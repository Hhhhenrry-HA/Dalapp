//! Private host state and authenticated local channels. Only the process
//! holding the home's writer lock starts the owner and forwarding listeners.
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::{FORWARD_LIMIT, Resident};
use std::{
    io::{self, Read, Write},
    panic::{AssertUnwindSafe, catch_unwind},
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

#[cfg(target_os = "linux")]
mod linux;
#[cfg(target_os = "linux")]
pub(crate) use linux::{Root, request_with_peer, require_private_file};
#[cfg(windows)]
mod windows;
#[cfg(target_os = "linux")]
use linux as platform;
pub use platform::{initialize, unlock};
#[cfg(windows)]
use windows as platform;

// Distinct OS addresses, never a role selected in a request body.
#[derive(Clone, Copy)]
enum Channel {
    Owner,
    Model,
    Forward,
    #[cfg(target_os = "linux")]
    Web,
}

#[cfg(windows)]
pub mod desktop;
mod web;
#[cfg(target_os = "linux")]
pub use web::admin_request;

pub mod model;
use platform::{Listener, connect_local};

fn listen(
    root: &Path,
    channel: Channel,
    stop: &AtomicBool,
    handler: &Handler<'_>,
) -> io::Result<()> {
    Listener::bind(root, channel)?.serve(stop, handler)
}

pub fn serve(
    root: &Path,
    stop: &AtomicBool,
    handler: &(dyn Fn(&[u8]) -> Vec<u8> + Sync),
) -> io::Result<()> {
    serve_owner(
        Listener::bind(root, Channel::Owner)?,
        stop,
        REQUEST_LIMIT,
        handler,
    )
}

fn serve_owner(
    listener: Listener,
    stop: &AtomicBool,
    limit: usize,
    handler: &(dyn Fn(&[u8]) -> Vec<u8> + Sync),
) -> io::Result<()> {
    listener.serve(stop, &|mut stream| {
        let message = read_frame(&mut stream, limit)?;
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        let response = handler(&message);
        // A shutdown intent must still get a reply. No unbounded drain.
        stream.reply_deadline(TRANSFER, true);
        respond(&mut stream, &response)
    })
}

pub(crate) struct Listeners {
    owner: Listener,
    forward: Listener,
    #[cfg(target_os = "linux")]
    web: web::Portal,
    #[cfg(windows)]
    desktop: desktop::Endpoint,
}

impl Listeners {
    #[cfg(windows)]
    pub(crate) fn jobs(&self) -> std::sync::Arc<dyn dalapp_kernel::channels::RemoteJobs> {
        self.desktop.jobs()
    }
    pub(crate) fn bind(root: &Path, _commands: crate::commands::Commands) -> io::Result<Self> {
        // Reserve both names before starting work or taking an owner request.
        let forward = Listener::bind(root, Channel::Forward)?;
        let owner = Listener::bind(root, Channel::Owner)?;
        Ok(Self {
            owner,
            forward,
            #[cfg(target_os = "linux")]
            web: web::Portal::new(root),
            #[cfg(windows)]
            desktop: desktop::Endpoint::new(root, _commands),
        })
    }

    pub(crate) fn serve(self, resident: &Resident) -> Result<()> {
        let Self {
            owner,
            forward,
            #[cfg(target_os = "linux")]
            web,
            #[cfg(windows)]
            desktop,
        } = self;
        let stop = resident.stopping();
        #[cfg(target_os = "linux")]
        let portal = &web;
        #[cfg(windows)]
        let portal = &desktop;
        thread::scope(|scope| {
            let forward = thread::Builder::new()
                .name("dalapp-forward".into())
                .spawn_scoped(scope, move || {
                    stop_on_exit(resident, || serve_forward(forward, resident))
                })?;
            let owner = stop_on_exit(resident, || {
                #[cfg(target_os = "linux")]
                let _http = thread::Builder::new()
                    .name("dalapp-web".into())
                    .spawn_scoped(scope, move || portal.serve(resident))?;
                #[cfg(windows)]
                let _phones = thread::Builder::new()
                    .name("dalapp-pair".into())
                    .spawn_scoped(scope, move || portal.listen(resident))?;
                serve_owner(owner, stop, OWNER_LIMIT, &|input| {
                    #[cfg(windows)]
                    if let Some(payload) = input.strip_prefix(desktop::PREFIX) {
                        return portal.exchange(resident, payload);
                    }
                    #[cfg(target_os = "linux")]
                    if let Some(payload) = input.strip_prefix(web::PREFIX) {
                        return portal.manage(resident, payload);
                    }
                    resident.exchange(input)
                })
            });
            owner.and(forward.join().map_err(|_| Error::Poisoned)?)
        })
    }
}

fn stop_on_exit(resident: &Resident, run: impl FnOnce() -> io::Result<()>) -> Result<()> {
    // Request shutdown before joining the sibling, even if this listener
    // failed or unwound. The resident owns the admission gate and wakeup.
    let served = catch_unwind(AssertUnwindSafe(run)).map_err(|_| Error::Poisoned);
    let stopped = resident.request_shutdown();
    served??;
    stopped
}

fn serve_forward(listener: Listener, resident: &Resident) -> io::Result<()> {
    let stop = resident.stopping();
    listener.serve(stop, &|mut stream| {
        let length = read_length(&mut stream, FORWARD_FRAME_LIMIT)?;
        let body_len = length
            .checked_sub(FORWARD_PREFIX)
            .ok_or(io::ErrorKind::InvalidData)?;
        let credential = read_credential(&mut stream)?;
        let mut message = vec![0; body_len];
        stream.read_exact(&mut message)?;
        if stop.load(Ordering::Acquire) {
            return Ok(());
        }
        let response = resident.forward(&credential, &message);
        stream.reply_deadline(TRANSFER, false);
        respond(&mut stream, &response)
    })
}

pub fn request(root: &Path, message: &[u8]) -> io::Result<Vec<u8>> {
    check_len(message.len(), REQUEST_LIMIT)?;
    let mut stream = connect_local(root, Channel::Owner, None)?;
    write_frame(&mut stream, message, REQUEST_LIMIT)?;
    receive(&mut stream)
}

/// Same-user CLI only. The resident's envelope enforces the ordinary 1 MiB
/// budget and its narrow exception for escaped skill Markdown. After the
/// entire frame is delivered, a lost reply must never look like a safe retry.
#[cfg(target_os = "linux")]
pub fn owner_request(root: &Path, message: &[u8]) -> Result<Vec<u8>> {
    let request = match dalapp_resident::Envelope::decode(message) {
        Ok(request) => request,
        Err(code) => return Ok(dalapp_resident::Response::Error(code).encode()),
    };
    if let Some(expected) = crate::linux::expected_home()?
        && !matches!(request.intent, dalapp_resident::Intent::Identify {})
        && request.home.as_deref() != Some(expected.as_str())
    {
        return Err(Error::Denied);
    }
    let waiting = request.intent.admission_target().is_some();
    let mut stream = connect_local(root, Channel::Owner, None)?;
    write_frame(&mut stream, message, OWNER_LIMIT)?;
    if waiting {
        // Admission may wait for an in-flight idle summary on this assistant.
        stream.reply_deadline(Duration::from_secs(300), false);
    }
    receive(&mut stream).map_err(|_| Error::Unconfirmed)
}

/// Trusted local clients supply a separate forwarding grant. The only wire
/// request is one length-prefixed frame containing the raw key, then JSON.
pub fn forward(root: &Path, credential: &Credential, message: &[u8]) -> io::Result<Vec<u8>> {
    check_len(message.len(), FORWARD_LIMIT)?;
    let mut stream = connect_local(root, Channel::Forward, None)?;
    write_length(
        &mut stream,
        FORWARD_PREFIX + message.len(),
        FORWARD_FRAME_LIMIT,
    )?;
    stream.write_all(credential.key_bytes())?;
    stream.write_all(message)?;
    receive(&mut stream)
}

/// One forwarding request from a raw credential prefix and JSON through EOF.
/// No owner state, other channel selection or command execution is involved.
pub fn forward_stdio(root: &Path, mut input: impl Read) -> Result<Vec<u8>> {
    let credential = read_credential(&mut input)?;
    let mut message = Vec::new();
    input
        .take(FORWARD_LIMIT as u64 + 1)
        .read_to_end(&mut message)?;
    if message.len() > FORWARD_LIMIT {
        return Err(Error::Budget);
    }
    Ok(forward(root, &credential, &message)?)
}

fn read_credential(input: &mut impl Read) -> io::Result<Credential> {
    struct Prefix([u8; FORWARD_PREFIX]);
    impl Drop for Prefix {
        fn drop(&mut self) {
            for byte in &mut self.0 {
                // SAFETY: each byte belongs to this live, exclusive buffer;
                // volatile stores keep the wipe after its last ordinary read.
                unsafe { std::ptr::write_volatile(byte, 0) };
            }
        }
    }
    let mut prefix = Prefix([0; FORWARD_PREFIX]);
    input.read_exact(&mut prefix.0)?;
    Ok(Credential::restore(prefix.0))
}

trait Session: Read + Write {
    /// Only owner replies detach the listener stop flag, so shutdown can ack.
    fn reply_deadline(&mut self, timeout: Duration, final_owner_reply: bool);
}

enum Stop<'a> {
    Listener(&'a AtomicBool),
    Worker(Arc<AtomicBool>),
}
impl std::ops::Deref for Stop<'_> {
    type Target = AtomicBool;
    fn deref(&self) -> &Self::Target {
        match self {
            Self::Listener(v) => v,
            Self::Worker(v) => v,
        }
    }
}

