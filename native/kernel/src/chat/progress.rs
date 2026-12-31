//! Read the visible turn without loading its question, tool payloads or receipts.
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
}

#[derive(Serialize)]
struct Failure {
    model: String,
    summary: bool,
    status: Option<u16>,
    error: Option<String>,
    rejection: Option<String>,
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
        let state = self.state()?;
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
                    input_token: if phase == Phase::Requesting {
                        state.inputs.get(&run).and_then(super::input::Window::token)
                    } else {
                        None
                    },
                })
            })
            .optional()?
            .ok_or(Error::Missing)?;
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
        Ok(view)
    }
}
