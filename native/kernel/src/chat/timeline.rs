//! Read the visible chat directly from committed facts. A page never splits
//! a call from its receipt, and never exposes the provider's replay envelope.
use super::{
    Cursor, Message, Record, TurnUsage,
    history::{self, Part},
};
use crate::{Credential, Error, Grant, Home, Phase, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;

mod tool_history;
pub use tool_history::{FileHistoryDetails, FileHistoryEdit, ToolHistorySummary, ToolHistoryView};

#[derive(Debug, Serialize)]
pub struct Line {
    pub id: String,
    pub at: i64,
    pub message: Message,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tool: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub tool_history: Option<ToolHistoryView>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub attachments: Vec<super::attachments::Attachment>,
    pub refused: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub translate_key: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub translation: Option<super::Translation>,
}

impl Line {
    fn new(id: String, at: i64, message: Message) -> Self {
        Self {
            id,
            at,
            message,
            tool: None,
            tool_history: None,
            attachments: vec![],
            refused: false,
            translate_key: None,
            translation: None,
        }
    }
}

#[derive(Debug, Serialize)]
pub enum HistorySeverity {
    Normal,
    Failed,
    Review,
}

#[derive(Debug, Serialize)]
pub enum HistoryOutcome {
    Confirmed,
    Failed,
    Skipped,
    Stopped,
    Unconfirmed,
}

#[derive(Debug, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum HistoryContent {
    Tool {
        tool_kind: tool_history::ToolHistoryName,
        name: Option<String>,
        outcome: HistoryOutcome,
        workspace: Option<String>,
        call_id: Option<String>,
        arguments: Option<String>,
        result: Option<String>,
        finished: Option<i64>,
    },
    Translated {
        original: String,
    },
    Notice {
        review: bool,
        text: String,
    },
    Other,
}

#[derive(Debug, Serialize)]
pub struct HistoryDetail {
    at: i64,
    translation: Option<String>,
    content: HistoryContent,
}

#[derive(Debug, Serialize)]
pub struct HistoryDetails {
    severity: HistorySeverity,
    entries: Vec<HistoryDetail>,
}

// Imported, display-only receipts. Their stored shape is not the live journal
// or the presentation contract, and this reader never writes it back.
#[derive(serde::Deserialize)]
struct StoredHistoryDetail {
    kind: String,
    at: i64,
    #[serde(default)]
    review: bool,
    outcome: Option<String>,
    name: Option<String>,
    workspace: Option<String>,
    call_id: Option<String>,
    arguments: Option<String>,
    result: Option<String>,
    finished: Option<i64>,
    original: Option<String>,
    text: Option<String>,
    translation: Option<String>,
}

fn history_details(raw: &str) -> Result<HistoryDetails> {
    let stored: Vec<StoredHistoryDetail> = serde_json::from_str(raw).map_err(|_| Error::Storage)?;
    let mut severity = HistorySeverity::Normal;
    let mut entries = Vec::with_capacity(stored.len());
    for row in stored {
        let outcome = row.outcome.as_deref();
        if row.review || outcome == Some("unknown") {
            severity = HistorySeverity::Review;
        } else if matches!(severity, HistorySeverity::Normal)
            && (row.kind == "notice" || outcome == Some("failed"))
        {
            severity = HistorySeverity::Failed;
        }
        let content = match row.kind.as_str() {
            "tool" => HistoryContent::Tool {
                // Imported names are display data, not evidence of a live shell receipt.
                tool_kind: tool_history::ToolHistoryName::of(
                    row.name.as_deref().unwrap_or_default(),
                    None,
                ),
                name: row.name,
                outcome: match outcome {
                    Some("confirmed") => HistoryOutcome::Confirmed,
                    Some("failed") => HistoryOutcome::Failed,
                    Some("skipped") => HistoryOutcome::Skipped,
                    Some("stopped") => HistoryOutcome::Stopped,
                    _ => HistoryOutcome::Unconfirmed,
                },
                workspace: row.workspace,
                call_id: row.call_id,
                arguments: row.arguments,
                result: row.result,
                finished: row.finished,
            },
            "translated" => HistoryContent::Translated {
                original: row.original.ok_or(Error::Storage)?,
            },
            "notice" => HistoryContent::Notice {
                review: row.review,
                text: row.text.ok_or(Error::Storage)?,
            },
            _ => HistoryContent::Other,
        };
        entries.push(HistoryDetail {
            at: row.at,
            translation: row.translation,
            content,
        });
    }
    Ok(HistoryDetails { severity, entries })
}