type Handler<'a> = dyn Fn(&mut dyn Session) -> io::Result<()> + Sync + 'a;

const KEY: &str = "owner.key";
const REQUEST_LIMIT: usize = 1 << 20;
#[cfg(target_os = "linux")]
const OWNER_LIMIT: usize = dalapp_resident::Envelope::MAX_WIRE;
#[cfg(windows)]
const OWNER_LIMIT: usize = REQUEST_LIMIT;
const RESPONSE_LIMIT: usize = 16 << 20;
const FORWARD_PREFIX: usize = 32;
const FORWARD_FRAME_LIMIT: usize = FORWARD_PREFIX + FORWARD_LIMIT;
const POLL: Duration = Duration::from_millis(10);
const TRANSFER: Duration = Duration::from_secs(2);
const ACK: [u8; 1] = [0xa5];

fn denied() -> io::Error {
    io::ErrorKind::PermissionDenied.into()
}

fn issue() -> io::Result<Credential> {
    Credential::issue().map_err(io::Error::other)
}

fn boundary(deadline: Instant, stop: Option<&AtomicBool>) -> io::Result<()> {
    if stop.is_some_and(|stop| stop.load(Ordering::Acquire)) {
        return Err(io::ErrorKind::ConnectionAborted.into());
    }
    if Instant::now() >= deadline {
        return Err(io::ErrorKind::TimedOut.into());
    }
    Ok(())
}

