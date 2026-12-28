//! Questions and committed answer versions. Selecting a version is not undoing its effects.
use super::services;
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, work};
use rusqlite::{Connection, OptionalExtension, params};

#[derive(Debug, Clone, PartialEq, Eq, serde::Serialize)]
pub struct AnswerVersion {
    pub run: i64,
    pub question: String,
    /// None is the archived wording of a previously unanswered question, not a selectable answer.
    pub answer: Option<String>,
    pub current: bool,
}

pub(crate) fn invalidate(db: &Connection, assistant: &str, rewrite: bool) -> Result<()> {
    db.execute(
        "UPDATE assistants SET history_epoch=history_epoch+1 WHERE id=?",
        [assistant],
    )?;
    if rewrite {
        db.execute(
            "DELETE FROM chat_checkpoints WHERE assistant=?",
            [assistant],
        )?;
    }
    Ok(())
}

fn last_question(db: &Connection, assistant: &str) -> Result<(i64, i64)> {
    db.query_row("SELECT root,run FROM chat_history WHERE assistant=? AND root IS NOT NULL ORDER BY seq DESC LIMIT 1",
        [assistant],|r|Ok((r.get(0)?,r.get(1)?))).optional()?.ok_or(Error::Missing)
}

fn may_replace(db: &Connection, assistant: &str, current: i64) -> Result<i64> {
    let (root, tail) = last_question(db, assistant)?;
    if tail!=current || !db.prepare("SELECT 1 FROM chat_turns t JOIN runs r ON r.id=t.root JOIN grants g ON g.id=r.origin WHERE t.run=? AND t.current=1 AND g.scope='owner'")?.exists([current])? {
        return Err(Error::Stale);
    }
    let mut versions = db.prepare("SELECT run FROM chat_turns WHERE root=?")?;
    for version in versions.query_map([root], |r| r.get::<_, i64>(0))? {
        if crate::channels::has_handoff(db, version?)? {
            return Err(Error::Denied);
        }
    }
    Ok(root)
}

pub(super) fn activate(
    db: &Connection,
    assistant: &str,
    run: i64,
    base: Option<i64>,
) -> Result<()> {
    if let Some(previous) = base {
        let root = may_replace(db, assistant, previous)?;
        db.execute("UPDATE chat_turns SET current=0 WHERE run=?", [previous])?;
        if db.execute(
            "UPDATE chat_turns SET current=1 WHERE run=? AND root=?",
            params![run, root],
        )? != 1
        {
            return Err(Error::Stale);
        }
    }
    invalidate(db, assistant, base.is_some())
}

// One run can fail more than once. A decision belongs to the exact failed
// dispatch the owner saw, not to whichever step next happens to fail.
fn next_model_step(db: &Connection, assistant: &str, run: i64) -> Result<String> {
    work::idle(db, assistant)?;
    let revision = services::selection(db, assistant)?
        .ok_or(Error::Stale)?
        .revision;
    let current = last_question(db, assistant)?.1;
    let epoch = super::history::epoch(db, assistant)?;
    let operation = db.query_row(
        "SELECT r.operation FROM chat_turns c JOIN runs r ON r.id=c.run
         JOIN assistants a ON a.id=r.assistant JOIN chat_operations o ON o.run=r.id AND o.id=r.operation
         WHERE c.run=?1 AND c.selection=?2 AND coalesce(c.based_on,c.run)=?3
         AND r.assistant=?4 AND c.resume_epoch=?5 AND r.phase=?6 AND r.policy=a.policy
         AND o.kind='model' AND o.outcome='failed'
         AND r.id=(SELECT max(id) FROM runs WHERE assistant=?4 AND scope=0)
         AND NOT EXISTS (SELECT 1 FROM chat_operations WHERE run=?1 AND outcome IN ('unknown','sent'))",
        params![run,revision,current,assistant,epoch,Phase::Failed], |r| r.get(0),
    ).optional()?.ok_or(Error::Stale)?;
    crate::resources::settled(db, run)?;
    super::runner::check_resources(db, assistant, run)?;
    Ok(operation)
}

impl Home {
    /// `edit=None` re-answers the current question. The caller supplies the exact
    /// visible version; the old one stays visible until the candidate commits.
    pub fn replace_question(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        request: &str,
        edit: Option<&str>,
    ) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        if request.trim().is_empty()
            || request.starts_with(crate::work::INLINE_PREFIX)
            || request.len() > 128
            || edit.is_some_and(|s| s.trim().is_empty() || s.len() > 65536)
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
            let same=tx.prepare("SELECT 1 FROM chat_turns t JOIN messages m ON m.run=t.run WHERE t.run=? AND t.based_on=? AND m.assistant=? AND t.edited=? AND (? IS NULL OR m.content=?)")?
                .exists(params![id,expected,assistant,edit.is_some(),edit,edit])?;
            return if same { Ok(id) } else { Err(Error::Conflict) };
        }
        let root = may_replace(&tx, assistant, expected)?;
        let (question,base):(String,Option<i64>)=tx.query_row("SELECT m.content,r.base_run FROM runs r JOIN messages m ON m.run=r.id WHERE r.id=? AND m.reply=0",[expected],|r|Ok((r.get(0)?,r.get(1)?)))?;
        let run = work::admit(
            &tx,
            assistant,
            actor.id,
            request,
            edit.unwrap_or(&question),
            base,
            false,
        )?;
        if tx.execute(
            "UPDATE chat_turns SET current=0,root=?,based_on=?,edited=? WHERE run=?",
            params![root, expected, edit.is_some(), run],
        )? != 1
        {
            return Err(Error::Missing);
        }
        tx.commit()?;
        Ok(run)
    }

    pub fn answer_versions(
        &self,
        owner: &Credential,
        target: &Target,
        root: i64,
    ) -> Result<Vec<AnswerVersion>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let mut stmt=state.db.prepare("SELECT run,question,answer,current FROM chat_archived_versions WHERE root=? AND assistant=? ORDER BY run")?;
        let result = stmt
            .query_map(params![root, target.assistant], |r| {
                Ok(AnswerVersion {
                    run: r.get(0)?,
                    question: r.get(1)?,
                    answer: r.get(2)?,
                    current: r.get(3)?,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(result)
    }

    pub fn choose_answer(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        version: i64,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        work::idle(&tx, &target.assistant)?;
        if !tx
            .prepare("SELECT 1 FROM chat_answers WHERE run=?")?
            .exists([version])?
        {
            return Err(Error::Missing);
        }
        activate(&tx, &target.assistant, version, Some(expected))?;
        tx.commit()?;
        Ok(())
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
        tx.execute("UPDATE chat_turns SET resume_epoch=NULL WHERE run=?", [run])?;
        work::transition(&tx, run, Phase::Failed, Phase::Accepted)?;
        tx.commit()?;
        Ok(())
    }

    /// Remove all versions together. The request tombstone cannot be submitted again.
    pub fn forget_question(&self, owner: &Credential, target: &Target, root: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        work::idle(&tx, &target.assistant)?;
        let ids=tx.prepare("SELECT c.run FROM chat_turns c JOIN runs r ON r.id=c.run WHERE r.assistant=? AND r.scope=0 AND c.root=? ORDER BY c.run DESC")?
            .query_map(params![target.assistant,root],|r|r.get::<_,i64>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
        if ids.is_empty() {
            return Err(Error::Missing);
        }
        for run in ids {
            if crate::channels::has_handoff(&tx, run)? {
                return Err(Error::Busy);
            }
            work::forget_run(&tx, run)?;
        }
        invalidate(&tx, &target.assistant, true)?;
        tx.commit()?;
        Ok(())
    }
}
