//! An owner's manual terminal borrows just the assistant's personal project.
//! External changes are never overwritten by an older terminal checkout.
use super::super::{Access, access};
use super::{EntryKey, Error, Resources, Result, Target, files, tree};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Serialize, Deserialize, PartialEq, Eq)]
pub struct TerminalBase {
    pub target: Target,
    project: String,
    revision: i64,
    grant: i64,
    pub folders: BTreeMap<String, String>,
    pub versions: BTreeMap<String, files::FileVersion>,
}

impl TerminalBase {
    pub fn same_grant(&self, other: &Self) -> bool {
        self.target == other.target
            && self.project == other.project
            && self.grant == other.grant
            && self.revision == other.revision
    }
}

impl Resources<'_> {
    fn terminal_base(&self, db: &Connection, target: &Target) -> Result<TerminalBase> {
        self.authorize(db, target)?;
        let mut own = access::projects(db, target)?
            .into_iter()
            .filter(|p| p.item.owner.as_deref() == Some(target.assistant.as_str()));
        let grant = own.next().ok_or(Error::Missing)?;
        if own.next().is_some() || grant.access != Access::Write {
            return Err(Error::Denied);
        }
        let project = grant.item.id;
        files::unlocked(db, &project, None)?;
        let folders = db
            .prepare("SELECT path,id FROM res_folders WHERE project=?")?
            .query_map([&project], |row| Ok((row.get(0)?, row.get(1)?)))?
            .collect::<rusqlite::Result<_>>()?;
        let mut versions = BTreeMap::new();
        loop {
            let (page, total) = files::page(db, &project, "", versions.len(), files::PAGE_MAX)?;
            for version in page {
                versions.insert(version.path.clone(), version);
            }
            if versions.len() >= total {
                break;
            }
        }
        Ok(TerminalBase {
            target: target.clone(),
            project,
            revision: grant.item.revision,
            grant: grant.epoch,
            folders,
            versions,
        })
    }

    pub fn terminal_workspace(&self, target: &Target) -> Result<TerminalBase> {
        let state = self.home.state()?;
        self.terminal_base(&state.db, target)
    }

    /// All edits including removals are committed together. On an intervening
    /// change, add the changed files under a separate folder instead; never
    /// apply deletes from an obsolete checkout.
    pub fn finish_terminal(
        &self,
        base: &TerminalBase,
        folders: &BTreeSet<String>,
        contents: &BTreeMap<String, String>,
        mut load: impl FnMut(&str) -> Result<Vec<u8>>,
    ) -> Result<Option<String>> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let now = self.terminal_base(&tx, &base.target)?;
        if !base.same_grant(&now) {
            return Err(Error::Stale);
        }
        if folders
            .iter()
            .chain(contents.keys())
            .any(|p| !files::path_ok(p))
        {
            return Err(Error::Invalid);
        }
        let project = &now.project;
        let removed = base
            .versions
            .keys()
            .filter(|path| !contents.contains_key(*path))
            .collect::<Vec<_>>();
        let erased = base
            .folders
            .keys()
            .rev()
            .filter(|path| !folders.contains(*path))
            .collect::<Vec<_>>();
        let new_dirs = folders
            .iter()
            .filter(|path| !base.folders.contains_key(*path))
            .collect::<Vec<_>>();
        let writes = contents
            .iter()
            .filter(|(path, hash)| {
                base.versions.get(*path).is_none_or(|v| &v.digest != *hash)
                    && now.versions.get(*path).is_none_or(|v| &v.digest != *hash)
            })
            .collect::<Vec<_>>();
        if writes.is_empty() && removed.is_empty() && erased.is_empty() && new_dirs.is_empty() {
            return Ok(None);
        }
        let conflict = &now != base;
        let copy = if conflict {
            let name = format!("终端副本-{}", &crate::unique()?[..8]);
            tree::mkdir(&tx, project, &name)?;
            Some(name)
        } else {
            for path in removed {
                files::Destination {
                    project: project.clone(),
                    path: path.clone(),
                    base: Some(base.versions[path].id.clone()),
                }
                .erase(&tx, None)?;
            }
            for path in erased {
                tree::remove(
                    &tx,
                    project,
                    &EntryKey {
                        path: path.clone(),
                        id: base.folders[path].clone(),
                    },
                )?;
            }
            None
        };
        let destination = |path: &str| {
            copy.as_ref()
                .map_or_else(|| path.to_owned(), |dir| format!("{dir}/{path}"))
        };
        for folder in new_dirs {
            let path = destination(folder);
            if !files::path_ok(&path) {
                return Err(Error::Invalid);
            }
            tree::ensure_parents(&tx, project, &path)?;
            tree::mkdir(&tx, project, &path)?;
        }
        for (path, hash) in writes {
            let bytes = load(path)?;
            if crate::digest(&bytes) != *hash {
                return Err(Error::Stale);
            }
            let original = base
                .versions
                .get(path)
                .filter(|_| !conflict)
                .map(|v| v.id.clone());
            files::Destination {
                project: project.clone(),
                path: destination(path),
                base: original.clone(),
            }
            .save(&tx, "input", &bytes, original.as_deref(), None, false)?;
        }
        tx.commit()?;
        Ok(copy)
    }
}

#[cfg(test)]
#[test]
fn terminal_changes_are_atomic_and_do_not_erase_a_concurrent_edit() -> Result<()> {
    // 工作区在终端打开后又被改过时，必须保留原件和终端修改，不能丢文件或串到同名助手。
    use crate::{Credential, Home, resources::ResourceHost};
    struct Offline;
    impl ResourceHost for Offline {}
    let root = std::env::temp_dir().join(format!("dalapp-terminal-{}", crate::unique()?));
    let owner = Credential::issue()?;
    let (target, other, copy) = {
        let home = Home::create(&root, &owner)?;
        let target = home.create_assistant(&owner, "同名")?;
        let other = home.create_assistant(&owner, "同名")?;
        let r = Resources::new(&home, &owner, &Offline);
        let initial = r.terminal_workspace(&target)?;
        let dirs = BTreeSet::from(["dir".into()]);
        let files = BTreeMap::from([("dir/file".into(), crate::digest(b"first"))]);
        assert!(
            r.finish_terminal(&initial, &dirs, &files, |_| Ok(b"mismatch".to_vec()))
                .is_err()
        );
        assert!(r.terminal_workspace(&target)?.folders.is_empty());
        assert!(
            r.finish_terminal(&initial, &dirs, &files, |_| Ok(b"first".to_vec()))?
                .is_none()
        );
        let original = r.terminal_workspace(&target)?;
        r.upload(
            &original.project,
            "dir/file",
            Some(&original.versions["dir/file"].id),
            b"assistant",
        )?;
        let next = BTreeMap::from([("dir/file".into(), crate::digest(b"terminal"))]);
        let copy = r
            .finish_terminal(&original, &dirs, &next, |_| Ok(b"terminal".to_vec()))?
            .ok_or(Error::Missing)?;
        (target, other, copy)
    };
    {
        let home = Home::open(&root, &owner)?;
        let r = Resources::new(&home, &owner, &Offline);
        let entries = r.terminal_workspace(&target)?.versions;
        assert_eq!(r.file(&target, &entries["dir/file"])?, b"assistant");
        assert_eq!(
            r.file(&target, &entries[&format!("{copy}/dir/file")])?,
            b"terminal"
        );
        assert!(r.terminal_workspace(&other)?.versions.is_empty());
    }
    std::fs::remove_dir_all(root)?;
    Ok(())
}
