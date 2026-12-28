use super::{Capture, Outcome, POLL, feed_stdin, spawn};
use std::{
    io,
    mem::zeroed,
    os::unix::process::CommandExt,
    process::{Child, Command, ExitStatus},
    thread,
    time::{Duration, Instant},
};

struct Group {
    child: Child,
    id: libc::pid_t,
    reaped: bool,
}

impl Group {
    fn leader_exited(&self) -> io::Result<bool> {
        // WNOWAIT leaves the original leader unreaped. Its PID cannot be reused
        // while we still need to signal this group.
        let mut info: libc::siginfo_t = unsafe { zeroed() };
        let flags = libc::WEXITED | libc::WNOWAIT | libc::WNOHANG;
        if unsafe { libc::waitid(libc::P_PID, self.id as libc::id_t, &mut info, flags) } != 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(unsafe { info.si_pid() } == self.id)
    }

    fn terminate(&self) {
        debug_assert!(!self.reaped);
        let _ = unsafe { libc::kill(-self.id, libc::SIGKILL) };
    }

    fn reap(&mut self) -> io::Result<ExitStatus> {
        let status = self.child.wait()?;
        self.reaped = true;
        Ok(status)
    }

    fn gone(&self) -> bool {
        // Post-reap this is only an observation. Never send a signal to a
        // numeric group identifier once its original anchor was released.
        (unsafe { libc::kill(-self.id, 0) == -1 })
            && io::Error::last_os_error().raw_os_error() == Some(libc::ESRCH)
    }
}

impl Drop for Group {
    fn drop(&mut self) {
        if !self.reaped {
            self.terminate();
            let _ = self.child.try_wait();
        }
    }
}

pub(super) fn run(
    command: &mut Command,
    timeout: Duration,
    confirmation: Duration,
    cancelled: &dyn Fn() -> bool,
    mut capture: Option<&mut Capture<'_>>,
    input: Option<&[u8]>,
) -> io::Result<Outcome> {
    if cancelled() {
        return Ok(Outcome::Stopped);
    }
    let mut child = spawn(command.process_group(0), capture.is_some())?;
    let _feeder = feed_stdin(child.stdin.take(), input);
    let mut group = Group {
        id: child.id() as libc::pid_t,
        child,
        reaped: false,
    };
    let start = Instant::now();
    let mut stopped = None;
    loop {
        match group.leader_exited() {
            Ok(true) => break,
            Err(e) if e.kind() == io::ErrorKind::Interrupted => (),
            Err(e) => {
                // An external reaper is outside the registration contract. It
                // can invalidate the anchor; avoid all negative-PID signals.
                group.reaped = e.raw_os_error() == Some(libc::ECHILD);
                return Ok(Outcome::Unknown);
            }
            Ok(false) => (),
        }
        let remaining = if let Some(since) = stopped {
            let elapsed = Instant::elapsed(&since);
            if elapsed >= confirmation {
                return Ok(Outcome::Unknown);
            }
            group.terminate();
            confirmation.saturating_sub(elapsed)
        } else if cancelled() || start.elapsed() >= timeout {
            group.terminate();
            stopped = Some(Instant::now());
            continue;
        } else {
            timeout.saturating_sub(start.elapsed())
        };
        if let Some(capture) = &mut capture {
            capture.tick();
        }
        thread::sleep(POLL.min(remaining));
    }
    // A registered command cannot leave background workers behind, even if its
    // leader returns early. Kill any stragglers while the ID is still anchored.
    group.terminate();
    let Ok(status) = group.reap() else {
        // If wait failed we cannot safely assume the anchor still exists.
        group.reaped = true;
        return Ok(Outcome::Unknown);
    };
    let since = stopped.unwrap_or_else(Instant::now);
    loop {
        if group.gone() {
            return Ok(if stopped.is_some() {
                Outcome::Stopped
            } else {
                Outcome::Exited(status)
            });
        }
        if since.elapsed() >= confirmation {
            return Ok(Outcome::Unknown);
        }
        thread::sleep(POLL.min(confirmation.saturating_sub(since.elapsed())));
    }
}
