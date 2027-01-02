use super::Resources;
use crate::{Error, Grant, Result, Target, unique};
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Kind {
    Memory,
    Skill,
    Project,
    Command,
    Mcp,
    Retrieval,
    Web,
    Office,
    Vision,
    Image,
    Audio,
    Video,
}

impl Kind {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::Memory => "memory",
            Self::Skill => "skill",
            Self::Project => "project",
            Self::Command => "command",
            Self::Mcp => "mcp",
            Self::Retrieval => "retrieval",
            Self::Web => "web",
            Self::Office => "office",
            Self::Vision => "vision",
            Self::Image => "image",
            Self::Audio => "audio",
            Self::Video => "video",
        }
    }
    pub(super) fn service(self) -> bool {
        !matches!(self, Self::Memory | Self::Skill | Self::Project)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[repr(i64)]
pub enum Access {
    None,
    Read,
    Write,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct ProjectPermission {
    pub item: Item,
    pub access: Access,
    pub epoch: i64,
}

/// A task retains the owner's exact choice even if the project is later
/// removed. Names are for the execution log, never for routing.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TaskSpace {
    id: String,
    name: String,
    revision: i64,
    epoch: i64,
    access: Access,
    shared: bool,
}

impl From<ProjectPermission> for TaskSpace {
    fn from(p: ProjectPermission) -> Self {
        Self {
            id: p.item.id,
            name: p.item.name,
            revision: p.item.revision,
            epoch: p.epoch,
            access: p.access,
            shared: p.item.owner.is_none(),
        }
    }
}

impl TaskSpace {
    pub(crate) fn reviewable(&self) -> bool {
        super::review_text::label(&self.name)
    }

    pub(crate) fn for_schedule(db: &Connection, target: &Target) -> Result<Option<Self>> {
        let spaces = projects(db, target)?
            .into_iter()
            .map(Self::from)
            .collect::<Vec<_>>();
        if spaces.is_empty() {
            return Ok(None);
        }
        Self::personal(&spaces)
            .cloned()
            .map(Some)
            .ok_or(Error::Denied)
    }

    pub fn personal(spaces: &[Self]) -> Option<&Self> {
        let mut own = spaces.iter().filter(|space| !space.shared);
        let first = own.next()?;
        own.next().is_none().then_some(first)
    }

    pub(crate) fn current(&self, db: &Connection, target: &Target) -> Result<bool> {
        let grant = match project(db, target, &self.id) {
            Ok(p) => p,
            Err(Error::Denied) => return Ok(false),
            Err(e) => return Err(e),
        };
        Ok(grant.epoch == self.epoch
            && grant.item.revision == self.revision
            && grant.item.name == self.name
            && grant.item.owner.is_none() == self.shared
            && self.access
                == if grant.write {
                    Access::Write
                } else {
                    Access::Read
                })
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Item {
    pub id: String,
    pub kind: Kind,
    /// None is a shared resource, not a public one.
    pub owner: Option<String>,
    pub name: String,
    /// Text for memory/skills, a host-local registry key for services. Not a secret or URL.
    pub body: String,
    pub revision: i64,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub(super) struct Permit {
    pub item: Item,
    pub epoch: i64,
    pub write: bool,
}

fn decode(row: &Row<'_>) -> rusqlite::Result<Item> {
    let kind: String = row.get(1)?;
    let kind =
        Kind::deserialize(serde::de::value::StrDeserializer::<serde::de::value::Error>::new(&kind))
            .map_err(|_| rusqlite::Error::InvalidQuery)?;
    Ok(Item {
        id: row.get(0)?,
        kind,
        owner: row.get(2)?,
        name: row.get(3)?,
        body: row.get(4)?,
        revision: row.get(5)?,
    })
}

pub(super) fn by_id(db: &Connection, id: &str) -> Result<Item> {
    db.query_row(
        "SELECT id,kind,owner,name,body,revision FROM res_items WHERE id=?",
        [id],
        decode,
    )
    .optional()?
    .ok_or(Error::Missing)
}

pub(super) fn validate(kind: Kind, name: &str, body: &str) -> Result<()> {
    // SSH reviews must show the complete user@host:port destination.
    let max_name = if matches!(kind, Kind::Memory | Kind::Command) {
        512
    } else {
        160
    };
    if name.trim().is_empty() || name.len() > max_name || name.chars().any(char::is_control) {
        return Err(Error::Invalid);
    }
    let valid = match kind {
        Kind::Memory => !body.contains('\0') && body.len() <= 256 * 1024,
        Kind::Skill => {
            !body.trim().is_empty() && body.len() <= super::MAX_SKILL_BYTES && !body.contains('\0')
        }
        Kind::Project => body.is_empty(),
        _ => {
            !body.is_empty()
                && body.len() <= 96
                && body
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
        }
    };
    if !valid {
        return Err(Error::Invalid);
    }
    Ok(())
}

pub(crate) fn join_library(db: &Connection, assistant: &str) -> Result<()> {
    let mut items = db.prepare("SELECT id FROM res_items WHERE share_new=1")?;
    for id in items.query_map([], |row| row.get::<_, String>(0))? {
        set_grant(db, assistant, &id?, Access::Write)?;
    }
    Ok(())
}

pub(super) fn share_library(db: &Connection, item: &str, enabled: bool) -> Result<()> {
    db.execute(
        "UPDATE res_items SET share_new=? WHERE id=?",
        params![enabled, item],
    )?;
    let mut people = db.prepare("SELECT id FROM active_contacts")?;
    for assistant in people.query_map([], |row| row.get::<_, String>(0))? {
        set_grant(
            db,
            &assistant?,
            item,
            if enabled { Access::Write } else { Access::None },
        )?;
    }
    Ok(())
}

pub(super) fn set_grant(db: &Connection, assistant: &str, id: &str, access: Access) -> Result<i64> {
    db.execute("INSERT INTO res_grants(assistant,item,epoch,after_run,access)
        VALUES (?,?,1,(SELECT coalesce(max(id),0) FROM runs),?)
        ON CONFLICT(assistant,item) DO UPDATE SET epoch=epoch+1,after_run=excluded.after_run,access=excluded.access
        WHERE access!=excluded.access",params![assistant,id,access as i64])?;
    Ok(db.query_row(
        "SELECT epoch FROM res_grants WHERE assistant=? AND item=?",
        params![assistant, id],
        |r| r.get(0),
    )?)
}

pub(super) fn insert(
    db: &Connection,
    kind: Kind,
    owner: Option<&str>,
    name: &str,
    body: &str,
) -> Result<Item> {
    insert_with_id(db, &unique()?, kind, owner, name, body)
}

pub(super) fn insert_with_id(
    db: &Connection,
    id: &str,
    kind: Kind,
    owner: Option<&str>,
    name: &str,
    body: &str,
) -> Result<Item> {
    validate(kind, name, body)?;
    db.execute(
        "INSERT INTO res_items(id,kind,owner,name,body,revision) VALUES (?,?,?,?,?,1)",
        params![id, kind.as_str(), owner, name, body],
    )?;
    if let Some(assistant) = owner {
        set_grant(db, assistant, id, Access::Write)?;
    }
    by_id(db, id)
}

/// A released file is owned by its original receipt. Remove that record first.
pub(super) fn remove(db: &Connection, id: &str, revision: i64) -> Result<()> {
    if db.prepare("SELECT 1 FROM res_parts p JOIN res_files f ON f.id=p.file WHERE f.project=?1
        UNION ALL SELECT 1 FROM res_actions WHERE project=?1 AND state IN ('waiting','sent','stopping','unknown')")?.exists([id])? {
        return Err(Error::Busy);
    }
    if db.execute(
        "DELETE FROM res_items WHERE id=? AND revision=?",
        params![id, revision],
    )? != 1
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn update(
    db: &Connection,
    item: &Item,
    revision: i64,
    name: &str,
    body: &str,
) -> Result<Item> {
    validate(item.kind, name, body)?;
    if item.revision != revision {
        return Err(Error::Stale);
    }
    if item.name == name && item.body == body {
        return Ok(item.clone());
    }
    if db.execute(
        "UPDATE res_items SET name=?,body=?,revision=revision+1 WHERE id=? AND revision=?",
        params![name, body, item.id, revision],
    )? != 1
    {
        return Err(Error::Stale);
    }
    if item.kind.service() && item.body != body {
        // Replacing a service is not an implicit authorization of its new destination.
        db.execute(
            "UPDATE res_grants SET epoch=epoch+1,access=0 WHERE item=? AND access!=0",
            [&item.id],
        )?;
    }
    by_id(db, &item.id)
}

fn grant_item(db: &Connection, target: &Target, item: &Item, access: Access) -> Result<i64> {
    if item.kind==Kind::Skill && access!=Access::None && db.prepare(
        "SELECT 1 FROM res_items i JOIN res_skills s ON s.item=i.id WHERE i.id=? AND i.share_new=0"
    )?.exists([&item.id])? {
        return Err(Error::Denied);
    }
    if item
        .owner
        .as_ref()
        .is_some_and(|owner| owner != &target.assistant)
    {
        return Err(Error::Denied);
    }
    if item.kind.service() && access == Access::Read {
        return Err(Error::Invalid);
    }
    set_grant(db, &target.assistant, &item.id, access)
}

/// A host supplies the configuration out of band; the kernel owns metadata
/// and grants. The host stages only the new revision before commit.
pub struct ServiceEdit<'a> {
    pub previous: Option<(&'a str, i64)>,
    pub kind: Kind,
    pub private: Option<&'a Target>,
    pub name: &'a str,
    pub body: &'a str,
    pub grants: &'a [Target],
}

impl Resources<'_> {
    /// The settings editor shows the same grants that dispatch will use.
    pub fn service_grants(&self, id: &str) -> Result<Vec<String>> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        if !by_id(&state.db, id)?.kind.service() {
            return Err(Error::Invalid);
        }
        let mut query = state.db.prepare(
            "SELECT assistant FROM res_grants WHERE item=? AND access>0 ORDER BY assistant",
        )?;
        Ok(query
            .query_map([id], |row| row.get(0))?
            .collect::<rusqlite::Result<_>>()?)
    }

    pub fn configure_service<T>(
        &self,
        edit: ServiceEdit<'_>,
        stage: impl FnOnce(&Item) -> Result<T>,
    ) -> Result<T> {
        self.configure_services(&[edit], |items| stage(&items[0]))
    }

    /// Switching providers replaces the old and new registrations in one
    /// transaction. Only inactive vault slots may be written during staging.
    pub fn configure_services<T>(
        &self,
        edits: &[ServiceEdit<'_>],
        stage: impl FnOnce(&[Item]) -> Result<T>,
    ) -> Result<T> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        let mut seen = HashSet::new();
        let mut items = Vec::with_capacity(edits.len());
        for edit in edits {
            if !edit.kind.service() || edit.previous.is_some_and(|(id, _)| !seen.insert(id)) {
                return Err(Error::Invalid);
            }
            items.push(self.edit_service(&tx, edit)?);
        }
        let result = stage(&items)?;
        tx.commit()?;
        Ok(result)
    }

    fn edit_service(&self, tx: &Connection, edit: &ServiceEdit<'_>) -> Result<Item> {
        if let Some(target) = edit.private {
            self.home.check_target(tx, target)?;
        }
        let private = edit.private.map(|t| t.assistant.as_str());
        let item = if let Some((id, revision)) = edit.previous {
            let current = by_id(tx, id)?;
            if current.kind != edit.kind {
                return Err(Error::Invalid);
            }
            if private.is_some() && private != current.owner.as_deref() {
                return Err(Error::Denied);
            }
            let next = revision.checked_add(1).ok_or(Error::Invalid)?;
            update(
                tx,
                &current,
                revision,
                edit.name,
                &format!("{}_r{next}", edit.body),
            )?
        } else {
            insert(tx, edit.kind, private, edit.name, edit.body)?
        };
        // An edit supplies the complete selection. Keep the epochs of unchanged
        // grants; a removed grant must immediately invalidate outstanding work.
        let selected: HashSet<_> = edit.grants.iter().map(|t| t.assistant.as_str()).collect();
        if edit.previous.is_some() {
            let mut query =
                tx.prepare("SELECT assistant FROM res_grants WHERE item=? AND access>0")?;
            let granted = query
                .query_map([&item.id], |row| row.get::<_, String>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            for id in granted {
                if !selected.contains(id.as_str()) && item.owner.as_ref() != Some(&id) {
                    set_grant(tx, &id, &item.id, Access::None)?;
                }
            }
        }
        for target in edit.grants {
            self.home.check_target(tx, target)?;
            grant_item(tx, target, &item, Access::Write)?;
        }
        Ok(item)
    }

    /// A local Office engine is a switch for this assistant, not another
    /// user-defined endpoint each time access is restored.
    pub fn enable_office(&self, target: &Target, name: &str, body: &str) -> Result<Item> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        self.authorize(&tx, target)?;
        let existing = tx
            .query_row(
                "SELECT id FROM res_items WHERE kind=? AND owner=? AND body=? ORDER BY id LIMIT 1",
                params![Kind::Office.as_str(), target.assistant, body],
                |row| row.get::<_, String>(0),
            )
            .optional()?;
        let item = if let Some(id) = existing {
            set_grant(&tx, &target.assistant, &id, Access::Write)?;
            by_id(&tx, &id)?
        } else {
            insert(&tx, Kind::Office, Some(&target.assistant), name, body)?
        };
        tx.commit()?;
        Ok(item)
    }

    pub fn create(
        &self,
        kind: Kind,
        private: Option<&Target>,
        name: &str,
        body: &str,
    ) -> Result<Item> {
        validate(kind, name, body)?;
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        if let Some(target) = private {
            self.home.check_target(&tx, target)?;
        }
        let item = insert(&tx, kind, private.map(|t| t.assistant.as_str()), name, body)?;
        tx.commit()?;
        Ok(item)
    }

    pub fn update(&self, id: &str, revision: i64, name: &str, body: &str) -> Result<Item> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        let item = update(&tx, &by_id(&tx, id)?, revision, name, body)?;
        tx.commit()?;
        Ok(item)
    }

    /// A released file is owned by its original receipt. Remove that record first.
    pub fn delete(&self, id: &str, revision: i64) -> Result<()> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        remove(&tx, id, revision)?;
        tx.commit()?;
        Ok(())
    }

    pub fn grant(&self, target: &Target, id: &str, access: Access) -> Result<i64> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        self.authorize(&tx, target)?;
        let item = by_id(&tx, id)?;
        let epoch = grant_item(&tx, target, &item, access)?;
        tx.commit()?;
        Ok(epoch)
    }

    pub fn search(&self, target: &Target, kind: Kind, query: &str) -> Result<Vec<Item>> {
        let state = self.home.state()?;
        self.authorize(&state.db, target)?;
        search(&state.db, target, None, kind, query)
    }

    /// All registered external/local service items (used during ordinary host startup).
    pub fn service_items(&self) -> Result<Vec<Item>> {
        let state = self.home.state()?;
        let db = &state.db;
        Grant::owner(db, self.owner)?;
        let mut stmt = db.prepare(
            "SELECT id,kind,owner,name,body,revision FROM res_items
             WHERE kind IN ('office','vision','image','audio','video','command','web','retrieval','mcp')
             ORDER BY id",
        )?;
        Ok(stmt
            .query_map([], decode)?
            .collect::<rusqlite::Result<Vec<_>>>()?)
    }

    /// Owner lookup of one resource item by id (e.g. verifying a project item for a command binding).
    pub fn item(&self, id: &str) -> Result<Item> {
        let state = self.home.state()?;
        let db = &state.db;
        Grant::owner(db, self.owner)?;
        by_id(db, id)
    }

    /// One memory or skill this assistant may currently read, with its full body.
    pub fn entry(&self, target: &Target, id: &str) -> Result<Item> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        db.query_row(
            &format!("{AUTHORIZED} AND i.id=?3 AND i.kind IN ('memory','skill')"),
            params![target.assistant, Option::<i64>::None, id],
            decode,
        )
        .optional()?
        .ok_or(Error::Missing)
    }

    /// List all projects currently accessible to `target` with their exact per-project
    /// permission (`read` or `write`), so owners can manage per-project permissions clearly.
    pub fn project_permissions(&self, target: &Target) -> Result<Vec<ProjectPermission>> {
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        projects(db, target)
    }
}