#[derive(Debug, Serialize)]
pub struct Transcript {
    pub seq: i64,
    pub root: Option<i64>,
    pub version: Option<i64>,
    pub phase: Option<Phase>,
    pub pinned: bool,
    pub forwarded: bool,
    pub audience: Option<crate::resources::Audience>,
    pub has_handoffs: bool,
    pub wrote_files: bool,
    pub model: Option<String>,
    pub service: Option<String>,
    pub usage: Option<TurnUsage>,
    pub lines: Vec<Line>,
    pub exports: Vec<super::attachments::Attachment>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub history_details: Option<HistoryDetails>,
}

#[derive(Debug, Serialize)]
pub struct Checkpoint {
    pub through: i64,
    pub text: String,
    pub at: i64,
}

impl Checkpoint {
    pub(crate) fn latest(
        db: &Connection,
        assistant: &str,
        thread: Option<i64>,
    ) -> Result<Option<Self>> {
        Ok(db.query_row(
            "SELECT through_seq,summary,created_ms FROM chat_checkpoints WHERE assistant=? AND thread IS ? ORDER BY through_seq DESC LIMIT 1",
            params![assistant, thread],
            |r| Ok(Self { through: r.get(0)?, text: r.get(1)?, at: r.get(2)? }),
        ).optional()?)
    }
}

#[derive(Debug, Serialize)]
pub struct Timeline {
    pub turns: Vec<Transcript>,
    pub topics: Vec<i64>,
    pub policy: i64,
    pub selection: i64,
    pub revision: i64,
    pub next: Option<crate::chat::Cursor>,
    pub checkpoint: Option<Checkpoint>,
    /// A manual compression is a run, but never a question to edit.
    pub latest: Option<i64>,
    pub read_mark: Option<i64>,
    pub replaceable: Option<i64>,
    pub can_compact: bool,
}

