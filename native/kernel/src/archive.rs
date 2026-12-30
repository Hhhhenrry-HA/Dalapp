//! Only two kinds of file exist in this slice: a source document and sealed versions.
//! File names are generated locally. A caller cannot ask for a path or supply an offset
//! into unverified bytes. The host supplies a private root, not a shared project tree.
use crate::{Credential, Error, Grant, Home, Phase, Result, Version, digest};
use rusqlite::{Connection, OptionalExtension, params};
use std::{
    fs::{self, File},
    io::{Read, Write},
    path::{Path, PathBuf},
};

pub const CHUNK_BYTES: usize = 64 * 1024;
pub(crate) const MAX_BYTES: usize = 1024 * 1024;
pub(crate) const SOURCES: &str = "sources";
pub(crate) const OBJECTS: &str = "objects";

pub(crate) fn require(path: &Path, directory: bool) -> Result<()> {
    let meta = fs::symlink_metadata(path).map_err(|_| Error::Storage)?;
    if (directory && !meta.is_dir()) || (!directory && !meta.is_file()) || meta.is_symlink() {
        return Err(Error::Storage);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if meta.file_attributes() & 0x400 != 0 {
            return Err(Error::Storage);
        } // reparse point
    }
    Ok(())
}

fn path(root: &Path, area: &str, id: &str) -> Result<PathBuf> {
    if id.len() != 32 || !id.bytes().all(|c| c.is_ascii_hexdigit()) {
        return Err(Error::Storage);
    }
    let dir = root.join(area);
    require(&dir, true)?;
    Ok(dir.join(id))
}

pub(crate) fn create(root: &Path, area: &str, id: &str, data: &[u8]) -> Result<()> {
    if data.is_empty() || data.len() > MAX_BYTES {
        return Err(Error::Invalid);
    }
    let mut file = File::create_new(path(root, area, id)?)?;
    file.write_all(data)?;
    file.sync_all()?;
    #[cfg(unix)]
    File::open(root.join(area))?.sync_all()?;
    Ok(())
}

pub(crate) fn discard(root: &Path, id: &str) -> Result<()> {
    remove(root, OBJECTS, id)
}

pub(crate) fn remove(root: &Path, area: &str, id: &str) -> Result<()> {
    let file = path(root, area, id)?;
    if file.try_exists()? {
        require(&file, false)?;
        fs::remove_file(file)?;
    }
    Ok(())
}

fn read(root: &Path, area: &str, id: &str) -> Result<Vec<u8>> {
    let file = path(root, area, id)?;
    require(&file, false).map_err(|_| Error::Content)?;
    let mut data = Vec::new();
    File::open(&file)?
        .take((MAX_BYTES + 1) as u64)
        .read_to_end(&mut data)?;
    if data.is_empty() || data.len() > MAX_BYTES {
        return Err(Error::Content);
    }
    Ok(data)
}

pub(crate) fn source(root: &Path, assistant: &str) -> Result<String> {
    String::from_utf8(read(root, SOURCES, assistant)?).map_err(|_| Error::Content)
}

pub(crate) fn sealed(root: &Path, version: &Version) -> Result<Vec<u8>> {
    let bytes = read(root, OBJECTS, &version.id)?;
    if bytes.len() != version.bytes || digest(&bytes) != version.digest {
        return Err(Error::Content);
    }
    Ok(bytes)
}

/// A missing or damaged version invalidates the pending approval. Propagate I/O faults.
pub(crate) fn intact(root: &Path, version: &Version) -> Result<bool> {
    match sealed(root, version) {
        Ok(_) => Ok(true),
        Err(Error::Content) => Ok(false),
        Err(e) => Err(e),
    }
}

pub(crate) fn version(db: &Connection, run: i64, assistant: &str) -> Result<Version> {
    db.query_row(
        "SELECT object,size,sha256 FROM runs WHERE id=? AND assistant=? AND phase=?",
        params![run, assistant, Phase::Delivered],
        |r| {
            Ok(Version {
                run,
                id: r.get(0)?,
                bytes: r.get::<_, u32>(1)? as usize,
                digest: r.get(2)?,
            })
        },
    )
    .optional()?
    .ok_or(Error::Missing)
}

impl Home {
    /// The current slice bounds each document at 1 MiB. Verify the whole immutable copy
    /// on every call, including after the client resumes at a nonzero offset.
    pub fn chunk(
        &self,
        actor: &Credential,
        target: &crate::Target,
        wanted: &Version,
        offset: usize,
    ) -> Result<Vec<u8>> {
        let state = self.state()?;
        Grant::owner(&state.db, actor)?;
        self.check_target(&state.db, target)?;
        let stored = version(&state.db, wanted.run, &target.assistant)?;
        if &stored != wanted {
            return Err(Error::Stale);
        }
        if offset >= stored.bytes {
            return Err(Error::Invalid);
        }
        let data = sealed(&self.root, &stored)?;
        Ok(data[offset..stored.bytes.min(offset + CHUNK_BYTES)].to_vec())
    }
}