pub(super) fn projects(db: &Connection, target: &Target) -> Result<Vec<ProjectPermission>> {
    let mut stmt = db.prepare(&format!(
        "{AUTHORIZED} AND i.kind='project' ORDER BY i.name, i.id"
    ))?;
    let mut out = Vec::new();
    for row in stmt.query_map(
        params![target.assistant, Option::<i64>::None],
        decode_permit,
    )? {
        let p = row?;
        out.push(ProjectPermission {
            item: p.item,
            epoch: p.epoch,
            access: if p.write { Access::Write } else { Access::Read },
        });
    }
    Ok(out)
}

fn decode_permit(row: &Row<'_>) -> rusqlite::Result<Permit> {
    Ok(Permit {
        item: decode(row)?,
        epoch: row.get(6)?,
        write: row.get::<_, i64>(7)? == Access::Write as i64,
    })
}

const AUTHORIZED: &str = "SELECT i.id,i.kind,i.owner,i.name,i.body,i.revision,g.epoch,g.access
    FROM res_items i JOIN res_grants g ON i.id=g.item
    WHERE g.assistant=?1 AND (i.owner IS NULL OR i.owner=?1) AND g.access>0
    AND (?2 IS NULL OR (g.after_run<?2 AND (i.kind!='project' OR NOT EXISTS(
        SELECT 1 FROM ch_occurrences o WHERE o.run=?2
        AND (json_extract(o.workspace,'$.id') IS NOT i.id
          OR json_extract(o.workspace,'$.epoch') IS NOT g.epoch
          OR json_extract(o.workspace,'$.revision') IS NOT i.revision)))))";

