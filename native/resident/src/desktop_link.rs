//! LAN link between the management phone and its Windows resident. The
//! invitation is transient. A locator on its own never authorizes a request.
use serde::{Deserialize, Serialize};
#[cfg(feature = "desktop-client")]
pub mod client;
use serde_json::{Value, json};
use std::{
    io::{self, Read, Write},
    net::{Ipv4Addr, TcpStream},
    time::{Duration, Instant},
};

pub const QR: &str = "dalapp:win:1:";
pub const NAME: &str = "dalapp.local";
pub const REQUEST: usize = crate::Envelope::MAX_WIRE + 4096;
pub const RESPONSE: usize = 16 << 20;
pub const ADDRESSES: usize = 12;

/// Owner-only job setup, carried by the authenticated desktop link.
#[derive(Deserialize, Serialize)]
#[serde(tag = "method", content = "data", rename_all = "snake_case")]
pub enum JobCall {
    JobLinks(()),
    JobKey {
        id: String,
    },
    JobRemove {
        id: String,
    },
    JobAdd {
        id: String,
        sender: String,
        title: String,
        endpoint: SshEndpoint,
    },
}

#[derive(Deserialize, Serialize)]
pub struct JobKey {
    pub id: String,
    pub key: String,
}

#[derive(Clone, Deserialize, PartialEq, Eq, Serialize)]
pub struct SshEndpoint {
    pub host: String,
    pub user: String,
    pub port: u16,
    pub server: String,
    pub key: String,
}

/// The transient invitation printed as a desktop pairing QR code.
#[derive(Deserialize, Serialize)]
pub struct PairInvitation {
    pub address: Address,
    pub code: String,
}

#[derive(Deserialize, Serialize)]
pub struct PairCode {
    pub code: String,
}

/// An invitation is not a management QR. It grants access to one assistant.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GuestInvite {
    pub address: Address,
    pub assistant: String,
    pub code: String,
}

impl GuestInvite {
    pub fn valid_for(&self, home: &str) -> bool {
        self.address.valid() && self.address.home != home && hex(&self.assistant, 32) && hex(&self.code, 64)
    }
}

/// Visitor operations are deliberately smaller than an owner request. Both
/// Android and Windows speak this same LAN protocol, not the local UI model.
#[derive(Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum GuestRequest {
    Dialog {
        assistant: String,
        #[serde(skip_serializing_if = "Option::is_none")]
        after: Option<dalapp_kernel::chat::Cursor>,
    },
    Send {
        assistant: String,
        request: String,
        text: String,
        selection: i64,
        policy: i64,
        history: i64,
    },
    Lookup { assistant: String, request: String },
}

impl GuestRequest {
    pub fn valid_text(text: &str) -> bool {
        !text.trim().is_empty() && text.len() <= 65536
    }

