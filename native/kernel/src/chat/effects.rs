//! One durable dispatch identity per external operation. A lost response is not
//! a failed operation and cannot be retried by pressing a different chat button.
use super::runner::Active;
use crate::{Credential, Error, Grant, Home, Phase, Result, resources, unique, work};
use rusqlite::{Connection, OptionalExtension, params};

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub enum Outcome {
    Sent,
    Confirmed,
    Failed,
    Unknown,
    Reconciled,
    /// The owner replaced this in-flight generation with new input. Its
    /// transport was interrupted; this makes no assertion about billing.
    Superseded,
}
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Operation {
    pub id: String,
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub summary: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub summary_usage: Option<super::Usage>,
    pub call: Option<String>,
    pub outcome: Outcome,
    pub receipt: Option<String>,
}

/// Only the first outstanding effect can be acknowledged from this view.
/// Never send prior receipts or model replay data to a confirmation dialog.
#[derive(serde::Serialize)]
pub struct PendingReceipt {
    run: i64,
    id: String,
    call: Option<String>,
    summary: bool,
    question: String,
    forwarded: bool,
    can_end: bool,
}

pub(super) fn dispatch(home: &Home, active: &Active, call: Option<&str>) -> Result<Option<String>> {
    let mut state = home.state()?;
    if call.is_none() && active.changed(&state) {
        return Ok(None);
    }
    let tx = state.db.transaction()?;
    active.check(&tx)?;
    super::runner::check_resources(&tx, &active.target.assistant, active.run)?;
    let op = unique()?;
    if call.is_none() {
        tx.execute(
            "UPDATE runs SET operation=?,model_receipt=NULL WHERE id=?",
            params![op, active.run],
        )?;
    }
    let kind = if call.is_some() { "tool" } else { "model" };
    tx.execute(
        "INSERT INTO chat_operations(id,run,kind,call_id,outcome) VALUES (?,?,?,?,'sent')",
        params![op, active.run, kind, call],
    )?;
    if call.is_none() {
        super::diagnostics::begin(&tx, &op, &active.chosen)?;
    }
    tx.commit()?;
    if call.is_none()
        && let Some(window) = state.inputs.get_mut(&active.run)
    {
        window.begin_read();
    }
    Ok(Some(op))
}

pub(super) fn supersede(
    home: &Home,
    active: &Active,
    op: &str,
    report: super::diagnostics::Report,
) -> Result<()> {
    let mut state = home.state()?;
    active.check(&state.db)?;
    if !active.changed(&state) {
        return Err(Error::Stale);
    }
    let tx = state.db.transaction()?;
    if tx.execute(
        "UPDATE chat_operations SET outcome='superseded' WHERE run=? AND id=? AND kind='model' AND outcome='sent'",
        params![active.run,op],
    )?!=1 { return Err(Error::Stale); }
    report.save(&tx, op, active.run, false)?;
    Ok(tx.commit()?)
}

pub(crate) fn valid_receipt(value: &str) -> bool {
    !value.trim().is_empty() && value.len() <= 512 && !value.chars().any(char::is_control)
}

/// Receipt and failure facts must survive even if a callback stopped the work or
/// invalidated the selection. Only subsequent work is subject to the new state.
pub(super) fn record(home: &Home, active: &Active, op: &str, result: Result<&str>) -> Result<()> {
    settle(home, active, op, result, None)
}

pub(super) fn record_model(
    home: &Home,
    active: &Active,
    op: &str,
    result: Result<&str>,
    report: super::diagnostics::Report,
    summary: bool,
) -> Result<()> {
    settle(home, active, op, result, Some((report, summary)))
}