pub(crate) fn project(db: &Connection, record: Record) -> Result<Transcript> {
    let (request, phase, started, finished, reasoning, partial, review, details) = db
        .prepare_cached(
            "SELECT original.request,r.phase,q.created_ms,a.created_ms,
                    coalesce(a.reasoning,t.partial_reasoning),t.partial,t.reply_rule IS NOT NULL,
                    (SELECT entries FROM chat_history_details WHERE question=q.seq AND run=r.id)
             FROM messages q LEFT JOIN runs original ON original.id=?3
             LEFT JOIN runs r ON r.id=?2 LEFT JOIN chat_answers a ON a.run=r.id
             LEFT JOIN chat_turns t ON t.run=r.id
             WHERE q.seq=?1",
        )?
        .query_row(params![record.seq, record.version, record.root], |r| {
            Ok((
                r.get(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get::<_, Option<i64>>(3)?,
                r.get(4)?,
                r.get(5)?,
                r.get::<_, bool>(6)?,
                r.get::<_, Option<String>>(7)?,
            ))
        })?;
    let key = match request {
        Some(id) if !record.forwarded => id,
        _ => format!("question:{}", record.seq),
    };
    let mut lines = vec![Line::new(key, started, Message::User(record.question))];
    lines[0].attachments = super::attachments::list(db, record.seq, None)?;
    if let Some(run) = record.version {
        if review {
            let mut call = None;
            for (index, message) in super::reply::prelude(run).into_iter().enumerate() {
                let mut line = Line::new(format!("prelude:{run}:{index}"), started, message);
                match &mut line.message {
                    Message::Assistant { text, calls, .. } => {
                        text.clear();
                        call = Some(calls[0].clone());
                    }
                    Message::Tool { value, .. } => {
                        if let Some(call) = call.take() {
                            line.tool_history = Some(tool_history::project(&call, value, false));
                            line.tool = Some(call.name);
                        }
                    }
                    _ => return Err(Error::Storage),
                }
                lines.push(line);
            }
        }
        let mut number = 0;
        for part in history::parts(db, run, record.additions)? {
            match part {
                Part::Input(i) => {
                    if let Some(text) = i.fragment {
                        lines.push(Line::new(
                            format!("fragment:{}", i.request),
                            i.created_ms,
                            Message::Assistant {
                                text,
                                reasoning: None,
                                calls: vec![],
                            },
                        ));
                    }
                    let mut line = Line::new(i.request, i.created_ms, Message::User(i.text));
                    line.attachments = super::attachments::list(db, record.seq, Some(&line.id))?;
                    lines.push(line);
                }
                Part::Tools(batch) => {
                    let delivery = record.answer.is_some()
                        && super::reply::delivered(&batch.messages).as_ref()
                            == record.answer.as_ref();
                    let mut events = batch.messages.into_iter();
                    let mut first = events.next().ok_or(Error::Storage)?;
                    let Message::Assistant { ref mut calls, .. } = first else {
                        return Err(Error::Storage);
                    };
                    let mut receipts = Vec::new();
                    for (index, (call, event)) in
                        std::mem::take(calls).into_iter().zip(events).enumerate()
                    {
                        let Message::Tool { id, value } = &event else {
                            return Err(Error::Storage);
                        };
                        if delivery && super::reply::is_reply(&call) && value["ok"] == true {
                            continue;
                        }
                        let refused = history::refused_pair(db, run, &call, id, value)?;
                        let tool_history = tool_history::project(&call, value, refused);
                        let mut line = Line::new(
                            format!("tool:{run}:{number}:{index}"),
                            batch.created_ms,
                            event,
                        );
                        line.tool = Some(call.name.clone());
                        line.tool_history = Some(tool_history);
                        calls.push(call);
                        line.refused = refused;
                        receipts.push(line);
                    }
                    if calls.is_empty() {
                        number += 1;
                        continue;
                    }
                    lines.push(Line::new(
                        format!("batch:{run}:{number}"),
                        batch.created_ms,
                        first,
                    ));
                    lines.extend(receipts);
                    number += 1;
                }
            }
        }
        if let Some(text) = record.answer.or(partial) {
            let at = finished.unwrap_or_else(|| lines.last().map_or(started, |line| line.at));
            lines.push(Line::new(
                format!("answer:{run}"),
                at,
                Message::Assistant {
                    text,
                    reasoning,
                    calls: vec![],
                },
            ));
        }
    }
    super::translate::project(db, record.seq, record.version, phase, &mut lines)?;
    Ok(Transcript {
        seq: record.seq,
        root: record.root,
        version: record.version,
        phase,
        pinned: record.pinned,
        forwarded: record.forwarded,
        audience: match record.version {
            Some(run) if record.has_reply => crate::resources::published_to(db, run)?,
            _ => None,
        },
        has_handoffs: match record.version {
            Some(run) => crate::channels::has_handoff(db, run)?,
            None => false,
        },
        wrote_files: record.wrote_files,
        history_details: details.as_deref().map(history_details).transpose()?,
        exports: match record.version {
            Some(run) => super::attachments::exports(db, run)?,
            None => vec![],
        },
        model: record.model,
        service: record.service,
        usage: record.usage,
        lines,
    })
}

impl Home {
    pub fn timeline(
        &self,
        owner: &Credential,
        target: &Target,
        search: &str,
        after: Option<&Cursor>,
        limit: usize,
    ) -> Result<Timeline> {
        self.read_timeline(owner, target, search, after, limit, None)
    }

    /// A search result is a reference to a specific revision. Never fall
    /// through to a different question after an edit or deletion.
    pub fn locate_turn(
        &self,
        owner: &Credential,
        target: &Target,
        seq: i64,
        revision: i64,
        limit: usize,
    ) -> Result<Timeline> {
        self.read_timeline(owner, target, "", None, limit, Some((seq, revision)))
    }

    fn read_timeline(
        &self,
        owner: &Credential,
        target: &Target,
        search: &str,
        after: Option<&Cursor>,
        limit: usize,
        focus: Option<(i64, i64)>,
    ) -> Result<Timeline> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        let start;
        let after = if let Some((seq, revision)) = focus {
            if !(1..=100).contains(&limit) {
                return Err(Error::Invalid);
            }
            if history::epoch(db, &target.assistant)? != revision {
                return Err(Error::Stale);
            }
            let mut stmt = db.prepare_cached(
                "SELECT position FROM private_page WHERE owner=? AND position>=? ORDER BY position LIMIT ?",
            )?;
            let ids = stmt
                .query_map(
                    params![target.assistant, seq, (limit as i64 + 1) / 2],
                    |r| r.get(0),
                )?
                .collect::<rusqlite::Result<Vec<i64>>>()?;
            if ids.first() != Some(&seq) {
                return Err(Error::Missing);
            }
            start = Cursor::before(
                target,
                revision,
                ids.last().ok_or(Error::Missing)?.saturating_add(1),
                "",
            );
            Some(&start)
        } else {
            after
        };
        let page = history::page(db, target, search, after, limit)?;
        let mut next = page.next;
        let mut turns: Vec<Transcript> = Vec::new();
        let mut bytes = 0;
        for row in page.records {
            let turn = project(db, row)?;
            bytes += serde_json::to_vec(&turn).map_err(|_| Error::Storage)?.len();
            if bytes > 2 << 20
                && let Some(last) = turns.last()
            {
                next = Some(Cursor::before(target, page.revision, last.seq, search));
                break;
            }
            turns.push(turn);
        }
        if let Some((seq, revision)) = focus
            && !turns.iter().any(|t| t.seq == seq)
        {
            // Large intermediate traces must not crowd the requested row out.
            let cursor = Cursor::before(target, revision, seq.saturating_add(1), "");
            let single = history::page(db, target, "", Some(&cursor), 1)?;
            turns = vec![project(
                db,
                single.records.into_iter().next().ok_or(Error::Missing)?,
            )?];
            next = single.next;
        }
        let topics = match (turns.last(), turns.first()) {
            (Some(first), Some(last)) if search.is_empty() => db
                .prepare_cached(
                    "SELECT through_seq FROM chat_checkpoints WHERE assistant=?1 AND thread IS NULL
                 AND through_seq BETWEEN ?2 AND ?3 AND summary='' ORDER BY through_seq",
                )?
                .query_map(params![target.assistant, first.seq, last.seq], |r| r.get(0))?
                .collect::<rusqlite::Result<Vec<i64>>>()?,
            _ => vec![],
        };
        let checkpoint = if after.is_none() && search.is_empty() {
            Checkpoint::latest(db, &target.assistant, None)?
        } else {
            None
        };
        let (policy, _, revision) = super::conditions(db, &target.assistant)?;
        let selection = db.query_row(
            "SELECT coalesce((SELECT revision FROM chat_selection WHERE assistant=?),0)",
            [&target.assistant],
            |r| r.get(0),
        )?;
        let latest = crate::work::latest_private(db, &target.assistant)?;
        let mut replaceable = None;
        let tail = after.is_none() && search.is_empty();
        if tail && let Some(run) = turns.first().and_then(|t| t.version) {
            match super::question::may_replace(db, &target.assistant, run) {
                Ok(_) => replaceable = Some(run),
                Err(Error::Stale | Error::Missing | Error::Denied) => (),
                Err(error) => return Err(error),
            }
        }
        let can_compact = tail
            && db
                .prepare_cached(
                    "SELECT 1 FROM private_page WHERE owner=? AND position>? AND NOT pinned
             AND (run IS NULL OR phase IN (?,?)) LIMIT 1",
                )?
                .exists(params![
                    target.assistant,
                    checkpoint.as_ref().map_or(0, |c| c.through),
                    Phase::Answered,
                    Phase::Delivered
                ])?;
        let read_mark = turns
            .first()
            .filter(|_| tail)
            .map(|turn| crate::inbox::stamp(turn.seq, turn.version, turn.phase));
        Ok(Timeline {
            read_mark,
            turns,
            topics,
            revision,
            selection,
            policy,
            next,
            checkpoint: checkpoint.filter(|mark| !mark.text.is_empty()),
            latest,
            replaceable,
            can_compact,
        })
    }
}
