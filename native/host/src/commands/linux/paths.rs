use dalapp_kernel::{Error, Result};
use std::{
    collections::VecDeque,
    env,
    ffi::OsStr,
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

/// Validate all names, including symlink parents *and* targets. Checking
/// only the final canonical path loses who can replace an intermediate
/// link between host launches.
pub(super) fn trusted(path: &Path) -> Result<PathBuf> {
    let owner = unsafe { libc::geteuid() };
    let mut pending: VecDeque<_> = path.iter().map(OsStr::to_owned).collect();
    let mut current = PathBuf::new();
    let mut links = 0;
    while let Some(part) = pending.pop_front() {
        if part == ".." {
            current.pop();
            continue;
        }
        current.push(part);
        let meta = current.symlink_metadata().map_err(|_| Error::Invalid)?;
        if meta.uid() != owner && meta.uid() != 0 {
            return Err(Error::Denied);
        }
        if meta.is_symlink() {
            // Match the Linux path-resolution limit, including loops.
            links += 1;
            if links > 40 {
                return Err(Error::Invalid);
            }
            let target = current.read_link()?;
            current.pop();
            for component in target.iter().rev() {
                pending.push_front(component.to_owned());
            }
            continue;
        }
        if !pending.is_empty() && !meta.is_dir() {
            return Err(Error::Invalid);
        }
        // A root-owned sticky parent (e.g. /tmp) protects an existing
        // owner-only child. The shared parent itself is never a work dir.
        let sticky_parent = !pending.is_empty()
            && meta.uid() == 0
            && meta.is_dir()
            && meta.mode() & libc::S_ISVTX != 0;
        if meta.mode() & 0o022 != 0 && !sticky_parent {
            return Err(Error::Denied);
        }
    }
    if current != path.canonicalize().map_err(|_| Error::Invalid)? {
        return Err(Error::Stale);
    }
    Ok(current)
}

pub(super) fn project(directory: &Path, root: Option<&Path>) -> Result<()> {
    let home = env::home_dir().ok_or(Error::Denied)?.canonicalize()?;
    if directory == home
        || [".local/share", ".ssh", ".gnupg", ".config"]
            .iter()
            .any(|part| directory.starts_with(home.join(part)))
    {
        return Err(Error::Denied);
    }
    crate::workspace::outside_private(directory, root)
}
