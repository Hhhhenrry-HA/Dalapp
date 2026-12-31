//! Offline, private copies. Never open a Room database in place: even a read-only
//! WAL connection may build a shared-memory index. The old writer must be stopped.
use super::{Error, Result, Source};
use sha2::{Digest, Sha256};
use std::{
    collections::BTreeMap,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
};

type Index = BTreeMap<PathBuf, (u64, [u8; 32])>;

// A repaired source (e.g. a missing file returned by the owner) gets its
// own backup. A failed attempt must not pin a broken input forever.
pub(super) fn backup_name(index: &Index) -> String {
    let mut hash = Sha256::new();
    for (path, (size, bytes)) in index {
        let raw = path.as_os_str().as_encoded_bytes();
        hash.update((raw.len() as u64).to_be_bytes());
        hash.update(raw);
        hash.update(size.to_be_bytes());
        hash.update(bytes);
    }
    format!("backup-v37-{}", crate::hex_digest(&hash.finalize()))
}

fn check(path: &Path) -> Result<fs::Metadata> {
    let m = fs::symlink_metadata(path)?;
    if m.is_symlink() {
        return Err(Error::Denied);
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        if m.file_attributes() & 0x400 != 0 {
            return Err(Error::Denied);
        }
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if m.is_file() && m.nlink() != 1 {
            return Err(Error::Denied);
        }
    }
    Ok(m)
}

