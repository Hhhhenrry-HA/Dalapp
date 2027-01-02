//! One mutable private question, its current attempt, and explicit continuation.
use super::services;
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, work};
use rusqlite::{Connection, OptionalExtension, params};

#[derive(serde::Serialize, Debug, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Seen {
    pub selection: i64,
    pub policy: i64,
    pub history: i64,
    pub compaction: Option<super::CompactionChoice>,
}

#[derive(serde::Serialize)]
pub struct ReplacementReceipt {
    pub run: i64,
}

impl Seen {
    pub(crate) fn check(&self, db: &Connection, assistant: &str) -> Result<()> {
        let (policy, _, history) = super::conditions(db, assistant)?;
        let selection = services::selection(db, assistant)?
            .ok_or(Error::Missing)?
            .revision;
        if (selection, policy, history) != (self.selection, self.policy, self.history) {
            return Err(Error::Stale);
        }
        Ok(())
    }
}

pub(crate) fn invalidate(db: &Connection, assistant: &str) -> Result<()> {
    db.execute(
        "UPDATE assistants SET history_epoch=history_epoch+1 WHERE id=?",
        [assistant],
    )?;
    Ok(())
}

fn last_question(db: &Connection, assistant: &str) -> Result<(i64, i64)> {
    db.query_row("SELECT root,run FROM private_page WHERE owner=? AND root IS NOT NULL ORDER BY position DESC LIMIT 1",
        [assistant],|r|Ok((r.get(0)?,r.get(1)?))).optional()?.ok_or(Error::Missing)
}

pub(super) fn may_replace(db: &Connection, assistant: &str, current: i64) -> Result<i64> {
    let (root, tail) = last_question(db, assistant)?;
    if tail != current {
        return Err(Error::Stale);
    }
    let phase = db
        .query_row(
            "SELECT r.phase FROM chat_turns t JOIN runs r ON r.id=t.run JOIN grants g ON g.id=r.origin
             WHERE t.run=? AND g.scope='owner'",
            [current],
            |r| r.get::<_, Phase>(0),
        )
        .optional()?
        .ok_or(Error::Stale)?;
    // A replacement discards the old operation log. Ending the wait for a
    // private model response did not authorize deleting or re-buying it.
    if crate::channels::has_handoff(db, current)?
        || (phase == Phase::Stopped && super::effects::unsettled(db, current)?)
    {
        return Err(Error::Denied);
    }
    Ok(root)
}

// One run can fail more than once. A decision belongs to the exact failed
// dispatch the owner saw, not to whichever step next happens to fail.
fn next_model_step(db: &Connection, assistant: &str, run: i64) -> Result<String> {
    work::idle(db, assistant)?;
    // Background compression has its own receipt, but it never supersedes
    // the owner's failed turn. Use the same head as the private timeline.
    if work::latest_private(db, assistant)? != Some(run) || super::effects::unsettled(db, run)? {
        return Err(Error::Stale);
    }
    let revision = services::selection(db, assistant)?
        .ok_or(Error::Stale)?
        .revision;
    let current = last_question(db, assistant)?.1;
    let epoch = super::history::epoch(db, assistant)?;
    let operation = db.query_row(
        "SELECT r.operation FROM chat_turns c JOIN runs r ON r.id=c.run
         JOIN assistants a ON a.id=r.assistant JOIN chat_operations o ON o.run=r.id AND o.id=r.operation
         WHERE c.run=?1 AND c.selection=?2 AND c.run=?3
         AND r.assistant=?4 AND c.resume_epoch=?5 AND r.phase=?6 AND r.policy=a.policy
         AND o.kind='model' AND o.outcome='failed'",
        params![run,revision,current,assistant,epoch,Phase::Failed], |r| r.get(0),
    ).optional()?.ok_or(Error::Stale)?;
    crate::resources::settled(db, run)?;
    super::runner::check_resources(db, assistant, run)?;
    Ok(operation)
}

impl Home {
    /// Replace the visible attempt and commit the owner's wording before
    /// dispatch. A stopped, refused or interrupted generation stays here.
    pub fn replace_question(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        request: &str,
        edit: Option<&str>,
    ) -> Result<i64> {
        self.replace(owner, target, expected, request, edit, None)
    }

