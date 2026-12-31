use super::*;
use rustls::{
    ServerConfig, ServerConnection, StreamOwned,
    pki_types::{CertificateDer, PrivatePkcs8KeyDer},
};
use std::{
    io::Write,
    net::{SocketAddr, TcpListener, TcpStream, UdpSocket},
    sync::atomic::Ordering,
    thread,
};

pub(super) struct Socket {
    pub(super) identity: Identity,
    tcp: TcpListener,
    udp: UdpSocket,
    tls: Arc<ServerConfig>,
    pin: String,
}
impl Socket {
    pub(super) fn fresh() -> Result<Self> {
        let pair = rcgen::generate_simple_self_signed(vec![protocol::NAME.to_owned()])
            .map_err(|_| Error::Random)?;
        Self::open(Identity {
            port: 0,
            cert: pair.cert.der().to_vec(),
            key: pair.signing_key.serialize_der(),
        })
    }
    pub(super) fn open(mut identity: Identity) -> Result<Self> {
        let tls =
            ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
                .with_protocol_versions(&[&rustls::version::TLS13])
                .map_err(|_| Error::Invalid)?
                .with_no_client_auth()
                .with_single_cert(
                    vec![CertificateDer::from(identity.cert.clone())],
                    PrivatePkcs8KeyDer::from(identity.key.clone()).into(),
                )
                .map_err(|_| Error::Storage)?;
        let tcp = TcpListener::bind((Ipv4Addr::UNSPECIFIED, identity.port))?;
        tcp.set_nonblocking(true)?;
        identity.port = tcp.local_addr()?.port();
        let udp = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, identity.port))?;
        udp.set_nonblocking(true)?;
        Ok(Self {
            pin: digest(&identity.cert),
            identity,
            tcp,
            udp,
            tls: Arc::new(tls),
        })
    }
    fn locate(&self) {
        let mut bytes = [0; 128];
        if let Ok((64, source)) = self.udp.recv_from(&mut bytes)
            && private(source)
            && let Ok(nonce) = std::str::from_utf8(&bytes[..32])
            && hex(nonce, 32)
            && digest(protocol::beacon(&self.pin, nonce, false).as_bytes()).as_bytes()[..32]
                == bytes[32..64]
        {
            let reply = digest(protocol::beacon(&self.pin, nonce, true).as_bytes());
            // Local discovery is advisory. No request or registration follows it.
            let _ = self.udp.send_to(&reply.as_bytes()[..32], source);
        }
    }
}

fn private(address: SocketAddr) -> bool {
    matches!(address.ip(),IpAddr::V4(ip) if ip.is_private())
}

fn answer(
    link: &Link,
    host: &Resident,
    grant: &Grant,
    socket: &Arc<Socket>,
    tcp: TcpStream,
) -> io::Result<()> {
    let relayed = tcp.peer_addr()?.ip().is_loopback();
    let tls = ServerConnection::new(socket.tls.clone()).map_err(io::Error::other)?;
    let budget = Duration::from_secs(12);
    let stop = || host.stopping().load(Ordering::Acquire);
    let mut stream = StreamOwned::new(
        tls,
        protocol::Timed::new(tcp, Instant::now() + budget, &stop)?,
    );
    protocol::send(&mut stream, &protocol::hello(host.identity()), 512)?;
    let frame = protocol::receive(&mut stream, protocol::REQUEST)?;
    let reply = link
        .dispatch(host, grant, socket, frame, relayed)
        .unwrap_or_else(|e| fault(crate::error_code(e)));
    // Recheck after any blocking resident call and before disclosing data.
    if reply["status"] == "ok"
        && let Some(generation) = reply.get("generation")
    {
        let current = link.state(host.identity()).map_err(io::Error::other)?;
        if current.record.as_ref().is_none_or(|r| {
            *generation != r.generation
                || reply["visitor"]
                    .as_str()
                    .is_some_and(|id| !r.visitors.contains_key(id))
        }) {
            return Err(io::ErrorKind::PermissionDenied.into());
        }
    }
    stream.sock.reset(budget);
    protocol::send(&mut stream, &reply, protocol::RESPONSE)?;
    stream.conn.send_close_notify();
    stream.flush()
}

pub(super) fn listen(link: &Link, host: &Resident, grant: &Grant) {
    let mut resume = Instant::now();
    let capacity = Arc::new(());
    thread::scope(|scope| {
        while !host.stopping().load(Ordering::Acquire) {
            let socket = link.state(host.identity()).ok().and_then(|mut s| {
                if s.open.is_none()
                    && Instant::now() >= resume
                    && let Some(r) = &s.record
                {
                    // A temporarily occupied port must not prevent local work.
                    resume = Instant::now() + Duration::from_secs(5);
                    s.open = Socket::open(r.identity.clone()).ok().map(Arc::new);
                }
                s.open.clone()
            });
            let Some(sock) = socket else {
                thread::sleep(Duration::from_millis(250));
                continue;
            };
            sock.locate();
            if Arc::strong_count(&capacity) <= 4
                && let Ok((tcp, remote)) = sock.tcp.accept()
            {
                if (private(remote) && tcp.local_addr().is_ok_and(private))
                    || (remote.ip().is_loopback()
                        && tcp.local_addr().is_ok_and(|addr| addr.ip().is_loopback()))
                {
                    let slot = capacity.clone();
                    let _connection = thread::Builder::new()
                        .name("dalapp-phone".into())
                        .spawn_scoped(scope, move || {
                            let _slot = slot;
                            // A broken TLS stream is terminal for this request. A
                            // missing receipt is resolved by the caller, never replayed.
                            let _closed = answer(link, host, grant, &sock, tcp);
                        });
                }
            } else {
                thread::sleep(Duration::from_millis(20));
            }
        }
    })
}
