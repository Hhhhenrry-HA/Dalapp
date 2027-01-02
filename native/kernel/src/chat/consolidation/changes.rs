//! Owner-only change notices. Body and source are fetched on demand from
//! the live entry and conversation, not copied into the notification.
use crate::{Credential, Error, Grant, Home, Result, Target, channels, resources::organizer};
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde::Serialize;

#[derive(Serialize)]
struct MemoryChange {
    id: i64,
    path: String,
    shared: bool,
    created_ms: i64,
    thread: Option<i64>,
    from: i64,
    through: i64,
    revision: i64,
    created: bool,
}

#[derive(Serialize)]
pub struct MemoryChanges {
    entries: Vec<MemoryChange>,
    next: Option<i64>,
    counts: channels::MemoryCounts,
    paused: Vec<i64>,
}

#[derive(Serialize)]
pub struct MemoryChangeDetail {
    #[serde(flatten)]
    change: MemoryChange,
    before: Option<String>,
    after: String,
    source: String,
    history: i64,
}

fn entry(r: &Row<'_>) -> rusqlite::Result<MemoryChange> {
    Ok(MemoryChange {
        id: r.get(0)?,
        path: r.get(1)?,
        shared: r.get(2)?,
        created_ms: r.get(3)?,
        thread: r.get(4)?,
        from: r.get(5)?,
        through: r.get(6)?,
        revision: r.get(7)?,
        created: r.get(8)?,
    })
}

fn cutoff(db: &Connection) -> Result<i64> {
    Ok(super::super::retention::clock(db)? - super::super::retention::WEEK_MS)
}

const LIMIT: usize = 20;
const FIELDS: &str = "SELECT u.id,i.name,i.owner IS NULL,u.created_ms,c.thread,
    u.first_seq,u.through_seq,u.revision,u.prior_revision IS NULL";
const LIVE: &str =
    " FROM res_memory_undo u JOIN res_items i ON i.id=u.item AND i.revision=u.revision
    JOIN chat_checkpoints c ON c.assistant=u.assistant AND c.through_seq=u.through_seq
    WHERE u.assistant=?1 AND u.created_ms>?2";

impl Home {
    pub fn memory_changes(
        &self,
        key: &Credential,
        target: &Target,
        before: Option<i64>,
    ) -> Result<MemoryChanges> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        let cutoff = cutoff(db)?;
        let mut entries = db
            .prepare_cached(&format!(
                "{FIELDS}{LIVE} AND u.id<?3 ORDER BY u.id DESC LIMIT ?4"
            ))?
            .query_map(
                params![
                    target.assistant,
                    cutoff,
                    before.unwrap_or(i64::MAX),
                    LIMIT as i64 + 1
                ],
                entry,
            )?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let next = if entries.len() > LIMIT {
            entries.pop();
            entries.last().map(|c| c.id)
        } else {
            None
        };
        Ok(MemoryChanges {
            entries,
            next,
            counts: channels::memory_counts(db, &target.assistant, cutoff)?,
            paused: db
                .prepare_cached(
                    "SELECT pending FROM chat_memory_progress
                 WHERE assistant=? AND dispatch IN ('unknown','partial') ORDER BY pending",
                )?
                .query_map([&target.assistant], |r| r.get(0))?
                .collect::<rusqlite::Result<_>>()?,
        })
    }

    pub fn retry_memory(&self, key: &Credential, target: &Target, through: i64) -> Result<()> {
        let state = self.state()?;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        if state.db.execute(
            "UPDATE chat_memory_progress SET dispatch=NULL
            WHERE assistant=? AND pending=? AND dispatch IN ('unknown','partial')",
            params![target.assistant, through],
        )? != 1
        {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub fn memory_change(
        &self,
        key: &Credential,
        target: &Target,
        id: i64,
    ) -> Result<MemoryChangeDetail> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        self.check_target(db, target)?;
        db.prepare_cached(&format!("{FIELDS},u.prior_body,i.body,
            (SELECT substr(content,1,200) FROM messages WHERE seq=u.first_seq AND assistant=u.assistant AND NOT reply),
            (SELECT history_epoch FROM assistants WHERE id=u.assistant){LIVE} AND u.id=?3"))?
            .query_row(params![target.assistant,cutoff(db)?,id],|r|Ok(MemoryChangeDetail {
                change:entry(r)?,before:r.get(9)?,after:r.get(10)?,source:r.get(11)?,history:r.get(12)?
            })).optional()?.ok_or(Error::Stale)
    }

    pub fn undo_memory(&self, key: &Credential, target: &Target, id: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, key)?;
        self.check_target(&tx, target)?;
        let (item, revision, prior): (String, i64, Option<String>) = tx
            .query_row(
                "SELECT item,revision,prior_body FROM res_memory_undo
             WHERE assistant=? AND id=? AND created_ms>?",
                params![target.assistant, id, cutoff(&tx)?],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        organizer::undo(&tx, &target.assistant, &item, revision, prior.as_deref())?;
        // The revision trigger (or item cascade for a creation) already
        // removed the before-image. No shadow write or cursor rewind.
        tx.commit()?;
        Ok(())
    }
}
