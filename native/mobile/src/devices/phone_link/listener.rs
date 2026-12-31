use super::*;
use jni::{JavaVM, objects::GlobalRef};
use rustls::{
    ServerConfig, ServerConnection, StreamOwned,
    pki_types::{CertificateDer, PrivatePkcs8KeyDer},
};
use sha2::{Digest, Sha256};
use std::{
    io,
    net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, UdpSocket},
    sync::Weak,
    thread,
};

pub(super) fn pin(book: &Book) -> String {
    Sha256::digest(&book.cert)
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}

pub(super) fn private_ip(req: &Value) -> Option<Ipv4Addr> {
    req["ip"]
        .as_str()?
        .parse::<Ipv4Addr>()
        .ok()
        .filter(Ipv4Addr::is_private)
}

struct Gate {
    active: Arc<AtomicBool>,
    state: Weak<Mutex<State>>,
    handle: i64,
    home: String,
    vm: JavaVM,
    vault: GlobalRef,
    tls: Arc<ServerConfig>,
}

pub(super) fn open(
    env: &mut JNIEnv,
    vault: &JObject,
    book: &mut Book,
    home: &str,
    ip: Ipv4Addr,
    handle: i64,
    state: Weak<Mutex<State>>,
) -> Result<Arc<AtomicBool>> {
    let first = book.port == 0;
    if first {
        let pair = rcgen::generate_simple_self_signed(vec![wire::NAME.to_owned()])
            .map_err(|_| Error::Random)?;
        book.cert = pair.cert.der().to_vec();
        book.key = pair.signing_key.serialize_der();
    }
    let tls =
        ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|_| Error::Invalid)?
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(book.cert.clone())],
                PrivatePkcs8KeyDer::from(book.key.clone()).into(),
            )
            .map_err(|_| Error::Storage)?;
    let tcp = TcpListener::bind((ip, book.port))?;
    tcp.set_nonblocking(true)?;
    book.port = tcp.local_addr()?.port();
    let udp = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, book.port))?;
    udp.set_nonblocking(true)?;
    let active = Arc::new(AtomicBool::new(true));
    let gate = Arc::new(Gate {
        active: active.clone(),
        state,
        handle,
        home: home.into(),
        vm: env.get_java_vm().map_err(|_| Error::Storage)?,
        vault: env.new_global_ref(vault).map_err(|_| Error::Storage)?,
        tls: Arc::new(tls),
    });
    let fingerprint = pin(book);
    if first {
        save(env, vault, &key(home), book)?;
    }
    thread::Builder::new()
        .name("phone-share".into())
        .spawn(move || {
            while gate.active.load(Ordering::Acquire) && gate.state.strong_count() > 0 {
                let mut buf = [0u8; 65];
                if let Ok((64, SocketAddr::V4(addr))) = udp.recv_from(&mut buf)
                    && addr.ip().is_private()
                    && let Ok(nonce) = std::str::from_utf8(&buf[..32])
                    && hex(nonce, 32)
                    && buf[32..64]
                        == crate::fingerprint(&wire::beacon(&fingerprint, nonce, false)).as_bytes()
                            [..32]
                {
                    let reply = crate::fingerprint(&wire::beacon(&fingerprint, nonce, true));
                    // Discovery is advisory; the TLS listener remains usable by address.
                    let _ = udp.send_to(&reply.as_bytes()[..32], addr);
                }
                match tcp.accept() {
                    Ok((stream, SocketAddr::V4(peer)))
                        if peer.ip().is_private() && Arc::strong_count(&gate) <= 4 =>
                    {
                        let endpoint = gate.clone();
                        if thread::Builder::new()
                            .name("phone-visitor".into())
                            .spawn(move || {
                                // A failed TLS handshake or malformed frame only closes this visitor.
                                let _ = endpoint.answer(stream);
                            })
                            .is_err()
                        {
                            break;
                        }
                    }
                    Ok(_) => {}
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        thread::sleep(Duration::from_millis(80))
                    }
                    Err(_) => break,
                }
            }
            gate.active.store(false, Ordering::Release);
        })?;
    Ok(active)
}

