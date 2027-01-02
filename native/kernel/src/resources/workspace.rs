//! The owner's view and edits of the same managed projects the assistant uses.
//! The Android shell holds only the project and entry the owner actually saw.
mod documents;
mod terminal;
mod tree;
use super::{Kind, Resources, access, files};
use crate::{Error, Result, Target};
pub use documents::DocumentAction;
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
pub use terminal::TerminalBase;
pub use tree::{WorkspaceNamePreview, WorkspaceNaming};
pub(super) use tree::{check_file, ensure_parents, parent_id};
pub(crate) use tree::{install, validate_tree};

pub const PREVIEW_BYTES: usize = 160 * 1024;

/// A text file small enough to read on the phone.
#[derive(Serialize)]
pub struct FilePreview {
    pub text: String,
}

pub(crate) fn create(db: &Connection, assistant: &str) -> Result<()> {
    access::insert(db, Kind::Project, Some(assistant), "工作区", "")?;
    Ok(())
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Workspace {
    pub target: Target,
    pub project: String,
    pub revision: i64,
    pub epoch: i64,
}

/// A snapshot for selection only. Every operation rechecks the grant.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WorkspaceChoice {
    pub space: Workspace,
    pub name: String,
    pub writable: bool,
    pub shared: bool,
}

impl access::ProjectPermission {
    fn choice(self, target: &Target) -> WorkspaceChoice {
        WorkspaceChoice {
            space: Workspace {
                target: target.clone(),
                project: self.item.id,
                revision: self.item.revision,
                epoch: self.epoch,
            },
            name: self.item.name,
            writable: self.access == access::Access::Write,
            shared: self.item.owner.is_none(),
        }
    }
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct EntryKey {
    path: String,
    id: String,
}

/// A reference to the version seen in the file browser, never an OS path.
#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct WorkspaceFile {
    space: Workspace,
    entry: EntryKey,
}

fn permit(db: &Connection, space: &Workspace) -> Result<access::Permit> {
    let grant = access::project(db, &space.target, &space.project)?;
    if (grant.item.revision, grant.epoch) != (space.revision, space.epoch) {
        return Err(Error::Stale);
    }
    Ok(grant)
}

impl WorkspaceFile {
    pub(crate) fn snapshot(&self, db: &Connection, target: &Target) -> Result<files::File> {
        if &self.space.target != target {
            return Err(Error::Denied);
        }
        permit(db, &self.space)?;
        files::unlocked(db, &self.space.project, None)?;
        let current = tree::file(db, &self.space.project, &self.entry)?;
        files::load(db, &current.project, &current.id, None)
    }
}

#[derive(Deserialize)]
#[serde(tag = "source", rename_all = "snake_case", deny_unknown_fields)]
pub enum WorkspaceRead {
    Owner {
        space: Workspace,
        entry: EntryKey,
        text_only: bool,
    },
    System {
        id: String,
        offset: u64,
        size: usize,
    },
}

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum WorkspaceAction {
    List {
        path: String,
        query: String,
        offset: usize,
    },
    Quote {
        entry: EntryKey,
    },
    Preview {
        entry: EntryKey,
    },
    Export {
        entry: EntryKey,
        offset: usize,
    },
    New {
        directory: EntryKey,
        name: String,
        import: bool,
    },
    Edit {
        entry: EntryKey,
    },
    Folder {
        directory: EntryKey,
        name: String,
    },
    Relocate {
        entry: EntryKey,
        destination: String,
        rename: bool,
    },
    Remove {
        entry: EntryKey,
    },
}

