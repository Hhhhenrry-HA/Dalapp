//! Manual PTY owned by one visit to the device page. No tool, history or retry path.
#[cfg(any(target_os = "android", target_os = "linux"))]
mod local;
#[cfg(any(target_os = "android", target_os = "linux"))]
mod pty;
use super::{Account, Devices, Pipe, field};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

pub(super) struct Terminal {
    visit: String,
    channel: Channel,
    pending: Vec<u8>,
}

enum Channel {
    Ssh(String, Pipe),
    #[cfg(any(target_os = "android", target_os = "linux"))]
    Phone(Box<local::Session>),
}
impl Channel {
    fn close(&mut self) -> Result<Value> {
        match self {
            Self::Ssh(_, pipe) => pipe.close()?,
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => match session.close() {
                Ok(Some(folder)) => return Ok(json!({"status":"copy","folder":folder})),
                Ok(None) => (),
                Err(Error::Busy) => return Ok(json!({"status":"local_busy"})),
                Err(Error::Budget) => return Ok(json!({"status":"local_large"})),
                Err(Error::Denied | Error::Invalid) => return Ok(json!({"status":"local_entry"})),
                Err(_) => return Ok(json!({"status":"local_pending"})),
            },
        }
        Ok(json!({"status":"closed"}))
    }
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        match self {
            Self::Ssh(_, pipe) => pipe.write(bytes),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => session.pty.write(bytes),
        }
    }
    fn poll(&mut self) -> Result<Option<Vec<u8>>> {
        match self {
            Self::Ssh(_, pipe) => pipe.poll(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => session.pty.poll(),
        }
    }
}

fn admission<'a>(devices: &Devices, req: &'a Value) -> Result<&'a str> {
    let visit = field(req, "visit")?;
    if visit.is_empty() {
        return Err(Error::Invalid);
    }
    // Account editing serializes opens, but never lock a reader across a handshake.
    if devices
        .0
        .terminal
        .lock()
        .map_err(|_| Error::Poisoned)?
        .is_some()
    {
        return Err(Error::Busy);
    }
    Ok(visit)
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub(super) fn phone(devices: &Devices, handle: i64, home: &str, req: &Value) -> Result<Value> {
    let visit = admission(devices, req)?;
    let target = dalapp_kernel::Target {
        home: home.to_owned(),
        assistant: field(req, "assistant")?.to_owned(),
    };
    let (session, recovered) = local::Session::open(handle, target)?;
    *devices.0.terminal.lock().map_err(|_| Error::Poisoned)? = Some(Terminal {
        visit: visit.to_owned(),
        channel: Channel::Phone(Box::new(session)),
        pending: Vec::new(),
    });
    Ok(json!({"status":"connected","recovered":recovered}))
}

pub(super) fn open(devices: &Devices, account: &Account, req: &Value) -> Result<Value> {
    let visit = admission(devices, req)?;
    let (pipe, reply) = Pipe::terminal(&devices.0.network, account)?;
    if reply["status"] == "connected" {
        *devices.0.terminal.lock().map_err(|_| Error::Poisoned)? = Some(Terminal {
            visit: visit.to_owned(),
            channel: Channel::Ssh(account.id(), pipe),
            pending: Vec::new(),
        });
    }
    Ok(reply)
}

pub(super) fn retire(devices: &Devices, id: &str) -> Result<()> {
    let mut current = devices.0.terminal.lock().map_err(|_| Error::Poisoned)?;
    if current
        .as_ref()
        .is_some_and(|t| matches!(&t.channel, Channel::Ssh(account,_) if account==id))
    {
        *current = None;
    }
    Ok(())
}

pub(super) fn exchange(devices: &Devices, req: &Value) -> Result<Value> {
    let visit = field(req, "visit")?;
    let action = field(req, "method")?;
    let mut current = devices.0.terminal.lock().map_err(|_| Error::Poisoned)?;
    let owned = current.as_mut().filter(|t| t.visit == visit);
    if action == "close" {
        if let Some(session) = owned {
            let result = session.channel.close();
            *current = None;
            return result;
        }
        return Ok(json!({"status":"closed"}));
    }
    let session = owned.ok_or(Error::Stale)?;
    if matches!(&session.channel,Channel::Ssh(_,pipe) if pipe.retired()) {
        *current = None;
        return Ok(json!({"status":"route"}));
    }
    match action {
        "write" => {
            let bytes = field(req, "input")?.as_bytes();
            session.channel.write(bytes)?;
            Ok(json!({"status":"ok"}))
        }
        "read" => {
            let bytes = session.channel.poll()?;
            let text = decode(&mut session.pending, bytes.as_deref());
            let status = if bytes.is_some() { "ok" } else { "end" };
            Ok(json!({"status":status,"text":text}))
        }
        _ => Err(Error::Invalid),
    }
}

// Keep only the unfinished UTF-8 character across SSH packets.
fn decode(pending: &mut Vec<u8>, bytes: Option<&[u8]>) -> String {
    let mut data = std::mem::take(pending);
    if let Some(bytes) = bytes {
        data.extend_from_slice(bytes);
        let mut offset = 0;
        while let Err(error) = std::str::from_utf8(&data[offset..]) {
            offset += error.valid_up_to();
            if let Some(bad) = error.error_len() {
                offset += bad;
            } else {
                *pending = data.split_off(offset);
                break;
            }
        }
    }
    String::from_utf8_lossy(&data).into_owned()
}