    pub fn assistant(&self) -> &str {
        match self {
            Self::Dialog { assistant, .. } | Self::Send { assistant, .. }
            | Self::Lookup { assistant, .. } => assistant,
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "method", content = "data", rename_all = "snake_case")]
pub enum GuestCall {
    Join(GuestInvite),
    Visit(GuestRequest),
}

#[derive(Serialize, Deserialize)]
pub struct GuestFrame {
    pub home: String,
    pub phone: String,
    pub secret: String,
    pub visitor: String,
    #[serde(flatten)]
    pub call: GuestCall,
}

impl GuestCall {
    pub fn assistant(&self) -> &str {
        match self {
            Self::Join(invite) => &invite.assistant,
            Self::Visit(request) => request.assistant(),
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum GuestReply {
    Ok { visitor: String, value: Value },
    Error { code: crate::Code },
}

/// How the desktop reached the phone and whether a VPS route is configured.
#[derive(Deserialize, Serialize)]
pub struct PcLinkView {
    pub home: String,
    pub active: bool,
    pub authorized: bool,
    pub generation: String,
    pub windows: bool,
    pub relay: Option<PcRelayView>,
    pub relayed: bool,
}

#[derive(Deserialize, Serialize)]
pub struct PcRelayView {
    pub server: String,
    pub port: u16,
}

#[derive(Clone, Deserialize, Serialize)]
pub struct RelaySetup {
    pub listen: u16,
    #[serde(flatten)]
    pub endpoint: SshEndpoint,
}

#[derive(Deserialize, Serialize)]
pub struct RelayKey {
    pub key: String,
}

/// Absolute budget per phase, including the TLS handshake. Short polls let
/// phone navigation and desktop shutdown interrupt an idle peer promptly.
pub struct Timed<'a> {
    stream: TcpStream,
    deadline: Instant,
    cancelled: &'a dyn Fn() -> bool,
}
impl<'a> Timed<'a> {
    pub fn new(
        stream: TcpStream,
        deadline: Instant,
        cancelled: &'a dyn Fn() -> bool,
    ) -> io::Result<Self> {
        stream.set_nonblocking(false)?;
        stream.set_nodelay(true)?;
        Ok(Self {
            stream,
            deadline,
            cancelled,
        })
    }
    pub fn reset(&mut self, budget: Duration) {
        self.deadline = Instant::now() + budget;
    }
    fn transfer(
        &mut self,
        mut io: impl FnMut(&mut TcpStream, Duration) -> io::Result<usize>,
    ) -> io::Result<usize> {
        loop {
            if (self.cancelled)() {
                return Err(io::ErrorKind::ConnectionAborted.into());
            }
            let remaining = self
                .deadline
                .checked_duration_since(Instant::now())
                .filter(|d| !d.is_zero())
                .ok_or(io::ErrorKind::TimedOut)?;
            match io(&mut self.stream, remaining.min(Duration::from_millis(400))) {
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut
                    ) =>
                {
                    continue;
                }
                other => return other,
            }
        }
    }
}
impl Read for Timed<'_> {
    fn read(&mut self, b: &mut [u8]) -> io::Result<usize> {
        self.transfer(|s, t| {
            s.set_read_timeout(Some(t))?;
            s.read(b)
        })
    }
}
impl Write for Timed<'_> {
    fn write(&mut self, b: &[u8]) -> io::Result<usize> {
        self.transfer(|s, t| {
            s.set_write_timeout(Some(t))?;
            s.write(b)
        })
    }
    fn flush(&mut self) -> io::Result<()> {
        self.stream.flush()
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Address {
    pub home: String,
    pub pin: String,
    pub port: u16,
    pub addresses: Vec<Ipv4Addr>,
}
impl Address {
    pub fn valid(&self) -> bool {
        hex(&self.home, 32)
            && hex(&self.pin, 64)
            && self.port != 0
            && (1..=ADDRESSES).contains(&self.addresses.len())
            && self.addresses.iter().all(Ipv4Addr::is_private)
    }
}

pub fn hex(s: &str, n: usize) -> bool {
    s.len() == n && s.bytes().all(|b| b.is_ascii_hexdigit())
}

pub fn hello(home: &str) -> Value {
    json!({"link":QR,"home":home,"protocol":crate::PROTOCOL})
}

fn frame_bytes(data: &Value, limit: usize) -> io::Result<Vec<u8>> {
    let bytes = serde_json::to_vec(data)?;
    if bytes.len() > limit {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(bytes)
}

pub fn send(out: &mut impl Write, data: &Value, limit: usize) -> io::Result<()> {
    write_frame(out, &frame_bytes(data, limit)?)
}

fn write_frame(out: &mut impl Write, bytes: &[u8]) -> io::Result<()> {
    out.write_all(&(bytes.len() as u32).to_be_bytes())?;
    out.write_all(bytes)?;
    out.flush()
}

pub fn receive(input: &mut impl Read, limit: usize) -> io::Result<Value> {
    let mut size = [0; 4];
    input.read_exact(&mut size)?;
    let n = u32::from_be_bytes(size) as usize;
    if n > limit {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let mut bytes = vec![0; n];
    input.read_exact(&mut bytes)?;
    serde_json::from_slice(&bytes).map_err(Into::into)
}

/// UDP carries a fresh random challenge and a public certificate hint only.
/// Never include home, invitation, phone or long-term credentials.
pub fn beacon(pin: &str, nonce: &str, reply: bool) -> String {
    format!("{QR}{pin}:{nonce}:{reply}")
}
