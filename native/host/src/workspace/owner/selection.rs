use super::Selection;
use crate::workspace::{Snapshot, Workspace, names, outside_private, platform, same};
use dalapp_kernel::{Error, Result};
use std::{env, ffi::OsStr, fs::File, os::unix::fs::MetadataExt, path::Path, sync::Arc};

fn visible(relative: &str) -> Result<Vec<&str>> {
    let parts = names(relative).map_err(|_| Error::Invalid)?;
    if parts.iter().any(|part| part.starts_with('.')) {
        return Err(Error::Denied);
    }
    Ok(parts)
}

fn owned(file: &File) -> Result<()> {
    let info = file.metadata()?;
    // SAFETY: geteuid has no arguments or failure mode.
    if info.uid() != unsafe { libc::geteuid() }
        || info.mode() & 0o022 != 0
        || (info.is_file() && info.mode() & 0o111 != 0)
    {
        return Err(Error::Denied);
    }
    Ok(())
}

impl Selection {
    /// Only an explicit, visible project *below* this user's home. This also
    /// excludes private configuration, login keys, service units and the
    /// installed application tree without guessing individual secret names.
    pub(super) fn workspace(&self, root: &Path) -> Result<Workspace> {
        let account = env::home_dir().ok_or(Error::Denied)?.canonicalize()?;
        let below = self
            .directory
            .strip_prefix(&account)
            .map_err(|_| Error::Denied)?;
        if below.as_os_str().is_empty() {
            return Err(Error::Denied);
        }
        let parts = visible(below.to_str().ok_or(Error::Invalid)?)?;
        outside_private(&self.directory, Some(root))?;
        let mut chain = platform::root(&account)?;
        owned(chain.last().ok_or(Error::Denied)?)?;
        for part in parts {
            let parent = chain.last().ok_or(Error::Denied)?;
            let child = platform::child(parent, OsStr::new(part), true, true)?;
            owned(&child)?;
            chain.push(child);
        }
        Ok(Workspace {
            root: self.directory.clone(),
            identity: Arc::new(chain),
        })
    }

    pub(super) fn preview(&self, workspace: &Workspace) -> Result<(Snapshot, Vec<u8>)> {
        visible(&self.relative)?;
        let chain = workspace.walk(&self.relative)?;
        for entry in &chain {
            owned(entry)?;
        }
        Ok(workspace.snapshot(&self.relative, chain)?)
    }

    pub(super) fn recheck(&self, root: &Path, snapshot: &Snapshot) -> Result<()> {
        let checked = self.workspace(root)?;
        same(&checked.identity, &snapshot.owner)?;
        let chain = checked.walk(&self.relative)?;
        same(&chain, &snapshot.chain)?;
        for entry in &chain {
            owned(entry)?;
        }
        Ok(())
    }
}