pub(super) fn present(path: &Path) -> Result<bool> {
    match check(path) {
        Ok(_) => Ok(true),
        Err(Error::Io(e)) if e.kind() == std::io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

pub(super) fn private_dir(path: &Path) -> Result<()> {
    let mut dir = fs::DirBuilder::new();
    #[cfg(unix)]
    {
        use std::os::unix::fs::DirBuilderExt;
        dir.mode(0o700);
    }
    dir.create(path)?;
    Ok(())
}

fn visit(source: &Path, relative: &Path, dest: Option<&Path>, index: &mut Index) -> Result<()> {
    let metadata = check(source)?;
    let out = dest.map(|d| d.join(relative));
    if metadata.is_dir() {
        if let Some(ref dir) = out {
            private_dir(dir)?;
        }
        if index.insert(relative.into(), (0, [0; 32])).is_some() {
            return Err(Error::Conflict);
        }
        for entry in fs::read_dir(source)? {
            let item = entry?;
            #[cfg(target_os = "linux")]
            {
                use std::os::unix::fs::FileTypeExt;
                // A stopped v37 host can leave its Unix listener behind.
                // Only the reserved socket is ephemeral, never a regular file.
                if relative == Path::new("server")
                    && item.file_name() == "api.sock"
                    && item.file_type()?.is_socket()
                {
                    continue;
                }
            }
            visit(&item.path(), &relative.join(item.file_name()), dest, index)?;
        }
        if let Some(ref dir) = out {
            sync_dir(dir)?;
        }
        return Ok(());
    }
    if !metadata.is_file() {
        return Err(Error::Denied);
    }
    let mut input = File::open(source)?;
    let mut writer = out
        .as_deref()
        .map(|p| OpenOptions::new().write(true).create_new(true).open(p))
        .transpose()?;
    let mut hash = Sha256::new();
    let mut block = vec![0u8; 65536];
    let mut size = 0u64;
    // Windows rejects even an EOF probe through a second handle to the
    // locked, empty server.lock. Preserve the empty file and its digest
    // without reading past the recorded length. Keep the writer lock held.
    while size < metadata.len() {
        let n = input.read(&mut block)?;
        if n == 0 {
            break;
        }
        hash.update(&block[..n]);
        size += n as u64;
        if let Some(file) = &mut writer {
            file.write_all(&block[..n])?
        }
    }
    if let Some(file) = writer {
        file.sync_all()?
    }
    if size != metadata.len()
        || input.metadata()?.len() != size
        || index
            .insert(relative.into(), (size, hash.finalize().into()))
            .is_some()
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn sync_dir(_dir: &Path) -> Result<()> {
    #[cfg(unix)]
    File::open(_dir)?.sync_all()?;
    Ok(())
}

impl Source<'_> {
    fn entries(&self) -> Result<Vec<(PathBuf, PathBuf)>> {
        let mut items = Vec::new();
        match self {
            Source::Host(root) => items.push((root.to_path_buf(), PathBuf::from("server"))),
            Source::Android {
                databases, files, ..
            } => {
                check(databases)?;
                for name in ["dalapp.db", "dalapp-services.db"] {
                    for suffix in ["", "-wal", "-journal"] {
                        let file = format!("{name}{suffix}");
                        let path = databases.join(&file);
                        if present(&path)? {
                            items.push((path, PathBuf::from(file)));
                        }
                    }
                }
                if present(files)? {
                    for name in ["assistants", "skills", "attachments"] {
                        let path = files.join(name);
                        if present(&path)? {
                            items.push((path, PathBuf::from(name)))
                        }
                    }
                }
            }
        }
        Ok(items)
    }
    pub(super) fn snapshot(&self, to: Option<&Path>) -> Result<Index> {
        let mut index = Index::new();
        for (path, relative) in self.entries()? {
            visit(&path, &relative, to, &mut index)?;
        }
        Ok(index)
    }
}
fn inventory(root: &Path) -> Result<Index> {
    check(root)?;
    let mut copy = Index::new();
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        visit(
            &entry.path(),
            Path::new(&entry.file_name()),
            None,
            &mut copy,
        )?;
    }
    Ok(copy)
}

// Kept outside the v37 index: deployed 38/39 backups are sealed under the
// original hash. Read Android's remaining private state once, without ever
// opening Room/DataStore or starting an old writer.
pub(super) fn phone_extras(parent: &Path, files: &Path, scratch: &Path) -> Result<PathBuf> {
    let private = parent.parent().ok_or(Error::Invalid)?;
    let mut backups = Vec::new();
    for entry in fs::read_dir(parent)? {
        let entry = entry?;
        if entry
            .file_name()
            .to_string_lossy()
            .starts_with("phone-backup-v37-")
        {
            backups.push(entry.path());
        }
    }
    let sealed = |index: &Index| parent.join(format!("phone-{}", backup_name(index)));
    let snapshot = |out: Option<&Path>| -> Result<Index> {
        let mut index = Index::new();
        let mut include = |file: PathBuf, name: &str| -> Result<()> {
            if present(&file)? {
                visit(&file, Path::new(name), out, &mut index)?;
            }
            Ok(())
        };
        let datastore = files.join("datastore");
        if present(&datastore)? {
            include(
                datastore.join("dalapp_preferences.preferences_pb"),
                "preferences.pb",
            )?;
        }
        for (file, name) in [
            ("speech-config-v1", "speech"),
            ("mcp-ssh-installations", "mcp-installations"),
        ] {
            let bak = private.join(format!("{file}.bak"));
            include(
                if present(&bak)? {
                    bak
                } else {
                    private.join(file)
                },
                name,
            )?;
        }
        for suffix in ["", "-wal", "-journal"] {
            let name = format!("chat-presentation.db{suffix}");
            include(private.join(&name), &name)?;
        }
        include(private.join("chat-avatars"), "chat-avatars")?;
        Ok(index)
    };
    let (backup, index) = if backups.is_empty() {
        let copy = scratch.join("phone-extras");
        private_dir(&copy)?;
        let index = snapshot(Some(&copy))?;
        if snapshot(None)? != index {
            return Err(Error::Stale);
        }
        verify(&copy, &index)?;
        sync_dir(&copy)?;
        let backup = sealed(&index);
        fs::rename(&copy, &backup)?;
        sync_dir(parent)?;
        (backup, index)
    } else if let [backup] = backups.as_slice() {
        let index = inventory(backup)?;
        if *backup != sealed(&index) {
            return Err(Error::Storage);
        }
        (backup.clone(), index)
    } else {
        return Err(Error::Conflict);
    };
    let mut copied = Index::new();
    for name in index
        .keys()
        .filter(|n| n.components().count() == 1 && !n.starts_with("chat-avatars"))
    {
        visit(&backup.join(name), name, Some(scratch), &mut copied)?;
        if copied.get(name) != index.get(name) {
            return Err(Error::Stale);
        }
    }
    Ok(backup)
}

pub(super) fn verify(root: &Path, index: &Index) -> Result<()> {
    if inventory(root)? != *index {
        return Err(Error::Storage);
    }
    Ok(())
}

// Read the sealed snapshot, never the active Room files. Copy journals
// alongside the two databases; no need to duplicate the entire workspace.
pub(super) fn copy_databases(root: &Path, scratch: &Path) -> Result<()> {
    let index = inventory(root)?;
    if root.file_name() != Some(std::ffi::OsStr::new(&backup_name(&index))) {
        return Err(Error::Storage);
    }
    let mut copied = Index::new();
    for path in index
        .keys()
        .filter(|path| path.components().count() == 1 && root.join(path).is_file())
    {
        visit(&root.join(path), path, Some(scratch), &mut copied)?;
        if copied.get(path) != index.get(path) {
            return Err(Error::Stale);
        }
    }
    Ok(())
}

// One random staging name per installation. A restart can reclaim only
// work it previously reserved under the same lock, never an arbitrary folder.
pub(super) fn reserve(parent: &Path) -> Result<(File, PathBuf)> {
    let record = parent.join("handover-v37.lock");
    let new = !present(&record)?;
    let mut opts = OpenOptions::new();
    opts.write(true).read(true).create_new(new);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut lock = opts.open(&record)?;
    lock.try_lock().map_err(|e| match e {
        fs::TryLockError::WouldBlock => Error::Locked,
        fs::TryLockError::Error(e) => Error::Io(e),
    })?;
    if lock.metadata()?.len() > 32 {
        return Err(Error::Content);
    }
    let mut name = String::new();
    lock.read_to_string(&mut name)?;
    if name.is_empty() {
        name = crate::unique()?;
        lock.write_all(name.as_bytes())?;
        lock.sync_all()?;
        sync_dir(parent)?;
    } else if name.len() != 32 || !name.bytes().all(|c| c.is_ascii_hexdigit()) {
        return Err(Error::Content);
    }
    Ok((lock, parent.join(format!("upgrade-v37-{name}.tmp"))))
}
