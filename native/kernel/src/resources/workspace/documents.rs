//! Android's read-only document tree. No path supplied by another app is
//! opened: ids name one grant and one managed folder or immutable file.
use super::{Resources, Workspace, access, files};
use crate::{Error, Result, Target, unique};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use unicode_properties::{GeneralCategory, UnicodeGeneralCategory};

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum DocumentAction {
    Choices,
    Current,
    Grant { space: Workspace },
    Revoke { token: String },
    Stat { id: String },
    Children { id: String },
    Child { parent: String, id: String },
}

/// A folder or file another app may open through the system picker.
#[derive(Serialize)]
pub struct SharedDocument {
    pub id: String,
    pub name: String,
    pub directory: bool,
    pub size: u32,
}

#[derive(Serialize)]
pub struct SharedChildren {
    pub entries: Vec<SharedDocument>,
    pub truncated: bool,
}

/// An assistant's own workspace the owner may expose to other apps.
#[derive(Serialize)]
pub struct DocumentChoice {
    pub space: Workspace,
    pub friend: String,
    pub name: String,
}

/// The one workspace currently exposed. `token` names this exposure only.
#[derive(Serialize)]
pub struct DocumentShare {
    pub space: Workspace,
    pub token: String,
    pub friend: String,
    pub name: String,
    pub root: SharedDocument,
}

struct Tree {
    token: String,
    space: Workspace,
    name: String,
}

impl Resources<'_> {
    fn personal_tree(&self, db: &Connection, token: String, space: Workspace) -> Result<Tree> {
        let item = self.workspace_permit(db, &space)?.item;
        if item.owner.as_deref() != Some(space.target.assistant.as_str()) {
            return Err(Error::Denied);
        }
        Ok(Tree {
            token,
            space,
            name: item.name,
        })
    }

    fn current_tree(&self, db: &Connection, device: &Connection) -> Result<Option<Tree>> {
        let row = device.query_row(
            "SELECT token,home,address,project,revision,epoch FROM document_access WHERE singleton=1",
            [],
            |r| Ok((r.get(0)?, Workspace {
                target: Target { home: r.get(1)?, assistant: r.get(2)? },
                project: r.get(3)?, revision: r.get(4)?, epoch: r.get(5)?
            }))
        ).optional()?;
        let Some((token, space)) = row else {
            return Ok(None);
        };
        match self.personal_tree(db, token, space) {
            Ok(tree) => Ok(Some(tree)),
            Err(Error::Denied | Error::Stale | Error::Missing) => {
                device.execute("DELETE FROM document_access WHERE singleton=1", [])?;
                Ok(None)
            }
            Err(e) => Err(e),
        }
    }

    fn document_choices(&self, db: &Connection) -> Result<Vec<DocumentChoice>> {
        let mut stmt = db.prepare("SELECT id,name FROM active_contacts ORDER BY name,id")?;
        let mut choices = Vec::new();
        for row in stmt.query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))? {
            let (assistant, friend) = row?;
            let target = Target {
                home: self.home.id.clone(),
                assistant,
            };
            for p in access::projects(db, &target)? {
                if p.item.owner.as_deref() == Some(target.assistant.as_str()) {
                    let choice = p.choice(&target);
                    choices.push(DocumentChoice {
                        space: choice.space,
                        friend: friend.clone(),
                        name: choice.name,
                    });
                }
            }
        }
        Ok(choices)
    }

    fn document_state(&self) -> Result<std::sync::MutexGuard<'_, crate::home::Inner>> {
        let mut state = self.home.state()?;
        crate::Grant::owner(&state.db, self.owner)?;
        state.device(self.home)?;
        Ok(state)
    }

    fn readable_tree(&self, db: &Connection, device: &Connection) -> Result<Tree> {
        let tree = self.current_tree(db, device)?.ok_or(Error::Denied)?;
        files::unlocked(db, &tree.space.project, None)?;
        Ok(tree)
    }

    pub(super) fn document_chunk(&self, id: &str, offset: u64, size: usize) -> Result<Vec<u8>> {
        let state = self.document_state()?;
        let tree = self.readable_tree(&state.db, state.device.as_ref().ok_or(Error::Storage)?)?;
        tree.read(&state.db, id, offset, size)
    }

    pub fn system_documents(&self, op: DocumentAction) -> Result<Value> {
        use DocumentAction::*;
        let state = self.document_state()?;
        let db = &state.db;
        let device = state.device.as_ref().ok_or(Error::Storage)?;
        match op {
            Stat { id } => {
                let tree = self.readable_tree(db, device)?;
                Ok(json!(tree.resolve(db, &id)?.describe(&tree)))
            }
            Children { id } => {
                let tree = self.readable_tree(db, device)?;
                Ok(json!(tree.children(db, &tree.resolve(db, &id)?)?))
            }
            Child { parent, id } => {
                let tree = self.readable_tree(db, device)?;
                let parent = tree.resolve(db, &parent)?;
                let entry = tree.resolve(db, &id)?;
                Ok(json!(
                    parent.directory
                        && !entry.path.is_empty()
                        && (parent.path.is_empty()
                            || entry
                                .path
                                .strip_prefix(parent.path.as_str())
                                .is_some_and(|suffix| suffix.starts_with('/')))
                ))
            }
            Choices => Ok(json!(self.document_choices(db)?)),
            Current => self
                .current_tree(db, device)?
                .map(|tree| tree.describe(db))
                .transpose()
                .map(|share| json!(share)),
            Grant { space } => {
                if self.current_tree(db, device)?.is_some() {
                    return Err(Error::Conflict);
                }
                let tree = self.personal_tree(db, unique()?, space)?;
                let description = tree.describe(db)?;
                let space = &tree.space;
                device.execute("INSERT INTO document_access(singleton,token,home,address,project,revision,epoch)
                    VALUES(1,?,?,?,?,?,?)",params![tree.token,space.target.home,space.target.assistant,
                        space.project,space.revision,space.epoch])?;
                Ok(json!(description))
            }
            Revoke { token } => {
                if device.execute("DELETE FROM document_access WHERE token=?", [token])? == 0 {
                    return Err(Error::Stale);
                }
                Ok(Value::Null)
            }
        }
    }
}