pub(super) fn memory_permit(db: &Connection, target: &Target, id: &str) -> Result<Permit> {
    db.query_row(
        &format!("{AUTHORIZED} AND i.id=?3 AND i.kind='memory'"),
        params![target.assistant, Option::<i64>::None, id],
        decode_permit,
    )
    .optional()?
    .ok_or(Error::Denied)
}

/// Current owner view, not authority for any already-admitted model run.
pub(super) fn project(db: &Connection, target: &Target, id: &str) -> Result<Permit> {
    db.query_row(
        &format!("{AUTHORIZED} AND i.id=?3 AND i.kind='project'"),
        params![target.assistant, Option::<i64>::None, id],
        decode_permit,
    )
    .optional()?
    .ok_or(Error::Denied)
}

/// A name-only confirmation must distinguish every currently visible project,
/// including a same-named one added after this run was admitted.
pub(super) fn unambiguous_project(db: &Connection, target: &Target, name: &str) -> Result<bool> {
    // SQLite's built-in NOCASE and trim only cover ASCII case and spaces.
    // Compare all visible projects, not just the first page of search hits.
    let key = name.trim().to_lowercase();
    let mut stmt = db.prepare(&format!(
        "SELECT name FROM ({AUTHORIZED} AND i.kind='project')"
    ))?;
    let mut rows = stmt.query(params![target.assistant, Option::<i64>::None])?;
    let mut found = false;
    while let Some(row) = rows.next()? {
        if row.get::<_, String>(0)?.trim().to_lowercase() == key {
            if found {
                return Ok(false);
            }
            found = true;
        }
    }
    Ok(found)
}