fn settle(
    home: &Home,
    active: &Active,
    op: &str,
    result: Result<&str>,
    metrics: Option<(super::diagnostics::Report, bool)>,
) -> Result<()> {
    let mut state = home.state()?;
    let tx = state.db.transaction()?;
    let (outcome, receipt, err) = match result {
        Ok(receipt) if valid_receipt(receipt) => ("confirmed", Some(receipt), None),
        Ok(_) | Err(Error::Unconfirmed) => ("unknown", None, Some(Error::Unconfirmed)),
        Err(error) => ("failed", None, Some(error)),
    };
    if tx.execute(
        "UPDATE chat_operations SET outcome=?,receipt=? WHERE id=? AND run=? AND outcome='sent'",
        params![outcome, receipt, op, active.run],
    )? != 1
    {
        return Err(Error::Stale);
    }
    tx.execute(
        "UPDATE runs SET model_receipt=? WHERE id=? AND operation=?",
        params![receipt, active.run, op],
    )?;
    if let Some((report, summary)) = metrics {
        report.save(&tx, op, active.run, summary)?;
    }
    tx.commit()?;
    if let Some(err) = err {
        return Err(err);
    }
    active.check(&state.db)
}

/// A scheduled batch can reach the external service outside the model loop. Its
/// journal and unknown operation must be recorded within the same transaction.
pub(crate) fn register_unknown(db: &Connection, run: i64, call_id: &str) -> Result<String> {
    let op = unique()?;
    if db.execute(
        "INSERT INTO chat_operations(id,run,kind,call_id,outcome)
        SELECT ?,id,'tool',?,'unknown' FROM runs WHERE id=? AND scope=1",
        params![op, call_id, run],
    )? != 1
    {
        return Err(Error::Denied);
    }
    Ok(op)
}

// A catch-up charge has its own receipt. Its outcome cannot decide whether
// the owner's main model call or any of its tools are safe to continue.
pub(crate) const OPTIONAL_SUMMARY: &str = "optional-summary-";

pub(super) fn summary_operation(optional: bool) -> Result<String> {
    let id = unique()?;
    Ok(if optional {
        format!("{OPTIONAL_SUMMARY}{id}")
    } else {
        id
    })
}

pub(super) fn unsettled(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare(
            "SELECT 1 FROM chat_operations WHERE run=? AND outcome IN ('sent','unknown')
                 AND NOT(kind='summary' AND id GLOB ? || '*')",
        )?
        .exists(params![run, OPTIONAL_SUMMARY])?)
}

// This is a decision to stop waiting, never proof of what the provider did.
// Only the owner's current private model dispatch is eligible. A tool, work
// thread, forwarded question or any other pending effect keeps its own gate.
fn endable_model(db: &Connection, run: i64, operation: &str) -> Result<bool> {
    Ok(db
        .prepare_cached(
            "SELECT 1 FROM runs r JOIN grants g ON g.id=r.origin
             JOIN chat_turns t ON t.run=r.id
             JOIN chat_operations o ON o.run=r.id AND o.id=r.operation
             WHERE r.id=?1 AND o.id=?2 AND r.phase=?3 AND r.scope=0 AND g.scope='owner'
               AND t.manual_epoch IS NULL AND r.model_receipt IS NULL
               AND o.kind='model' AND o.call_id IS NULL AND o.outcome='unknown' AND o.receipt IS NULL
               AND NOT EXISTS (SELECT 1 FROM chat_operations other WHERE other.run=r.id
                   AND (other.kind='tool' OR (other.id!=o.id AND other.outcome IN ('sent','unknown'))))
               AND NOT EXISTS (SELECT 1 FROM res_actions WHERE run=r.id)",
        )?
        .exists(params![run, operation, Phase::Unconfirmed])?
        && !crate::channels::has_handoff(db, run)?)
}

