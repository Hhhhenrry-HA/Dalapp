//! The journal is the clock. A due hint has no authority to charge for a
//! model request: repeat the identity and idle checks after measuring it.
use super::{ContextMeter, selection};
use crate::{Credential, Error, Grant, Home, Ready, Result, Target, home::Inner, work};
use rusqlite::{Connection, OptionalExtension, params};

const QUIET_MS: i64 = 5 * 60 * 1000;
// The inline namespace already rejects owner-supplied request keys. A normal
// notification reply uses only a decimal run id after the colon.
pub(crate) const IDLE_PATTERN: &str = "inline:idle:*";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct IdleJob {
    pub target: Target,
    pub due: i64,
    seq: i64,
    history: i64,
    selection: i64,
    service: String,
    revision: i64,
    policy: i64,
    through: i64,
}

pub(super) fn is_idle(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare_cached(
            "SELECT 1 FROM runs r JOIN chat_turns t ON t.run=r.id
        WHERE r.id=?1 AND r.scope=0 AND t.manual_epoch IS NOT NULL AND r.request GLOB ?2",
        )?
        .exists(params![run, IDLE_PATTERN])?)
}

// At most one private turn, its own inputs and its own operation receipts.
// The bounded device request log can be cleared; an answer carries its own
// commit time and a live host also knows when an interrupted run ended.
fn last(state: &Inner, who: &str, before: i64) -> Result<Option<(i64, i64)>> {
    let latest = state.db.prepare_cached(
        "SELECT q.seq,max(q.created_ms,coalesce(a.created_ms,0),
            coalesce((SELECT created_ms FROM chat_inputs WHERE run=q.run ORDER BY position DESC LIMIT 1),0),
            coalesce((SELECT created_ms FROM chat_batches WHERE run=q.run ORDER BY batch DESC LIMIT 1),0),
            coalesce((SELECT max(l.created+coalesce(l.duration,0)) FROM chat_operations o
                CROSS JOIN request_log l ON l.op=o.id WHERE o.run=q.run),0))
         FROM messages q LEFT JOIN chat_answers a ON a.run=q.run
         WHERE q.seq=(SELECT position FROM private_order WHERE owner=?1 AND position<?2
                      ORDER BY position DESC LIMIT 1) AND q.assistant=?1 AND q.reply=0"
    )?.query_row(params![who,before], |r|Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?))).optional()?;
    let ended = state.last_finished.get(who).copied().unwrap_or_default();
    Ok(latest.map(|(seq, at)| (seq, at.max(ended))))
}

fn boundary(db: &Connection, who: &str) -> Result<(i64, i64)> {
    Ok(db
        .prepare_cached(
            "SELECT through_seq,created_ms FROM chat_checkpoints
        WHERE assistant=? AND thread IS NULL ORDER BY through_seq DESC LIMIT 1",
        )?
        .query_row([who], |r| Ok((r.get(0)?, r.get(1)?)))
        .optional()?
        .unwrap_or_default())
}

fn candidate(home: &Home, state: &Inner, who: &str) -> Result<Option<IdleJob>> {
    let db = &state.db;
    let Some((seq, at)) = last(state, who, i64::MAX)? else {
        return Ok(None);
    };
    let (policy, _, history) = super::conditions(db, who)?;
    let Some((selected, service, revision)) = db
        .prepare_cached(
            "SELECT s.revision,s.service,c.revision FROM chat_selection s
             JOIN chat_services c ON c.id=s.service WHERE s.assistant=?",
        )?
        .query_row([who], |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)))
        .optional()?
    else {
        return Ok(None);
    };
    let (through, marked) = boundary(db, who)?;
    if through >= seq {
        return Ok(None);
    }
    match work::idle(db, who) {
        Err(Error::Busy) => return Ok(None),
        result => result?,
    }
    Ok(Some(IdleJob {
        target: Target {
            home: home.id.clone(),
            assistant: who.into(),
        },
        due: at.max(marked).saturating_add(QUIET_MS),
        seq,
        history,
        policy,
        selection: selected,
        service,
        revision,
        through,
    }))
}

/// A new question resets the clock, so inspect its predecessor, using the
/// admission time rather than time spent waiting for the first model call.
pub(super) fn catch_up(home: &Home, run: i64) -> Result<bool> {
    let state = home.state()?;
    let db = &state.db;
    let Some((who, seq, at)) = db
        .prepare_cached(
            "SELECT q.assistant,q.seq,q.created_ms FROM messages q
         JOIN runs r ON r.id=q.run JOIN grants g ON g.id=r.origin
         JOIN chat_turns t ON t.run=q.run
         WHERE q.run=? AND q.reply=0 AND r.scope=0 AND g.scope='owner' AND t.replaces IS NULL
           AND NOT EXISTS (SELECT 1 FROM chat_operations WHERE run=q.run)",
        )?
        .query_row([run], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, i64>(1)?,
                r.get::<_, i64>(2)?,
            ))
        })
        .optional()?
    else {
        return Ok(false);
    };
    let Some((previous, last_at)) = last(&state, &who, seq)? else {
        return Ok(false);
    };
    let (through, marked) = boundary(db, &who)?;
    Ok(through < previous && at.saturating_sub(last_at.max(marked)) >= QUIET_MS)
}

