//! Manual PTY owned by one visit to the device page. No tool, history or retry path.
use super::{Account, Devices, Pipe, field};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

pub(super) struct Terminal {
    visit: String,
    account: String,
    pipe: Pipe,
    pending: Vec<u8>,
}

pub(super) fn open(devices: &Devices, account: &Account, req: &Value) -> Result<Value> {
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
    let (pipe, reply) = Pipe::terminal(&devices.0.network, account)?;
    if reply["status"] == "connected" {
        *devices.0.terminal.lock().map_err(|_| Error::Poisoned)? = Some(Terminal {
            visit: visit.to_owned(),
            account: account.id(),
            pipe,
            pending: Vec::new(),
        });
    }
    Ok(reply)
}

pub(super) fn retire(devices: &Devices, id: &str) -> Result<()> {
    let mut current = devices.0.terminal.lock().map_err(|_| Error::Poisoned)?;
    if current.as_ref().is_some_and(|t| t.account == id) {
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
            let result = session.pipe.close();
            *current = None;
            result?;
        }
        return Ok(json!({"status":"closed"}));
    }
    let session = owned.ok_or(Error::Stale)?;
    if session.pipe.retired() {
        *current = None;
        return Ok(json!({"status":"route"}));
    }
    match action {
        "write" => {
            let bytes = field(req, "input")?.as_bytes();
            match session.pipe.write(bytes) {
                Ok(()) => Ok(json!({"status":"ok"})),
                Err(error) => {
                    *current = None;
                    Err(error)
                }
            }
        }
        "read" => {
            let bytes = session.pipe.poll()?;
            let text = decode(&mut session.pending, bytes.as_deref());
            let status = if bytes.is_some() {
                "ok"
            } else {
                *current = None;
                "end"
            };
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
