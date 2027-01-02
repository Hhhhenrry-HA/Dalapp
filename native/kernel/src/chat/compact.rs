//! The owner chooses an optional summary model by its service record, not
//! the request alias. Resolve once at admission and inherit that choice on
//! every child and queued turn. No credentials are part of the snapshot.
use super::{Message, Preset, Request, Selection, services};
use crate::{Error, Result};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
mod records;
mod window;
pub(crate) use records::{numbered, original};
pub(crate) use window::CompactionGuard;
pub(super) use window::{Span, Window, append_history};

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct CompactionChoice {
    pub percent: i32,
    pub record: Option<String>,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
pub enum SummaryRejection {
    Empty,
    NoSavings,
    Budget,
}

impl rusqlite::types::FromSql for SummaryRejection {
    fn column_result(value: rusqlite::types::ValueRef<'_>) -> rusqlite::types::FromSqlResult<Self> {
        crate::stored_variant(value.as_str()?).map_err(|_| rusqlite::types::FromSqlError::InvalidType)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SummaryTarget {
    pub service: String,
    pub revision: i64,
    pub model: String,
}
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Policy {
    pub percent: i32,
    pub summary: Option<SummaryTarget>,
    // Only a fresh, confirmed private fold may revisit a rejected result.
    #[serde(default)]
    retry_rejected: bool,
}

impl CompactionChoice {
    pub(crate) fn resolve(&self, db: &Connection) -> Result<Policy> {
        if !matches!(self.percent, -1 | 0 | 70 | 80 | 90) {
            return Err(Error::Invalid);
        }
        let summary = if let Some(id) = &self.record {
            if id.trim().is_empty() {
                return Err(Error::Invalid);
            }
            let mut stmt=db.prepare_cached("SELECT s.id,s.revision,json_extract(m.value,'$.name')
                FROM chat_services s,json_each(s.presets) m WHERE json_extract(m.value,'$.record.id')=? LIMIT 2")?;
            let mut rows = stmt.query([id])?;
            let row = rows.next()?.ok_or(Error::Missing)?;
            let chosen = SummaryTarget {
                service: row.get(0)?,
                revision: row.get(1)?,
                model: row.get(2)?,
            };
            if rows.next()?.is_some() {
                return Err(Error::Conflict);
            }
            Some(chosen)
        } else {
            None
        };
        Ok(Policy {
            percent: self.percent,
            summary,
            retry_rejected: false,
        })
    }

    pub(crate) fn bind(&self, db: &Connection, run: i64) -> Result<()> {
        self.resolve(db)?.bind(db, run)
    }
}

impl Policy {
    fn bind(&self, db: &Connection, run: i64) -> Result<()> {
        let policy = serde_json::to_string(self).map_err(|_| Error::Storage)?;
        db.execute(
            "UPDATE chat_turns SET compaction=? WHERE run=?",
            params![policy, run],
        )?;
        Ok(())
    }
}

pub(crate) fn inherit(db: &Connection, run: i64, source: i64) -> Result<()> {
    db.execute("UPDATE chat_turns SET compaction=(SELECT compaction FROM chat_turns WHERE run=?1) WHERE run=?2",
        params![source,run])?;
    Ok(())
}

impl Policy {
    pub(crate) fn read(db: &Connection, run: i64) -> Result<Option<Self>> {
        let stored: Option<String> = db.query_row(
            "SELECT compaction FROM chat_turns WHERE run=?",
            [run],
            |r| r.get(0),
        )?;
        stored
            .map(|raw| serde_json::from_str(&raw).map_err(|_| Error::Storage))
            .transpose()
    }

    pub(crate) fn target(&self, db: &Connection, main: &Selection) -> Result<Selection> {
        let Some(t) = &self.summary else {
            return Ok(main.clone());
        };
        services::preset_for(db, &t.service, t.revision, &t.model)?.ok_or(Error::Stale)
    }

    pub(super) fn trigger(&self, main: &Preset) -> usize {
        let Some(size) = threshold(main, self.percent) else {
            return usize::MAX;
        };
        main.bytes(size).min(main.input_bytes())
    }
}

pub(crate) fn threshold(main: &Preset, percent: i32) -> Option<usize> {
    let size = match percent {
        0 => return None,
        -1 => main.window * 228 / 256,
        p => main.window * (p as usize) / 100,
    };
    Some(size.min(main.window.saturating_sub(main.reserve)))
}

use super::{ChatModel, context, effects, runner::Active};
use crate::{Credential, Grant, Home, Phase, Target, work};
use rusqlite::OptionalExtension;

pub(crate) fn preference(db: &Connection) -> Result<CompactionChoice> {
    Ok(db
        .query_row(
            "SELECT percent,record FROM compression_preference WHERE singleton=1",
            [],
            |r| {
                Ok(CompactionChoice {
                    percent: r.get(0)?,
                    record: r.get(1)?,
                })
            },
        )
        .optional()?
        .unwrap_or(CompactionChoice {
            percent: -1,
            record: None,
        }))
}

impl Home {
    /// The device remembers the owner's choice across restarts. Existing turns
    /// keep the exact service revision already bound at admission.
    pub fn compression_preference(&self, owner: &Credential) -> Result<CompactionChoice> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        preference(state.device(self)?)
    }

    pub fn set_compression_preference(
        &self,
        owner: &Credential,
        seen: &CompactionChoice,
        choice: &CompactionChoice,
    ) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        choice.resolve(&state.db)?;
        let db = state.device(self)?;
        if &preference(db)? != seen {
            return Err(Error::Stale);
        }
        if choice.percent == -1 && choice.record.is_none() {
            db.execute("DELETE FROM compression_preference", [])?;
        } else {
            db.execute("INSERT INTO compression_preference VALUES(1,?,?)
                ON CONFLICT(singleton) DO UPDATE SET percent=excluded.percent,record=excluded.record",
                params![choice.percent, choice.record])?;
        }
        Ok(())
    }

    /// A manual summary has a receipt and a cancellation address, but never
    /// inserts a synthetic question or advances the visible history on admission.
    pub fn compact_private(
        &self,
        owner: &Credential,
        target: &Target,
        request: &str,
        seen: &super::Seen,
        installed: &[(&str, i64)],
        retry_rejected: bool,
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        if request.trim().is_empty()
            || request.len() > 128
            || request.starts_with(work::INLINE_PREFIX)
        {
            return Err(Error::Invalid);
        }
        let choice = seen.compaction.as_ref().ok_or(Error::Invalid)?;
        if super::input::reserved(&state, request)? {
            return Err(Error::Conflict);
        }
        let tx = state.db.transaction()?;
        let assistant = &target.assistant;
        let actor = Grant::for_assistant(&tx, owner, assistant)?;
        if let Some((run, same)) = tx
            .query_row(
                "SELECT r.id, r.assistant=?3 AND t.manual_epoch IS ?4 AND t.selection=?5
             FROM runs r LEFT JOIN chat_turns t ON t.run=r.id
             WHERE r.scope=0 AND r.origin=?1 AND r.request=?2",
                params![actor.id, request, assistant, seen.history, seen.selection],
                |r| Ok((r.get(0)?, r.get::<_, bool>(1)?)),
            )
            .optional()?
        {
            return if same { Ok(run) } else { Err(Error::Conflict) };
        }
        seen.check(&tx, assistant)?;
        work::require_transport(&tx, assistant, installed)?;
        let run = work::reserve_run(&tx, assistant, actor.id, request, None, false)?;
        super::bind_turn(&tx, assistant, run, true)?;
        let mut policy = choice.resolve(&tx)?;
        policy.retry_rejected = retry_rejected;
        policy.bind(&tx, run)?;
        tx.execute(
            "UPDATE chat_turns SET manual_epoch=? WHERE run=?",
            params![seen.history, run],
        )?;
        tx.commit()?;
        Ok(run)
    }
}

const INSTRUCTIONS: &str = "Your private conversation with the owner has reached the context window limit. The records below are leaving your context; you write the notes that will stand in their place.

The notes record what happened: what the owner said, what you said and did, what tools returned, what was completed and what was verified.
Each entry cites where it comes from: record numbers such as [#4521] or a range [#4521-4560], and for a document, its path with the record where it was read, such as ARCHITECTURE.md:38 [#4533].
Requests, plans and intentions appear as the words of whoever expressed them, with the record number. The notes contain an entry about what comes next only when a record states it.
Stories, role-play and creative scenes are recorded as events within the story, in the story's terms.
The previous notes are records as well. Their entries keep their original numbers.
Write in the language of the conversation.";

const GROUP_INSTRUCTIONS: &str = "Write brief factual notes for your own view of this group. Attribute posts to their speakers and distinguish private working notes from published messages. Record decisions, requests, tool results and what was actually verified. Cite the record numbers and retain citations in earlier notes. Write in the language of the group.";
const WORK_INSTRUCTIONS: &str = "Write brief factual notes for this separate assignment. The first record gives the standing assignment, retained outside the notes. Record corrections, tool results, verified outcomes, uncertainties and delivery receipts, distinguishing requests from completed work. Cite the record numbers and retain citations in earlier notes. Write in the language of the assignment.";

// A terminal fold has exactly one immutable source run. Editing an input
// replaces that run. Its existing receipt identifies the held-out owner
// text even after the source's bulky tool results are reduced.
pub(super) fn terminal_key(who: &str, run: i64) -> String {
    crate::digest(format!("tail\0{who}\0{run}").as_bytes())
}

struct Writer<'a> {
    policy: &'a Policy,
    preset: Selection,
    model: &'a dyn ChatModel,
    assignment: Option<String>,
    system: String,
    optional: bool,
    retry_rejected: bool,
}

impl Active {
    fn marker(&self, db: &Connection, through: i64, text: &str) -> Result<Vec<Message>> {
        if self.scoped && self.thread.is_none() {
            return crate::channels::group_marker(db, self.run, through, text);
        }
        Ok(vec![context::framed(text)])
    }

    fn save_prefix(&self, db: &Connection, through: i64, text: &str) -> Result<()> {
        if self.scoped && self.thread.is_none() {
            return crate::channels::save_group_checkpoint(db, self.run, through, text);
        }
        context::save(db, &self.target.assistant, self.thread, through, text)
    }
}

pub(super) fn manual(home: &Home, active: &Active, runtime: &super::Runtime<'_>) -> Result<Phase> {
    let (mut request, mut window) = active.manual_request(home, runtime)?;
    let idle = super::idle::is_idle(&home.state()?.db, active.run)?;
    let mut replay = vec![None; request.messages.len()];
    window.compact(
        home,
        active,
        runtime,
        &mut request,
        &mut replay,
        0,
        true,
        idle,
    )
}

impl<'a> Writer<'a> {
    fn new(
        home: &Home,
        active: &'a Active,
        runtime: &super::Runtime<'a>,
        optional: bool,
        manual: bool,
    ) -> Result<Self> {
        let policy = active.compaction.as_ref().ok_or(Error::Storage)?;
        let state = home.state()?;
        let db = &state.db;
        active.check(db)?;
        let who = &active.target.assistant;
        Ok(Self {
            policy,
            preset: policy.target(db, &active.chosen)?,
            model: runtime.summary_model(policy)?,
            assignment: active
                .thread
                .map(|id| context::assignment(db, who, id).map(|(_, goal)| goal))
                .transpose()?,
            system: if active.thread.is_some() {
                WORK_INSTRUCTIONS.into()
            } else if active.scoped {
                GROUP_INSTRUCTIONS.into()
            } else {
                format!("{}\n\n{INSTRUCTIONS}", super::prompt::persona(db, who)?)
            },
            optional,
            retry_rejected: manual && !optional && policy.retry_rejected,
        })
    }

    /// Retry only a returned note that is empty, exceeds the budget or
    /// fails to save space. Never repeat an ambiguous provider operation.
    fn fold(
        &self,
        home: &Home,
        active: &Active,
        prior: Option<&str>,
        records: &[records::Entry],
        old_size: usize,
        terminal: Option<i64>,
        marker: impl Fn(&str) -> Result<Vec<Message>>,
    ) -> Result<Option<(String, Vec<Message>)>> {
        if records.is_empty() {
            return Ok(None);
        }
        let mut raw = String::new();
        let mut starts = Vec::with_capacity(records.len());
        for record in records {
            if !raw.is_empty() {
                raw.push('\n');
            }
            starts.push((raw.len(), record.seq));
            raw.push_str(&record.text);
        }
        let key = if let Some(run) = terminal {
            terminal_key(&active.target.assistant, run)
        } else {
            crate::digest(
                format!(
                    "{}\0{}\0{raw}",
                    active.target.assistant,
                    prior.unwrap_or_default()
                )
                .as_bytes(),
            )
        };
        let rejected = {
            let mut state = home.state()?;
            let blocked = state.db.prepare_cached(
                "SELECT 1 FROM chat_operations WHERE summary_key=? AND outcome IN ('sent','unknown')",
            )?.exists([&key])?;
            if blocked {
                state
                    .compression
                    .blocked
                    .insert(active.target.assistant.clone(), active.run);
                return Ok(None);
            }
            let rejected = state.db.prepare_cached(
                "SELECT 1 FROM chat_operations WHERE summary_key=? AND summary_rejection IS NOT NULL",
            )?.exists([&key])?;
            if rejected && !self.retry_rejected {
                return Ok(None);
            }
            rejected
        };
        let mut system = self.system.clone();
        if rejected {
            system.push_str("\nThe last notes did not fit. Return a shorter, nonempty digest, preserving source numbers, decisions and unresolved work.");
        }
        let mut remaining = raw.as_str();
        let mut note = prior.map(str::to_owned);
        let model = &self.preset.model;
        while !remaining.is_empty() {
            let mut request = Request {
                model: model.name.clone(),
                system: system.clone(),
                messages: vec![],
                tools: vec![],
                settings: model.settings(),
            };
            if let Some(goal) = &self.assignment {
                request.messages.push(Message::User(goal.clone()));
            }
            if let Some(text) = &note {
                request
                    .messages
                    .push(Message::Summary(records::previous(text)));
            }
            let mut n = remaining.len().min(model.input_bytes());
            let offset = raw.len() - remaining.len();
            let (start, seq) = starts[starts.partition_point(|(pos, _)| *pos <= offset) - 1];
            let continuation = if start == offset {
                String::new()
            } else {
                numbered(seq, "")
            };
            loop {
                while !remaining.is_char_boundary(n) {
                    n -= 1;
                }
                if n == 0 {
                    return Err(Error::Budget);
                }
                request
                    .messages
                    .push(Message::User(format!("{continuation}{}", &remaining[..n])));
                let bytes = context::measure(&request)?;
                if bytes <= model.input_bytes() {
                    break;
                }
                request.messages.pop();
                n = n.saturating_sub((bytes - model.input_bytes()).min(n.div_ceil(2)));
            }
            let final_chunk = n == remaining.len();
            // Prefer a complete original record. A single oversized record
            // keeps its own source number on every UTF-8 continuation.
            if !final_chunk {
                let (boundary, _) =
                    starts[starts.partition_point(|(pos, _)| *pos <= offset + n) - 1];
                if boundary > offset {
                    n = boundary - offset;
                    request.messages.pop();
                    request
                        .messages
                        .push(Message::User(format!("{continuation}{}", &remaining[..n])));
                }
            }
            let mut accepted = None;
            for attempt in 0..2 {
                let (op, candidate) = self.write(home, active, &request, &key)?;
                let rejection = if candidate.trim().is_empty() {
                    SummaryRejection::Empty
                } else if final_chunk {
                    let shown = marker(&candidate)?;
                    let size = context::cost(&shown)?;
                    if size > active.chosen.model.input_bytes() {
                        SummaryRejection::Budget
                    } else if size >= old_size {
                        SummaryRejection::NoSavings
                    } else {
                        return Ok(Some((candidate, shown)));
                    }
                } else if candidate.len() >= n + note.as_ref().map_or(0, String::len) {
                    SummaryRejection::NoSavings
                } else {
                    let mut next = request.clone();
                    next.messages
                        .truncate(usize::from(self.assignment.is_some()));
                    next.messages
                        .push(Message::Summary(records::previous(&candidate)));
                    next.messages
                        .push(Message::User(remaining[n..].chars().take(1).collect()));
                    if context::measure(&next)? <= model.input_bytes() {
                        accepted = Some(candidate);
                        break;
                    }
                    SummaryRejection::Budget
                };
                if attempt == 1 {
                    let state = home.state()?;
                    if state.db.execute(
                        "UPDATE chat_operations SET summary_rejection=? WHERE id=? AND run=?
                         AND summary_key=? AND outcome='confirmed'",
                        params![crate::stored_name(rejection)?, op, active.run, key],
                    )? != 1
                    {
                        return Err(Error::Stale);
                    }
                    return Ok(None);
                }
            }
            note = accepted;
            remaining = &remaining[n..];
        }
        Ok(None)
    }

    fn write(
        &self,
        home: &Home,
        active: &Active,
        request: &Request,
        key: &str,
    ) -> Result<(String, String)> {
        let op = {
            let mut state = home.state()?;
            active.check(&state.db)?;
            if self.policy.target(&state.db, &active.chosen)? != self.preset {
                return Err(Error::Stale);
            }
            super::check_resources(&state.db, &active.target.assistant, active.run)?;
            let id = effects::summary_operation(self.optional)?;
            let tx = state.db.transaction()?;
            tx.execute(
                "INSERT INTO chat_operations(id,run,kind,outcome,summary_key) VALUES(?,?,'summary','sent',?)",
                params![id, active.run, key],
            )?;
            super::diagnostics::begin(&tx, &id, &self.preset)?;
            tx.commit()?;
            id
        };
        let started = std::time::Instant::now();
        let result = self.model.generate_reported(
            &op,
            request,
            &vec![None; request.messages.len()],
            &mut |_| !active.cancelled(home),
        );
        let report = super::diagnostics::Report::capture(started, self.model, &result);
        let turn = match result {
            Ok((turn, _, _)) => {
                effects::record_model(home, active, &op, Ok(&turn.receipt), report, true)?;
                turn
            }
            Err(e) => {
                effects::record_model(home, active, &op, Err(e), report, true)?;
                return Err(Error::Storage);
            }
        };
        let state = home.state()?;
        if self.policy.target(&state.db, &active.chosen)? != self.preset {
            return Err(Error::Stale);
        }
        Ok((op, turn.text))
    }
}