    pub fn prepare_replacement(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        request: &str,
        edit: Option<&str>,
        seen: &Seen,
    ) -> Result<i64> {
        self.replace(owner, target, expected, request, edit, Some(seen))
    }

    fn replace(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        request: &str,
        edit: Option<&str>,
        seen: Option<&Seen>,
    ) -> Result<i64> {
        let mut state = self.state()?;
        if super::input::reserved(&state, request)? {
            Grant::owner(&state.db, owner)?;
            return Err(Error::Conflict);
        }
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        if request.trim().is_empty()
            || request.starts_with(crate::work::INLINE_PREFIX)
            || request.len() > 128
            || edit.is_some_and(|s| s.len() > 65536)
        {
            return Err(Error::Invalid);
        }
        let assistant = &target.assistant;
        let actor = Grant::for_assistant(&tx, owner, assistant)?;
        if let Some(id) = tx
            .query_row(
                "SELECT id FROM runs WHERE origin=? AND request=? AND scope=0",
                params![actor.id, request],
                |r| r.get::<_, i64>(0),
            )
            .optional()?
        {
            let same=tx.prepare("SELECT 1 FROM chat_turns t JOIN messages m ON m.run=t.run WHERE t.run=? AND t.replaces=? AND m.assistant=? AND t.edited=? AND (? IS NULL OR m.content=?)")?
                .exists(params![id,expected,assistant,edit.is_some(),edit,edit])?;
            return if same { Ok(id) } else { Err(Error::Conflict) };
        }
        work::idle(&tx, assistant)?;
        if let Some(seen) = seen {
            seen.check(&tx, assistant)?;
        }
        let root = may_replace(&tx, assistant, expected)?;
        if edit.is_some_and(|s|s.trim().is_empty()) && !tx.prepare_cached(
            "SELECT 1 FROM chat_attachments f JOIN messages q ON q.seq=f.question WHERE q.run=? AND f.addition IS NULL"
        )?.exists([expected])?{return Err(Error::Invalid);}
        let base = tx.query_row("SELECT base_run FROM runs WHERE id=?", [expected], |r| {
            r.get(0)
        })?;
        let run = work::reserve_run(&tx, assistant, actor.id, request, base, false)?;
        // The question row survives a retry. Retain its receipt only if the
        // original question text survives; the superseded answer never does.
        tx.execute(
            "DELETE FROM chat_translations WHERE question IN (SELECT seq FROM messages WHERE run=?1)
             AND (line<>'question' OR (?2 IS NOT NULL AND ?2<>(SELECT content FROM messages WHERE seq=question)))",
            params![expected, edit],
        )?;
        // Keep the question's row, pin, timestamp and position. No answer or
        // tool batch migrates. Editing this bubble does not edit later USER lines.
        if tx.execute(
            "UPDATE messages SET run=?1,content=coalesce(?2,content)
             WHERE run=?3 AND assistant=?4 AND reply=0",
            params![run, edit, expected, assistant],
        )? != 1
        {
            return Err(Error::Stale);
        }
        tx.execute(
            "UPDATE chat_inputs SET run=?,after_batch=0,fragment=NULL WHERE run=? AND content IS NOT NULL",
            params![run,expected],
        )?;
        work::forget_run(&tx, expected)?;
        super::bind_turn(&tx, assistant, run, true)?;
        if let Some(choice) = seen.and_then(|s| s.compaction.as_ref()) {
            choice.bind(&tx, run)?;
        }
        tx.execute(
            "UPDATE chat_turns SET root=?,replaces=?,edited=? WHERE run=?",
            params![root, expected, edit.is_some(), run],
        )?;
        invalidate(&tx, assistant)?;
        if seen.is_some() {
            work::transition(&tx, run, Phase::Accepted, Phase::Prepared)?;
        }
        tx.commit()?;
        Ok(run)
    }

