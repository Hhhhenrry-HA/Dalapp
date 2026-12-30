//! Only a committed checkpoint is work. The model and its staged changes
//! live outside the writer; the cursor and every before-image commit together.
mod changes;
#[cfg(test)]
mod tests;
use super::{ChatModel, Message, Request, Selection, compact, services};
use crate::{Credential, Error, Grant, Home, Result, Target, resources::organizer};
pub use changes::{MemoryChangeDetail, MemoryChanges};
use rusqlite::{Connection, OptionalExtension, params};
use std::cell::Cell;

const INSTRUCTIONS: &str = "These records have just left your context. Your memory keeps what the owner should not have to explain again: services and how to use them, devices and environments, procedures, preferences and corrections, agreements and decisions, people and relationships, long-running matters. These are examples, not a complete list.

One entry per topic, under a stable name. Update an existing entry when the topic already exists.
Each fact cites its record numbers and says whose it is: stated by the owner, confirmed by the owner, or inferred by you.
When new records contradict an entry, the earlier version moves to a dated History section within that entry.
Facts useful to any assistant, such as services, devices and procedures, go to shared memory. Matters between you and the owner, and anything you are unsure about sharing, go to private memory.
Your memory records what the owner and you said and did. Your own assessments and advice are not part of it.

Use [#4521] or [#4521-4560] for record citations, substituting the actual record numbers.";

#[derive(Clone, Debug, PartialEq, Eq, Hash)]
pub struct MemoryJob {
    pub assistant: String,
    pub thread: Option<i64>,
    pub through: i64,
    after: i64,
    home: String,
}

// Only pending lanes enter the partial index. SQLite's single min()
// supplies the corresponding thread and cursor for this assistant.
const LANES: &str = "SELECT p.assistant,nullif(p.lane,0),coalesce(p.through_seq,0),min(p.pending)
    FROM chat_memory_progress p INDEXED BY chat_memory_due
    CROSS JOIN active_contacts a ON a.id=p.assistant
    WHERE p.pending IS NOT NULL AND p.dispatch IS NULL AND a.writable
    GROUP BY p.assistant";
impl MemoryJob {
    fn check(&self, db: &Connection) -> Result<(i64, i64, i64)> {
        db.query_row(
            "SELECT a.policy,a.profile_revision,c.created_ms FROM chat_checkpoints c
             JOIN active_contacts a ON c.assistant=a.id AND a.writable
             WHERE c.assistant=?1 AND c.thread IS ?2 AND c.through_seq=?3
             AND (?2 IS NULL OR EXISTS (SELECT 1 FROM ch_work w JOIN runs r ON r.id=w.run
                WHERE w.thread=?2 AND w.run=w.thread AND r.assistant=?1))
             AND EXISTS (SELECT 1 FROM chat_memory_progress WHERE assistant=?1
                 AND lane=coalesce(?2,0) AND coalesce(through_seq,0)=?4 AND pending=?3)
             AND NOT EXISTS (SELECT 1 FROM chat_checkpoints WHERE assistant=?1 AND thread IS ?2
                 AND through_seq>?4 AND through_seq<?3)",
            params![self.assistant, self.thread, self.through, self.after],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or(Error::Stale)
    }

    fn selection(&self, home: &Home, key: &Credential) -> Result<(Selection, i64)> {
        let mut state = home.state()?;
        self.selection_locked(home, key, &mut state)
    }

    fn selection_locked(
        &self,
        home: &Home,
        key: &Credential,
        state: &mut crate::home::Inner,
    ) -> Result<(Selection, i64)> {
        Grant::owner(&state.db, key)?;
        if self.home != home.id {
            return Err(Error::Denied);
        }
        self.check(&state.db)?;
        let preference = compact::preference(state.device(home)?)?;
        let db = &state.db;
        let main = services::selection(db, &self.assistant)?.ok_or(Error::Missing)?;
        let selected = preference.resolve(db)?.target(db, &main)?;
        if !selected.model.tools {
            return Err(Error::Invalid);
        }
        let revision = db.query_row(
            "SELECT revision FROM chat_services WHERE id=? AND presets IS NOT NULL",
            [&selected.service],
            |r| r.get(0),
        )?;
        Ok((selected, revision))
    }

    fn page(&self, db: &Connection, after: i64) -> Result<Vec<i64>> {
        let sql = if self.thread.is_some() {
            "SELECT m.seq FROM ch_work_dialogue w JOIN messages m ON m.run=w.run AND m.reply=0
             WHERE w.thread=?4 AND m.assistant=?1 AND m.seq>?2 AND m.seq<=?3
             AND w.run>coalesce((SELECT run FROM messages WHERE seq=?2),0)
             ORDER BY w.run LIMIT 32"
        } else {
            "SELECT h.position FROM private_page h LEFT JOIN grants g ON g.id=h.origin
             WHERE h.owner=?1 AND h.position>?2 AND h.position<=?3 AND ?4 IS NULL
             AND (h.run IS NULL OR g.scope='owner') ORDER BY h.position LIMIT 32"
        };
        Ok(db
            .prepare_cached(sql)?
            .query_map(
                params![self.assistant, after, self.through, self.thread],
                |r| r.get(0),
            )?
            .collect::<rusqlite::Result<_>>()?)
    }
}

impl Home {
    pub fn memory_jobs(&self, key: &Credential) -> Result<Vec<MemoryJob>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        Ok(db
            .prepare_cached(LANES)?
            .query_map([], |r| {
                Ok(MemoryJob {
                    assistant: r.get(0)?,
                    thread: r.get(1)?,
                    after: r.get(2)?,
                    through: r.get(3)?,
                    home: self.id.clone(),
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }

    pub fn memory_model(&self, key: &Credential, job: &MemoryJob) -> Result<(String, i64)> {
        let (selected, revision) = job.selection(self, key)?;
        Ok((selected.service, revision))
    }

    pub fn consolidate(
        &self,
        key: &Credential,
        job: &MemoryJob,
        service: &str,
        revision: i64,
        model: &dyn ChatModel,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<usize> {
        let (chosen, current) = job.selection(self, key)?;
        if chosen.service != service || current != revision {
            return Err(Error::Stale);
        }
        // Claim this exact unpaid prefix before leaving the writer. The
        // claim also survives process death; recovery turns sent into
        // unknown, never back into an automatic retry.
        if cancelled() {
            return Err(Error::Stale);
        }
        if self.state()?.db.execute(
            "UPDATE chat_memory_progress SET dispatch='sent'
            WHERE assistant=? AND lane=? AND pending=? AND coalesce(through_seq,0)=?
            AND dispatch IS NULL",
            params![
                job.assistant,
                job.thread.unwrap_or(0),
                job.through,
                job.after
            ],
        )? != 1
        {
            return Err(Error::Stale);
        }
        let received = Cell::new(false);
        let result = self.organize_prefix(key, job, chosen, revision, model, cancelled, &received);
        if let Err(error) = &result {
            // Earlier tool steps and chunks can already have been billed.
            // No automatic retry may buy them again after a later failure.
            let pause = if matches!(error, Error::Unconfirmed) {
                Some("unknown")
            } else if received.get() {
                Some("partial")
            } else {
                None
            };
            self.state()?.db.execute(
                "UPDATE chat_memory_progress SET dispatch=?
                WHERE assistant=? AND lane=? AND pending=? AND dispatch='sent'",
                params![pause, job.assistant, job.thread.unwrap_or(0), job.through],
            )?;
            if pause.is_some()
                && !matches!(
                    error,
                    Error::Poisoned | Error::Storage | Error::Database(_) | Error::Io(_)
                )
            {
                // The scheduler must not set an automatic retry timer.
                return Err(Error::Unconfirmed);
            }
        }
        result
    }

    fn organize_prefix(
        &self,
        key: &Credential,
        job: &MemoryJob,
        chosen: Selection,
        revision: i64,
        model: &dyn ChatModel,
        cancelled: &dyn Fn() -> bool,
        received: &Cell<bool>,
    ) -> Result<usize> {
        let target = Target {
            home: self.id.clone(),
            assistant: job.assistant.clone(),
        };
        let (stamp, persona, mut edits) = {
            let state = self.state()?;
            let db = &state.db;
            (
                job.check(db)?,
                super::persona(db, &job.assistant)?,
                organizer::Draft::new(db, target)?,
            )
        };
        let session = Session {
            home: self,
            received,
            key,
            revision,
            job,
            stamp,
            model,
            selected: &chosen,
            cancelled,
            persona,
        };
        let mut after = job.after;
        let mut block = String::new();
        let mut sources = Vec::new();
        let mut remaining = session.capacity(&edits)?;
        loop {
            let ids = job.page(&self.state()?.db, after)?;
            if ids.is_empty() {
                break;
            }
            for seq in ids {
                if cancelled() {
                    return Err(Error::Stale);
                }
                let original =
                    compact::original(&self.state()?.db, &self.root, &job.assistant, seq)?;
                let mut rest = original.as_str();
                while !rest.is_empty() {
                    let bytes = if rest.len() <= remaining {
                        super::measure(&rest)?
                    } else {
                        usize::MAX
                    };
                    if bytes <= remaining {
                        sources.push(seq);
                        block.push_str(rest);
                        block.push('\n');
                        remaining -= bytes;
                        break;
                    }
                    if block.is_empty() || rest.len() < original.len() {
                        // A single large tool result can span multiple calls.
                        // Split on character boundaries, never take excerpts.
                        let cut = prefix(rest, remaining)?;
                        sources.push(seq);
                        block.push_str(&rest[..cut]);
                        rest = &rest[cut..];
                    }
                    session.run(&mut edits, std::mem::take(&mut block), &sources)?;
                    sources.clear();
                    remaining = session.capacity(&edits)?;
                    if !rest.is_empty() && rest.len() < original.len() {
                        block = super::numbered(seq, "");
                        remaining = remaining.checked_sub(block.len()).ok_or(Error::Budget)?;
                    }
                }
                after = seq;
            }
        }
        if !block.is_empty() {
            session.run(&mut edits, block, &sources)?;
        }
        if cancelled() {
            return Err(Error::Stale);
        }

        let mut state = self.state()?;
        if job.selection_locked(self, key, &mut state)? != (chosen, revision) {
            return Err(Error::Stale);
        }
        let tx = state.db.transaction()?;
        Grant::owner(&tx, key)?;
        if job.check(&tx)? != stamp {
            return Err(Error::Stale);
        }
        let count = edits.commit(&tx, job.through)?;
        if tx.execute(
            "UPDATE chat_memory_progress SET through_seq=pending,dispatch=NULL,
            pending=(SELECT min(through_seq) FROM chat_checkpoints
                WHERE assistant=?1 AND thread IS ?2 AND through_seq>?3)
            WHERE assistant=?1 AND lane=coalesce(?2,0) AND pending=?3 AND dispatch='sent'",
            params![job.assistant, job.thread, job.through],
        )? != 1
        {
            return Err(Error::Stale);
        }
        tx.commit()?;
        Ok(count)
    }
}

fn prefix(text: &str, budget: usize) -> Result<usize> {
    let mut cut = text.len().min(budget);
    while cut > 0 {
        while !text.is_char_boundary(cut) {
            cut -= 1;
        }
        let section = &text[..cut];
        if super::measure(&section)? - 2 <= budget {
            break;
        }
        cut /= 2;
    }
    if cut == 0 {
        return Err(Error::Budget);
    }
    Ok(cut)
}

struct Session<'a> {
    home: &'a Home,
    received: &'a Cell<bool>,
    key: &'a Credential,
    revision: i64,
    job: &'a MemoryJob,
    stamp: (i64, i64, i64),
    model: &'a dyn ChatModel,
    selected: &'a Selection,
    cancelled: &'a dyn Fn() -> bool,
    persona: String,
}

impl Session<'_> {
    fn request(&self, edits: &organizer::Draft, text: String) -> Request {
        Request {
            model: self.selected.model.name.clone(),
            system: format!(
                "{}\n\n{}\n\n{}",
                self.persona,
                edits.directory(),
                INSTRUCTIONS
            ),
            messages: vec![Message::User(text)],
            tools: organizer::specs(),
            settings: self.selected.model.settings(),
        }
    }

    fn capacity(&self, edits: &organizer::Draft) -> Result<usize> {
        // Leave room for tool calls and their replies, independently of
        // the model's output reserve.
        let room = self
            .selected
            .model
            .input_bytes()
            .checked_sub(super::measure(&self.request(edits, String::new()))?)
            .ok_or(Error::Budget)?;
        Ok(room * 3 / 4)
    }

    fn check(&self, db: &Connection, edits: &organizer::Draft) -> Result<()> {
        if self.job.check(db)? != self.stamp {
            return Err(Error::Stale);
        }
        edits.check(db)
    }

    fn run(&self, edits: &mut organizer::Draft, text: String, sources: &[i64]) -> Result<()> {
        let mut request = self.request(edits, text);
        let mut replay = vec![None];
        let mut ids = std::collections::HashSet::new();
        for _ in 0..32 {
            if (self.cancelled)() {
                return Err(Error::Stale);
            }
            super::context::fits(&request, self.selected)?;
            let op = crate::unique()?;
            {
                let mut state = self.home.state()?;
                let (current, revision) =
                    self.job.selection_locked(self.home, self.key, &mut state)?;
                if current != *self.selected || revision != self.revision {
                    return Err(Error::Stale);
                }
                self.check(&state.db, edits)?;
                super::diagnostics::begin_memory(&state.db, &op, self.selected, self.job)?;
            }
            let started = std::time::Instant::now();
            let result = self
                .model
                .generate_reported(&op, &request, &replay, &mut |_| !(self.cancelled)());
            let outcome = match &result {
                Ok((turn, ..)) if super::valid_receipt(&turn.receipt) => "confirmed",
                Ok(_) | Err(Error::Unconfirmed) => "unknown",
                Err(_) => "failed",
            };
            if result.is_ok() || matches!(&result, Err(Error::Unconfirmed)) {
                self.received.set(true);
            }
            super::diagnostics::Report::capture(started, self.model, &result).memory(
                &self.home.state()?.db,
                &op,
                outcome,
            )?;
            let (turn, native, _) = result?;
            if !super::valid_receipt(&turn.receipt) {
                return Err(Error::Unconfirmed);
            }
            if turn.calls.is_empty() {
                return if turn.text.trim().is_empty() || edits.needs_citations() {
                    Err(Error::Format)
                } else {
                    Ok(())
                };
            }
            let calls = turn.calls;
            request.messages.push(Message::Assistant {
                text: turn.text,
                reasoning: turn.reasoning,
                calls: calls.clone(),
            });
            replay.push(native);
            let state = self.home.state()?;
            self.check(&state.db, edits)?;
            for call in calls {
                if call.id.trim().is_empty() || !ids.insert(call.id.clone()) {
                    return Err(Error::Format);
                }
                let value = edits.apply(&state.db, &call, sources)?;
                request.messages.push(Message::Tool { id: call.id, value });
                replay.push(None);
            }
        }
        Err(Error::Budget)
    }
}
