#[path = "linux/edit.rs"]
mod edit;
pub(super) use edit::{Unconfirmed, replace};

use std::{
    env,
    ffi::{CStr, CString, OsStr},
    fs::File,
    io,
    mem::size_of,
    os::{
        fd::{AsRawFd, FromRawFd},
        unix::{ffi::OsStrExt, fs::MetadataExt},
    },
    path::{Component, Path, PathBuf},
};

/// Both local file selection and registered commands must stay outside
/// host storage, installed programs, and any service credential mount.
pub(crate) fn outside_private(directory: &Path, root: Option<&Path>) -> dalapp_kernel::Result<()> {
    let credentials = env::var_os("CREDENTIALS_DIRECTORY").map(PathBuf::from);
    let program = env::current_exe()?;
    for private in [root, credentials.as_deref(), program.parent()]
        .into_iter()
        .flatten()
    {
        let private = private.canonicalize()?;
        if directory.starts_with(&private) || private.starts_with(directory) {
            return Err(dalapp_kernel::Error::Denied);
        }
    }
    Ok(())
}

#[repr(C)]
struct OpenHow {
    flags: u64,
    mode: u64,
    resolve: u64,
}

fn open(parent: i32, name: &CStr, directory: bool, rooted: bool) -> io::Result<File> {
    let flags = libc::O_PATH
        | libc::O_CLOEXEC
        | libc::O_NOFOLLOW
        | if directory { libc::O_DIRECTORY } else { 0 };
    // No read access (or device/FIFO open side effect) until the resulting type is checked.
    let fd = if rooted {
        // Even a same-device bind mount is a boundary. No fallback to an
        // unconfined open if this kernel cannot enforce the resolution policy.
        const NO_XDEV: u64 = 0x01;
        const NO_SYMLINKS: u64 = 0x04;
        const BENEATH: u64 = 0x08;
        let how = OpenHow {
            flags: flags as u64,
            mode: 0,
            resolve: NO_XDEV | NO_SYMLINKS | BENEATH,
        };
        unsafe {
            libc::syscall(
                libc::SYS_openat2,
                parent,
                name.as_ptr(),
                &how as *const OpenHow,
                size_of::<OpenHow>(),
            ) as i32
        }
    } else {
        unsafe { libc::openat(parent, name.as_ptr(), flags) }
    };
    if fd == -1 {
        return Err(io::Error::last_os_error());
    }
    // openat returned a fresh owned descriptor.
    let file = unsafe { File::from_raw_fd(fd) };
    let metadata = file.metadata()?;
    if if directory {
        !metadata.is_dir()
    } else {
        !metadata.is_file()
    } {
        return Err(super::changed());
    }
    Ok(file)
}

pub(super) fn child(
    parent: &File,
    name: &OsStr,
    directory: bool,
    rooted: bool,
) -> io::Result<File> {
    let name = CString::new(name.as_bytes()).map_err(|_| super::changed())?;
    open(parent.as_raw_fd(), &name, directory, rooted)
}

pub(super) fn root(path: &Path) -> io::Result<Vec<File>> {
    let mut parts = path.components();
    if parts.next() != Some(Component::RootDir) {
        return Err(super::changed());
    }
    let mut chain = vec![open(libc::AT_FDCWD, c"/", true, false)?];
    for part in parts {
        let Component::Normal(name) = part else {
            return Err(super::changed());
        };
        chain.push(child(
            chain.last().ok_or_else(super::changed)?,
            name,
            true,
            false,
        )?);
    }
    Ok(chain)
}

pub(super) fn walk(root: &File, parts: &[&str]) -> io::Result<Vec<File>> {
    let mut chain = Vec::new();
    for (index, part) in parts.iter().enumerate() {
        chain.push(child(
            chain.last().unwrap_or(root),
            OsStr::new(part),
            index + 1 != parts.len(),
            true,
        )?);
    }
    Ok(chain)
}

pub(super) fn id(file: &File) -> io::Result<(u64, u64)> {
    let m = file.metadata()?;
    Ok((m.dev(), m.ino()))
}

#[derive(PartialEq, Eq)]
pub(super) struct Stamp(u64, i64, i64, i64, i64);

pub(super) fn stamp(file: &File) -> io::Result<(Stamp, u64)> {
    let m = file.metadata()?;
    if !m.is_file() || m.nlink() != 1 {
        return Err(super::changed());
    }
    Ok((
        Stamp(
            m.size(),
            m.mtime(),
            m.mtime_nsec(),
            m.ctime(),
            m.ctime_nsec(),
        ),
        m.size(),
    ))
}

fn descriptor(file: &File) -> String {
    format!("/proc/self/fd/{}", file.as_raw_fd())
}

pub(super) fn reader(file: &File) -> io::Result<File> {
    // /proc/self/fd opens the pinned regular inode, not the supplied project path.
    let result = File::open(descriptor(file))?;
    if id(&result)? != id(file)? {
        return Err(super::changed());
    }
    Ok(result)
}