impl Home {
    pub fn pending_receipt(
        &self,
        owner: &Credential,
        run: i64,
        channel_text: Option<&str>,
    ) -> Result<Option<PendingReceipt>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut pending = state
            .db
            .prepare_cached(
                "SELECT o.id,o.call_id,o.kind='summary',coalesce(?2,m.content,''),g.scope='forward'
             FROM chat_operations o JOIN runs r ON r.id=o.run JOIN grants g ON g.id=r.origin
             LEFT JOIN messages m ON m.run=r.id AND m.reply=0
             WHERE o.run=?1 AND o.outcome='unknown' AND r.phase=?3
               AND NOT(o.kind='summary' AND o.id GLOB ?4 || '*') ORDER BY o.rowid LIMIT 1",
            )?
            .query_row(
                params![run, channel_text, Phase::Unconfirmed, OPTIONAL_SUMMARY],
                |row| {
                    Ok(PendingReceipt {
                        run,
                        id: row.get(0)?,
                        call: row.get(1)?,
                        summary: row.get(2)?,
                        question: row.get(3)?,
                        forwarded: row.get(4)?,
                        can_end: false,
                    })
                },
            )
            .optional()?;
        if let Some(action) = &mut pending {
            action.can_end = endable_model(&state.db, run, &action.id)?;
        }
        Ok(pending)
    }

    /// Release the private lane without certifying a charge, discarding the
    /// partial answer, or creating a resumable step. Recheck the displayed id
    /// under the write transaction so a delayed click cannot affect a new turn.
    pub fn end_unconfirmed_model(
        &self,
        owner: &Credential,
        run: i64,
        operation: &str,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        if !endable_model(&tx, run, operation)? {
            return Err(Error::Stale);
        }
        work::transition(&tx, run, Phase::Unconfirmed, Phase::Stopped)?;
        Ok(tx.commit()?)
    }

    pub fn operations(&self, owner: &Credential, run: i64) -> Result<Vec<Operation>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut stmt = state.db.prepare(
            "SELECT id,call_id,outcome,receipt,kind='summary',summary_usage FROM chat_operations WHERE run=? ORDER BY rowid",
        )?;
        let mut rows = stmt.query([run])?;
        let mut operations = Vec::new();
        while let Some(row) = rows.next()? {
            use super::LogOutcome;
            let outcome = match crate::stored_variant(&row.get::<_, String>(2)?)? {
                LogOutcome::Sent => Outcome::Sent,
                LogOutcome::Confirmed => Outcome::Confirmed,
                LogOutcome::Failed => Outcome::Failed,
                LogOutcome::Unknown => Outcome::Unknown,
                LogOutcome::Reconciled => Outcome::Reconciled,
                LogOutcome::Superseded => Outcome::Superseded,
            };
            operations.push(Operation {
                summary: row.get(4)?,
                summary_usage: row
                    .get::<_, Option<String>>(5)?
                    .map(|s| serde_json::from_str(&s).map_err(|_| Error::Storage))
                    .transpose()?,
                id: row.get(0)?,
                call: row.get(1)?,
                outcome,
                receipt: row.get(3)?,
            });
        }
        Ok(operations)
    }

    /// Record the owner's *independent* verification of an effect. This releases
    /// the slot only. It cannot manufacture a result, charge again or resume a tool.
    pub fn reconcile_operation(
        &self,
        owner: &Credential,
        run: i64,
        operation: &str,
        receipt: &str,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        if !valid_receipt(receipt) {
            return Err(Error::Invalid);
        }
        if work::phase(&tx, run)? != Phase::Unconfirmed {
            return Err(Error::Stale);
        }
        let changed=tx.execute("UPDATE chat_operations SET outcome='reconciled',receipt=? WHERE id=? AND run=? AND outcome='unknown'",params![receipt,operation,run])?;
        let document = tx.execute(
            "UPDATE runs SET model_receipt=? WHERE id=? AND operation=? AND model_receipt IS NULL",
            params![receipt, run, operation],
        )?;
        if changed == 0 && document == 0 {
            return Err(Error::Stale);
        }
        resources::reconcile(&tx, run, operation, receipt)?;
        if !unsettled(&tx, run)? {
            resources::settled(&tx, run)?;
            work::transition(&tx, run, Phase::Unconfirmed, Phase::Interrupted)?;
        }
        tx.commit()?;
        Ok(())
    }
}
