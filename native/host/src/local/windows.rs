mod security;

use super::*;
use security::{Root, User, bool_result, wide};
use sha2::{Digest, Sha256};
use std::{
    fmt::Write as _,
    os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle},
    path::Path,
    ptr::{null, null_mut},
    thread,
};
use windows_sys::Win32::{
    Foundation::{
        ERROR_BROKEN_PIPE, ERROR_IO_PENDING, ERROR_NO_DATA, ERROR_PIPE_BUSY, ERROR_PIPE_CONNECTED,
        ERROR_PIPE_NOT_CONNECTED, GENERIC_READ, HANDLE, INVALID_HANDLE_VALUE, WAIT_TIMEOUT,
    },
    Storage::FileSystem::{
        CreateFileW, FILE_FLAG_FIRST_PIPE_INSTANCE, FILE_FLAG_OVERLAPPED, FILE_WRITE_DATA,
        OPEN_EXISTING, PIPE_ACCESS_DUPLEX, READ_CONTROL, ReadFile, SECURITY_IDENTIFICATION,
        SECURITY_SQOS_PRESENT, WriteFile,
    },
    System::{
        IO::{CancelIoEx, GetOverlappedResult, GetOverlappedResultEx, OVERLAPPED},
        Pipes::{
            ConnectNamedPipe, CreateNamedPipeW, DisconnectNamedPipe, PIPE_REJECT_REMOTE_CLIENTS,
        },
        Threading::CreateEventW,
    },
};

pub use security::{initialize, unlock};

const BUFFER: u32 = 64 << 10;

fn pipe_name(user: &User, root: &Root, channel: Channel) -> Vec<u16> {
    let info = &root.info;
    let mut hasher = Sha256::new();
    hasher.update(user.text.as_bytes());
    hasher.update(info.dwVolumeSerialNumber.to_le_bytes());
    hasher.update(info.nFileIndexHigh.to_le_bytes());
    hasher.update(info.nFileIndexLow.to_le_bytes());
    let mut name = String::from(match channel {
        Channel::Owner => r"\\.\pipe\Dalapp-Local-",
        Channel::Model => r"\\.\pipe\Dalapp-Model-",
        Channel::Forward => r"\\.\pipe\Dalapp-Forward-",
    });
    for byte in hasher.finalize() {
        write!(&mut name, "{byte:02x}").expect("write to String");
    }
    wide(name.as_ref())
}

fn gone(e: &io::Error) -> bool {
    matches!(
        e.raw_os_error().map(|n| n as u32),
        Some(ERROR_BROKEN_PIPE | ERROR_NO_DATA | ERROR_PIPE_NOT_CONNECTED)
    )
}

fn owned(raw: HANDLE) -> io::Result<OwnedHandle> {
    if raw.is_null() || raw == INVALID_HANDLE_VALUE {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: caller passes a newly allocated Win32 handle whose close belongs here.
    Ok(unsafe { OwnedHandle::from_raw_handle(raw) })
}

// A pending operation must be drained even after CancelIoEx: the kernel may
// still access the OVERLAPPED and caller buffer until completion. The guard
// also enforces this on unwinding. This is local, cancellable named-pipe I/O.
struct Pending {
    pipe: HANDLE,
    overlapped: *mut OVERLAPPED,
    active: bool,
}
impl Drop for Pending {
    fn drop(&mut self) {
        if self.active {
            let mut transferred = 0;
            // SAFETY: the handles and OVERLAPPED stay live. Wait for cancellation
            // or a racing normal completion before lending back the memory.
            unsafe {
                CancelIoEx(self.pipe, self.overlapped);
                GetOverlappedResult(self.pipe, self.overlapped, &mut transferred, 1);
            }
        }
    }
}

fn io_transfer(
    pipe: HANDLE,
    deadline: Option<Instant>,
    stop: Option<&AtomicBool>,
    accept: bool,
    operation: impl FnOnce(*mut OVERLAPPED) -> i32,
) -> io::Result<usize> {
    // SAFETY: fresh unnamed, non-inheritable manual-reset event.
    let event = owned(unsafe { CreateEventW(null(), 1, 0, null()) })?;
    let mut overlapped = OVERLAPPED {
        hEvent: event.as_raw_handle(),
        ..Default::default()
    };
    let ov = &raw mut overlapped;
    let result = operation(ov);
    if result == 0 {
        let e = io::Error::last_os_error();
        match e.raw_os_error().map(|n| n as u32) {
            Some(ERROR_PIPE_CONNECTED) if accept => return Ok(0),
            Some(ERROR_IO_PENDING) => (),
            _ => return Err(e),
        }
    }
    let mut pending = Pending {
        pipe,
        overlapped: ov,
        active: result == 0,
    };
    loop {
        if stop.is_some_and(|stop| stop.load(Ordering::Acquire)) {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        if let Some(end) = deadline {
            boundary(end, None)?;
        }
        let mut transferred = 0;
        // SAFETY: one valid outstanding operation, with stable storage and event.
        // Callback buffers remain alive until this function (including Drop) returns.
        if unsafe { GetOverlappedResultEx(pipe, ov, &mut transferred, POLL.as_millis() as u32, 0) }
            != 0
        {
            pending.active = false;
            return Ok(transferred as usize);
        }
        let e = io::Error::last_os_error();
        if e.raw_os_error().map(|n| n as u32) != Some(WAIT_TIMEOUT) {
            // The guard is deliberately left armed on unexpected wait errors.
            return Err(e);
        }
    }
}

struct Transfer<'a, P> {
    pipe: P,
    deadline: Instant,
    stop: Option<Stop<'a>>,
}

impl<P: std::borrow::Borrow<OwnedHandle>> Session for Transfer<'_, P> {
    fn reply_deadline(&mut self, timeout: Duration, final_owner_reply: bool) {
        if final_owner_reply {
            self.stop = None;
        }
        self.deadline = Instant::now() + timeout;
    }
}

