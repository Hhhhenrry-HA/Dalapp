//! A private, local rehearsal format, NOT an encrypted backup or a handover.
//! The separate receipt pins the exact manifest bytes; names in records are
//! never resolved as paths. Only a complete, sealed directory can be read.
use super::{Files, Seal, database, validate};
use crate::{Error, Result, archive, digest, home};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::{Read, Write},
    path::{Component, Path, PathBuf},
    time::{SystemTime, UNIX_EPOCH},
};

const MANIFEST: &str = "manifest.json";
const FORMAT: u32 = 1;
// This isolated probe rebuilds in memory. Oversized snapshots fail explicitly,
// rather than truncating history, attachments or the set of tables.
const MANIFEST_LIMIT: usize = 32 * 1024 * 1024;
pub(super) const FILES_LIMIT: usize = 128 * 1024 * 1024;

#[derive(Serialize, Deserialize, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub(super) enum Kind {
    Readable,
    RecoverySample,
    ReadOnly,
}

#[derive(Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub(super) struct Stamp {
    bytes: usize,
    sha256: String,
}
impl Stamp {
    fn new(data: &[u8]) -> Self {
        Self {
            bytes: data.len(),
            sha256: digest(data),
        }
    }
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Manifest {
    pub kind: Kind,
    format_version: u32,
    storage_version: i64,
    pub schema_sha256: String,
    pub source_home: String,
    pub read_only_identity: Option<String>,
    captured_unix_seconds: u64,
    encrypted: bool,
    missing: Vec<String>,
    pub files: BTreeMap<String, Stamp>,
    pub records: database::Records,
}

impl Manifest {
    pub fn new(
        source: &str,
        kind: Kind,
        schema: String,
        records: database::Records,
    ) -> Result<Self> {
        Ok(Self {
            kind,
            format_version: FORMAT,
            storage_version: home::SCHEMA,
            schema_sha256: schema,
            source_home: source.to_owned(),
            read_only_identity: None,
            captured_unix_seconds: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map_err(|_| Error::Storage)?
                .as_secs(),
            encrypted: false,
            missing: Vec::new(),
            files: BTreeMap::new(),
            records,
        })
    }

    fn encode(&self) -> Result<Vec<u8>> {
        let bytes = serde_json::to_vec_pretty(self).map_err(|_| Error::Storage)?;
        if bytes.len() > MANIFEST_LIMIT {
            return Err(Error::Budget);
        }
        Ok(bytes)
    }

    pub fn rebuild(&self, files: &Files) -> Result<Connection> {
        let id = self.read_only_identity.as_deref().ok_or(Error::Storage)?;
        if !validate::hex(id, 32) || id == self.source_home {
            return Err(Error::Storage);
        }
        let db = database::rebuild(id, &self.schema_sha256, &self.records, files)?;
        // Require a fixed point. Do not silently repair a snapshot containing
        // an active grant, a fresh task, a changed type or an extra file.
        let mut expected = Files::new();
        if database::collect(&db, &mut expected)? != self.records {
            return Err(Error::Storage);
        }
        validate::documents(&db, &mut expected, |name, _, _| {
            files.get(name).cloned().ok_or(Error::Content)
        })?;
        if &expected != files {
            return Err(Error::Content);
        }
        Ok(db)
    }
}

fn budget(stamps: &BTreeMap<String, Stamp>) -> Result<()> {
    let mut left = FILES_LIMIT;
    for stamp in stamps.values() {
        left = left.checked_sub(stamp.bytes).ok_or(Error::Budget)?;
    }
    Ok(())
}

// The host supplies a private parent as for Home::create. Reject traversal,
// shared/reparse aliases and all nesting inside an existing home or package.
fn directory(path: &Path) -> Result<PathBuf> {
    if path.components().any(|p| p == Component::ParentDir) {
        return Err(Error::Invalid);
    }
    #[cfg(windows)]
    if let Some(Component::Prefix(prefix)) = path.components().next() {
        use std::path::Prefix;
        if !matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)) || !path.has_root() {
            return Err(Error::Invalid);
        }
    }
    let path = std::path::absolute(path)?;
    for ancestor in path.ancestors() {
        archive::require(ancestor, true)?;
    }
    Ok(path.canonicalize()?)
}

fn fresh(path: &Path) -> Result<PathBuf> {
    let leaf = path
        .file_name()
        .and_then(|n| n.to_str())
        .ok_or(Error::Invalid)?;
    if leaf.contains([':', '\\']) || leaf.ends_with([' ', '.']) {
        return Err(Error::Invalid);
    }
    let parent = directory(path.parent().ok_or(Error::Invalid)?)?;
    for ancestor in parent.ancestors() {
        if ancestor.join(home::DB).try_exists()? || ancestor.join(MANIFEST).try_exists()? {
            return Err(Error::Denied);
        }
    }
    let root = parent.join(leaf);
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        fs::DirBuilder::new().mode(0o700).create(&root)?;
    }
    #[cfg(not(unix))]
    fs::create_dir(&root)?;
    Ok(root)
}

