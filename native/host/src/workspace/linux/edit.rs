//! Never truncate an approved original. Complete an anonymous file first,
//! then exchange names in the pinned parent. Until the new entry is verified
//! and synced the exact old entry stays available for rollback.
use super::{descriptor, id, open, reader, stamp};
use crate::workspace::{MAX_FILE_BYTES, Snapshot, Workspace, changed, same, sha256_hex};
use std::{
    ffi::{CStr, CString},
    fmt,
    fs::{File, OpenOptions},
    io::{self, Read, Write},
    os::{
        fd::AsRawFd,
        unix::fs::{MetadataExt, OpenOptionsExt},
    },
};

#[derive(Debug)]
pub(in crate::workspace) struct Unconfirmed(io::Error);

impl fmt::Display for Unconfirmed {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "workspace edit needs reconciliation: {}", self.0)
    }
}

impl std::error::Error for Unconfirmed {}

fn uncertain(error: io::Error) -> io::Error {
    io::Error::other(Unconfirmed(error))
}

fn stage(parent: &File, original: &File, bytes: &[u8]) -> io::Result<File> {
    // Directory write permission alone must not authorize replacing a
    // read-only original. Reopen the pinned regular file, never a new name.
    let writable = OpenOptions::new().write(true).open(descriptor(original))?;
    if id(&writable)? != id(original)? {
        return Err(changed());
    }
    let old = writable.metadata()?;
    let mut next = OpenOptions::new()
        .read(true)
        .write(true)
        .mode(0o600)
        .custom_flags(libc::O_TMPFILE)
        .open(descriptor(parent))?;
    // Never promote a replacement to a privileged program or silently
    // discard an ACL, capability, or other extended metadata.
    if old.mode() & (libc::S_ISUID | libc::S_ISGID) != 0 {
        return Err(io::ErrorKind::Unsupported.into());
    }
    for file in [&writable, &next] {
        // SAFETY: null with size zero requests only the attribute-list size.
        match unsafe { libc::flistxattr(file.as_raw_fd(), std::ptr::null_mut(), 0) } {
            0 => (),
            -1 => return Err(io::Error::last_os_error()),
            _ => return Err(io::ErrorKind::Unsupported.into()),
        }
    }
    next.write_all(bytes)?;
    let new = next.metadata()?;
    if (new.uid(), new.gid()) != (old.uid(), old.gid())
        && unsafe { libc::fchown(next.as_raw_fd(), old.uid(), old.gid()) } == -1
    {
        return Err(io::Error::last_os_error());
    }
    next.set_permissions(old.permissions())?;
    next.sync_all()?;
    Ok(next)
}

fn attach(parent: &File, next: &File) -> io::Result<CString> {
    let mut token = [0; 16];
    getrandom::fill(&mut token).map_err(|_| io::Error::other("workspace temporary name"))?;
    let name = CString::new(format!(".dalapp-txn-{:032x}", u128::from_le_bytes(token)))?;
    let source = CString::new(descriptor(next))?;
    // SAFETY: both strings are terminated and the anonymous file stays
    // open. linkat creates a new name only, never overwriting another file.
    if unsafe {
        libc::linkat(
            libc::AT_FDCWD,
            source.as_ptr(),
            parent.as_raw_fd(),
            name.as_ptr(),
            libc::AT_SYMLINK_FOLLOW,
        )
    } == -1
    {
        return Err(io::Error::last_os_error());
    }
    Ok(name)
}

fn exchange(parent: &File, a: &CStr, b: &CStr) -> io::Result<()> {
    let fd = parent.as_raw_fd();
    // SAFETY: the single-component names and directory fd remain valid.
    if unsafe {
        libc::syscall(
            libc::SYS_renameat2,
            fd,
            a.as_ptr(),
            fd,
            b.as_ptr(),
            libc::RENAME_EXCHANGE,
        )
    } == -1
    {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

fn require(parent: &File, name: &CStr, expected: &File) -> io::Result<()> {
    let current = open(parent.as_raw_fd(), name, false, true)?;
    if id(&current)? != id(expected)? || current.metadata()?.nlink() != 1 {
        return Err(changed());
    }
    Ok(())
}

fn remove(parent: &File, name: &CStr, expected: &File) -> io::Result<()> {
    require(parent, name, expected)?;
    // SAFETY: only the verified single-component transaction name is removed.
    if unsafe { libc::unlinkat(parent.as_raw_fd(), name.as_ptr(), 0) } == -1 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

pub(in crate::workspace) fn replace(
    workspace: &Workspace,
    approved: &Snapshot,
    parent: &File,
    leaf: &str,
    bytes: &[u8],
) -> io::Result<()> {
    let (original, ancestors) = approved.chain.split_last().ok_or_else(changed)?;
    let destination = CString::new(leaf)?;
    let directory = File::open(descriptor(parent))?;
    let next = stage(parent, original, bytes)?;
    // Staging can take time. Check the entire path and approved bytes again
    // before making a name visible, and the identities just before exchange.
    workspace.read(approved)?;
    let scratch = attach(parent, &next)?;
    let commit = || {
        require(parent, &scratch, &next)?;
        require(parent, &destination, original)?;
        if stamp(original)?.0 != approved.stamp {
            return Err(changed());
        }
        exchange(parent, &scratch, &destination)
    };
    if let Err(error) = commit() {
        remove(parent, &scratch, &next)?;
        return Err(error);
    }
    let displaced = open(parent.as_raw_fd(), &scratch, false, true).map_err(uncertain)?;
    let verify = || {
        // Exchange changes ctime. Verify what actually moved by identity
        // and bytes, rather than treating the old timestamp as unchanged.
        if id(&displaced)? != id(original)? {
            return Err(changed());
        }
        let old_stamp = stamp(original)?.0;
        let mut previous = Vec::new();
        reader(original)?
            .take(MAX_FILE_BYTES as u64 + 1)
            .read_to_end(&mut previous)?;
        if sha256_hex(&previous) != approved.digest {
            return Err(changed());
        }
        drop(previous);
        let chain = workspace.walk(&approved.relative)?;
        let (current, directories) = chain.split_last().ok_or_else(changed)?;
        same(ancestors, directories)?;
        if id(current)? != id(&next)? || workspace.capture(&approved.relative, &chain)?.0 != bytes {
            return Err(changed());
        }
        directory.sync_all()?;
        if stamp(original)?.0 != old_stamp {
            return Err(changed());
        }
        Ok(())
    };
    if let Err(error) = verify() {
        // Never roll back over a newer entry or roll in a changed scratch
        // name. A failed rollback is not proof that no change took place.
        let rollback = || {
            require(parent, &destination, &next)?;
            require(parent, &scratch, &displaced)?;
            exchange(parent, &scratch, &destination)?;
            remove(parent, &scratch, &next)?;
            directory.sync_all()
        };
        rollback().map_err(uncertain)?;
        return Err(error);
    }
    remove(parent, &scratch, original).map_err(uncertain)?;
    directory.sync_all().map_err(uncertain)
}
