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

pub fn exchange(
    address: &mut Address,
    expected: &str,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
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
) -> Result<Value> {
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
        protocol::send(&mut stream, frame, protocol::REQUEST).map_err(|e| {
            if e.kind() == io::ErrorKind::InvalidInput {
                Error::Budget
            } else {
                Error::Unconfirmed
            }
        })?;
        return protocol::receive(&mut stream, protocol::RESPONSE).map_err(|_| Error::Unconfirmed);
    }
    if cancel() {
        return Err(Error::Stale);
    }
    if mismatch {
        return Ok(fail("PC_IDENTITY"));
    }
    Ok(fail("PC_OFFLINE"))
}
