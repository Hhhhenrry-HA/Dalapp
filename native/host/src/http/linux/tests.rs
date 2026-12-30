//! Loopback only. A retry or an unsafe redirect can duplicate a charge or
//! leak the owner's credentials; a false EOF can commit a truncated reply.
use super::*;
use std::{
    io::{self, BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    process::{Child, Command, Stdio},
    sync::{Arc, atomic::AtomicBool, mpsc},
    thread,
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(5);

fn post(
    http: &Transport,
    url: &str,
    cancel: &Arc<AtomicBool>,
) -> Result<(u16, HttpBody), Dispatch> {
    http.post(&HttpRequest {
        url,
        headers: &[("Authorization", "Bearer sample".into())],
        body: b"{}",
        proxy: None,
        cancel,
    })
}

fn listener() -> TcpListener {
    TcpListener::bind("127.0.0.1:0").unwrap()
}

fn receive(listener: TcpListener) -> (TcpStream, String) {
    let mut stream = listener.accept().unwrap().0;
    stream.set_read_timeout(Some(WAIT)).unwrap();
    let mut input = BufReader::new(&mut stream);
    let mut head = String::new();
    while !head.ends_with("\r\n\r\n") {
        assert_ne!(input.read_line(&mut head).unwrap(), 0);
        assert!(head.len() <= HEAD);
    }
    if head.starts_with("POST ") {
        let mut body = [0; 2];
        input.read_exact(&mut body).unwrap();
        assert_eq!(&body, b"{}");
    }
    drop(input);
    (stream, head)
}

#[test]
fn chunked_reply_is_delivered_as_the_original_bytes() {
    let listener = listener();
    let url = format!("http://{}/v1/x", listener.local_addr().unwrap());
    let (seen, wait) = mpsc::channel();
    let server = thread::spawn(move || {
        let (mut stream, sent) = receive(listener);
        assert!(sent.starts_with("POST /v1/x HTTP/1.1\r\n"));
        assert!(sent.contains("\r\nAuthorization: Bearer sample\r\n"));
        stream.write_all(b"HTTP/1.1 103 Early Hints\r\nMcp-Session-Id: ignored\r\n\r\n\
            HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nmcp-session-id: current\r\n\r\n6\r\ndata: \r\n").unwrap();
        // The consumer must see the first event before we finish the reply.
        wait.recv_timeout(WAIT).unwrap();
        let block = vec![b'z'; HEAD * 2];
        write!(stream, "{:x}\r\n", block.len()).unwrap();
        stream.write_all(&block).unwrap();
        stream
            .write_all(b"\r\n0\r\nMcp-Session-Id: trailer\r\n\r\n")
            .unwrap();
    });
    let (status, mut stream, token) = Transport::new()
        .mcp_post(&HttpRequest {
            url: &url,
            headers: &[("Authorization", "Bearer sample".into())],
            body: b"{}",
            proxy: None,
            cancel: &Arc::default(),
        })
        .unwrap();
    assert_eq!(status, 200);
    assert_eq!(token.as_deref(), Some("current"));
    let mut first = [0; 6];
    stream.read_exact(&mut first).unwrap();
    assert_eq!(&first, b"data: ");
    seen.send(()).unwrap();
    let mut rest = Vec::new();
    stream.read_to_end(&mut rest).unwrap();
    assert_eq!(rest, vec![b'z'; HEAD * 2]);
    server.join().unwrap();
}

#[test]
fn refused_connection_is_proven_unsent() {
    let http = Transport::new();
    assert!(http.supports("https://api.example.test/v1"));
    let url = format!("http://{}/", listener().local_addr().unwrap());
    assert_eq!(
        post(&http, &url, &Arc::default()).err(),
        Some(Dispatch::NotSent)
    );
}

#[test]
fn cancel_or_disconnect_after_upload_never_resends_or_reports_unsent() {
    let http = Transport::new();
    for stop in [true, false] {
        let listener = listener();
        let address = listener.local_addr().unwrap();
        let first = listener.try_clone().unwrap();
        let cancelled = Arc::new(AtomicBool::new(false));
        let signal = cancelled.clone();
        let server = thread::spawn(move || {
            let (mut stream, _) = receive(first);
            if stop {
                signal.store(true, Ordering::Release);
                // Finite read timeout also catches a wait for response headers
                // that cannot be interrupted by the worker's stop signal.
                match stream.read(&mut [0]) {
                    Ok(0) => (),
                    Err(e) if e.kind() == io::ErrorKind::ConnectionReset => (),
                    result => panic!("cancelled socket still open: {result:?}"),
                }
            }
        });
        let url = format!("http://{address}/");
        assert_eq!(post(&http, &url, &cancelled).err(), Some(Dispatch::Unknown));
        server.join().unwrap();
        listener.set_nonblocking(true).unwrap();
        assert_eq!(
            listener.accept().unwrap_err().kind(),
            io::ErrorKind::WouldBlock
        );
    }
}

#[test]
fn proxy_cannot_see_origin_headers_and_redirects_are_not_followed() {
    let http = Transport::new();
    let proxy = listener();
    let route = proxy.local_addr().unwrap().to_string();
    let server = thread::spawn(move || {
        let (mut stream, head) = receive(proxy);
        assert!(head.starts_with("CONNECT provider.invalid:443 "));
        assert!(!head.contains("sample"));
        stream
            .write_all(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            .unwrap();
    });
    let reply = http.post(&HttpRequest {
        url: "https://provider.invalid/v1",
        headers: &[("x-api-key", "sample".into())],
        body: b"{}",
        proxy: Some(&route),
        cancel: &Arc::default(),
    });
    assert_eq!(reply.err(), Some(Dispatch::NotSent));
    server.join().unwrap();

    let origin = listener();
    let url = format!("http://{}/", origin.local_addr().unwrap());
    let target = listener();
    let other = target.local_addr().unwrap();
    let server = thread::spawn(move || {
        let (mut stream, _) = receive(origin);
        write!(stream, "HTTP/1.1 307 Temporary Redirect\r\nLocation: http://{other}/\r\nContent-Length: 0\r\n\r\n").unwrap();
    });
    assert_eq!(post(&http, &url, &Arc::default()).unwrap().0, 307);
    server.join().unwrap();
    target.set_nonblocking(true).unwrap();
    assert_eq!(
        target.accept().unwrap_err().kind(),
        io::ErrorKind::WouldBlock
    );
}

// An approved public page never grants access to the owner's local services,
// even if the library resolves an unusual hostname to a loopback address.
#[test]
fn public_pages_cannot_use_local_models_or_a_proxy_to_reach_them() {
    let http = Transport::new();
    let local = listener();
    let address = local.local_addr().unwrap();
    let server = thread::spawn(move || {
        let (mut stream, request) = receive(local);
        assert!(request.starts_with("POST /model "));
        stream
            .write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n")
            .unwrap();
    });
    let url = format!("http://127.1:{}/", address.port());
    let route = address.to_string();
    for proxy in [None, Some(route.as_str())] {
        let read = http.get_public(&HttpRequest {
            url: &url,
            headers: &[],
            body: &[],
            proxy,
            cancel: &Arc::default(),
        });
        assert_eq!(read.err(), Some(Dispatch::NotSent));
    }
    let model = format!("http://{address}/model");
    assert_eq!(post(&http, &model, &Arc::default()).unwrap().0, 200);
    server.join().unwrap();
}

struct TlsServer(Child);
impl Drop for TlsServer {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

// Isolated trust root. Only the matching certificate AND host may receive
// the request. Neither a TLS rejection nor a missing CA can fall back to HTTP.
#[test]
fn tls_checks_certificate_and_hostname_before_dispatch() {
    check_runtime().unwrap();
    let temp = tempfile::tempdir().unwrap();
    let openssl = || {
        let mut command = Command::new("openssl");
        command
            .current_dir(temp.path())
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        command
    };
    assert!(
        openssl()
            .args([
                "req",
                "-new",
                "-x509",
                "-newkey",
                "rsa:2048",
                "-nodes",
                "-days",
                "1",
                "-subj",
                "/CN=127.0.0.1",
                "-addext",
                "subjectAltName=IP:127.0.0.1",
                "-keyout",
                "key.pem",
                "-out",
                "cert.pem",
            ])
            .status()
            .unwrap()
            .success()
    );
    let address = listener().local_addr().unwrap();
    let mut server = TlsServer(
        openssl()
            .args([
                "s_server",
                "-quiet",
                "-www",
                "-accept",
                &address.to_string(),
                "-cert",
                "cert.pem",
                "-key",
                "key.pem",
            ])
            .spawn()
            .unwrap(),
    );
    let deadline = Instant::now() + WAIT;
    while TcpStream::connect_timeout(&address, Duration::from_millis(100)).is_err() {
        assert!(server.0.try_wait().unwrap().is_none() && Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }
    let mut http = Transport::new();
    let request = |client: &Transport, host: &str| {
        client.get(&HttpRequest {
            url: &format!("https://{host}:{}/", address.port()),
            headers: &[("Authorization", "Bearer sample".into())],
            body: &[],
            proxy: None,
            cancel: &Arc::default(),
        })
    };
    assert_eq!(request(&http, "127.0.0.1").err(), Some(Dispatch::NotSent));
    http.roots = CString::new(temp.path().join("cert.pem").as_os_str().as_bytes()).unwrap();
    assert_eq!(request(&http, "localhost").err(), Some(Dispatch::NotSent));
    assert_eq!(request(&http, "127.0.0.1").unwrap().0, 200);
}