impl<P: std::borrow::Borrow<OwnedHandle>> Read for Transfer<'_, P> {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        let amount = data.len().min(BUFFER as usize) as u32;
        let pipe = self.pipe.borrow().as_raw_handle();
        boundary(self.deadline, self.stop.as_deref())?;
        let result = io_transfer(
            pipe,
            Some(self.deadline),
            self.stop.as_deref(),
            false,
            |ov| {
                // SAFETY: data is borrowed for the full execution of io_transfer.
                unsafe { ReadFile(pipe, data.as_mut_ptr(), amount, null_mut(), ov) }
            },
        );
        match result {
            Err(e) if gone(&e) => Ok(0),
            result => result,
        }
    }
}

impl<P: std::borrow::Borrow<OwnedHandle>> Write for Transfer<'_, P> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        let amount = data.len().min(BUFFER as usize) as u32;
        let pipe = self.pipe.borrow().as_raw_handle();
        boundary(self.deadline, self.stop.as_deref())?;
        io_transfer(
            pipe,
            Some(self.deadline),
            self.stop.as_deref(),
            false,
            |ov| {
                // SAFETY: data and its associated OVERLAPPED are valid until completion.
                unsafe { WriteFile(pipe, data.as_ptr(), amount, null_mut(), ov) }
            },
        )
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(super) struct Listener {
    handle: OwnedHandle,
    _root: Root,
}

impl Listener {
    pub(super) fn bind(root: &Path, channel: Channel) -> io::Result<Self> {
        let user = User::current()?;
        // Keep the verified root open without delete sharing throughout the listener lifetime.
        let root = Root::open(root, &user)?;
        let name = pipe_name(&user, &root, channel);
        let acl = user.descriptor(false)?;
        let attributes = acl.attributes();
        // SAFETY: name and SECURITY_ATTRIBUTES storage remain live for CreateNamedPipeW.
        // A single retained instance reserves the name even when clients disconnect.
        let handle = owned(unsafe {
            CreateNamedPipeW(
                name.as_ptr(),
                PIPE_ACCESS_DUPLEX | FILE_FLAG_OVERLAPPED | FILE_FLAG_FIRST_PIPE_INSTANCE,
                PIPE_REJECT_REMOTE_CLIENTS,
                1,
                BUFFER,
                BUFFER,
                0,
                &attributes,
            )
        })?;
        Ok(Self {
            handle,
            _root: root,
        })
    }

    pub(super) fn serve(self, stop: &AtomicBool, handler: &Handler<'_>) -> io::Result<()> {
        let pipe = self.handle.as_raw_handle();
        while !stop.load(Ordering::Acquire) {
            let accepted = io_transfer(pipe, None, Some(stop), true, |ov| {
                // SAFETY: reserved overlapped server handle, with stable OVERLAPPED.
                unsafe { ConnectNamedPipe(pipe, ov) }
            });
            match accepted {
                Ok(_) => {
                    let mut stream = Transfer {
                        pipe: &self.handle,
                        deadline: Instant::now() + TRANSFER,
                        stop: Some(Stop::Listener(stop)),
                    };
                    // Never replay a disconnected session or promote its channel.
                    let _ = handler(&mut stream);
                }
                Err(_) if stop.load(Ordering::Acquire) => break,
                Err(e) if gone(&e) => (),
                Err(e) => return Err(e),
            }
            // SAFETY: no asynchronous operation remains; the retained pipe handle
            // itself stays live so its name is never reopened between sessions.
            if let Err(e) = bool_result(unsafe { DisconnectNamedPipe(pipe) })
                && !gone(&e)
            {
                return Err(e);
            }
        }
        Ok(())
    }
}

pub(super) fn connect_local(
    root: &Path,
    channel: Channel,
    cancel: Option<Arc<AtomicBool>>,
) -> io::Result<impl Session + use<>> {
    let user = User::current()?;
    let root = Root::open(root, &user)?;
    let name = pipe_name(&user, &root, channel);
    let deadline = Instant::now() + TRANSFER;
    let handle = loop {
        boundary(deadline, cancel.as_deref())?;
        // SAFETY: local pipe pathname buffered as NUL-terminated UTF-16. Do not
        // request GENERIC_WRITE: on a pipe it includes create-instance rights.
        let result = owned(unsafe {
            CreateFileW(
                name.as_ptr(),
                GENERIC_READ | READ_CONTROL | FILE_WRITE_DATA,
                0,
                null(),
                OPEN_EXISTING,
                FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION,
                null_mut(),
            )
        });
        match result {
            Ok(handle) => break handle,
            Err(e) if e.raw_os_error().map(|n| n as u32) == Some(ERROR_PIPE_BUSY) => {
                thread::sleep(POLL)
            }
            Err(e) => return Err(e),
        }
    };
    let pipe = handle.as_raw_handle();
    user.verify(pipe, false)?;
    Ok(Transfer {
        pipe: handle,
        deadline: Instant::now() + TRANSFER,
        stop: cancel.map(Stop::Worker),
    })
}
