//! HTTP/1.1 over a plain TCP stream. Linux uses it for loopback and LAN
//! engines; HTTPS needs a TLS stack this build does not carry, so `supports`
//! reports it and the service shows as unavailable instead of silently failing.
use super::{CONNECT_MS, IDLE_MS, SEND_MS, parse};
use dalapp_resident::{Dispatch, Http, HttpBody, HttpRequest};
use std::{
    io::{self, BufRead, BufReader, Read, Write},
    net::{TcpStream, ToSocketAddrs},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

const POLL: Duration = Duration::from_millis(25);
const HEAD: usize = 64 << 10;

pub(crate) struct Plain;

impl Plain {
    fn send(&self, method: &str, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        let url = parse(request.url).map_err(|_| Dispatch::NotSent)?;
        if url.secure {
            return Err(Dispatch::NotSent);
        }
        let (address, target) = match request.proxy {
            Some(proxy) => (proxy.to_owned(), request.url.to_owned()),
            None => (
                format!("{}:{}", bracket(url.host), url.port),
                url.path.into(),
            ),
        };
        let stream = connect(&address).map_err(|_| Dispatch::NotSent)?;
        if request.cancel.load(Ordering::Acquire) {
            return Err(Dispatch::NotSent);
        }
        let mut head = format!(
            "{method} {target} HTTP/1.1\r\nHost: {}:{}\r\nConnection: close\r\n",
            bracket(url.host),
            url.port,
        );
        if !request.body.is_empty() || method == "POST" {
            head.push_str(&format!("Content-Length: {}\r\n", request.body.len()));
        }
        for (name, value) in request.headers {
            head.push_str(&format!("{name}: {value}\r\n"));
        }
        head.push_str("\r\n");
        let mut writer = &stream;
        // Once any byte may have left, the outcome is unknown.
        stream
            .set_write_timeout(Some(Duration::from_millis(SEND_MS.into())))
            .map_err(|_| Dispatch::NotSent)?;
        writer
            .write_all(head.as_bytes())
            .and_then(|()| {
                if request.body.is_empty() {
                    Ok(())
                } else {
                    writer.write_all(request.body)
                }
            })
            .map_err(|_| Dispatch::Unknown)?;
        let mut reader = BufReader::new(Watched::new(stream, request.cancel.clone()));
        let (status, framing) = response_head(&mut reader).map_err(|_| Dispatch::Unknown)?;
        let body: HttpBody = match framing {
            Framing::Chunked => Box::new(BufReader::new(Chunked {
                inner: reader,
                left: 0,
                done: false,
            })),
            Framing::Length(n) => Box::new(reader.take(n)),
            Framing::Close => Box::new(reader),
        };
        Ok((status, body))
    }
}

impl Http for Plain {
    fn supports(&self, url: &str) -> bool {
        parse(url).is_ok_and(|u| !u.secure)
    }

    fn post(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.send("POST", request)
    }

    fn get(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.send("GET", request)
    }
}

fn bracket(host: &str) -> String {
    if host.contains(':') {
        format!("[{host}]")
    } else {
        host.to_owned()
    }
}

fn connect(address: &str) -> io::Result<TcpStream> {
    let mut last = io::Error::from(io::ErrorKind::NotFound);
    for addr in address.to_socket_addrs()? {
        match TcpStream::connect_timeout(&addr, Duration::from_millis(CONNECT_MS.into())) {
            Ok(stream) => return Ok(stream),
            Err(e) => last = e,
        }
    }
    Err(last)
}

/// Reads observe the worker's stop signal and an idle limit.
struct Watched {
    stream: TcpStream,
    cancel: Arc<AtomicBool>,
}
impl Watched {
    fn new(stream: TcpStream, cancel: Arc<AtomicBool>) -> Self {
        Self { stream, cancel }
    }
}
impl Read for Watched {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let idle = Instant::now() + Duration::from_millis(IDLE_MS.into());
        self.stream.set_read_timeout(Some(POLL))?;
        loop {
            if self.cancel.load(Ordering::Acquire) {
                return Err(io::ErrorKind::ConnectionAborted.into());
            }
            match self.stream.read(buf) {
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    if Instant::now() >= idle {
                        return Err(io::ErrorKind::TimedOut.into());
                    }
                }
                other => return other,
            }
        }
    }
}

enum Framing {
    Chunked,
    Length(u64),
    Close,
}