fn write_new(root: &Path, name: &str, data: &[u8]) -> Result<()> {
    let mut f = File::create_new(root.join(name))?;
    f.write_all(data)?;
    f.sync_all()?;
    Ok(())
}

fn asset_name(name: &str) -> bool {
    let Some((prefix, rest)) = name.split_once('-') else {
        return false;
    };
    match prefix {
        "source" | "delivery" => rest
            .strip_suffix(".txt")
            .is_some_and(|id| validate::hex(id, 32)),
        "resource" => rest
            .strip_suffix(".bin")
            .is_some_and(|id| validate::hex(id, 64)),
        _ => false,
    }
}

pub(super) fn save(path: &Path, manifest: &mut Manifest, files: &Files) -> Result<(PathBuf, Seal)> {
    manifest.files = files
        .iter()
        .map(|(name, data)| (name.clone(), Stamp::new(data)))
        .collect();
    budget(&manifest.files)?;
    let bytes = manifest.encode()?;
    let seal = Seal {
        source_home: manifest.source_home.clone(),
        manifest_sha256: digest(&bytes),
    };
    let root = fresh(path)?;
    // No rename-over-existing race: exclusive directory and file creation,
    // content first, completion record last. A crash never leaves a writable home.
    let publish = || -> Result<()> {
        for (name, data) in files {
            let readable = manifest.kind == Kind::Readable
                && matches!(name.as_str(), "history.txt" | "FORMAT.txt");
            if !readable && !asset_name(name) {
                return Err(Error::Storage);
            }
            write_new(&root, name, data)?;
        }
        write_new(&root, MANIFEST, &bytes)?;
        #[cfg(unix)]
        {
            File::open(&root)?.sync_all()?;
            File::open(root.parent().ok_or(Error::Storage)?)?.sync_all()?;
        }
        Ok(())
    };
    if let Err(error) = publish() {
        if directory(&root)? != root {
            return Err(Error::Storage);
        }
        fs::remove_dir_all(&root)?;
        return Err(error);
    }
    Ok((root, seal))
}

fn read(root: &Path, name: &str, limit: usize) -> Result<Vec<u8>> {
    let path = root.join(name);
    archive::require(&path, false).map_err(|_| Error::Content)?;
    let f = File::open(&path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if f.metadata()?.nlink() != 1 {
            return Err(Error::Storage);
        }
    }
    let mut data = Vec::new();
    f.take((limit + 1) as u64).read_to_end(&mut data)?;
    if data.len() > limit {
        return Err(Error::Content);
    }
    Ok(data)
}

pub(super) fn asset(root: &Path, name: &str, stamp: &Stamp) -> Result<Vec<u8>> {
    if !asset_name(name) {
        return Err(Error::Storage);
    }
    archive::require(root, true)?;
    let bytes = read(root, name, stamp.bytes)?;
    if Stamp::new(&bytes) != *stamp {
        return Err(Error::Content);
    }
    Ok(bytes)
}

pub(super) fn load(path: &Path, seal: &Seal, kind: Kind) -> Result<(PathBuf, Manifest, Files)> {
    let root = directory(path)?;
    let bytes = read(&root, MANIFEST, MANIFEST_LIMIT)?;
    if digest(&bytes) != seal.manifest_sha256 {
        return Err(Error::Content);
    }
    let manifest: Manifest = serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
    if manifest.source_home != seal.source_home {
        return Err(Error::Denied);
    }
    if manifest.kind != kind
        || manifest.format_version != FORMAT
        || manifest.storage_version != home::SCHEMA
        || manifest.encrypted
        || !manifest.missing.is_empty()
        || !validate::hex(&manifest.source_home, 32)
        || manifest.read_only_identity.is_some() != (kind == Kind::ReadOnly)
        || manifest.encode()? != bytes
    {
        return Err(Error::Storage);
    }
    budget(&manifest.files)?;
    for entry in fs::read_dir(&root)? {
        let name = entry?
            .file_name()
            .into_string()
            .map_err(|_| Error::Storage)?;
        if name != MANIFEST && !manifest.files.contains_key(&name) {
            return Err(Error::Storage);
        }
    }
    let mut files = Files::new();
    for (name, stamp) in &manifest.files {
        files.insert(name.clone(), asset(&root, name, stamp)?);
    }
    Ok((root, manifest, files))
}