pub(super) fn permit(
    db: &Connection,
    target: &Target,
    run: i64,
    id: &str,
    kind: Kind,
    write: bool,
) -> Result<Permit> {
    let p = db
        .query_row(
            &format!("{AUTHORIZED} AND i.id=?3"),
            params![target.assistant, run, id],
            decode_permit,
        )
        .optional()?
        .ok_or(Error::Denied)?;
    if p.item.kind != kind || (write && !p.write) {
        return Err(Error::Denied);
    }
    Ok(p)
}

/// Grants created or changed at/after admission never enter this set. Only
/// revocation, removal or replacement can change its cardinality, always downward.
pub(crate) fn authority(db: &Connection, assistant: &str, run: i64) -> Result<i64> {
    // Withdrawing the one delivery destination is irreversible, even if no
    // project grant changed. Do not let a text-only follow-up complete that run.
    // An entry this run deleted after approval removed exactly one admitted grant;
    // count it so that only an outside revocation changes the stamp.
    db.query_row(
        &format!(
            "SELECT count(*)+(SELECT count(*) FROM res_actions WHERE run=?2 AND state='done'
            AND tool IN ('memory_delete','skill_delete'))
         FROM ({AUTHORIZED})
         HAVING NOT EXISTS(SELECT 1 FROM res_routes WHERE run=?2 AND active=0)"
        ),
        params![assistant, run],
        |r| r.get(0),
    )
    .optional()?
    .ok_or(Error::Stale)
}

