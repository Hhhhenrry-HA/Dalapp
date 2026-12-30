//! Only this run's released, receipt-backed products can enter a reply. The route is
//! fixed by the host at admission. A proposed reply stays invisible until final commit.
use super::{FileVersion, Kind, Resources, access, files};
use crate::{CHUNK_BYTES, Error, Grant, Phase, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, HashSet};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Audience {
    Private,
    Work(i64),
    Group(i64),
    Scheduled(i64),
    Delegated(i64),
}

impl Audience {
    fn files_only(self, db: &Connection, run: i64) -> Result<bool> {
        Ok(matches!(self, Self::Group(_)) && crate::work::phase(db, run)? != Phase::Answered)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case", deny_unknown_fields)]
pub enum Part {
    Text(String),
    File(FileVersion),
}

impl Part {
    pub(crate) fn is_file(&self) -> bool {
        matches!(self, Self::File(_))
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Reply {
    pub run: i64,
    pub receipt: String,
    pub audience: Audience,
    pub parts: Vec<Part>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub transcripts: BTreeMap<String, String>,
}

fn actual(db: &Connection, run: i64, release: bool) -> Result<Audience> {
    let scoped: bool = db.query_row("SELECT scope FROM runs WHERE id=?", [run], |r| r.get(0))?;
    if !scoped {
        return Ok(Audience::Private);
    }
    crate::channels::resource_route(db, run, release)
}

pub(super) fn route(db: &Connection, run: i64, release: bool) -> Result<Option<Audience>> {
    let Some(stored) = db
        .query_row(
            "SELECT audience FROM res_routes WHERE run=? AND active=1",
            [run],
            |r| r.get::<_, String>(0),
        )
        .optional()?
    else {
        return Ok(None);
    };
    let audience = serde_json::from_str(&stored).map_err(|_| Error::Content)?;
    if actual(db, run, release)? != audience {
        return Err(Error::Denied);
    }
    Ok(Some(audience))
}

/// The transcript provides the original address, never a download grant.
/// Withdrawal or a change of scope removes the button, not the conversation.
pub(crate) fn published_to(db: &Connection, run: i64) -> Result<Option<Audience>> {
    match route(db, run, true) {
        Err(Error::Denied) => Ok(None),
        other => other,
    }
}

pub(super) fn check(
    db: &Connection,
    target: &Target,
    run: i64,
    parts: &[Part],
) -> Result<Audience> {
    let audience = route(db, run, false)?.ok_or(Error::Denied)?;
    if parts.is_empty() || parts.len() > 32 {
        return Err(Error::Invalid);
    }
    let mut files = HashSet::new();
    let mut total = 0;
    for part in parts {
        match part {
            Part::Text(text) => {
                total += text.len();
                if text.trim().is_empty() || total > 65536 {
                    return Err(Error::Invalid);
                }
            }
            Part::File(v) => {
                if !files.insert(&v.id) || files.len() > super::MAX_REPLY_FILES {
                    return Err(Error::Invalid);
                }
                access::permit(db, target, run, &v.project, Kind::Project, false)?;
                files::unlocked(db, &v.project, None)?;
                let producer=db.query_row("SELECT a.tool FROM res_files f JOIN res_actions a ON a.operation=f.producer
                    WHERE f.id=? AND f.private=0 AND a.run=? AND a.state='done' AND a.receipt IS NOT NULL",
                    params![v.id,run],|r|r.get::<_,String>(0)).optional()?.ok_or(Error::Denied)?;
                if matches!(audience, Audience::Delegated(_))
                    && (producer != "generate_image" || v.kind != "image")
                {
                    return Err(Error::Denied);
                }
                if !files::load(db, &v.project, &v.id, None)?
                    .version
                    .matches_receipt(v)
                {
                    return Err(Error::Stale);
                }
            }
        }
    }
    Ok(audience)
}

pub(super) fn store(db: &Connection, run: i64, operation: &str, parts: &[Part]) -> Result<()> {
    let mut stmt =
        db.prepare("INSERT INTO res_parts(run,position,operation,text,file) VALUES (?,?,?,?,?)")?;
    for (position, part) in parts.iter().enumerate() {
        let (text, file) = match part {
            Part::Text(text) => (Some(text), None),
            Part::File(v) => (None, Some(&v.id)),
        };
        stmt.execute(params![run, position as i64, operation, text, file])?;
    }
    Ok(())
}

/// Check a proposed publication without assuming that the channel has published it.
/// The channel owns its roster, approval and audience checks.
pub(crate) fn validate_release(db: &Connection, run: i64) -> Result<()> {
    super::settled(db, run)?;
    if !db
        .prepare(
            "SELECT 1 FROM res_routes t JOIN res_parts p ON p.run=t.run
        WHERE t.run=? AND t.active=1 AND p.position=0",
        )?
        .exists([run])?
    {
        return Err(Error::Denied);
    }
    if db
        .prepare(
            "SELECT 1 FROM res_parts p JOIN runs r ON r.id=p.run
        LEFT JOIN res_files f ON f.id=p.file
        LEFT JOIN res_grants g ON g.assistant=r.assistant AND g.item=f.project
        LEFT JOIN res_items i ON i.id=f.project
        LEFT JOIN res_actions a ON a.operation=f.producer
        WHERE p.run=? AND p.file IS NOT NULL AND (g.item IS NULL OR g.access=0 OR g.after_run>=r.id
        OR (i.owner IS NOT NULL AND i.owner!=r.assistant) OR f.private=1
        OR a.run IS NOT r.id OR a.state!='done' OR a.receipt IS NULL)",
        )?
        .exists([run])?
    {
        return Err(Error::Denied);
    }
    Ok(())
}

/// Called by the channel's own approval path, never a download authorization.
pub(crate) fn preview_parts(db: &Connection, run: i64) -> Result<Vec<Part>> {
    super::settled(db, run)?;
    let mut parts = Vec::new();
    let mut stmt=db.prepare("SELECT p.position,p.text,f.project,p.file,b.run,b.state FROM res_parts p
        JOIN res_routes r ON r.run=p.run AND r.active=1
        JOIN res_actions a ON a.operation=p.operation AND a.run=p.run AND a.tool='release_reply' AND a.state='done'
        LEFT JOIN res_files f ON f.id=p.file LEFT JOIN res_actions b ON b.operation=f.producer
        WHERE p.run=? ORDER BY p.position")?;
    let mut rows = stmt.query([run])?;
    while let Some(r) = rows.next()? {
        if r.get::<_, u32>(0)? as usize != parts.len() {
            return Err(Error::Content);
        }
        parts.push(match r.get::<_, Option<String>>(1)? {
            Some(text) => Part::Text(text),
            None => {
                if r.get::<_, i64>(4)? != run || r.get::<_, String>(5)? != "done" {
                    return Err(Error::Content);
                }
                Part::File(
                    files::load(db, &r.get::<_, String>(2)?, &r.get::<_, String>(3)?, None)?
                        .version,
                )
            }
        });
    }
    Ok(parts)
}

impl Resources<'_> {
    /// A destination is a host fact, not a tool parameter. Explicit opt-in even in private chat.
    pub fn route(&self, target: &Target, run: i64, audience: Audience) -> Result<()> {
        let state = self.home.state()?;
        let db = &state.db;
        self.live(db, target, run, false)?;
        if actual(db, run, false)? != audience {
            return Err(Error::Denied);
        }
        let encoded = serde_json::to_string(&audience).map_err(|_| Error::Invalid)?;
        db.execute("INSERT INTO res_routes(run,audience,active) VALUES (?,?,1) ON CONFLICT(run) DO NOTHING",params![run,encoded])?;
        if route(db, run, false)? != Some(audience) {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub fn withdraw(&self, run: i64) -> Result<()> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        if state
            .db
            .execute("UPDATE res_routes SET active=0 WHERE run=?", [run])?
            != 1
        {
            return Err(Error::Missing);
        }
        Ok(())
    }

    fn released(
        &self,
        db: &Connection,
        target: &Target,
        run: i64,
        audience: Audience,
    ) -> Result<String> {
        // A delegated or scheduled result belongs to its recipient even after
        // the sender is removed. This read grants no access to their workspace.
        if matches!(audience, Audience::Delegated(_) | Audience::Scheduled(_)) {
            Grant::owner(db, self.owner)?;
            if target.home != self.home.id {
                return Err(Error::Denied);
            }
        } else {
            self.authorize(db, target)?;
        }
        if !db
            .prepare("SELECT 1 FROM runs WHERE id=? AND assistant=? AND (phase=? OR scope=1)")?
            .exists(params![run, target.assistant, Phase::Answered])?
            || route(db, run, true)? != Some(audience)
        {
            return Err(Error::Denied);
        }
        validate_release(db, run)?;
        db.query_row("SELECT a.receipt FROM res_parts p JOIN res_actions a ON a.operation=p.operation
            WHERE p.run=? AND a.run=p.run AND a.state='done' AND a.tool='release_reply' AND p.position=0",[run],|r|r.get(0))
            .optional()?.ok_or(Error::Missing)
    }

    pub fn released_files(&self, target: &Target, run: i64, audience: Audience) -> Result<bool> {
        let state = self.home.state()?;
        let db = &state.db;
        if !db
            .prepare("SELECT 1 FROM res_parts WHERE run=? AND file IS NOT NULL")?
            .exists([run])?
        {
            return Ok(false);
        }
        match self.released(db, target, run, audience) {
            Ok(_) => Ok(true),
            Err(Error::Denied | Error::Missing | Error::Stale) => Ok(false),
            Err(e) => Err(e),
        }
    }

    pub fn reply(&self, target: &Target, run: i64, audience: Audience) -> Result<Reply> {
        let state = self.home.state()?;
        let db = &state.db;
        let receipt = self.released(db, target, run, audience)?;
        let mut parts = preview_parts(db, run)?;
        if audience.files_only(db, run)? {
            parts.retain(Part::is_file);
        }
        let mut clips = db.prepare_cached(
            "SELECT f.id,f.spoken_text FROM res_parts p
            JOIN res_files f ON f.id=p.file WHERE p.run=? AND f.spoken_text IS NOT NULL",
        )?;
        let transcripts = clips
            .query_map([run], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<BTreeMap<String, String>>>()?;
        Ok(Reply {
            run,
            receipt,
            audience,
            parts,
            transcripts,
        })
    }

    /// Reading a delivered message has exactly the release gate of opening
    /// it. Neither a saved voice transcript nor a recovered file-only reply
    /// contributes text. This does not fetch the file bytes.
    pub fn written_reply(&self, target: &Target, run: i64, audience: Audience) -> Result<String> {
        let state = self.home.state()?;
        let db = &state.db;
        self.released(db, target, run, audience)?;
        if audience.files_only(db, run)? {
            return Ok(String::new());
        }
        let mut parts = db.prepare_cached(
            "SELECT text FROM res_parts WHERE run=? AND text IS NOT NULL ORDER BY position",
        )?;
        Ok(parts
            .query_map([run], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<String>>>()?
            .join("\n"))
    }

    /// Every chunk rechecks the recipient, release receipt, ordinal and complete immutable version.
    pub fn chunk(
        &self,
        target: &Target,
        reply: &Reply,
        position: usize,
        offset: usize,
    ) -> Result<Vec<u8>> {
        let state = self.home.state()?;
        let db = &state.db;
        if self.released(db, target, reply.run, reply.audience)? != reply.receipt {
            return Err(Error::Stale);
        }
        let Some(Part::File(wanted)) = reply.parts.get(position) else {
            return Err(Error::Invalid);
        };
        // Recovery exposes file ordinals, never the withheld text parts. The
        // stored release and producer receipts keep their original positions.
        let by_ordinal = if reply.audience.files_only(db, reply.run)? {
            "SELECT file FROM res_parts WHERE run=? AND file IS NOT NULL ORDER BY position LIMIT 1 OFFSET ?"
        } else {
            "SELECT file FROM res_parts WHERE run=? AND position=? AND file IS NOT NULL"
        };
        let file_id = db
            .query_row(by_ordinal, params![reply.run, position as i64], |r| {
                r.get::<_, String>(0)
            })
            .optional()?;
        if file_id.as_ref() != Some(&wanted.id) {
            return Err(Error::Stale);
        }
        let file = files::load(db, &wanted.project, &wanted.id, None)?;
        if !file.version.matches_receipt(wanted)
            || offset >= file.bytes.len() && (offset != 0 || !file.bytes.is_empty())
        {
            return Err(Error::Stale);
        }
        Ok(file.bytes[offset..file.bytes.len().min(offset + CHUNK_BYTES)].to_vec())
    }
}
