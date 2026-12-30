//! Read-only imports. A preview pins the approved object identities and records
//! content; approval never promotes a caller-supplied path into a write target.

#[cfg(target_os = "linux")]
mod owner;
#[cfg(windows)]
#[path = "windows.rs"]
mod platform;
#[cfg(target_os = "linux")]
#[path = "linux.rs"]
mod platform;
#[cfg(target_os = "linux")]
pub use owner::owner_file;
#[cfg(target_os = "linux")]
pub(crate) use platform::outside_private;

use dalapp_kernel::resources::MAX_FILE_BYTES;
use sha2::{Digest, Sha256};
use std::{
    fs::File,
    io::{self, Read},
    path::{Path, PathBuf},
    sync::Arc,
};

pub struct Workspace {
    root: PathBuf,
    identity: Arc<Vec<File>>,
}

#[cfg(windows)]
impl Workspace {
    pub(crate) fn directory_id(&self) -> io::Result<(u64, [u8; 16])> {
        platform::id(self.identity.last().ok_or_else(changed)?)
    }
    pub(crate) fn command_folder(path: &Path, private: &Path) -> io::Result<Self> {
        let selected = Self::open(path)?;
        let private = Self::open(private)?;
        let selected_id = selected.directory_id()?;
        let private_id = private.directory_id()?;
        for handle in selected.identity.iter() {
            if platform::id(handle)? == private_id {
                return Err(changed());
            }
        }
        for handle in private.identity.iter() {
            if platform::id(handle)? == selected_id {
                return Err(changed());
            }
        }
        Ok(selected)
    }
    pub fn hold(&self) -> io::Result<Vec<File>> {
        let handles = self
            .identity
            .iter()
            .map(platform::hold)
            .collect::<io::Result<Vec<_>>>()?;
        same(&handles, &platform::root(&self.root)?)?;
        Ok(handles)
    }
}

pub struct Snapshot {
    owner: Arc<Vec<File>>,
    relative: String,
    chain: Vec<File>,
    stamp: platform::Stamp,
    size: usize,
    digest: String,
}

/// Kept by the trusted file picker until the owner confirms, never serialized
/// into a client-supplied path. Only the managed copy may be written.
pub struct Import<'a> {
    workspace: &'a Workspace,
    resident: &'a dalapp_resident::Resident,
    snapshot: Snapshot,
    choice: dalapp_kernel::resources::ImportTarget,
}
impl<'a> Import<'a> {
    pub fn prepare(
        workspace: &'a Workspace,
        relative: &str,
        resident: &'a dalapp_resident::Resident,
        choice: dalapp_kernel::resources::ImportTarget,
    ) -> io::Result<Self> {
        Ok(Self {
            workspace,
            resident,
            snapshot: workspace.preview(relative)?,
            choice,
        })
    }
    pub fn snapshot(&self) -> &Snapshot {
        &self.snapshot
    }
    pub fn confirm(self) -> dalapp_kernel::Result<dalapp_kernel::resources::FileVersion> {
        let bytes = self.workspace.read(&self.snapshot)?;
        self.resident.import(&self.choice, &bytes)
    }
}

/// Explicit owner-authorized direct edit of a pinned original file inside the workspace.
/// Separate from [`Import`] (which only writes a managed copy inside the home database).
/// Preparing a [`DirectEdit`] pins the root chain, ancestor directories, target handle ID,
/// OS stamp, and original SHA-256 without touching disk. Confirming re-verifies every pinned
/// handle and digest before opening a confined write handle and producing an immutable receipt.
pub struct DirectEdit<'a> {
    workspace: &'a Workspace,
    snapshot: Snapshot,
    bytes: Vec<u8>,
    after_digest: String,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DirectEditReceipt {
    pub relative: String,
    pub before_digest: String,
    pub after_digest: String,
    pub bytes_written: usize,
}

fn sha256_hex(bytes: &[u8]) -> String {
    use std::fmt::Write as _;
    let mut out = String::with_capacity(64);
    for byte in Sha256::digest(bytes) {
        write!(out, "{byte:02x}").expect("writing only to a String");
    }
    out
}

impl<'a> DirectEdit<'a> {
    pub fn prepare(workspace: &'a Workspace, relative: &str, bytes: Vec<u8>) -> io::Result<Self> {
        if bytes.len() > MAX_FILE_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "workspace file too large",
            ));
        }
        let snapshot = workspace.preview(relative)?;
        Ok(Self::from_snapshot(workspace, snapshot, bytes))
    }

    fn from_snapshot(workspace: &'a Workspace, snapshot: Snapshot, bytes: Vec<u8>) -> Self {
        let after_digest = sha256_hex(&bytes);
        Self {
            workspace,
            snapshot,
            bytes,
            after_digest,
        }
    }

    pub fn snapshot(&self) -> &Snapshot {
        &self.snapshot
    }

    pub fn relative(&self) -> &str {
        &self.snapshot.relative
    }

    pub fn after_size(&self) -> usize {
        self.bytes.len()
    }

    pub fn after_digest(&self) -> &str {
        &self.after_digest
    }

    /// Apply the owner-approved bytes directly to the pinned original file.
    /// Fails closed if the root, any ancestor directory, target inode/file-id,
    /// link count, reparse/symlink attribute, or original bytes changed since `prepare`.
    pub fn confirm(self) -> io::Result<DirectEditReceipt> {
        self.workspace.write_pinned(&self.snapshot, &self.bytes)?;
        Ok(DirectEditReceipt {
            relative: self.snapshot.relative,
            before_digest: self.snapshot.digest,
            after_digest: self.after_digest,
            bytes_written: self.bytes.len(),
        })
    }
}