impl Gate {
    fn answer(&self, tcp: TcpStream) -> io::Result<()> {
        // Do not hold the host lock during socket writes. A revocation also
        // interrupts an in-flight reply on its next transfer.
        let epoch = std::cell::Cell::new(None);
        let stop = || {
            !self.active.load(Ordering::Acquire)
                || epoch.get().is_some_and(|n: u64| {
                    !self
                        .state
                        .upgrade()
                        .is_some_and(|s| s.lock().is_ok_and(|state| state.generation == n))
                })
        };
        let tls = ServerConnection::new(self.tls.clone()).map_err(io::Error::other)?;
        let mut io = StreamOwned::new(
            tls,
            wire::Timed::new(tcp, Instant::now() + Duration::from_secs(12), &stop)?,
        );
        wire::send(&mut io, &wire::hello(&self.home), 512)?;
        let frame = wire::receive(&mut io, 400 * 1024)?;
        let reply = match self.dispatch(&frame, &epoch) {
            Ok(value) => json!({"status":"ok","visitor":frame["visitor"],"value":value}),
            Err(e) => json!({"status":"error","code":dalapp_resident::Code::from(e)}),
        };
        wire::send(&mut io, &reply, wire::RESPONSE)
    }
    fn dispatch(&self, frame: &Value, epoch: &std::cell::Cell<Option<u64>>) -> Result<Value> {
        let host = resident(self.handle)?;
        let id = field(frame, "visitor")?;
        let peer = field(frame, "phone")?;
        let secret = field(frame, "secret")?;
        if !hex(id, 32)
            || !hex(peer, 32)
            || !hex(secret, 64)
            || peer == self.home
            || frame["home"] != self.home
            || host.identity() != self.home
            || host.stopping().load(Ordering::Acquire)
        {
            return Err(Error::Denied);
        }
        let verifier = crate::fingerprint(secret);
        let data = &frame["data"];
        let state = self.state.upgrade().ok_or(Error::Stale)?;
        let mut state = state.lock().map_err(|_| Error::Poisoned)?;
        if !self.active.load(Ordering::Acquire)
            || !state
                .live
                .as_ref()
                .is_some_and(|v| Arc::ptr_eq(v, &self.active))
        {
            return Err(Error::Denied);
        }
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Error::Storage)?;
        epoch.set(Some(state.generation));
        let slot = key(&self.home);
        let vault = self.vault.as_obj();
        let mut book: Book = read(&mut env, vault, &slot)?;
        if frame["method"] == "join" && !book.visitors.contains_key(id) {
            let offer = state
                .offer
                .as_ref()
                .filter(|o| {
                    o.until > Instant::now()
                        && data["code"] == o.code
                        && data["assistant"] == o.assistant
                })
                .ok_or(Error::Denied)?;
            if book.visitors.len() >= 32 {
                return Err(Error::Budget);
            }
            book.visitors.insert(
                id.into(),
                Visitor {
                    assistant: offer.assistant.clone(),
                    verifier: verifier.clone(),
                    peer: peer.into(),
                    forward: None,
                    receipt_origin: None,
                },
            );
            save(&mut env, vault, &slot, &book)?;
            state.offer = None;
        }
        let v = book
            .visitors
            .get_mut(id)
            .filter(|v| {
                v.peer == peer && v.verifier == verifier && data["assistant"] == v.assistant
            })
            .ok_or(Error::Denied)?;
        match field(frame, "method")? {
            "join" => Ok(v.summary(id)),
            "visit" => {
                if data["op"] == "send" {
                    let (origin, _) = v.forward.ok_or(Error::Stale)?;
                    if v.receipt_origin != Some(origin) {
                        v.receipt_origin = Some(origin);
                        save(&mut env, vault, &slot, &book)?;
                    }
                }
                visit(&host, &book.visitors[id], id, data)
            }
            _ => Err(Error::Denied),
        }
    }
}

fn visit(host: &Resident, v: &Visitor, id: &str, data: &Value) -> Result<Value> {
    let target = json!({"home":host.identity(),"assistant":v.assistant});
    if data["op"] == "dialog" {
        let page = run(
            host,
            json!({"action":"peer_dialog","target":target,"after":data["after"]}),
        )?;
        let mut records = Vec::new();
        for record in page["records"].as_array().ok_or(Error::Content)? {
            let mut lines = vec![json!({"user":true,"text":record["question"]})];
            if let Some(parts) = record["additions"].as_array() {
                for part in parts {
                    lines.push(json!({"user":true,"text":part["text"]}));
                }
            }
            if let Some(text) = record["answer"].as_str() {
                lines.push(json!({"text":text}));
            }
            records.push(json!({"lines":lines,"phase":record["phase"]}));
        }
        return Ok(
            json!({"records":records,"next":page["next"],"ready":page["ready"],"send":v.forward.is_some(),
            "selection":page["selection"],"history":page["history"],"policy":page["policy"]}),
        );
    }
    let nonce = field(data, "request")?;
    if !hex(nonce, 32) {
        return Err(Error::Invalid);
    }
    let request = format!("guest:{id}:{nonce}");
    if data["op"] == "lookup" {
        let origin = v.receipt_origin.ok_or(Error::Missing)?;
        run(
            host,
            json!({"action":"lookup","target":target,"request":request,"origin":origin}),
        )?;
        return Ok(json!(true));
    }
    if data["op"] != "send" {
        return Err(Error::Denied);
    }
    let (_, token) = v.forward.ok_or(Error::Denied)?;
    let seen = dalapp_kernel::chat::Seen {
        history: data["history"].as_i64().ok_or(Error::Invalid)?,
        selection: data["selection"].as_i64().ok_or(Error::Invalid)?,
        policy: data["policy"].as_i64().ok_or(Error::Invalid)?,
        compaction: None,
    };
    let message =
        json!({"protocol":PROTOCOL,"target":target,"request":request,"text":field(data,"text")?});
    use dalapp_resident::Code;
    match host.forward_seen(
        &Credential::restore(token),
        message.to_string().as_bytes(),
        seen,
    ) {
        Response::Ok(_) => Ok(json!(true)),
        Response::Error(Code::Busy) => Err(Error::Busy),
        Response::Error(Code::Stale | Code::Missing) => Err(Error::Stale),
        Response::Error(Code::Denied) => Err(Error::Denied),
        Response::Error(Code::Invalid) => Err(Error::Invalid),
        _ => Err(Error::Unconfirmed),
    }
}
