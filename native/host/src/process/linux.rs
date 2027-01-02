use super::{Capture, Outcome, POLL, capture, spawn};
use std::{
    io::{self, PipeWriter, Write},
    mem::zeroed,
    os::{fd::AsRawFd, unix::process::CommandExt},
    process::{Child, Command, ExitStatus, Stdio},
    thread,
    time::{Duration, Instant},
};

#[cfg(test)]
#[test]
fn a_clean_exit_cannot_certify_a_partially_delivered_file() -> io::Result<()> {
    use dalapp_kernel::resources::{MAX_COMMAND_OUTPUT, MAX_FILE_BYTES};
    let source = vec![b'x'; MAX_FILE_BYTES];
    // The test harness lists its tests and exits without reading stdin.
    let mut task = Command::new(std::env::current_exe()?);
    task.arg("--list").current_dir(std::env::current_dir()?);
    for input in [None, Some(source.as_slice())] {
        let (status, output) = super::run_captured(
            &mut task,
            Duration::from_secs(5),
            Duration::from_secs(3),
            &|| false,
            MAX_COMMAND_OUTPUT,
            &|_| true,
            input,
        )?;
        assert!(matches!(status, Outcome::Exited(s) if s.success()));
        assert_eq!(output.is_some(), input.is_none());
    }
    Ok(())
}

/// Keep the write end in the supervisor: no detached feeder can outlive a
/// cancellation, and an early exit cannot turn a partial input into success.
struct Input<'a> {
    writer: PipeWriter,
    remaining: &'a [u8],
}

impl<'a> Input<'a> {
    fn new(command: &mut Command, bytes: &'a [u8]) -> io::Result<Self> {
        let (reader, writer) = io::pipe()?;
        capture::prepare(&writer)?;
        command.stdin(reader);
        Ok(Self {
            writer,
            remaining: bytes,
        })
    }

    fn tick(&mut self) -> io::Result<bool> {
        if !self.remaining.is_empty() {
            match self.writer.write(self.remaining) {
                Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
                Ok(n) => self.remaining = &self.remaining[n..],
                Err(e)
                    if matches!(
                        e.kind(),
                        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
                    ) =>
                {
                    ()
                }
                Err(e) => return Err(e),
            }
        }
        Ok(self.remaining.is_empty())
    }

    fn wait(&self, duration: Duration) {
        let mut fd = libc::pollfd {
            fd: self.writer.as_raw_fd(),
            events: libc::POLLOUT,
            revents: 0,
        };
        // Wake early when a reader makes room. Readiness (including an error
        // or interruption) is only a hint; the next write decides delivery.
        unsafe { libc::poll(&mut fd, 1, duration.as_millis() as i32) };
    }
}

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
            if matches!(self.child.try_wait(), Ok(None)) {
                // The outcome is already unknown (or the caller unwound).
                // SIGKILL is asynchronous; reap this one owned leader when
                // it exits, without extending the confirmation deadline or
                // sending another signal after the anchor is released.
                let leader = self.id;
                let _ = thread::Builder::new()
                    .name("dalapp-reap".into())
                    .spawn(move || {
                        while unsafe { libc::waitpid(leader, std::ptr::null_mut(), 0) } == -1
                            && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted
                        {
                        }
                    });
            }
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
    let mut input = input.map(|bytes| Input::new(command, bytes)).transpose()?;
    if cancelled() {
        return Ok(Outcome::Stopped);
    }
    let child = spawn(command.process_group(0), capture.is_some())?;
    // The parent must not hold a reader open if the child closes its stdin.
    command.stdin(Stdio::null());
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
            input = None;
            group.terminate();
            stopped = Some(Instant::now());
            continue;
        } else {
            timeout.saturating_sub(start.elapsed())
        };
        if let Some(capture) = &mut capture {
            capture.tick();
            if let Some(source) = &mut input {
                match source.tick() {
                    Ok(true) => input = None,
                    Ok(false) => (),
                    Err(_) => {
                        capture.incomplete_input();
                        input = None;
                    }
                }
            }
        }
        let delay = POLL.min(remaining);
        if let Some(input) = &input {
            input.wait(delay);
        } else {
            thread::sleep(delay);
        }
    }
    // A registered command cannot leave background workers behind, even if its
    // leader returns early. Kill any stragglers while the ID is still anchored.
    group.terminate();
    if input.is_some_and(|source| !source.remaining.is_empty())
        && let Some(capture) = &mut capture
    {
        capture.incomplete_input();
    }
    let Ok(status) = group.reap() else {
        // If wait failed we cannot safely assume the anchor still exists.
        group.reaped = true;
        return Ok(Outcome::Unknown);
    };
    let since = stopped.unwrap_or_else(Instant::now);
    loop {
        // A dedicated SSH supervisor adopts its descendants. Reap only
        // children in the command's own group after reaping its leader.
        while unsafe { libc::waitpid(-group.id, std::ptr::null_mut(), libc::WNOHANG) } > 0 {}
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