    /// A late service callback can only start its own prepared attempt once.
    pub fn start_prepared(&self, owner: &Credential, target: &Target, run: i64) -> Result<()> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        if last_question(db, &target.assistant)?.1 != run {
            return Err(Error::Stale);
        }
        work::transition(db, run, Phase::Prepared, Phase::Accepted)
    }

    /// A read-only hint. Only the write transaction can consume this step.
    pub fn resume_step(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
    ) -> Result<Option<String>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        match next_model_step(&state.db, &target.assistant, run) {
            Ok(step) => Ok(Some(step)),
            Err(Error::Busy | Error::Stale | Error::Missing | Error::Unconfirmed) => Ok(None),
            Err(error) => Err(error),
        }
    }

    /// Resume the exact next model step. A stopped, unconfirmed or superseded
    /// generation cannot be treated as a fresh answer or an implicit tool retry.
    pub fn resume_model(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
        step: &str,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        if next_model_step(&tx, &target.assistant, run)? != step {
            return Err(Error::Stale);
        }
        super::history::batch_messages(&tx, run)?;
        tx.execute(
            "UPDATE chat_turns SET resume_epoch=NULL,partial=NULL,partial_reasoning=NULL WHERE run=?",
            [run],
        )?;
        work::transition(&tx, run, Phase::Failed, Phase::Accepted)?;
        tx.commit()?;
        Ok(())
    }

    /// An empty checkpoint is a topic boundary. It never mutates the
    /// journal, the indexes, an existing memory or its organization cursor.
    pub fn new_topic(&self, owner: &Credential, target: &Target, revision: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        let who = &target.assistant;
        work::idle(&tx, who)?;
        if super::history::epoch(&tx, who)? != revision {
            return Err(Error::Stale);
        }
        let through = tx
            .query_row(
                "SELECT position FROM private_page WHERE owner=? ORDER BY position DESC LIMIT 1",
                [who],
                |row| row.get::<_, i64>(0),
            )
            .optional()?;
        if let Some(seq) = through {
            let changed = tx.execute(
                "INSERT INTO chat_checkpoints(assistant,thread,through_seq,summary)
                 VALUES(?1,NULL,?2,'') ON CONFLICT(assistant,through_seq) DO UPDATE SET
                 summary='',created_ms=excluded.created_ms WHERE thread IS NULL AND summary!=''",
                params![who, seq],
            )?;
            if changed == 1 {
                invalidate(&tx, who)?;
            }
        }
        tx.commit()?;
        state.compression.reset(who);
        Ok(())
    }

    /// The confirmation applies only to the displayed private transcript.
    /// Delete in one transaction without materializing the history in RAM.
    pub fn clear_private(&self, owner: &Credential, target: &Target, revision: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        let who = &target.assistant;
        work::idle(&tx, who)?;
        if super::history::epoch(&tx, who)? != revision {
            return Err(Error::Stale);
        }
        // Projects and scoped journals own independent artifacts. Never
        // mistake an imported document delivery for a regular chat attempt.
        let mut before = i64::MAX;
        loop {
            let Some((seq,run))=tx.query_row(
                "SELECT position,run FROM private_page WHERE owner=? AND position<? AND run IS NOT NULL ORDER BY position DESC LIMIT 1",
                params![who,before],|r| Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?))
            ).optional()? else {break};
            if crate::channels::has_handoff(&tx, run)? || work::phase(&tx, run)? == Phase::Delivered
            {
                return Err(Error::Busy);
            }
            work::forget_run(&tx, run)?;
            before = seq;
        }
        tx.execute(
            "DELETE FROM messages WHERE assistant=? AND run IS NULL",
            [who],
        )?;
        let manual = tx
            .prepare(
                "SELECT t.run FROM chat_turns t JOIN runs r ON r.id=t.run
             WHERE t.manual_epoch IS NOT NULL AND r.scope=0 AND r.assistant=?",
            )?
            .query_map([who], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        for run in manual {
            work::forget_run(&tx, run)?;
        }
        invalidate(&tx, who)?;
        tx.commit()?;
        state.compression.reset(who);
        state.last_finished.remove(who);
        Ok(())
    }

    /// Remove the sole current attempt. The request tombstone cannot be submitted again.
    pub fn forget_question(&self, owner: &Credential, target: &Target, root: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        work::idle(&tx, &target.assistant)?;
        let run = tx
            .query_row(
                "SELECT c.run FROM chat_turns c JOIN runs r ON r.id=c.run
             WHERE r.assistant=? AND r.scope=0 AND c.root=? AND c.manual_epoch IS NULL",
                params![target.assistant, root],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Missing)?;
        if crate::channels::has_handoff(&tx, run)? {
            return Err(Error::Busy);
        }
        work::forget_run(&tx, run)?;
        invalidate(&tx, &target.assistant)?;
        tx.commit()?;
        Ok(())
    }
}
