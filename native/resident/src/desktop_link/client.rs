//! A QR pins the exact certificate. The standard rustls provider verifies
//! possession of its private key on every new connection. A new IP is only
//! a hint; never send application bytes to an unverified listener.
use crate::desktop_link::{self as protocol, Address};
use dalapp_kernel::{Credential, Error, Result};
use serde_json::{Value, json};
fn fail(code: &str) -> Value {
    json!({"status":"error","code":code})
}
use rustls::{
    CertificateError, ClientConfig, ClientConnection, DigitallySignedStruct, SignatureScheme,
    StreamOwned,
    client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
    crypto::{self, WebPkiSupportedAlgorithms},
    pki_types::{CertificateDer, ServerName, UnixTime},
};
use sha2::{Digest, Sha256};
use std::{
    io,
    net::{Ipv4Addr, SocketAddr, TcpStream, UdpSocket},
    sync::Arc,
    time::{Duration, Instant},
};

#[derive(Debug)]
struct Pin(String, WebPkiSupportedAlgorithms);
type Tls<T> = std::result::Result<T, rustls::Error>;
impl ServerCertVerifier for Pin {
    fn verify_server_cert(
        &self,
        leaf: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Tls<ServerCertVerified> {
        let pin: String = Sha256::digest(leaf.as_ref())
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        if pin != self.0 {
            return Err(CertificateError::UnknownIssuer.into());
        }
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        message: &[u8],
        leaf: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Tls<HandshakeSignatureValid> {
        crypto::verify_tls12_signature(message, leaf, signature, &self.1)
    }
    fn verify_tls13_signature(
        &self,
        message: &[u8],
        leaf: &CertificateDer<'_>,
        signature: &DigitallySignedStruct,
    ) -> Tls<HandshakeSignatureValid> {
        crypto::verify_tls13_signature(message, leaf, signature, &self.1)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.1.supported_schemes()
    }
}

fn fingerprint(s: &str) -> String {
    Sha256::digest(s.as_bytes())
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect()
}
fn locate(address: &Address) -> Result<Option<Ipv4Addr>> {
    let nonce: String = Credential::issue()?.key_bytes()[..16]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect();
    let query = fingerprint(&protocol::beacon(&address.pin, &nonce, false));
    let reply = fingerprint(&protocol::beacon(&address.pin, &nonce, true));
    let udp = UdpSocket::bind((Ipv4Addr::UNSPECIFIED, 0))?;
    udp.set_broadcast(true)?;
    udp.set_read_timeout(Some(Duration::from_millis(500)))?;
    let body = format!("{nonce}{}", &query[..32]);
    udp.send_to(body.as_bytes(), (Ipv4Addr::BROADCAST, address.port))?;
    let mut bytes = [0; 64];
    if let Ok((32, SocketAddr::V4(remote))) = udp.recv_from(&mut bytes)
        && remote.ip().is_private()
        && remote.port() == address.port
        && bytes[..32] == reply.as_bytes()[..32]
    {
        return Ok(Some(*remote.ip()));
    }
    Ok(None)
}

fn connect<'a>(
    config: Arc<ClientConfig>,
    address: &Address,
    ip: Ipv4Addr,
    deadline: Instant,
    cancel: &'a dyn Fn() -> bool,
) -> Result<StreamOwned<ClientConnection, protocol::Timed<'a>>> {
    if !ip.is_private() {
        return Err(Error::Denied);
    }
    let tcp = TcpStream::connect_timeout(&(ip, address.port).into(), Duration::from_millis(800))?;
    let tcp = protocol::Timed::new(
        tcp,
        deadline.min(Instant::now() + Duration::from_secs(4)),
        cancel,
    )?;
    let name = ServerName::try_from(protocol::NAME).map_err(|_| Error::Invalid)?;
    let tls = ClientConnection::new(config, name).map_err(|_| Error::Invalid)?;
    let mut stream = StreamOwned::new(tls, tcp);
    let hello = protocol::receive(&mut stream, 512).map_err(|e| match e.kind() {
        io::ErrorKind::InvalidData => Error::Denied,
        _ => Error::Io(e),
    })?;
    if hello != protocol::hello(&address.home) {
        return Err(Error::Denied);
    }
    stream.sock.reset(Duration::from_secs(16));
    Ok(stream)
}

/// Only a local failure before submission permits another route. A code
/// in an application reply is not evidence that nothing was written.
pub enum Delivery {
    Before(Value),
    Attempted(Result<Value>),
}

impl Delivery {
    pub fn response(self) -> Result<Value> {
        match self {
            Self::Before(reply) => Ok(reply),
            Self::Attempted(result) => result,
        }
    }
}

/// Direct TLS and the relay share the same preflight. Once writing begins,
/// even an InvalidInput from the stream says nothing about remote execution.
pub fn submit(stream: &mut (impl io::Read + io::Write), frame: &Value) -> Result<Delivery> {
    let bytes = protocol::frame_bytes(frame, protocol::REQUEST).map_err(|error| match error.kind() {
        io::ErrorKind::InvalidInput => Error::Budget,
        _ => Error::Content,
    })?;
    let reply = protocol::write_frame(stream, &bytes)
        .and_then(|_| protocol::receive(stream, protocol::RESPONSE))
        .map_err(|_| Error::Unconfirmed)
        .and_then(|reply| {
            if crate::management::valid_reply(&reply) { Ok(reply) } else { Err(Error::Unconfirmed) }
        });
    Ok(Delivery::Attempted(reply))
}

pub enum GuestFailure {
    Before(Error),
    Rejected(Error),
    Unknown,
}

