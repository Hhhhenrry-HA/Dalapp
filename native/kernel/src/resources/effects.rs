use super::Resources;
use crate::{Error, Grant, Result};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Effect {
    Waiting,
    Sent,
    Stopping,
    Unknown,
    Stopped,
    Rejected,
    Failed,
    Done,
    Reconciled,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ActionStatus {
    pub run: i64,
    pub state: Effect,
    pub receipt: Option<String>,
}

#[derive(Default, Debug, Clone, PartialEq, Eq)]
pub struct CommandTail {
    pub bytes: Vec<u8>,
    pub total: u64,
}

pub(super) fn status(db: &Connection, operation: &str) -> Result<ActionStatus> {
    let (run, state, receipt): (i64, String, Option<String>) = db
        .query_row(
            "SELECT run,state,receipt FROM res_actions WHERE operation=?",
            [operation],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    let state = Effect::deserialize(
        serde::de::value::StrDeserializer::<serde::de::value::Error>::new(&state),
    )
    .map_err(|_| Error::Content)?;
    Ok(ActionStatus {
        run,
        state,
        receipt,
    })
}

/// True when the operation never reserved a reviewed or external effect, so a
/// refusal of its arguments can be returned to the model for correction.
pub(crate) fn untouched(db: &Connection, operation: &str) -> Result<bool> {
    Ok(!db
        .prepare_cached("SELECT 1 FROM res_actions WHERE operation=?")?
        .exists([operation])?)
}

pub(crate) fn settled(db: &Connection, run: i64) -> Result<()> {
    let pending=db.query_row("SELECT state FROM res_actions WHERE run=? AND state IN ('waiting','sent','stopping','unknown')",[run],|r|r.get::<_,String>(0)).optional()?;
    match pending.as_deref() {
        None => Ok(()),
        Some("unknown") => Err(Error::Unconfirmed),
        Some(_) => Err(Error::Busy),
    }
}

pub(crate) fn reconcile(db: &Connection, run: i64, operation: &str, receipt: &str) -> Result<()> {
    if !crate::chat::valid_receipt(receipt) {
        return Err(Error::Invalid);
    }
    db.execute("UPDATE res_actions SET state='reconciled',receipt=? WHERE run=? AND operation=? AND state='unknown'",params![receipt,run,operation])?;
    Ok(())
}

pub(crate) fn forget_run(db: &Connection, run: i64) -> Result<()> {
    settled(db, run)?;
    db.execute("DELETE FROM res_routes WHERE run=?", [run])?;
    db.execute("DELETE FROM res_files WHERE private=1 AND producer IN (SELECT operation FROM res_actions WHERE run=?)",[run])?;
    db.execute("DELETE FROM res_actions WHERE run=?", [run])?;
    Ok(())
}

impl Resources<'_> {
    /// Owner confirmation for a standalone (non-chat) dispatch. The shared runner
    /// reconciles its own operations through Home::reconcile_operation instead.
    pub fn resolve(&self, operation: &str, receipt: &str) -> Result<()> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        let action = status(&tx, operation)?;
        if action.state != Effect::Unknown
            || tx
                .prepare("SELECT 1 FROM chat_operations WHERE id=?")?
                .exists([operation])?
        {
            return Err(Error::Stale);
        }
        reconcile(&tx, action.run, operation, receipt)?;
        crate::work::transition(
            &tx,
            action.run,
            crate::Phase::Unconfirmed,
            crate::Phase::Interrupted,
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn action(&self, operation: &str) -> Result<ActionStatus> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        status(&state.db, operation)
    }

    /// Returns Stopping until the host confirms termination. An unknown process
    /// continues fencing the project even after a restart or a grant change.
    pub fn stop(&self, operation: &str) -> Result<Effect> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        state.db.execute("UPDATE res_actions SET state=CASE state WHEN 'waiting' THEN 'stopped' ELSE 'stopping' END
            WHERE operation=? AND state IN ('waiting','sent')",[operation])?;
        Ok(status(&state.db, operation)?.state)
    }

    pub fn tail(&self, operation: &str) -> Result<CommandTail> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        state
            .command_tails
            .get(operation)
            .cloned()
            .ok_or(Error::Missing)
    }

    pub(super) fn append(&self, operation: &str, data: &[u8]) -> Result<()> {
        const LIMIT: usize = 8192;
        let mut state = self.home.state()?;
        let tail = state.command_tails.get_mut(operation).ok_or(Error::Stale)?;
        tail.total = tail.total.saturating_add(data.len() as u64);
        tail.bytes
            .extend_from_slice(&data[data.len().saturating_sub(LIMIT)..]);
        tail.bytes.drain(..tail.bytes.len().saturating_sub(LIMIT));
        Ok(())
    }
}
