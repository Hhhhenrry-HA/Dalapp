//! Process policy for the unprivileged Linux launcher. Library clients never
//! change their caller's signal dispositions or umask.
use dalapp_kernel::{Error, Result};
use std::{
    io,
    path::Path,
    sync::atomic::{AtomicBool, Ordering},
    thread,
    time::{Duration, Instant},
};

static TERMINATING: AtomicBool = AtomicBool::new(false);

extern "C" fn terminate(_: libc::c_int) {
    // Signal context: no allocation, locking, filesystem access or cleanup.
    TERMINATING.store(true, Ordering::Release);
}

pub(crate) fn terminating() -> bool {
    TERMINATING.load(Ordering::Acquire)
}

pub(crate) fn expected_home() -> Result<Option<String>> {
    std::env::var_os("DALAPP_EXPECTED_HOME")
        .map(|id| id.into_string().map_err(|_| Error::Denied))
        .transpose()
}

pub(crate) fn zones() -> dalapp_resident::TzifZones {
    dalapp_resident::TzifZones::new("/usr/share/zoneinfo".into())
}

pub fn check_runtime() -> Result<()> {
    use dalapp_kernel::channels::Zones;
    zones().offset_ms("Etc/UTC", 0)?;
    crate::http::check_runtime()
}

/// Called once, on the main thread before any files, credentials or workers.
pub fn prepare(serving: bool) -> Result<()> {
    // SAFETY: the identity calls take no arguments. umask is process-wide;
    // no other threads have started. Both prctl operations take scalar values.
    unsafe {
        if libc::geteuid() == 0
            || libc::geteuid() != libc::getuid()
            || libc::getegid() != libc::getgid()
        {
            return Err(Error::Denied);
        }
        libc::umask(0o077);
        if libc::prctl(libc::PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0
            || libc::prctl(libc::PR_SET_DUMPABLE, 0, 0, 0, 0) != 0
        {
            return Err(io::Error::last_os_error().into());
        }
    }
    if serving {
        // SAFETY: sigaction keeps a pointer to the static handler, not to
        // the temporary descriptor. Child exec resets caught signals.
        unsafe {
            let mut action: libc::sigaction = std::mem::zeroed();
            action.sa_sigaction = terminate as *const () as libc::sighandler_t;
            action.sa_flags = libc::SA_RESTART;
            if libc::sigemptyset(&mut action.sa_mask) != 0
                || libc::sigaction(libc::SIGTERM, &action, std::ptr::null_mut()) != 0
                || libc::sigaction(libc::SIGINT, &action, std::ptr::null_mut()) != 0
            {
                return Err(io::Error::last_os_error().into());
            }
        }
    }
    Ok(())
}

/// systemd's post-start check. Only the side-effect-free identity handshake
/// may be retried. A wrong account, protocol or reply fails immediately.
pub fn wait_ready(root: &Path) -> Result<(String, i32)> {
    let expected = expected_home()?;
    let end = Instant::now() + Duration::from_secs(60);
    loop {
        match crate::service::identify_with_peer(root) {
            Ok((id, _)) if expected.as_ref().is_some_and(|wanted| *wanted != id) => {
                return Err(Error::Denied);
            }
            Err(Error::Io(e))
                if matches!(
                    e.kind(),
                    io::ErrorKind::NotFound | io::ErrorKind::ConnectionRefused
                ) && Instant::now() < end =>
            {
                thread::sleep(Duration::from_millis(100));
            }
            other => return other,
        }
    }
}
