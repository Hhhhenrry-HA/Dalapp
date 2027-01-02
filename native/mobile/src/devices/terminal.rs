//! Manual PTY owned by one visit to the device page. No tool, history or retry path.
#[cfg(any(target_os = "android", target_os = "linux"))]
mod local;
#[cfg(any(target_os = "android", target_os = "linux"))]
mod pty;
use super::{
    Account, Devices, Pipe,
    protocol::TerminalAction,
    reply::{SshOutcome, TerminalEnd, TerminalOpenReply, TerminalReply},
};
use dalapp_kernel::{Error, Result};

pub(super) struct Terminal {
    visit: String,
    channel: Channel,
    pending: Vec<u8>,
}

enum Channel {
    Ssh {
        account: String,
        pipe: Pipe,
        has_root: bool,
    },
    #[cfg(any(target_os = "android", target_os = "linux"))]
    Phone(Box<local::Session>),
}
impl Channel {
    fn close(&mut self) -> TerminalReply {
        match self {
            Self::Ssh { pipe, .. } => match pipe.close() {
                Ok(()) => TerminalReply::Closed,
                Err(_) => TerminalReply::CloseUnconfirmed,
            },
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => match session.close() {
                Ok(Some(folder)) => TerminalReply::Copy { folder },
                Ok(None) => TerminalReply::Closed,
                Err(Error::Busy) => TerminalReply::LocalBusy,
                Err(Error::Budget) => TerminalReply::LocalLarge,
                Err(Error::Denied | Error::Invalid) => TerminalReply::LocalEntry,
                Err(_) => TerminalReply::LocalPending,
            },
        }
    }
    fn end(&self) -> TerminalEnd {
        match self {
            Self::Ssh { has_root: true, .. } => TerminalEnd::CheckRoot,
            Self::Ssh { .. } => TerminalEnd::Lost,
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(_) => TerminalEnd::Local,
        }
    }
    fn write(&mut self, bytes: &[u8]) -> Result<()> {
        match self {
            Self::Ssh { pipe, .. } => pipe.write(bytes),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => session.pty.write(bytes),
        }
    }
    fn poll(&mut self) -> Result<Option<Vec<u8>>> {
        match self {
            Self::Ssh { pipe, .. } => pipe.poll(),
            #[cfg(any(target_os = "android", target_os = "linux"))]
            Self::Phone(session) => session.pty.poll(),
        }
    }
}

fn admission(devices: &Devices, visit: &str) -> Result<()> {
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
    Ok(())
}

#[cfg(any(target_os = "android", target_os = "linux"))]
pub(super) fn phone(
    devices: &Devices,
    handle: i64,
    home: &str,
    visit: &str,
    assistant: String,
) -> Result<TerminalOpenReply> {
    let target = dalapp_kernel::Target {
        home: home.to_owned(),
        assistant,
    };
    let (session, recovered) =
        match admission(devices, visit).and_then(|()| local::Session::open(handle, target)) {
            Ok(value) => value,
            Err(Error::Busy) => return Ok(TerminalOpenReply::LocalBusy),
            Err(_) => return Ok(TerminalOpenReply::LocalFailed),
        };
    *devices.0.terminal.lock().map_err(|_| Error::Poisoned)? = Some(Terminal {
        visit: visit.to_owned(),
        channel: Channel::Phone(Box::new(session)),
        pending: Vec::new(),
    });
    Ok(TerminalOpenReply::Connected { recovered })
}

pub(super) fn open(devices: &Devices, account: &Account, visit: &str) -> Result<TerminalOpenReply> {
    let (pipe, outcome) = match admission(devices, visit)
        .and_then(|()| Pipe::terminal(&devices.0.network, account))
    {
        Ok(value) => value,
        Err(Error::Busy) => return Ok(TerminalOpenReply::Busy),
        Err(Error::Stale) => return Ok(TerminalOpenReply::Stale),
        Err(_) => return Ok(TerminalOpenReply::Connection),
    };
    Ok(match outcome {
        SshOutcome::Connected { .. } => {
            *devices.0.terminal.lock().map_err(|_| Error::Poisoned)? = Some(Terminal {
                visit: visit.to_owned(),
                channel: Channel::Ssh {
                    account: account.id(),
                    pipe,
                    has_root: !account.root.trim().is_empty(),
                },
                pending: Vec::new(),
            });
            TerminalOpenReply::Connected { recovered: false }
        }
        SshOutcome::Changed => TerminalOpenReply::Changed,
        SshOutcome::Login => TerminalOpenReply::Login,
        SshOutcome::Key => TerminalOpenReply::Key,
        SshOutcome::NoShell => TerminalOpenReply::NoShell,
        SshOutcome::Connection | SshOutcome::Probe { .. } | SshOutcome::Ok | SshOutcome::NoSftp => {
            TerminalOpenReply::Connection
        }
    })
}

pub(super) fn retire(devices: &Devices, id: &str) -> Result<()> {
    let mut current = devices.0.terminal.lock().map_err(|_| Error::Poisoned)?;
    if current
        .as_ref()
        .is_some_and(|t| matches!(&t.channel, Channel::Ssh { account, .. } if account == id))
    {
        *current = None;
    }
    Ok(())
}

pub(super) fn exchange(
    devices: &Devices,
    visit: &str,
    action: TerminalAction,
) -> Result<TerminalReply> {
    let mut current = devices.0.terminal.lock().map_err(|_| Error::Poisoned)?;
    let owned = current.as_mut().filter(|t| t.visit == visit);
    if matches!(action, TerminalAction::Close) {
        return Ok(if let Some(session) = owned {
            let result = session.channel.close();
            *current = None;
            result
        } else {
            TerminalReply::Closed
        });
    }
    let Some(session) = owned else {
        return Ok(TerminalReply::Stale);
    };
    if matches!(&session.channel, Channel::Ssh { pipe, .. } if pipe.retired()) {
        *current = None;
        return Ok(TerminalReply::Route);
    }
    Ok(match action {
        TerminalAction::Write { input } => match session.channel.write(input.as_bytes()) {
            Ok(()) => TerminalReply::Written,
            Err(Error::Stale) => TerminalReply::Stale,
            Err(_) => TerminalReply::Unconfirmed,
        },
        TerminalAction::Read => match session.channel.poll() {
            Ok(bytes) => {
                let text = decode(&mut session.pending, bytes.as_deref());
                if bytes.is_some() {
                    TerminalReply::Output { text }
                } else {
                    TerminalReply::End {
                        text,
                        reason: session.channel.end(),
                    }
                }
            }
            Err(error) => match session.channel.end() {
                TerminalEnd::Local => TerminalReply::LocalFailed,
                _ if matches!(error, Error::Stale) => TerminalReply::Stale,
                _ => TerminalReply::Lost,
            },
        },
        TerminalAction::Close => return Err(Error::Invalid),
    })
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
