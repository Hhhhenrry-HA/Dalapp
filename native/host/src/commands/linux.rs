mod paths;

use dalapp_kernel::{Error, Result};
use std::{
    fs::{File, Metadata, OpenOptions},
    io,
    os::{
        fd::AsRawFd,
        unix::{
            ffi::OsStrExt,
            fs::{MetadataExt, OpenOptionsExt},
            process::CommandExt,
        },
    },
    path::Path,
    process::Command,
};

pub(super) struct Pinned {
    program: File,
    directory: File,
    revision: (i64, i64),
}

fn pin(path: &Path) -> Result<File> {
    // Resolve the owner's selection once. O_PATH never reads a device or
    // waits for a FIFO, even if the configured path is no longer a program.
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_PATH | libc::O_NOFOLLOW)
        .open(path)
        .map_err(|_| Error::Invalid)
}

fn revision(meta: &Metadata) -> (i64, i64) {
    (meta.ctime(), meta.ctime_nsec())
}

fn close_on_exec_from(first: u32) -> io::Result<()> {
    // SAFETY: no pointer parameters. Called in the child or with an empty
    // descriptor range when testing support in the host.
    if unsafe {
        libc::syscall(
            libc::SYS_close_range,
            first,
            u32::MAX,
            libc::CLOSE_RANGE_CLOEXEC,
        )
    } == -1
    {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn descriptor(file: &File) -> String {
    format!("/proc/self/fd/{}", file.as_raw_fd())
}

fn checked(file: &File, path: &Path) -> Result<Metadata> {
    let expected = file.metadata()?;
    let current = path.metadata()?;
    if (current.dev(), current.ino()) != (expected.dev(), expected.ino()) {
        return Err(Error::Stale);
    }
    Ok(expected)
}

impl Pinned {
    pub(super) fn open(task: &Command, root: Option<&Path>) -> Result<Self> {
        if task.get_args().any(|arg| arg.as_bytes().contains(&0))
            || task.get_envs().any(|(key, value)| {
                key.is_empty()
                    || key.as_bytes().iter().any(|b| matches!(*b, 0 | b'='))
                    || value.is_some_and(|v| v.as_bytes().contains(&0))
            })
        {
            return Err(Error::Invalid);
        }
        let program_path = paths::trusted(Path::new(task.get_program()))?;
        let directory_path = paths::trusted(task.get_current_dir().ok_or(Error::Invalid)?)?;
        paths::project(&directory_path, root)?;
        let program = pin(&program_path)?;
        let directory = pin(&directory_path)?;
        let meta = program.metadata()?;
        let cwd = directory.metadata()?;
        if !meta.is_file() || meta.mode() & 0o111 == 0 || !cwd.is_dir() {
            return Err(Error::Invalid);
        }
        if cwd.uid() != unsafe { libc::geteuid() } || cwd.mode() & 0o022 != 0 {
            return Err(Error::Denied);
        }
        // u32::MAX cannot be an open file descriptor. Probe without touching
        // any live host descriptor or changing the host's death signal.
        let mut signal: libc::c_int = 0;
        if close_on_exec_from(u32::MAX).is_err()
            || unsafe { libc::prctl(libc::PR_GET_PDEATHSIG, &raw mut signal, 0, 0, 0) } == -1
            || checked(&program, Path::new(&descriptor(&program))).is_err()
            || checked(&directory, Path::new(&descriptor(&directory))).is_err()
        {
            return Err(io::Error::from(io::ErrorKind::Unsupported).into());
        }
        Ok(Self {
            program,
            directory,
            revision: revision(&meta),
        })
    }

    pub(super) fn command(&self, spec: &Command) -> Result<Command> {
        let meta = checked(
            &self.program,
            &paths::trusted(Path::new(spec.get_program()))?,
        )?;
        if revision(&meta) != self.revision {
            return Err(Error::Stale);
        }
        checked(
            &self.directory,
            &paths::trusted(spec.get_current_dir().ok_or(Error::Invalid)?)?,
        )?;
        // Use the pinned objects even if a name changes after the check.
        let program = self.program.as_raw_fd();
        let mut command = Command::new(descriptor(&self.program));
        command
            .arg0(spec.get_program())
            .current_dir(descriptor(&self.directory));
        let host = std::process::id() as libc::pid_t;
        // SAFETY: the registration outlives spawn. Only child-local system
        // calls run after fork; no allocation, locks, or callbacks. Stdio was
        // already installed by Command. A #! interpreter needs the selected
        // executable descriptor, but no other host handles may cross exec.
        unsafe {
            command.pre_exec(move || {
                close_on_exec_from(3)?;
                if libc::prctl(libc::PR_SET_PDEATHSIG, libc::SIGKILL, 0, 0, 0) == -1
                    || libc::fcntl(program, libc::F_SETFD, 0) == -1
                {
                    return Err(io::Error::last_os_error());
                }
                if libc::getppid() != host {
                    return Err(io::Error::from_raw_os_error(libc::ECHILD));
                }
                Ok(())
            });
        }
        Ok(command)
    }
}