fn line(reader: &mut impl BufRead, budget: &mut usize) -> io::Result<String> {
    let mut bytes = Vec::new();
    reader.take(*budget as u64).read_until(b'\n', &mut bytes)?;
    *budget = budget
        .checked_sub(bytes.len())
        .ok_or(io::ErrorKind::InvalidData)?;
    if bytes.pop() != Some(b'\n') {
        return Err(io::ErrorKind::InvalidData.into());
    }
    if bytes.last() == Some(&b'\r') {
        bytes.pop();
    }
    String::from_utf8(bytes).map_err(|_| io::ErrorKind::InvalidData.into())
}

fn response_head(reader: &mut impl BufRead) -> io::Result<(u16, Framing)> {
    let mut budget = HEAD;
    let status_line = line(reader, &mut budget)?;
    let mut parts = status_line.split(' ');
    if !parts.next().is_some_and(|v| v.starts_with("HTTP/1.")) {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let status: u16 = parts
        .next()
        .and_then(|s| s.parse().ok())
        .ok_or(io::ErrorKind::InvalidData)?;
    let mut framing = Framing::Close;
    loop {
        let header = line(reader, &mut budget)?;
        if header.is_empty() {
            return Ok((status, framing));
        }
        let (name, value) = header.split_once(':').ok_or(io::ErrorKind::InvalidData)?;
        let value = value.trim();
        if name.eq_ignore_ascii_case("transfer-encoding") {
            if !value.eq_ignore_ascii_case("chunked") {
                return Err(io::ErrorKind::InvalidData.into());
            }
            framing = Framing::Chunked;
        } else if name.eq_ignore_ascii_case("content-length")
            && !matches!(framing, Framing::Chunked)
        {
            framing = Framing::Length(value.parse().map_err(|_| io::ErrorKind::InvalidData)?);
        }
    }
}

struct Chunked<R> {
    inner: R,
    left: u64,
    done: bool,
}
impl<R: BufRead> Read for Chunked<R> {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        if self.done || buf.is_empty() {
            return Ok(0);
        }
        if self.left == 0 {
            let mut budget = HEAD;
            let size = line(&mut self.inner, &mut budget)?;
            let size = size.split(';').next().unwrap_or("").trim();
            self.left = u64::from_str_radix(size, 16).map_err(|_| io::ErrorKind::InvalidData)?;
            if self.left == 0 {
                // Trailers end with an empty line.
                while !line(&mut self.inner, &mut budget)?.is_empty() {}
                self.done = true;
                return Ok(0);
            }
        }
        let want = buf.len().min(self.left as usize);
        let n = self.inner.read(&mut buf[..want])?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        self.left -= n as u64;
        if self.left == 0 {
            let mut budget = 2;
            if !line(&mut self.inner, &mut budget)?.is_empty() {
                return Err(io::ErrorKind::InvalidData.into());
            }
        }
        Ok(n)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{net::TcpListener, thread};

    fn request(url: &str, cancel: &Arc<AtomicBool>) -> Result<(u16, HttpBody), Dispatch> {
        let headers = [("Authorization", "Bearer k".to_owned())];
        Plain.post(&HttpRequest {
            url,
            headers: &headers,
            body: b"{}",
            proxy: None,
            cancel,
        })
    }

    #[test]
    fn chunked_reply_is_delivered_as_the_original_bytes() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = thread::spawn(move || {
            let (mut s, _) = listener.accept().unwrap();
            let mut seen = Vec::new();
            let mut buf = [0; 4096];
            while !seen.ends_with(b"{}") {
                let n = s.read(&mut buf).unwrap();
                seen.extend_from_slice(&buf[..n]);
            }
            s.write_all(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n6\r\ndata: \r\n3\r\nok\n\r\n0\r\n\r\n")
                .unwrap();
            String::from_utf8(seen).unwrap()
        });
        let cancel = Arc::default();
        let (status, mut body) =
            request(&format!("http://127.0.0.1:{port}/v1/x"), &cancel).unwrap();
        let mut text = String::new();
        body.read_to_string(&mut text).unwrap();
        assert_eq!((status, text.as_str()), (200, "data: ok\n"));
        let sent = server.join().unwrap();
        assert!(sent.starts_with("POST /v1/x HTTP/1.1\r\n"));
        assert!(sent.contains("\r\nAuthorization: Bearer k\r\n"));
    }

    #[test]
    fn refused_connection_is_proven_unsent() {
        let port = TcpListener::bind("127.0.0.1:0")
            .unwrap()
            .local_addr()
            .unwrap()
            .port();
        let cancel = Arc::default();
        assert_eq!(
            request(&format!("http://127.0.0.1:{port}/"), &cancel).err(),
            Some(Dispatch::NotSent)
        );
        assert!(!Plain.supports("https://api.example.test/v1"));
    }
}
