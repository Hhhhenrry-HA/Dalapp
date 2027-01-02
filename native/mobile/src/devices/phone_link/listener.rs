use super::*;
use wire::{GuestCall, GuestFrame, GuestRequest};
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

pub(super) fn private_ip(ip: Option<&str>) -> Option<Ipv4Addr> {
    ip?.parse::<Ipv4Addr>().ok().filter(Ipv4Addr::is_private)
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
        let raw = wire::receive(&mut io, dalapp_resident::FORWARD_LIMIT)?;
        let result = serde_json::from_value::<GuestFrame>(raw).map_err(|_| Error::Invalid)
            .and_then(|frame| self.dispatch(frame, &epoch));
        let reply = result.unwrap_or_else(|error| wire::GuestReply::Error { code: dalapp_resident::Code::from(error) });
        wire::send(&mut io, &json!(reply), wire::RESPONSE)
    }
    fn dispatch(&self, frame: GuestFrame, epoch: &std::cell::Cell<Option<u64>>) -> Result<wire::GuestReply> {
        let host = resident(self.handle)?;
        let id = frame.visitor.as_str();
        let peer = frame.phone.as_str();
        let secret = frame.secret.as_str();
        if !hex(id, 32)
            || !hex(peer, 32)
            || !hex(secret, 64)
            || peer == self.home
            || frame.home != self.home
            || host.identity() != self.home
            || host.stopping().load(Ordering::Acquire)
        {
            return Err(Error::Denied);
        }
        let verifier = crate::fingerprint(secret);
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
        if let GuestCall::Join(invite) = &frame.call && !book.visitors.contains_key(id) {
            let offer = state
                .offer
                .as_ref()
                .filter(|o| {
                    o.until > Instant::now()
                        && invite.code == o.code
                        && invite.assistant == o.assistant
                        && invite.address.home == self.home
                        && invite.address.pin == pin(&book)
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
        let v = book.visitors.get_mut(id)
            .filter(|v| v.peer == peer && v.verifier == verifier && frame.call.assistant() == v.assistant)
            .ok_or(Error::Denied)?;
        let value = match frame.call {
            GuestCall::Join(_) => json!(v.summary(id)),
            GuestCall::Visit(request) => {
                if matches!(&request, GuestRequest::Send { .. }) {
                    let (origin, _) = v.forward.ok_or(Error::Stale)?;
                    if v.receipt_origin != Some(origin) {
                        v.receipt_origin = Some(origin);
                        save(&mut env, vault, &slot, &book)?;
                    }
                }
                visit(&host, &book.visitors[id], id, request)?
            }
        };
        Ok(wire::GuestReply::Ok { visitor: frame.visitor, value })
    }
}

fn visit(host: &Resident, v: &Visitor, id: &str, input: GuestRequest) -> Result<Value> {
    let target = dalapp_kernel::Target {
        home: host.identity().into(),
        assistant: v.assistant.clone(),
    };
    let key = |nonce: String| -> Result<String> {
        if !hex(&nonce, 32) { return Err(Error::Invalid); }
        Ok(format!("guest:{id}:{nonce}"))
    };
    let (request, text, seen) = match input {
        GuestRequest::Dialog { after, .. } => {
            let page = host.visitor_dialog(target, after, v.forward.is_some())?;
            return Ok(json!(page));
        }
        GuestRequest::Lookup { request, .. } => {
            let origin = v.receipt_origin.ok_or(Error::Missing)?;
            run(host, Intent::Lookup { target, request: key(request)?, origin: Some(origin) })?;
            return Ok(json!(true));
        }
        GuestRequest::Send { request, text, history, selection, policy, .. } => (
            key(request)?, text, dalapp_kernel::chat::Seen { history, selection, policy, compaction: None },
        ),
    };
    let (_, token) = v.forward.ok_or(Error::Denied)?;
    let message = serde_json::to_vec(&dalapp_resident::ForwardMessage {
        protocol: PROTOCOL, target, request, text,
    }).map_err(|_| Error::Invalid)?;
    use dalapp_resident::Code;
    match host.forward_seen(&Credential::restore(token), &message, seen) {
        Response::Ok(_) => Ok(json!(true)),
        Response::Error(Code::Busy) => Err(Error::Busy),
        Response::Error(Code::Stale | Code::Missing) => Err(Error::Stale),
        Response::Error(Code::Denied) => Err(Error::Denied),
        Response::Error(Code::Invalid) => Err(Error::Invalid),
        _ => Err(Error::Unconfirmed),
    }
}
