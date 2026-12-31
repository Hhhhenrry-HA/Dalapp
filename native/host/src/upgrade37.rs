//! One-time local handover. The launcher has stopped and disabled the old
//! service before this entry. Confirm that with the same lock as FileChannel.
use crate::local;
use dalapp_kernel::{
    Error, Home, Result,
    resources::upgrade37::{Source, migrate},
};
use std::{
    fs::{self, File, OpenOptions},
    path::Path,
};

fn writer(source: &Path) -> Result<File> {
    let path = source.join("server.lock");
    if !fs::symlink_metadata(source)?.is_dir() || !fs::symlink_metadata(&path)?.is_file() {
        return Err(Error::Denied);
    }
    let mut opts = OpenOptions::new();
    opts.read(true).write(true);
    #[cfg(target_os = "linux")]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK);
    }
    let file = opts.open(path)?;
    if file.metadata()?.len() != 0 {
        return Err(Error::Denied);
    }
    #[cfg(windows)]
    file.try_lock().map_err(|_| Error::Locked)?;
    #[cfg(target_os = "linux")]
    {
        use std::os::unix::{fs::MetadataExt, io::AsRawFd};
        let m = file.metadata()?;
        if m.uid() != unsafe { libc::geteuid() } || m.nlink() != 1 {
            return Err(Error::Denied);
        }
        // Java takes a POSIX record lock, not flock. OFD avoids dropping
        // our reservation if another descriptor is closed during copying.
        let mut lock: libc::flock = unsafe { std::mem::zeroed() };
        lock.l_type = libc::F_WRLCK as _;
        lock.l_whence = libc::SEEK_SET as _;
        if unsafe { libc::fcntl(file.as_raw_fd(), libc::F_OFD_SETLK, &lock) } < 0 {
            return Err(Error::Locked);
        }
    }
    Ok(file)
}

pub fn take_over(root: &Path, source: &Path) -> Result<String> {
    #[cfg(target_os = "linux")]
    crate::linux::prepare(false)?;
    if !root.is_absolute()
        || !source.is_absolute()
        || root.file_name().is_none()
        || root.starts_with(source)
        || source.starts_with(root)
    {
        return Err(Error::Invalid);
    }
    let _old = writer(source)?;
    let key = if root.try_exists()? {
        // Retry only the unpublished work of this launcher.
        if !root.join("handover-v37.lock").is_file() || root.join("home").try_exists()? {
            return Err(Error::Conflict);
        }
        local::unlock(root)?
    } else {
        local::initialize(root)?
    };
    let target = root.join("home");
    let report = migrate(Source::Host(source), &target, &key)?;
    let key = local::unlock(root)?;
    let home = Home::open(&target, &key)?;
    let id = home.identity(&key)?.to_owned();
    let mut receipt = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(root.join("handover-v37.json"))?;
    serde_json::to_writer(&mut receipt, &report).map_err(|_| Error::Unconfirmed)?;
    receipt.sync_all()?;
    #[cfg(target_os = "linux")]
    File::open(root)?.sync_all()?;
    Ok(id)
}
