//! One durable dispatch identity per external operation. A lost response is not
//! a failed operation and cannot be retried by pressing a different chat button.
use super::runner::Active;
use crate::{Credential, Error, Grant, Home, Phase, Result, resources, unique, work};
use rusqlite::{Connection, params};

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub enum Outcome {
    Sent,
    Confirmed,
    Failed,
    Unknown,
    Reconciled,
}
#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Operation {
    pub id: String,
    pub call: Option<String>,
    pub outcome: Outcome,
    pub receipt: Option<String>,
}

pub(super) fn dispatch(home: &Home, active: &Active, call: Option<&str>) -> Result<String> {
    let mut state = home.state()?;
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
    tx.commit()?;
    Ok(op)
}

pub(crate) fn valid_receipt(value: &str) -> bool {
    !value.trim().is_empty() && value.len() <= 512 && !value.chars().any(char::is_control)
}

/// Receipt and failure facts must survive even if a callback stopped the work or
/// invalidated the selection. Only subsequent work is subject to the new state.
pub(super) fn record(home: &Home, active: &Active, op: &str, result: Result<&str>) -> Result<()> {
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

pub(super) fn unsettled(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM chat_operations WHERE run=? AND outcome IN ('sent','unknown')")?
        .exists([run])?)
}

impl Home {
    pub fn operations(&self, owner: &Credential, run: i64) -> Result<Vec<Operation>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut stmt = state.db.prepare(
            "SELECT id,call_id,outcome,receipt FROM chat_operations WHERE run=? ORDER BY rowid",
        )?;
        let mut rows = stmt.query([run])?;
        let mut operations = Vec::new();
        while let Some(row) = rows.next()? {
            let outcome = match row.get::<_, String>(2)?.as_str() {
                "sent" => Outcome::Sent,
                "confirmed" => Outcome::Confirmed,
                "failed" => Outcome::Failed,
                "unknown" => Outcome::Unknown,
                "reconciled" => Outcome::Reconciled,
                _ => return Err(Error::Storage),
            };
            operations.push(Operation {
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
