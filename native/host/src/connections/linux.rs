//! Same protection as `owner.key`: owner-only modes inside the 0700 data root.
use crate::local::{Root, require_private_file};
use dalapp_kernel::Result;
use std::{
    fs::{DirBuilder, File, OpenOptions},
    io,
    os::unix::fs::{DirBuilderExt, OpenOptionsExt},
    path::Path,
};

pub(crate) fn protect(clear: &mut [u8]) -> Result<Vec<u8>> {
    Ok(clear.to_vec())
}

pub(crate) fn unprotect(sealed: &mut [u8]) -> Result<Vec<u8>> {
    Ok(sealed.to_vec())
}

pub(crate) fn directory(root: &Path, name: &str, create: bool) -> io::Result<Root> {
    let parent = Root::open(root)?;
    let dir = parent.child(name);
    if create {
        match DirBuilder::new().mode(0o700).create(&dir) {
            Ok(()) => parent.sync()?,
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (),
            Err(e) => return Err(e),
        }
    }
    Root::open(&dir)
}

pub(crate) fn read_file(path: &Path) -> io::Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    require_private_file(&file)?;
    Ok(file)
}

pub(crate) fn create_file(path: &Path) -> Result<File> {
    let file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?;
    require_private_file(&file)?;
    Ok(file)
}
