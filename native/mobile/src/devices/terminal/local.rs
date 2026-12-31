//! A checkout exists only while the owner's terminal has unsaved edits.
//! No shell input, output, PID or startup commands are persisted.
use super::super::local as owner;
use super::pty::Pty;
use dalapp_kernel::{
    Error, Result, Target,
    resources::{MAX_INPUT_BYTES, TerminalBase},
};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
};

pub(super) struct Session {
    handle: i64,
    root: PathBuf,
    base: TerminalBase,
    pub pty: Pty,
}

fn directory(path: &Path) -> Result<()> {
    if !path.symlink_metadata()?.is_dir() || path.canonicalize()? != path {
        return Err(Error::Denied);
    }
    Ok(())
}

fn regular(path: &Path) -> Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    if !meta.is_file() || meta.nlink() != 1 || path.canonicalize()? != path {
        return Err(Error::Denied);
    }
    Ok(file)
}

fn read(path: &Path) -> Result<Vec<u8>> {
    let mut data = Vec::new();
    regular(path)?
        .take(MAX_INPUT_BYTES as u64 + 1)
        .read_to_end(&mut data)?;
    if data.len() > MAX_INPUT_BYTES {
        return Err(Error::Budget);
    }
    Ok(data)
}

struct Tree {
    folders: BTreeSet<String>,
    files: BTreeMap<String, String>,
}
impl Tree {
    fn scan(&mut self, root: &Path, folder: &Path) -> Result<()> {
        directory(folder)?;
        for entry in fs::read_dir(folder)? {
            let entry = entry?;
            let absolute = entry.path();
            let path = absolute
                .strip_prefix(root)
                .ok()
                .and_then(Path::to_str)
                .filter(|s| s.len() <= 512)
                .ok_or(Error::Invalid)?
                .to_owned();
            let kind = entry.file_type()?;
            if kind.is_dir() {
                self.folders.insert(path);
                self.scan(root, &absolute)?;
            } else if kind.is_file() {
                let hash = Sha256::digest(read(&absolute)?)
                    .iter()
                    .map(|b| format!("{b:02x}"))
                    .collect();
                self.files.insert(path, hash);
            } else {
                return Err(Error::Denied);
            }
        }
        Ok(())
    }
}

impl Session {
    pub fn open(handle: i64, target: Target) -> Result<(Self, bool)> {
        let home = &target.home;
        let parent = crate::slot()
            .map_err(|_| Error::Stale)?
            .directory
            .clone()
            .ok_or(Error::Stale)?
            .parent()
            .ok_or(Error::Stale)?
            .canonicalize()?;
        let key = crate::fingerprint(&format!("{}\0{}", home, target.assistant));
        let root = parent.join(format!("terminal-{key}"));
        let prepare = root.with_extension("opening");
        let finished = root.with_extension("saved");
        // These two names are private to this checkout. Neither can hold an
        // unpublished edit: only 'root' may be opened by a shell.
        for path in [&prepare, &finished] {
            if path.try_exists()? {
                directory(path)?;
                fs::remove_dir_all(path)?;
            }
        }
        let recovered = root.try_exists()?;
        let current = owner(handle, home, |r| r.terminal_workspace(&target))?;
        let base = if recovered {
            directory(&root)?;
            let original: TerminalBase = serde_json::from_reader(regular(&root.join("baseline"))?)
                .map_err(|_| Error::Storage)?;
            if !original.same_grant(&current) {
                return Err(Error::Stale);
            }
            original
        } else {
            fs::create_dir(&prepare)?;
            let folder = prepare.join("files");
            fs::create_dir(&folder)?;
            for path in current.folders.keys() {
                fs::create_dir(folder.join(path))?;
            }
            for (path, version) in &current.versions {
                let data = owner(handle, home, |r| r.file(&target, version))?;
                File::create_new(folder.join(path))?.write_all(&data)?;
            }
            let mut state = File::create_new(prepare.join("baseline"))?;
            serde_json::to_writer(&mut state, &current).map_err(|_| Error::Storage)?;
            state.sync_all()?;
            fs::rename(&prepare, &root)?;
            current
        };
        let work = root.join("files");
        directory(&work)?;
        let pty = Pty::start(&work)?;
        Ok((
            Self {
                handle,
                root,
                base,
                pty,
            },
            recovered,
        ))
    }

    pub fn close(&mut self) -> Result<Option<String>> {
        self.pty.stop()?;
        directory(&self.root)?;
        let work = self.root.join("files");
        let mut tree = Tree {
            folders: BTreeSet::new(),
            files: BTreeMap::new(),
        };
        tree.scan(&work, &work)?;
        let copy = owner(self.handle, &self.base.target.home, |r| {
            r.finish_terminal(&self.base, &tree.folders, &tree.files, |path| {
                read(&work.join(path))
            })
        })?;
        let published = self.root.with_extension("saved");
        fs::rename(&self.root, &published)?;
        fs::remove_dir_all(published)?;
        Ok(copy)
    }
}