pub(super) fn mcp_servers(
    db: &Connection,
    target: &Target,
    run: Option<i64>,
) -> Result<Vec<Permit>> {
    let mut stmt = db.prepare(&format!(
        "{AUTHORIZED} AND i.kind='mcp' AND g.access=?3 ORDER BY i.id"
    ))?;
    Ok(stmt
        .query_map(
            params![target.assistant, run, Access::Write as i64],
            decode_permit,
        )?
        .collect::<rusqlite::Result<_>>()?)
}

pub(super) fn inventory(
    db: &Connection,
    target: &Target,
    run: Option<i64>,
) -> Result<(HashSet<Kind>, Vec<Permit>)> {
    let mut stmt = db.prepare(&format!(
        "SELECT id,kind,owner,name,
        CASE WHEN kind IN ('memory','skill') THEN '' ELSE body END,revision,epoch,access
        FROM ({AUTHORIZED} AND i.kind!='mcp') ORDER BY id"
    ))?;
    let mut kinds = HashSet::new();
    let mut writable = HashSet::new();
    let mut items = Vec::new();
    for row in stmt.query_map(params![target.assistant, run], decode_permit)? {
        let p = row?;
        kinds.insert(p.item.kind);
        if p.item.kind.service()
            || p.item.kind == Kind::Project
            || p.write && writable.insert(p.item.kind)
        {
            items.push(p);
        }
        if items.len() > 256 {
            return Err(Error::Content);
        }
    }
    Ok((kinds, items))
}