fn visible(path: &str) -> bool {
    files::path_ok(path)
        && path.split('/').enumerate().all(|(depth, part)| {
            let name = part.to_lowercase();
            let (stem, ext) = name.rsplit_once('.').unwrap_or((&name, ""));
            depth < 24
                && !part.starts_with('.')
                && !part
                    .chars()
                    .any(|ch| ch.general_category() == GeneralCategory::Format)
                && !matches!(
                    stem,
                    "credentials"
                        | "secrets"
                        | "passwords"
                        | "id_rsa"
                        | "id_dsa"
                        | "id_ecdsa"
                        | "id_ed25519"
                )
                && !matches!(
                    ext,
                    "pem" | "key" | "jks" | "keystore" | "p12" | "pfx" | "kdbx"
                )
        })
}

struct Entry {
    path: String,
    key: String,
    directory: bool,
    size: u32,
}

impl Entry {
    fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Self> {
        Ok(Self {
            path: r.get(0)?,
            key: r.get(1)?,
            directory: r.get(2)?,
            size: r.get(3)?,
        })
    }

    fn describe(&self, tree: &Tree) -> SharedDocument {
        let (id, name) = if self.path.is_empty() {
            (format!("{}:root", tree.token), tree.name.as_str())
        } else {
            let kind = if self.directory { "d" } else { "f" };
            (
                format!("{}:{kind}:{}", tree.token, self.key),
                self.path.rsplit('/').next().unwrap_or_default(),
            )
        };
        SharedDocument {
            id,
            name: name.to_owned(),
            directory: self.directory,
            size: self.size,
        }
    }
}

impl Tree {
    fn root(&self) -> Entry {
        Entry {
            path: String::new(),
            key: String::new(),
            directory: true,
            size: 0,
        }
    }

    fn describe(&self, db: &Connection) -> Result<DocumentShare> {
        let friend: String = db.query_row(
            "SELECT name FROM active_contacts WHERE id=?",
            [&self.space.target.assistant],
            |r| r.get(0),
        )?;
        Ok(DocumentShare {
            space: self.space.clone(),
            token: self.token.clone(),
            friend,
            name: self.name.clone(),
            root: self.root().describe(self),
        })
    }

    fn resolve(&self, db: &Connection, id: &str) -> Result<Entry> {
        let (token, key) = id.split_once(':').ok_or(Error::Missing)?;
        if token != self.token {
            return Err(Error::Denied);
        }
        if key == "root" {
            return Ok(self.root());
        }
        let (kind, key) = key.split_once(':').ok_or(Error::Missing)?;
        let sql = match kind {
            "d" => "SELECT path,id,1,0 FROM res_folders WHERE project=?1 AND id=?2".to_owned(),
            "f" => format!(
                "SELECT f.path,f.id,0,length(f.bytes) {} AND f.id=?2",
                files::CURRENT
            ),
            _ => return Err(Error::Missing),
        };
        db.prepare_cached(&sql)?
            .query_row(params![self.space.project, key], Entry::row)
            .optional()?
            .filter(|entry| visible(&entry.path))
            .ok_or(Error::Missing)
    }

    fn children(&self, db: &Connection, parent: &Entry) -> Result<SharedChildren> {
        if !parent.directory {
            return Err(Error::Missing);
        }
        const SCAN: usize = 4096;
        const PAGE: usize = 512;
        let mut stmt = db.prepare_cached(&format!(
            "SELECT path,id,1,0 FROM res_folders WHERE project=?1 AND workspace_parent(path)=?2
            UNION ALL SELECT f.path,f.id,0,length(f.bytes) {} AND workspace_parent(f.path)=?2
            ORDER BY 3 DESC,1 LIMIT ?3",
            files::CURRENT
        ))?;
        let mut entries = Vec::new();
        let mut truncated = false;
        let rows = stmt.query_map(
            params![self.space.project, parent.path, (SCAN + 1) as i64],
            Entry::row,
        )?;
        for (n, row) in rows.enumerate() {
            let entry = row?;
            if n == SCAN || entries.len() == PAGE {
                truncated = true;
                break;
            }
            if visible(&entry.path) {
                entries.push(entry.describe(self));
            }
        }
        Ok(SharedChildren { entries, truncated })
    }

    fn read(&self, db: &Connection, id: &str, offset: u64, size: usize) -> Result<Vec<u8>> {
        let entry = self.resolve(db, id)?;
        if entry.directory {
            return Err(Error::Missing);
        }
        if offset >= u64::from(entry.size) || size == 0 {
            return Ok(vec![]);
        }
        let bytes: Vec<u8> = db.query_row(
            "SELECT substr(bytes,?3,?4) FROM res_files WHERE project=?1 AND id=?2",
            params![
                self.space.project,
                entry.key,
                (offset + 1) as i64,
                size.min(crate::CHUNK_BYTES) as i64
            ],
            |r| r.get(0),
        )?;
        Ok(bytes)
    }
}
