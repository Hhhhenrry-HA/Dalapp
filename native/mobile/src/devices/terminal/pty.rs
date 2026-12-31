//! A real interactive Android PTY. No execution-by-string entry point and no
//! inherited app environment, login scripts or SSH secrets.
use dalapp_kernel::{Error, Result};
use std::{
    fs::File,
    io::{self, Read, Write},
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::process::CommandExt,
    },
    path::Path,
    process::{Child, Command},
    ptr,
    time::{Duration, Instant},
};

pub(super) struct Pty {
    device: File,
    child: Child,
    stopped: bool,
}

impl Pty {
    pub fn start(path: &Path) -> Result<Self> {
        let mut master = -1;
        let mut slave = -1;
        let size = libc::winsize {
            ws_row: 24,
            ws_col: 80,
            ws_xpixel: 0,
            ws_ypixel: 0,
        };
        // SAFETY: openpty fills two distinct descriptors on success. Move
        // each into a File immediately, with exactly one owning destructor.
        let (device, terminal) = unsafe {
            if libc::openpty(&mut master, &mut slave, ptr::null_mut(), ptr::null(), &size) < 0 {
                return Err(io::Error::last_os_error().into());
            }
            (File::from_raw_fd(master), File::from_raw_fd(slave))
        };
        // SAFETY: both descriptors remain owned for the duration of fcntl.
        unsafe {
            for fd in [master, slave] {
                if libc::fcntl(fd, libc::F_SETFD, libc::FD_CLOEXEC) < 0 {
                    return Err(io::Error::last_os_error().into());
                }
            }
            if libc::fcntl(master, libc::F_SETFL, libc::O_NONBLOCK) < 0 {
                return Err(io::Error::last_os_error().into());
            }
        }
        let android = cfg!(target_os = "android");
        let mut command = Command::new(if android { "/system/bin/sh" } else { "/bin/sh" });
        command
            .arg("-i")
            .current_dir(path)
            .env_clear()
            .env(
                "PATH",
                if android {
                    "/system/bin:/system/xbin"
                } else {
                    "/usr/bin:/bin"
                },
            )
            .env("HOME", path)
            .env("ENV", "/dev/null")
            .env("HISTFILE", "/dev/null")
            .env("TERM", "xterm-256color")
            .env("LANG", "C.UTF-8")
            .stdin(terminal.try_clone()?)
            .stdout(terminal.try_clone()?)
            .stderr(terminal);
        // SAFETY: only async-signal-safe process setup after fork; stdin has
        // already been duplicated from the slave. No parent app TTY is used.
        unsafe {
            command.pre_exec(|| {
                if libc::setsid() < 0 || libc::ioctl(0, libc::TIOCSCTTY, 0) < 0 {
                    return Err(io::Error::last_os_error());
                }
                Ok(())
            });
        }
        Ok(Self {
            device,
            child: command.spawn()?,
            stopped: false,
        })
    }

    pub fn write(&mut self, mut bytes: &[u8]) -> Result<()> {
        let deadline = Instant::now() + Duration::from_secs(3);
        while !bytes.is_empty() {
            match self.device.write(bytes) {
                Ok(0) => return Err(Error::Unconfirmed),
                Ok(n) => bytes = &bytes[n..],
                Err(e) if e.kind() == io::ErrorKind::WouldBlock && Instant::now() < deadline => {
                    std::thread::sleep(Duration::from_millis(8))
                }
                Err(_) => return Err(Error::Unconfirmed),
            }
        }
        Ok(())
    }
    pub fn poll(&mut self) -> Result<Option<Vec<u8>>> {
        let mut bytes = vec![0; 32768];
        match self.device.read(&mut bytes) {
            Ok(0) => Ok(None),
            Ok(n) => {
                bytes.truncate(n);
                Ok(Some(bytes))
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => Ok(Some(Vec::new())),
            Err(e) if e.raw_os_error() == Some(libc::EIO) => Ok(None),
            Err(e) => Err(e.into()),
        }
    }
    pub fn stop(&mut self) -> Result<()> {
        if self.stopped {
            return Ok(());
        }
        let leader = self.child.id() as libc::pid_t;
        // SAFETY: only signal groups of our own controlling terminal while
        // the unreaped child still reserves the session leader's PID.
        unsafe {
            let foreground = libc::tcgetpgrp(self.device.as_raw_fd());
            if foreground > 1 && foreground != leader && libc::getsid(foreground) == leader {
                libc::kill(-foreground, libc::SIGKILL);
            }
            if leader > 1 {
                libc::kill(-leader, libc::SIGKILL);
            }
        }
        self.child.wait()?;
        self.stopped = true;
        Ok(())
    }
}
impl Drop for Pty {
    fn drop(&mut self) {
        let _ = self.stop();
    }
}
