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
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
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
    if name.trim().is_empty() || name.len() > 160 || name.chars().any(char::is_control) {
        return Err(Error::Invalid);
    }
    let valid = match kind {
        Kind::Memory | Kind::Skill => !body.trim().is_empty() && body.len() <= 65536,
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
    validate(kind, name, body)?;
    let id = unique()?;
    db.execute(
        "INSERT INTO res_items(id,kind,owner,name,body,revision) VALUES (?,?,?,?,?,1)",
        params![id, kind.as_str(), owner, name, body],
    )?;
    if let Some(assistant) = owner {
        set_grant(db, assistant, &id, Access::Write)?;
    }
    by_id(db, &id)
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
    pub fn configure_service<T>(
        &self,
        edit: ServiceEdit<'_>,
        stage: impl FnOnce(&Item) -> Result<T>,
    ) -> Result<T> {
        if !edit.kind.service() {
            return Err(Error::Invalid);
        }
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        if let Some(target) = edit.private {
            self.home.check_target(&tx, target)?;
        }
        let private = edit.private.map(|t| t.assistant.as_str());
        let item = if let Some((id, revision)) = edit.previous {
            let current = by_id(&tx, id)?;
            if current.kind != edit.kind {
                return Err(Error::Invalid);
            }
            if private.is_some() && private != current.owner.as_deref() {
                return Err(Error::Denied);
            }
            let next = revision.checked_add(1).ok_or(Error::Invalid)?;
            update(
                &tx,
                &current,
                revision,
                edit.name,
                &format!("{}_r{next}", edit.body),
            )?
        } else {
            insert(&tx, edit.kind, private, edit.name, edit.body)?
        };
        for target in edit.grants {
            self.home.check_target(&tx, target)?;
            grant_item(&tx, target, &item, Access::Write)?;
        }
        let result = stage(&item)?;
        tx.commit()?;
        Ok(result)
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
                access: if p.write { Access::Write } else { Access::Read },
            });
        }
        Ok(out)
    }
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
    AND (?2 IS NULL OR g.after_run<?2)";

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
        "SELECT count(*)+(SELECT count(*) FROM res_actions WHERE run=?2 AND state='done'
            AND tool IN ('memory_delete','skill_delete'))
         FROM res_grants WHERE assistant=?1 AND after_run<?2 AND access>0
         HAVING NOT EXISTS(SELECT 1 FROM res_routes WHERE run=?2 AND active=0)",
        params![assistant, run],
        |r| r.get(0),
    )
    .optional()?
    .ok_or(Error::Stale)
}

pub(super) fn mcp_servers(db: &Connection, target: &Target, run: i64) -> Result<Vec<Permit>> {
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
    run: i64,
) -> Result<(HashSet<Kind>, Vec<Permit>)> {
    let mut stmt = db.prepare(&format!("{AUTHORIZED} AND i.kind!='mcp' ORDER BY i.id"))?;
    let mut kinds = HashSet::new();
    let mut items = Vec::new();
    for row in stmt.query_map(params![target.assistant, run], decode_permit)? {
        let mut p = row?;
        kinds.insert(p.item.kind);
        if !p.item.kind.service() {
            p.item.body.clear();
        }
        if p.item.kind.service() || p.item.kind == Kind::Project || p.write {
            items.push(p);
        }
        if items.len() > 256 {
            return Err(Error::Content);
        }
    }
    Ok((kinds, items))
}

/// One authorized memory, skill or project, as the model sees it in its directory.
/// Bodies never enter the directory; the model reads them through tools.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Entry {
    pub id: String,
    pub kind: Kind,
    pub name: String,
    pub shared: bool,
    pub writable: bool,
}

/// Entries admitted with this run (grants made later are not visible), sorted by
/// kind, scope and name; `omitted` counts entries beyond `max_bytes`.
pub(crate) fn directory(
    db: &Connection,
    assistant: &str,
    run: i64,
    max_bytes: usize,
) -> Result<(Vec<Entry>, usize)> {
    let mut stmt = db.prepare(&format!(
        "{AUTHORIZED} AND i.kind IN ('memory','skill','project')
        ORDER BY i.kind, i.owner IS NULL, i.name, i.id"
    ))?;
    let mut entries = Vec::new();
    let mut omitted = 0;
    let mut used = 0;
    for row in stmt.query_map(params![assistant, run], decode_permit)? {
        let p = row?;
        let cost = p.item.name.len() + p.item.id.len() + 48;
        if omitted > 0 || used + cost > max_bytes {
            omitted += 1;
            continue;
        }
        used += cost;
        entries.push(Entry {
            shared: p.item.owner.is_none(),
            id: p.item.id,
            kind: p.item.kind,
            name: p.item.name,
            writable: p.write,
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

/// Skills explicitly activated in `run` through a confirmed `skill_read` tool receipt.
/// Assistant plain-text self-claims, failed/unconfirmed calls, or later-revoked skills
/// are never projected as active.
pub(crate) fn active_skills(
    db: &Connection,
    assistant: &str,
    run: i64,
    max_bytes: usize,
) -> Result<Vec<Item>> {
    use crate::chat::Message;
    use std::collections::HashMap;
    let batches = crate::chat::batch_messages(db, run)?;
    let mut pending_reads: HashMap<String, String> = HashMap::new();
    let mut unlocked: Vec<String> = Vec::new();
    let mut seen: HashSet<String> = HashSet::new();
    for msg in batches {
        match msg {
            Message::Assistant { calls, .. } => {
                pending_reads.clear();
                for call in calls {
                    if call.name == "skill_read"
                        && let Some(id) = call.arguments.get("id").and_then(|v| v.as_str())
                    {
                        pending_reads.insert(call.id, id.to_owned());
                    }
                }
            }
            Message::Tool { id, value } => {
                let Some(req_id) = pending_reads.get(&id) else {
                    continue;
                };
                let confirmed = db
                    .prepare_cached(
                        "SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='confirmed' AND receipt IS NOT NULL",
                    )?
                    .exists(params![run, id])?;
                if confirmed {
                    let skill_id = value
                        .get("id")
                        .and_then(|v| v.as_str())
                        .unwrap_or(req_id.as_str());
                    if seen.insert(skill_id.to_owned()) {
                        unlocked.push(skill_id.to_owned());
                    }
                }
            }
            Message::User(_) | Message::Summary(_) => pending_reads.clear(),
            Message::Image { .. } => {}
        }
    }
    let mut out = Vec::new();
    let mut used = 0usize;
    for skill_id in unlocked {
        let Some(p) = db
            .query_row(
                &format!("{AUTHORIZED} AND i.id=?3 AND i.kind='skill'"),
                params![assistant, run, skill_id],
                decode_permit,
            )
            .optional()?
        else {
            continue;
        };
        let cost = p.item.name.len() + p.item.body.len() + 64;
        if used + cost > max_bytes {
            break;
        }
        used += cost;
        out.push(p.item);
    }
    Ok(out)
}
