use crate::{Error, Home, Phase, Preview, Result, Ticket, archive, digest, unique, work};
use rusqlite::{Connection, params};

/// Business data, not a prompt or platform conversation key. A provider may format it
/// only AFTER the home has selected this assistant's history and exact attachments.
#[derive(Debug)]
pub struct ModelInput {
    pub history: Vec<(bool, String)>, // true for the assistant's committed replies
    pub source: String,
    pub previous: Option<String>,
    pub question: String,
}

pub struct ModelReply {
    pub document: String,
    pub receipt: String,
}

/// Installed by the host, never chosen by the caller. An unconfirmed dispatch cannot
/// be retried by the kernel. A provider returns a reply only after a complete stream.
pub trait Model {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ModelReply>;
}

pub(crate) fn policy(db: &Connection, run: i64) -> Result<bool> {
    Ok(db.query_row("SELECT a.writable=1 AND a.policy=r.policy FROM assistants a JOIN runs r ON r.assistant=a.id WHERE r.id=?",
        [run],|r|r.get(0))?)
}

impl Home {
    fn input(&self, db: &Connection, run: i64) -> Result<ModelInput> {
        let (assistant,base,question): (String,Option<i64>,String) = db.query_row(
            "SELECT r.assistant,r.base_run,m.content FROM runs r JOIN messages m ON m.run=r.id AND m.reply=0 WHERE r.id=?",
            [run],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?)))?;
        let source = archive::source(&self.root, &assistant)?;
        let load = |id| {
            let version = archive::version(db, id, &assistant)?;
            String::from_utf8(archive::sealed(&self.root, &version)?).map_err(|_| Error::Content)
        };
        let previous = base.map(load).transpose()?;
        let mut stmt = db.prepare(
            "SELECT m.reply,m.content,m.run FROM messages m LEFT JOIN runs r ON r.id=m.run
            WHERE m.assistant=? AND (m.run IS NULL OR r.phase=?) ORDER BY m.seq",
        )?;
        let mut rows = stmt.query(params![assistant, Phase::Delivered])?;
        let mut history = Vec::new();
        let mut budget: usize = 4 * archive::MAX_BYTES;
        while let Some(row) = rows.next()? {
            let reply = row.get::<_, bool>(0)?;
            let text: String = if reply {
                load(row.get(2)?)?
            } else {
                row.get(1)?
            };
            budget = budget.checked_sub(text.len()).ok_or(Error::Content)?;
            history.push((reply, text));
        }
        Ok(ModelInput {
            history,
            source,
            previous,
            question,
        })
    }

    /// Host worker entry. Never hold the SQLite mutex across a streaming service call.
    pub fn prepare(&self, run: i64, model: &dyn Model) -> Result<Phase> {
        let operation = unique()?;
        let (input, source_digest) = {
            let state = self.state()?;
            if work::phase(&state.db, run)? != Phase::Accepted || !state.db.prepare(
                "SELECT 1 FROM runs WHERE id=? AND scope=0 AND NOT EXISTS(SELECT 1 FROM chat_turns WHERE run=runs.id)"
            )?.exists([run])? {
                return Err(Error::Stale);
            }
            if !policy(&state.db, run)? {
                work::transition(&state.db, run, Phase::Accepted, Phase::Changed)?;
                return Err(Error::Stale);
            }
            let input = self.input(&state.db, run)?;
            let source_digest = digest(input.source.as_bytes());
            state.db.execute(
                "UPDATE runs SET phase=?,operation=? WHERE id=?",
                params![Phase::Requesting, operation, run],
            )?;
            (input, source_digest)
        };
        let cancelled = || {
            !matches!(
                self.state().and_then(|s| work::phase(&s.db, run)),
                Ok(Phase::Requesting)
            )
        };
        let reply = model.generate(&operation, input, &cancelled);
        let mut state = self.state()?;
        let phase = work::phase(&state.db, run)?;
        let reply = match reply {
            Ok(reply)
                if !reply.document.trim().is_empty()
                    && reply.document.len() <= archive::MAX_BYTES
                    && !reply.receipt.is_empty() =>
            {
                reply
            }
            _ => {
                work::transition(&state.db, run, phase, Phase::Unconfirmed)?;
                return Err(Error::Unconfirmed);
            }
        };
        let next = if phase == Phase::Stopping {
            Phase::Stopped
        } else if !policy(&state.db, run)? {
            Phase::Changed
        } else {
            Phase::AwaitingApproval
        };
        let issued_through = state
            .db
            .query_row("SELECT max(id) FROM grants", [], |r| r.get(0))?;
        let ticket = Ticket {
            run,
            revision: unique()?,
        };
        state.db.execute(
            "UPDATE runs SET phase=?,model_receipt=? WHERE id=?",
            params![next, reply.receipt, run],
        )?;
        if next == Phase::AwaitingApproval {
            state.proposals.insert(
                run,
                Preview {
                    ticket,
                    source_digest,
                    document: reply.document,
                    issued_through,
                },
            );
        }
        Ok(next)
    }
}
