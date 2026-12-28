//! Same protection as `owner.key`: owner-only modes inside the 0700 data root.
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

pub(crate) fn create_dir(dir: &Path) -> Result<()> {
    match DirBuilder::new().mode(0o700).create(dir) {
        Err(e) if e.kind() != io::ErrorKind::AlreadyExists => Err(e.into()),
        _ => Ok(()),
    }
}

pub(crate) fn create_file(path: &Path) -> Result<File> {
    Ok(OpenOptions::new()
        .write(true)
        .create(true)
        .truncate(true)
        .mode(0o600)
        .custom_flags(libc::O_NOFOLLOW)
        .open(path)?)
}