// An unavailable summary connection is not a measured window. A configuration
// change should be enough to make this same window eligible again.
fn available(
    db: &Connection,
    choice: &super::CompactionChoice,
    installed: &[(&str, i64)],
) -> Result<Option<super::CompactionPolicy>> {
    if choice.percent == 0 {
        return Ok(None);
    }
    match choice.resolve(db) {
        Ok(policy)
            if policy
                .summary
                .as_ref()
                .is_none_or(|t| installed.contains(&(t.service.as_str(), t.revision))) =>
        {
            Ok(Some(policy))
        }
        Ok(_) | Err(Error::Missing | Error::Conflict) => Ok(None),
        Err(e) => Err(e),
    }
}

impl Home {
    pub fn note_finished(&self, key: &Credential, target: &Target, at: i64) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        if target.home != self.id {
            return Err(Error::Denied);
        }
        if state
            .db
            .prepare_cached("SELECT 1 FROM active_contacts WHERE id=?")?
            .exists([&target.assistant])?
        {
            state.last_finished.insert(target.assistant.clone(), at);
        }
        Ok(())
    }

    /// One cheap seek per selected assistant, no transcript or tool loading
    /// until the first eligible deadline. The host excludes in-flight jobs.
    pub fn next_idle(
        &self,
        key: &Credential,
        installed: &[(&str, i64)],
        skip: impl Fn(&IdleJob) -> bool,
    ) -> Result<Option<IdleJob>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        let choice = super::preference(state.device(self)?)?;
        if available(&state.db, &choice, installed)?.is_none() {
            return Ok(None);
        }
        let db = &state.db;
        let mut stmt = db.prepare_cached(
            "SELECT a.id FROM chat_selection s JOIN active_contacts a ON a.id=s.assistant
             WHERE s.service IS NOT NULL ORDER BY a.id",
        )?;
        let mut next: Option<IdleJob> = None;
        for id in stmt.query_map([], |r| r.get::<_, String>(0))? {
            if let Some(item) = candidate(self, &state, &id?)?
                && installed.contains(&(item.service.as_str(), item.revision))
                && !skip(&item)
                && next.as_ref().is_none_or(|other| item.due < other.due)
            {
                next = Some(item);
            }
        }
        Ok(next)
    }

    /// Only the maintenance lane consumes this receipt. An ordinary worker
    /// must never race the host and dispatch the same summary a second time.
    pub fn claim_idle(
        &self,
        key: &Credential,
        job: &IdleJob,
        now: i64,
        installed: &[(&str, i64)],
        meter: &ContextMeter<'_>,
    ) -> Result<Option<Ready>> {
        if job.due > now {
            return Err(Error::Stale);
        }
        let Some(reading) = self.context_reading(
            key,
            &job.target,
            None,
            crate::inbox::Draft {
                text: String::new(),
                files: vec![],
                group: None,
            },
            None,
            meter,
        )?
        else {
            return Err(Error::Stale);
        };
        let mut state = self.state()?;
        let who = &job.target.assistant;
        Grant::owner(&state.db, key)?;
        self.check_target(&state.db, &job.target)?;
        if candidate(self, &state, who)?.as_ref() != Some(job) {
            return Err(Error::Stale);
        }
        let main = selection(&state.db, who)?.ok_or(Error::Stale)?;
        if !state.compression.due(who, &main.model, reading.units()) {
            return Ok(None);
        }
        let choice = super::preference(state.device(self)?)?;
        if !installed.contains(&(job.service.as_str(), job.revision)) {
            return Err(Error::Stale);
        }
        let tx = state.db.transaction()?;
        let policy = available(&tx, &choice, installed)?.ok_or(Error::Stale)?;
        let actor = Grant::for_assistant(&tx, key, who)?;
        let prefix = IDLE_PATTERN.trim_end_matches('*');
        let request = format!("{prefix}{}", crate::unique()?);
        let run = work::reserve_run(&tx, who, actor.id, &request, None, false)?;
        super::bind_turn(&tx, who, run, true)?;
        choice.bind(&tx, run)?;
        tx.execute(
            "UPDATE chat_turns SET manual_epoch=? WHERE run=?",
            params![job.history, run],
        )?;
        tx.commit()?;
        Ok(Some(Ready {
            run,
            target: job.target.clone(),
            service: main.service,
            revision: job.revision,
            recipient: crate::resources::Audience::Private,
            compaction: Some(policy),
        }))
    }
}