pub enum GuestResult {
    Joined(crate::generated::web::Visitor),
    Dialog(crate::generated::web::VisitDialog),
    Confirmed,
}

/// A visit has its own connection, one request and one response. A dropped
/// send acknowledgement permits one read of that exact request, never a send.
pub fn visit(
    address: &mut Address,
    mut frame: protocol::GuestFrame,
    cancel: &dyn Fn() -> bool,
) -> std::result::Result<GuestResult, GuestFailure> {
    use protocol::{GuestCall::Visit, GuestRequest};
    if let Visit(GuestRequest::Send { request, text, .. }) = &frame.call
        && (!protocol::hex(request, 32) || !GuestRequest::valid_text(text))
    {
        return Err(GuestFailure::Before(Error::Invalid));
    }
    match visit_once(address, &frame, cancel) {
        Err(GuestFailure::Unknown) if !cancel() => {
            let Visit(GuestRequest::Send { assistant, request, .. }) = frame.call else {
                return Err(GuestFailure::Unknown);
            };
            frame.call = Visit(GuestRequest::Lookup { assistant, request });
            // Not found, revoked or offline *during lookup* says nothing
            // about whether the earlier submission was admitted.
            visit_once(address, &frame, cancel).map_err(|_| GuestFailure::Unknown)
        }
        result => result,
    }
}

fn visit_once(
    address: &mut Address,
    frame: &protocol::GuestFrame,
    cancel: &dyn Fn() -> bool,
) -> std::result::Result<GuestResult, GuestFailure> {
    use GuestFailure::{Before, Rejected, Unknown};
    use crate::Code;
    use protocol::{GuestCall, GuestReply, GuestRequest};
    let data = serde_json::to_value(frame).map_err(|_| Before(Error::Invalid))?;
    let raw = match deliver(address, &frame.home, &data, cancel).map_err(Before)? {
        Delivery::Before(status) if status["code"] == "PC_OFFLINE" => return Err(Before(Error::Missing)),
        Delivery::Before(_) => return Err(Before(Error::Denied)),
        Delivery::Attempted(reply) => reply.map_err(|_| Unknown)?,
    };
    let value = match serde_json::from_value(raw).map_err(|_| Unknown)? {
        GuestReply::Ok { visitor, value } if visitor == frame.visitor => value,
        GuestReply::Error { code } => return Err(match code {
            Code::Busy => Rejected(Error::Busy),
            Code::Denied => Rejected(Error::Denied),
            Code::Stale => Rejected(Error::Stale),
            Code::Missing if matches!(frame.call, GuestCall::Visit(GuestRequest::Send { .. })) => Rejected(Error::Stale),
            Code::Invalid => Rejected(Error::Invalid),
            _ => Unknown,
        }),
        _ => return Err(Unknown),
    };
    match &frame.call {
        GuestCall::Join(invite) => {
            let row: crate::generated::web::Visitor = serde_json::from_value(value).map_err(|_| Unknown)?;
            if row.id != frame.visitor || row.peer != frame.phone || row.assistant != invite.assistant {
                return Err(Unknown);
            }
            Ok(GuestResult::Joined(row))
        }
        GuestCall::Visit(GuestRequest::Dialog { .. }) => {
            serde_json::from_value(value).map(GuestResult::Dialog).map_err(|_| Unknown)
        }
        GuestCall::Visit(_) if value == true => Ok(GuestResult::Confirmed),
        _ => Err(Unknown),
    }
}

pub fn deliver(
    address: &mut Address,
    expected: &str,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Delivery> {
    if !address.valid() || address.home != expected {
        return Err(Error::Storage);
    }
    let config = client_config(address)?;
    direct(address, config, frame, cancel)
}

pub fn client_config(address: &Address) -> Result<Arc<ClientConfig>> {
    let provider = crypto::ring::default_provider();
    let verifier = Pin(
        address.pin.clone(),
        provider.signature_verification_algorithms,
    );
    let config = Arc::new(
        ClientConfig::builder_with_provider(Arc::new(provider))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|_| Error::Invalid)?
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(verifier))
            .with_no_client_auth(),
    );
    Ok(config)
}

fn direct(
    address: &mut Address,
    config: Arc<ClientConfig>,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Delivery> {
    let deadline = Instant::now() + Duration::from_secs(6);
    let mut candidates = address.addresses.clone().into_iter();
    let mut discovery = true;
    let mut mismatch = false;
    while Instant::now() < deadline && !cancel() {
        let ip = if let Some(ip) = candidates.next() {
            ip
        } else if discovery {
            discovery = false;
            match locate(address) {
                Ok(Some(ip)) => ip,
                Ok(None) | Err(Error::Io(_)) => break,
                Err(e) => return Err(e),
            }
        } else {
            break;
        };
        let mut stream = match connect(config.clone(), address, ip, deadline, cancel) {
            Err(Error::Io(_)) => continue,
            Err(Error::Denied) => {
                mismatch = true;
                continue;
            }
            other => other?,
        };
        if cancel() {
            return Err(Error::Stale);
        }
        address.addresses.retain(|v| *v != ip);
        address.addresses.insert(0, ip);
        address.addresses.truncate(protocol::ADDRESSES);
        // From here on, a write may already have been accepted. Do not
        // proceed to another address, even if the first reply is lost.
        return submit(&mut stream, frame);
    }
    if cancel() {
        return Err(Error::Stale);
    }
    if mismatch {
        return Ok(Delivery::Before(fail("PC_IDENTITY")));
    }
    Ok(Delivery::Before(fail("PC_OFFLINE")))
}
