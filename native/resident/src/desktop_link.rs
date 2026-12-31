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

pub fn send(out: &mut impl Write, data: &Value, limit: usize) -> io::Result<()> {
    let bytes = serde_json::to_vec(data)?;
    if bytes.len() > limit {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    out.write_all(&(bytes.len() as u32).to_be_bytes())?;
    out.write_all(&bytes)?;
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