impl Snapshot {
    pub fn size(&self) -> usize {
        self.size
    }

    pub fn digest(&self) -> &str {
        &self.digest
    }
}

fn changed() -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, "workspace object changed")
}

fn names(relative: &str) -> io::Result<Vec<&str>> {
    let parts: Vec<_> = relative.split('/').collect();
    if relative.len() > 4096
        || parts.iter().any(|s| {
            s.is_empty()
                || s.len() > 255
                || *s == "."
                || *s == ".."
                || s.trim() != *s
                || s.ends_with('.')
                || s.contains(['\\', ':'])
                || s.chars().any(char::is_control)
        })
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "invalid relative file",
        ));
    }
    Ok(parts)
}

fn same(a: &[File], b: &[File]) -> io::Result<()> {
    if a.len() != b.len() {
        return Err(changed());
    }
    for (left, right) in a.iter().zip(b) {
        if platform::id(left)? != platform::id(right)? {
            return Err(changed());
        }
    }
    Ok(())
}

impl Workspace {
    pub fn open(root: &Path) -> io::Result<Self> {
        if !root.is_absolute() || root.parent().is_none() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "select an absolute project directory",
            ));
        }
        Ok(Self {
            root: root.to_path_buf(),
            identity: Arc::new(platform::root(root)?),
        })
    }

    fn walk(&self, relative: &str) -> io::Result<Vec<File>> {
        let parts = names(relative)?;
        let roots = platform::root(&self.root)?;
        same(&self.identity, &roots)?;
        platform::walk(roots.last().ok_or_else(changed)?, &parts)
    }

    fn capture(
        &self,
        relative: &str,
        chain: &[File],
    ) -> io::Result<(Vec<u8>, platform::Stamp, String)> {
        let file = chain.last().ok_or_else(changed)?;
        let (before, length) = platform::stamp(file)?;
        if length > MAX_FILE_BYTES as u64 {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "workspace file too large",
            ));
        }
        let mut data = Vec::new();
        platform::reader(file)?
            .take(MAX_FILE_BYTES as u64 + 1)
            .read_to_end(&mut data)?;
        let (after, _) = platform::stamp(file)?;
        if before != after || data.len() as u64 != length {
            return Err(changed());
        }
        same(chain, &self.walk(relative)?)?;
        let digest = sha256_hex(&data);
        Ok((data, after, digest))
    }

    pub fn preview(&self, relative: &str) -> io::Result<Snapshot> {
        let chain = self.walk(relative)?;
        Ok(self.snapshot(relative, chain)?.0)
    }

    fn snapshot(&self, relative: &str, chain: Vec<File>) -> io::Result<(Snapshot, Vec<u8>)> {
        let (data, stamp, digest) = self.capture(relative, &chain)?;
        let snapshot = Snapshot {
            owner: Arc::clone(&self.identity),
            relative: relative.into(),
            chain,
            stamp,
            size: data.len(),
            digest,
        };
        Ok((snapshot, data))
    }

    pub fn read(&self, approved: &Snapshot) -> io::Result<Vec<u8>> {
        if !Arc::ptr_eq(&self.identity, &approved.owner) {
            return Err(changed());
        }
        let chain = self.walk(&approved.relative)?;
        same(&approved.chain, &chain)?;
        let (data, stamp, digest) = self.capture(&approved.relative, &chain)?;
        if stamp != approved.stamp || data.len() != approved.size || digest != approved.digest {
            return Err(changed());
        }
        Ok(data)
    }

    fn write_pinned(&self, approved: &Snapshot, bytes: &[u8]) -> io::Result<()> {
        if bytes.len() > MAX_FILE_BYTES {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "workspace file too large",
            ));
        }
        if !Arc::ptr_eq(&self.identity, &approved.owner) {
            return Err(changed());
        }
        let parts = names(&approved.relative)?;
        let roots = platform::root(&self.root)?;
        same(&self.identity, &roots)?;
        let chain = platform::walk(roots.last().ok_or_else(changed)?, &parts)?;
        same(&approved.chain, &chain)?;
        let (data, stamp, digest) = self.capture(&approved.relative, &chain)?;
        if stamp != approved.stamp || data.len() != approved.size || digest != approved.digest {
            return Err(changed());
        }
        drop(data);
        let parent = if chain.len() >= 2 {
            &chain[chain.len() - 2]
        } else {
            roots.last().ok_or_else(changed)?
        };
        let leaf = parts.last().ok_or_else(changed)?;
        #[cfg(target_os = "linux")]
        platform::replace(self, approved, parent, leaf, bytes)?;
        #[cfg(windows)]
        {
            use std::io::Write;
            let target = chain.last().ok_or_else(changed)?;
            let mut handle = platform::writer(parent, leaf, target, &approved.stamp)?;
            handle.set_len(0)?;
            handle.write_all(bytes)?;
            handle.sync_all()?;
        }
        Ok(())
    }
}
