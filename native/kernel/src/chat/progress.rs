//! Read the visible turn without loading its question, tool payloads or receipts.
use super::compact::SummaryRejection;
use crate::{Credential, Error, Grant, Home, Phase, Result, Target};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;

#[derive(Serialize)]
pub struct TurnProgress {
    run: i64,
    pub phase: Phase,
    active: bool,
    manual: bool,
    batch: Option<i64>,
    input: Option<i64>,
    summarizing: bool,
    summary_pending: bool,
    input_token: Option<String>,
    delegation: Option<crate::channels::Approval>,
    failure: Option<Failure>,
    issue_id: Option<String>,
    issue_dismissed: bool,
}

#[derive(Serialize)]
pub struct Failure {
    model: String,
    summary: bool,
    status: Option<u16>,
    error: Option<String>,
    rejection: Option<SummaryRejection>,
}

impl Home {
    /// A queued successor or sibling has its own address and cannot take
    /// over an older view. The two cursors advance only at journal commits.
    pub fn turn_progress(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
        thread: Option<i64>,
    ) -> Result<TurnProgress> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let mut query = state.db.prepare_cached(
            "SELECT r.phase,t.manual_epoch IS NOT NULL,
                (SELECT max(batch) FROM chat_batches WHERE run=r.id),
                (SELECT max(position) FROM chat_inputs WHERE run=r.id),
                EXISTS(SELECT 1 FROM chat_operations WHERE run=r.id AND kind='summary' AND outcome='sent')
             FROM runs r JOIN chat_turns t ON t.run=r.id
             WHERE r.id=?1 AND r.assistant=?2 AND r.scope=(?3 IS NOT NULL)
               AND (?3 IS NULL OR EXISTS (
                   SELECT 1 FROM ch_work_turns w WHERE w.run=?1 AND w.thread=?3))",
        )?;
        let mut view = query
            .query_row(params![run, target.assistant, thread], |r| {
                let phase = r.get(0)?;
                Ok(TurnProgress {
                    run,
                    phase,
                    active: matches!(phase, Phase::Accepted | Phase::Requesting | Phase::Stopping),
                    manual: r.get(1)?,
                    batch: r.get(2)?,
                    input: r.get(3)?,
                    summarizing: r.get(4)?,
                    summary_pending: state.compression.blocked.get(&target.assistant) == Some(&run),
                    delegation: None,
                    failure: None,
                    issue_id: None,
                    issue_dismissed: false,
                    input_token: if phase == Phase::Requesting {
                        state.inputs.get(&run).and_then(super::input::Window::token)
                    } else {
                        None
                    },
                })
            })
            .optional()?
            .ok_or(Error::Missing)?;
        drop(query);
        if view.phase == Phase::Requesting && thread.is_none() {
            view.delegation = crate::channels::delegation_review(&state.db, run)?;
        }
        if matches!(
            view.phase,
            Phase::Failed
                | Phase::Unconfirmed
                | Phase::Interrupted
                | Phase::Unchanged
                | Phase::Compacted
                | Phase::Answered
        ) {
            // A successful retry supersedes the earlier error. An answered
            // question can still have a failed, optional catch-up summary.
            view.failure = state
                .db
                .prepare_cached(
                    "SELECT l.model,o.kind='summary',l.status,l.provider_error,o.summary_rejection
                 FROM chat_operations o JOIN request_log l ON l.op=o.id
                 WHERE o.rowid=(SELECT max(rowid) FROM chat_operations WHERE run=?1
                    AND (?2=0 OR kind='summary'))
                 AND (o.outcome IN ('failed','unknown') OR o.summary_rejection IS NOT NULL)",
                )?
                .query_row(params![run, view.phase == Phase::Answered], |r| {
                    Ok(Failure {
                        model: r.get(0)?,
                        summary: r.get(1)?,
                        status: r.get(2)?,
                        error: r.get(3)?,
                        rejection: r.get(4)?,
                    })
                })
                .optional()?;
        }
        if view.failure.is_some()
            || matches!(
                view.phase,
                Phase::Failed | Phase::Interrupted | Phase::Unconfirmed | Phase::Unchanged
            )
        {
            let last: Option<String> = state.db.query_row(
                "SELECT (SELECT id FROM chat_operations WHERE run=? ORDER BY rowid DESC LIMIT 1)",
                [run],
                |row| row.get(0),
            )?;
            // A retry in the same run owns a different operation. A dismissal
            // only affects presentation, never the operation or its receipt.
            let token = crate::digest(
                format!(
                    "{run}:{}:{}",
                    view.phase as i64,
                    last.as_deref().unwrap_or("")
                )
                .as_bytes(),
            );
            let address = thread
                .map(crate::outbox::work_address)
                .unwrap_or_else(|| target.assistant.clone());
            view.issue_dismissed = state
                .device(self)?
                .prepare_cached("SELECT 1 FROM chat_display WHERE address=? AND dismissed_issue=?")?
                .exists(params![address, token])?;
            view.issue_id = Some(token);
        }
        Ok(view)
    }

    pub fn dismiss_turn_issue(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
        thread: Option<i64>,
        issue: &str,
    ) -> Result<()> {
        let turn = self.turn_progress(owner, target, run, thread)?;
        if turn.issue_id.as_deref() != Some(issue) {
            return Err(Error::Stale);
        }
        let mut state = self.state()?;
        self.check_target(&state.db, target)?;
        let address = thread
            .map(crate::outbox::work_address)
            .unwrap_or_else(|| target.assistant.clone());
        state.device(self)?.execute(
            "INSERT INTO chat_display(address,dismissed_issue) VALUES(?,?)
             ON CONFLICT(address) DO UPDATE SET dismissed_issue=excluded.dismissed_issue",
            params![address, issue],
        )?;
        Ok(())
    }
}