impl Resources<'_> {
    pub fn workspace_choices(
        &self,
        target: &Target,
        destination: bool,
    ) -> Result<Vec<WorkspaceChoice>> {
        Ok(self
            .project_permissions(target)?
            .into_iter()
            .map(|p| p.choice(target))
            .filter(|choice| !destination || choice.writable)
            .collect())
    }

    fn workspace_permit(&self, db: &Connection, space: &Workspace) -> Result<access::Permit> {
        self.authorize(db, &space.target)?;
        permit(db, space)
    }

    fn workspace_grant(&self, db: &Connection, space: &Workspace) -> Result<access::Permit> {
        let grant = self.workspace_permit(db, space)?;
        files::unlocked(db, &space.project, None)?;
        Ok(grant)
    }

    pub fn workspace_document(&self, read: &WorkspaceRead) -> Result<Option<Vec<u8>>> {
        let (space, entry, text_only) = match read {
            WorkspaceRead::Owner {
                space,
                entry,
                text_only,
            } => (space, entry, *text_only),
            WorkspaceRead::System { id, offset, size } => {
                return self.document_chunk(id, *offset, *size).map(Some);
            }
        };
        let state = self.home.state()?;
        let db = &state.db;
        self.workspace_grant(db, space)?;
        let current = tree::file(db, &space.project, entry)?;
        let bytes = files::load(db, &current.project, &current.id, None)?.bytes;
        if text_only && (bytes.contains(&0) || std::str::from_utf8(&bytes).is_err()) {
            return Ok(None);
        }
        Ok(Some(bytes))
    }

    pub fn workspace(&self, space: &Workspace, op: WorkspaceAction) -> Result<Value> {
        use WorkspaceAction::*;
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let project = &space.project;
        let grant = self.workspace_grant(&tx, space)?;
        if !grant.write
            && !matches!(
                op,
                List { .. } | Quote { .. } | Preview { .. } | Export { .. }
            )
        {
            return Err(Error::Denied);
        }
        let prepare = |name: String, base: Option<String>| -> Result<Value> {
            if !access::unambiguous_project(&tx, &space.target, &grant.item.name)? {
                return Err(Error::Stale);
            }
            files::Destination {
                project: project.clone(),
                path: name.clone(),
                base: base.clone(),
            }
            .check(&tx)?;
            let directory = parent_id(&tx, project, &name)?.ok_or(Error::Missing)?;
            Ok(json!(files::ImportTarget {
                target: space.target.clone(),
                project: project.clone(),
                revision: space.revision,
                grant: space.epoch,
                name,
                base,
                directory: Some(directory)
            }))
        };
        let result = match op {
            Export { entry, offset } => {
                let current = tree::file(&tx, project, &entry)?;
                let file = files::load(&tx, project, &current.id, None)?;
                let data = file.bytes.get(offset..).ok_or(Error::Stale)?;
                json!({"file":file.version,"bytes":&data[..data.len().min(128*1024)]})
            }
            List {
                path,
                query,
                offset,
            } => json!(tree::list(&tx, project, path, &query, offset)?),
            Preview { entry } => {
                let current = tree::file(&tx, project, &entry)?;
                let file = files::load(&tx, project, &current.id, None)?;
                if file.bytes.len() > PREVIEW_BYTES {
                    return Err(Error::Budget);
                }
                let text = std::str::from_utf8(&file.bytes).map_err(|_| Error::Content)?;
                if text.contains('\0') {
                    return Err(Error::Content);
                }
                json!(FilePreview {
                    text: text.to_owned()
                })
            }
            Quote { entry } => {
                tree::file(&tx, project, &entry)?;
                json!(format!("请查看{}文件 `{}` ", grant.item.name, entry.path))
            }
            New {
                directory,
                name,
                import,
            } => {
                tree::verify_dir(&tx, project, &directory)?;
                let path = if import {
                    tree::import_name(&tx, project, &directory.path, &name)?
                } else {
                    tree::child(&directory.path, &name)?
                };
                prepare(path, None)?
            }
            Edit { entry } => prepare(entry.path, Some(entry.id))?,
            Folder { directory, name } => {
                tree::verify_dir(&tx, project, &directory)?;
                tree::mkdir(&tx, project, &tree::child(&directory.path, &name)?)?;
                Value::Null
            }
            Relocate {
                entry,
                destination,
                rename,
            } => {
                tree::relocate(&tx, project, &entry, &destination, rename)?;
                Value::Null
            }
            Remove { entry } => {
                tree::remove(&tx, project, &entry)?;
                Value::Null
            }
        };
        tx.commit()?;
        Ok(result)
    }
}