fn check_len(length: usize, limit: usize) -> io::Result<()> {
    if length > limit {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(())
}

fn read_length(stream: &mut impl Read, limit: usize) -> io::Result<usize> {
    let mut length = [0; 4];
    stream.read_exact(&mut length)?;
    let length = u32::from_be_bytes(length) as usize;
    check_len(length, limit)?;
    Ok(length)
}

fn read_frame(stream: &mut impl Read, limit: usize) -> io::Result<Vec<u8>> {
    let length = read_length(stream, limit)?;
    let mut message = vec![0; length];
    stream.read_exact(&mut message)?;
    Ok(message)
}

fn write_length(stream: &mut impl Write, length: usize, limit: usize) -> io::Result<()> {
    check_len(length, limit)?;
    stream.write_all(&(length as u32).to_be_bytes())
}

fn write_frame(stream: &mut impl Write, message: &[u8], limit: usize) -> io::Result<()> {
    write_length(stream, message.len(), limit)?;
    stream.write_all(message)
}

fn receive(stream: &mut (impl Read + Write)) -> io::Result<Vec<u8>> {
    let response = read_frame(stream, RESPONSE_LIMIT)?;
    stream.write_all(&ACK)?;
    Ok(response)
}

fn respond(stream: &mut (impl Read + Write), response: &[u8]) -> io::Result<()> {
    write_frame(stream, response, RESPONSE_LIMIT)?;
    // Windows may discard buffered data when its listening instance disconnects.
    // The ack proves the client drained the complete response before disconnect.
    let mut ack = [0; 1];
    stream.read_exact(&mut ack)?;
    if ack != ACK {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(())
}