/// Only explicit memory headers may accompany an entry's name in the system
/// prompt. Never carry full bodies through the directory query.
pub(crate) struct Entry {
    pub(crate) kind: Kind,
    pub(crate) line: String,
}

pub(crate) fn directory(
    db: &Connection,
    assistant: &str,
    run: Option<i64>,
    max_bytes: usize,
    list_projects: bool,
) -> Result<(Vec<Entry>, usize)> {
    let mut stmt = db.prepare(&format!(
        "SELECT id,kind,owner,name,CASE WHEN kind='memory' THEN substr(body,1,?3) ELSE '' END,revision,epoch,access,
          s.identifier,s.description
         FROM ({AUTHORIZED} AND (i.kind IN ('memory','skill') OR (?4 AND i.kind='project'))) LEFT JOIN res_skills s ON s.item=id
         ORDER BY kind,owner IS NULL,name,id"
    ))?;
    let mut entries = Vec::new();
    let mut omitted = 0;
    let mut used = std::collections::HashMap::new();
    for row in stmt.query_map(
        params![assistant, run, super::memory::HEADER as i64, list_projects],
        |row| {
            Ok((
                decode_permit(row)?,
                row.get::<_, Option<String>>(8)?,
                row.get::<_, Option<String>>(9)?,
            ))
        },
    )? {
        let (p, identifier, hint) = row?;
        let shared = p.item.owner.is_none();
        let mut value = serde_json::json!({
            "kind":p.item.kind,"name":p.item.name,
            "scope":if shared {"shared"} else {"private"},
            "writable":p.write
        });
        let (description, _) = super::memory::split(&p.item.body);
        if p.item.kind == Kind::Project {
            // One complete project directory replaces a copy in every tool
            // schema. Unlike memories and skills, projects have no lookup
            // tool for undisclosed ids. inventory() bounds the catalog.
            value["id"] = p.item.id.into();
        }
        if let Some(id) = identifier {
            value["id"] = id.into();
            value["description"] = hint.into();
        }
        if !description.is_empty() {
            value["description"] = description.into();
        }
        let line = value.to_string();
        let bytes = used.entry((p.item.kind, shared)).or_insert(0usize);
        *bytes += line.len() + 1;
        if p.item.kind != Kind::Project && *bytes > max_bytes {
            omitted += 1;
            continue;
        }
        entries.push(Entry {
            kind: p.item.kind,
            line,
        });
    }
    Ok((entries, omitted))
}

pub(super) fn search(
    db: &Connection,
    target: &Target,
    run: Option<i64>,
    kind: Kind,
    query: &str,
) -> Result<Vec<Item>> {
    if (run.is_some() && !matches!(kind, Kind::Memory | Kind::Skill)) || query.len() > 1024 {
        return Err(Error::Invalid);
    }
    let mut stmt=db.prepare(&format!("{AUTHORIZED} AND i.kind=?3 AND (instr(i.name,?4)>0 OR instr(i.body,?4)>0) ORDER BY i.name,i.id LIMIT 32"))?;
    let mut items = Vec::new();
    let mut budget = 256 * 1024;
    for row in stmt.query_map(params![target.assistant, run, kind.as_str(), query], decode)? {
        let item = row?;
        if item.body.len() > budget {
            break;
        }
        budget -= item.body.len();
        items.push(item);
    }
    Ok(items)
}

