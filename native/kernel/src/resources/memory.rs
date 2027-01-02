//! The owner's view of the very same entries used by memory tools. A shared
//! entry with individual grants is not automatically a grant to future friends.
use super::{Item, Kind, Resources, access};
use crate::{Error, Grant, Result, Target};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};

pub(crate) mod organizer;

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum MemoryBook {
    Private { target: Target },
    Shared,
    Paired,
}

#[derive(Deserialize, Serialize, Clone, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct MemoryKey {
    pub id: String,
    pub revision: i64,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct MemoryEdit {
    pub key: Option<MemoryKey>,
    pub path: String,
    pub description: String,
    pub body: String,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MemoryDoc {
    pub key: MemoryKey,
    pub path: String,
    pub description: String,
    pub body: String,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MemoryPage {
    pub entries: Vec<MemoryRow>,
    #[serde(deserialize_with = "Deserialize::deserialize")]
    pub next: Option<MemoryCursor>,
    pub description_limit: usize,
}

#[derive(Clone, PartialEq, Eq, PartialOrd, Ord, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct MemoryCursor {
    path: String,
    id: String,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MemoryRow {
    pub key: MemoryKey,
    pub path: String,
    pub title: String,
    pub preview: String,
    pub individual: bool,
}

impl MemoryRow {
    pub fn cursor(&self) -> MemoryCursor {
        MemoryCursor {
            path: self.path.clone(),
            id: self.key.id.clone(),
        }
    }
}

const PREFIX: &str = "<!-- dalapp:description ";
const SUFFIX: &str = " -->";
const MAX_DESCRIPTION: usize = 160;
pub(super) const HEADER: usize = PREFIX.len() + MAX_DESCRIPTION + SUFFIX.len() + 2;
const PAGE: usize = 40;

fn valid(s: &str) -> bool {
    s.encode_utf16().count() <= MAX_DESCRIPTION
        && !s.contains("-->")
        && !s.chars().any(char::is_control)
}

/// A Markdown heading or ordinary first line must never enter a model directory.
pub(super) fn split(text: &str) -> (&str, &str) {
    if text.starts_with(PREFIX) {
        let (line, body) = text.split_once('\n').unwrap_or((text, ""));
        if let Some(desc) = line
            .strip_suffix('\r')
            .unwrap_or(line)
            .strip_prefix(PREFIX)
            .and_then(|s| s.strip_suffix(SUFFIX))
            && valid(desc)
            && !desc.trim().is_empty()
        {
            return (desc, body);
        }
    }
    ("", text)
}

fn compose(next: &MemoryEdit, original: &str) -> Result<String> {
    let desc = next.description.as_str();
    if !valid(desc) {
        return Err(Error::Invalid);
    }
    let body = &next.body;
    if desc.trim().is_empty() {
        return Ok(body.clone());
    }
    if split(original).0 == desc {
        if let Some((header, _)) = original.split_once('\n') {
            return Ok(format!("{header}\n{body}"));
        }
        if body.is_empty() {
            return Ok(original.to_owned());
        }
    }
    Ok(format!("{PREFIX}{}{SUFFIX}\n{body}", desc.trim()))
}

fn new_path(path: &str) -> Result<String> {
    let path = path.trim();
    let name = path.strip_prefix(['/', '\\']).unwrap_or(path);
    if name.contains('\\')
        || name.split('/').any(|p| {
            p.trim().is_empty() || matches!(p, "." | "..") || p.starts_with(".dalapp-txn-")
        })
    {
        return Err(Error::Invalid);
    }
    Ok(if name.to_ascii_lowercase().ends_with(".md") {
        name.to_owned()
    } else {
        format!("{name}.md")
    })
}

impl From<Item> for MemoryDoc {
    fn from(item: Item) -> Self {
        let (description, body) = split(&item.body);
        Self {
            key: MemoryKey {
                id: item.id,
                revision: item.revision,
            },
            path: item.name,
            description: description.into(),
            body: body.into(),
        }
    }
}

fn checked(
    db: &Connection,
    owner: Option<&str>,
    key: &MemoryKey,
    book: &MemoryBook,
) -> Result<Item> {
    if matches!(book, MemoryBook::Paired)
        && !db
            .prepare("SELECT 1 FROM res_items WHERE id=? AND share_new=1")?
            .exists([&key.id])?
    {
        return Err(Error::Denied);
    }
    let item = access::by_id(db, &key.id)?;
    if item.kind != Kind::Memory || item.owner.as_deref() != owner {
        return Err(Error::Denied);
    }
    if item.revision != key.revision {
        return Err(Error::Stale);
    }
    Ok(item)
}

impl Resources<'_> {
    fn book<'a>(&self, db: &Connection, book: &'a MemoryBook) -> Result<Option<&'a str>> {
        Grant::owner(db, self.owner)?;
        match book {
            MemoryBook::Private { target } => {
                self.home.check_target(db, target)?;
                Ok(Some(&target.assistant))
            }
            MemoryBook::Shared | MemoryBook::Paired => Ok(None),
        }
    }

    pub fn memories(
        &self,
        book: &MemoryBook,
        query: &str,
        after: Option<MemoryCursor>,
    ) -> Result<MemoryPage> {
        let state = self.home.state()?;
        let db = &state.db;
        let owner = self.book(db, book)?;
        let mut stmt = db.prepare(
            "SELECT id,revision,name,body,owner IS NULL AND share_new=0 FROM res_items
             WHERE kind='memory' AND owner IS ?1 AND (name,id)>(?2,?3)
             AND (?4='' OR instr(lower(name),lower(?4))>0 OR instr(lower(body),lower(?4))>0)
             ORDER BY name,id LIMIT ?5",
        )?;
        let (path, id) = after.map(|c| (c.path, c.id)).unwrap_or_default();
        let mut rows = stmt.query(params![owner, path, id, query.trim(), PAGE as i64 + 1])?;
        let mut entries = Vec::new();
        let mut next = None;
        while let Some(row) = rows.next()? {
            if entries.len() == PAGE {
                next = entries.last().map(MemoryRow::cursor);
                break;
            }
            let path: String = row.get(2)?;
            let text: String = row.get(3)?;
            let (description, body) = split(&text);
            let title = body
                .lines()
                .map(str::trim)
                .find(|l| l.starts_with('#'))
                .map(|l| l.trim_start_matches('#').trim())
                .filter(|t| !t.is_empty())
                .unwrap_or_else(|| {
                    path.rsplit('/')
                        .next()
                        .unwrap_or(&path)
                        .trim_end_matches(".md")
                });
            let preview = if description.is_empty() {
                body.chars()
                    .take(120)
                    .collect::<String>()
                    .replace(['\r', '\n'], " ")
            } else {
                description.to_owned()
            };
            entries.push(MemoryRow {
                key: MemoryKey {
                    id: row.get(0)?,
                    revision: row.get(1)?,
                },
                title: title.chars().take(160).collect(),
                path,
                preview,
                individual: row.get(4)?,
            });
        }
        Ok(MemoryPage {
            entries,
            next,
            description_limit: MAX_DESCRIPTION,
        })
    }

    pub fn memory(&self, book: &MemoryBook, key: &MemoryKey) -> Result<MemoryDoc> {
        let state = self.home.state()?;
        let owner = self.book(&state.db, book)?;
        checked(&state.db, owner, key, book).map(Into::into)
    }

    pub fn save_memory(&self, book: &MemoryBook, edit: &MemoryEdit) -> Result<MemoryDoc> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let owner = self.book(&tx, book)?;
        let saved = if let Some(key) = &edit.key {
            let item = checked(&tx, owner, key, book)?;
            if item.name != edit.path {
                return Err(Error::Stale);
            }
            access::update(
                &tx,
                &item,
                key.revision,
                &item.name,
                &compose(edit, &item.body)?,
            )?
        } else {
            let name = new_path(&edit.path)?;
            if tx
                .prepare("SELECT 1 FROM res_items WHERE kind='memory' AND owner IS ? AND name=?")?
                .exists(params![owner, name])?
            {
                return Err(Error::Stale);
            }
            let item = access::insert(&tx, Kind::Memory, owner, &name, &compose(edit, "")?)?;
            if owner.is_none() {
                access::share_library(&tx, &item.id, true)?;
            }
            item
        };
        tx.commit()?;
        Ok(saved.into())
    }

    pub fn delete_memory(&self, book: &MemoryBook, key: &MemoryKey) -> Result<()> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let owner = self.book(&tx, book)?;
        checked(&tx, owner, key, book)?;
        access::remove(&tx, &key.id, key.revision)?;
        tx.commit()?;
        Ok(())
    }
}