/// Bind a confirmed read to its saved tool pair. Deletion of the pair or the
/// referenced document releases the link; prose cannot activate a skill.
pub(crate) fn record_skill_reads(
    db: &Connection,
    run: i64,
    batch: &[crate::chat::Message],
) -> Result<()> {
    for msg in batch {
        let crate::chat::Message::Assistant { calls, .. } = msg else {
            continue;
        };
        for call in calls.iter().filter(|c| c.name == "skill_read") {
            if let Some((id, revision)) = batch.iter().find_map(|message| match message {
                crate::chat::Message::Tool { id, value } if id == &call.id => {
                    Some((value.get("id")?.as_str()?, value.get("revision")?.as_i64()?))
                }
                _ => None,
            }) {
                db.execute(
                    "UPDATE chat_operations SET skill=?3,skill_revision=?4 WHERE run=?1 AND kind='tool' AND call_id=?2
                     AND outcome='confirmed' AND receipt IS NOT NULL
                     AND EXISTS(SELECT 1 FROM res_items WHERE id=?3 AND kind='skill')",
                    params![run,call.id,id,revision],
                )?;
            }
        }
    }
    Ok(())
}

// The latest grant must predate both the read and this request. A revoked
// authorization, even if later restored, cannot replay instructions.
const ACTIVE: &str = "SELECT max(o.rowid) FROM chat_operations o JOIN runs r ON r.id=o.run
    WHERE o.skill=i.id AND r.assistant=g.assistant AND o.run>g.after_run
    AND (r.scope=0 AND (?2 IS NULL OR (SELECT scope FROM runs WHERE id=?2)=0)
        AND EXISTS (SELECT 1 FROM messages m WHERE m.run=r.id AND m.reply=0
          AND m.seq>coalesce((SELECT max(through_seq) FROM chat_checkpoints INDEXED BY chat_topics
              WHERE assistant=g.assistant AND thread IS NULL AND summary=''),0))
        OR r.id=?2 OR r.id IN (SELECT w.run FROM ch_work w WHERE w.thread=(SELECT thread FROM ch_work WHERE run=?2)))";

pub(super) fn active_ids(
    db: &Connection,
    assistant: &str,
    run: Option<i64>,
) -> Result<HashSet<String>> {
    let mut stmt = db.prepare(&format!(
        "SELECT i.id FROM res_items i JOIN res_grants g ON g.item=i.id
        WHERE g.assistant=?1 AND i.kind='skill' AND (i.owner IS NULL OR i.owner=?1)
        AND g.access>0 AND (?2 IS NULL OR g.after_run<?2) AND ({ACTIVE}) IS NOT NULL"
    ))?;
    Ok(stmt
        .query_map(params![assistant, run], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?)
}

pub(crate) fn active_skills(
    db: &Connection,
    assistant: &str,
    run: Option<i64>,
    thread: Option<i64>,
    max_bytes: usize,
) -> Result<(Vec<Item>, usize)> {
    let mut stmt = db.prepare(&format!(
        "SELECT coalesce(s.identifier,i.id),i.kind,i.owner,i.name,
            CASE WHEN length(cast(i.body AS BLOB))<=?3 THEN i.body ELSE '' END,
            i.revision,({ACTIVE}) AS last_read
        FROM res_items i JOIN res_grants g ON g.item=i.id
        LEFT JOIN res_skills s ON s.item=i.id WHERE g.assistant=?1
        AND i.kind='skill' AND (i.owner IS NULL OR i.owner=?1) AND g.access>0 AND (?4 IS NULL OR g.after_run<?4)
        AND last_read IS NOT NULL ORDER BY last_read DESC"
    ))?;
    let mut out = Vec::new();
    let mut used = 0;
    let mut omitted = 0;
    // Before admission a work draft has a thread for skill reads, but no
    // historic grant cutoff. A private draft sees only private skill reads.
    for row in stmt.query_map(
        params![assistant, run.or(thread), max_bytes as i64, run],
        decode,
    )? {
        let item = row?;
        let cost = item.name.len() + item.id.len() + item.body.len() + 10;
        if item.body.is_empty() || used + cost > max_bytes {
            omitted += 1;
            continue;
        }
        used += cost;
        out.push(item);
    }
    Ok((out, omitted))
}
