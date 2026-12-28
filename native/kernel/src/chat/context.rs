//! Projection and compaction change model input, never the original transcript.
use super::{Message, Request, Selection, history, plan, services};
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, archive, work};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{collections::VecDeque, path::Path};

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Compression {
    target: Target,
    revision: i64,
    selection: i64,
    through: i64,
    keep: usize,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    draft: String,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    prefix: Vec<Message>,
}
impl Compression {
    pub fn prefix(&self) -> &[Message] {
        &self.prefix
    }

    pub fn through(&self) -> i64 {
        self.through
    }

    /// Local extractive draft built from the previewed prefix (including
    /// confirmed tool outcomes and unfinished plan goals) for owner review.
    pub fn draft(&self) -> &str {
        &self.draft
    }
}

fn checkpoint(db: &Connection, assistant: &str) -> Result<(i64, Option<String>)> {
    Ok(db
        .query_row(
            "SELECT through_seq,summary FROM chat_checkpoints WHERE assistant=?",
            [assistant],
            |r| Ok((r.get(0)?, Some(r.get(1)?))),
        )
        .optional()?
        .unwrap_or_default())
}

fn save(db: &Connection, assistant: &str, through: i64, summary: &str) -> Result<()> {
    db.execute(
        "INSERT INTO chat_checkpoints VALUES (?1,?2,?3)
        ON CONFLICT(assistant) DO UPDATE SET through_seq=?2,summary=?3",
        params![assistant, through, summary],
    )?;
    Ok(())
}

struct Exchange {
    seq: i64,
    pinned: bool,
    messages: Vec<Message>,
    tools: Vec<String>,
    goal: Option<String>,
    cost: usize,
}

fn compact_value(value: &Value) -> String {
    // Never turn a partial ID, amount or path into a different receipt.
    match value {
        Value::Object(map) => map
            .iter()
            .map(|(key, v)| {
                let text = match v {
                    Value::Array(a) => format!("[{} items]", a.len()),
                    Value::Object(o) => o
                        .get("id")
                        .or_else(|| o.get("path"))
                        .map_or_else(|| format!("{{{} fields}}", o.len()), Value::to_string),
                    _ => v.to_string(),
                };
                if text.len() > 256 {
                    format!("{key}={MORE}")
                } else {
                    format!("{key}={text}")
                }
            })
            .collect::<Vec<_>>()
            .join(", "),
        Value::String(s) => s.to_owned(),
        other => other.to_string(),
    }
}

fn extract_batch_highlights(db: &Connection, run: i64) -> Result<(Vec<String>, Option<String>)> {
    let batches = history::batch_messages(db, run)?;
    if batches.is_empty() {
        return Ok((Vec::new(), None));
    }
    let goal = plan::Tracker::recover(&batches).unfinished_summary();
    let mut tools = Vec::new();
    let mut pending: &[super::ToolCall] = &[];
    for message in &batches {
        match message {
            Message::Assistant { calls, .. } => pending = calls,
            Message::Tool { id, value } => {
                if let Some(call) = pending.iter().find(|c| c.id == *id)
                    && call.name != plan::NAME
                    && !super::runner::is_refusal(value)
                {
                    let brief = compact_value(value);
                    if brief.is_empty() {
                        tools.push(call.name.clone());
                    } else {
                        tools.push(format!("{}({})", call.name, brief));
                    }
                }
            }
            _ => {}
        }
    }
    Ok((tools, goal))
}

/// Read older exchanges incrementally. Keep complete pairs; document bytes always
/// come from the sealed version, never from a workspace path supplied by a model.
fn each(
    db: &Connection,
    root: &Path,
    assistant: &str,
    before: i64,
    from: i64,
    mut emit: impl FnMut(Exchange) -> Result<()>,
) -> Result<()> {
    let mut stmt = db.prepare(
        "SELECT seq,run,question,answer,pinned,phase FROM chat_history WHERE assistant=?1
        AND seq<?2 AND (pinned OR seq>?3) AND (run IS NULL OR phase IN (?4,?5)) ORDER BY seq",
    )?;
    let mut rows = stmt.query(params![
        assistant,
        before,
        from,
        Phase::Answered,
        Phase::Delivered
    ])?;
    while let Some(r) = rows.next()? {
        let mut messages = vec![Message::User(r.get(2)?)];
        let run: Option<i64> = r.get(1)?;
        let answer = if r.get::<_, Option<Phase>>(5)? == Some(Phase::Delivered) {
            let version = archive::version(db, run.ok_or(Error::Storage)?, assistant)?;
            Some(String::from_utf8(archive::sealed(root, &version)?).map_err(|_| Error::Content)?)
        } else {
            r.get::<_, Option<String>>(3)?
        };
        if let Some(text) = answer.filter(|text| !text.trim().is_empty()) {
            messages.push(Message::Assistant {
                text,
                reasoning: None,
                calls: vec![],
            });
        }
        let (tools, goal) = match run {
            Some(run_id) => extract_batch_highlights(db, run_id)?,
            None => (Vec::new(), None),
        };
        let cost = cost(&messages)?;
        emit(Exchange {
            seq: r.get(0)?,
            pinned: r.get(4)?,
            messages,
            tools,
            goal,
            cost,
        })?;
    }
    Ok(())
}

fn measure<T: serde::Serialize>(input: &T) -> Result<usize> {
    Ok(serde_json::to_vec(input).map_err(|_| Error::Invalid)?.len())
}

/// Exact growth of a non-empty message array: each element plus its comma.
fn cost(messages: &[Message]) -> Result<usize> {
    messages.iter().map(|m| Ok(measure(m)? + 1)).sum()
}

/// Serialized size of text inside a JSON string, quotes excluded.
fn escaped(text: &str) -> Result<usize> {
    Ok(measure(&text)? - 2)
}

/// The summary is conversation data, never an instruction; the header says what it is.
const HEADER: &str = "Earlier chat:";
const MORE: &str = "\u{2026}";
/// Escaped "\n" between lines.
const SEP: usize = 2;
/// Prefer complete statements to equal-size fragments. Repeated list rows
/// have a common shape after abstracting numbers; a note in the middle
/// must not compete with hundreds of instances of the same template.
fn statements(input: &str) -> impl Iterator<Item = &str> {
    input
        .split_inclusive(['\n', '。', '！', '？', '；', '!', '?', ';'])
        .map(str::trim)
        .filter(|s| !s.is_empty())
}

fn shape(text: &str) -> String {
    let mut out = String::new();
    let mut digit = false;
    for c in text.chars() {
        if !c.is_ascii_digit() {
            out.push(c);
            digit = false;
        } else if !digit {
            out.push('#');
            digit = true;
        }
    }
    out
}

fn excerpt(input: &str, budget: usize) -> Result<Option<String>> {
    if escaped(input)? <= budget {
        return Ok(Some(input.to_owned()));
    }
    let mut count = std::collections::HashMap::new();
    let parts: Vec<_> = statements(input)
        .map(|s| {
            let key = shape(s);
            *count.entry(key.clone()).or_insert(0usize) += 1;
            (s, key)
        })
        .collect();
    let mut order: Vec<usize> = (0..parts.len()).collect();
    order.sort_by_key(|&i| (count[&parts[i].1], i.min(parts.len() - 1 - i), i));
    let mut chosen = vec![false; parts.len()];
    let mut left = budget;
    for i in order {
        // Account for a separator and possible omission markers on both sides.
        let bytes = escaped(parts[i].0)? + 1 + 2 * MORE.len();
        if bytes <= left {
            chosen[i] = true;
            left -= bytes;
        }
    }
    let mut out = String::new();
    for ((s, _), keep) in parts.into_iter().zip(chosen) {
        if keep {
            if !out.is_empty() {
                out.push(' ');
            }
            out.push_str(s);
        } else if !out.ends_with(MORE) {
            out.push_str(MORE);
        }
    }
    Ok((!out.is_empty() && out != MORE).then_some(out))
}

/// Collapse long runs of the same repeated character (>= 12) so padding or
/// dividers do not crowd out substantive tokens at any position in a message.
fn compact_runs(input: &str) -> String {
    let mut out = String::with_capacity(input.len());
    let mut chars = input.chars().peekable();
    while let Some(c) = chars.next() {
        let mut count = 1usize;
        while chars.peek() == Some(&c) {
            chars.next();
            count += 1;
        }
        if count >= 12
            && !c.is_numeric()
            && (out.is_empty() || out.ends_with(char::is_whitespace))
            && chars.peek().is_none_or(|next| next.is_whitespace())
        {
            if !out.is_empty() && !out.ends_with(' ') && chars.peek().is_some() {
                out.push(' ');
            }
        } else {
            for _ in 0..count {
                out.push(c);
            }
        }
    }
    let trimmed = out.trim();
    if trimmed.is_empty() && !input.trim().is_empty() {
        MORE.into()
    } else {
        trimmed.to_owned()
    }
}

fn framed(body: &str) -> Message {
    Message::Summary(format!("{HEADER}\n{body}"))
}

/// Bytes a framed summary costs in the request besides its body.
fn frame_cost() -> Result<usize> {
    Ok(cost(&[Message::Summary(String::new())])? + escaped(HEADER)? + SEP)
}

/// One summary line. `group` ties a user line to its answer; prior lines stand alone.
struct Piece {
    label: &'static str,
    text: String,
    len: usize,
    group: usize,
    prior: bool,
}

impl Piece {
    fn new(label: &'static str, text: &str, group: usize, prior: bool) -> Result<Option<Self>> {
        let text = compact_runs(text);
        if text.is_empty() {
            return Ok(None);
        }
        Ok(Some(Self {
            label,
            len: escaped(&text)?,
            text,
            group,
            prior,
        }))
    }

    fn need(&self) -> usize {
        self.label.len() + self.len.min(64)
    }
}

/// One folded exchange as role-labelled lines, including confirmed tool
/// outcomes and any unfinished plan goal from that turn.
fn exchange_pieces(exchange: &Exchange, group: usize) -> Result<Vec<Piece>> {
    let mut out = Vec::new();
    for message in &exchange.messages {
        out.extend(match message {
            Message::User(text) => Piece::new("U:", text, group, false)?,
            Message::Assistant { text, .. } => Piece::new("A:", text, group, false)?,
            _ => None,
        });
    }
    for tool in &exchange.tools {
        out.extend(Piece::new("T:", tool, group, false)?);
    }
    if let Some(goal) = &exchange.goal {
        out.extend(Piece::new("G:", goal, group, false)?);
    }
    Ok(out)
}

/// Body bytes of these lines, each followed by a separator; `least` uses minimal shares.
fn lines(pieces: &[Piece], least: bool) -> usize {
    pieces
        .iter()
        .map(|p| {
            SEP + if least {
                p.need()
            } else {
                p.label.len() + p.len
            }
        })
        .sum()
}

/// Keep a checkpoint intact when possible; never parse arbitrary owner
/// text as a command, receipt or new role.
fn prior_pieces(prior: &str) -> Result<Vec<Piece>> {
    Ok(vec![Piece {
        label: "",
        text: prior.to_owned(),
        len: escaped(prior)?,
        group: 0,
        prior: true,
    }])
}

/// Keep concise facts in full. Share the rest among oversized entries,
/// redistributing space returned by complete statements. Render chronologically.
fn condense(pieces: Vec<Piece>, budget: usize) -> Result<Option<String>> {
    if pieces.is_empty() {
        return Ok(None);
    }
    let mut result = vec![None; pieces.len()];
    let mut left = budget + SEP;
    let mut order: Vec<usize> = (0..pieces.len()).collect();
    order.sort_by_key(|&i| {
        let p = &pieces[i];
        let edge = p.group == 0 || p.group == pieces.last().unwrap().group;
        (!p.prior, !edge, p.len, i)
    });
    let mut oversized = Vec::new();
    for i in order {
        let p = &pieces[i];
        let size = p.label.len() + p.len + SEP;
        if size <= left && (p.len <= 256 || p.prior) {
            left -= size;
            result[i] = Some(format!("{}{}", p.label, p.text));
        } else {
            oversized.push(i);
        }
    }
    let mut remaining = oversized.len();
    for i in oversized {
        let p = &pieces[i];
        let overhead = p.label.len() + SEP;
        let share = (left / remaining).saturating_sub(overhead);
        remaining -= 1;
        if let Some(text) = excerpt(&p.text, share)? {
            left -= overhead + escaped(&text)?;
            result[i] = Some(format!("{}{text}", p.label));
        }
    }
    // Do not replace a whole instruction with the answer alone. An earlier
    // checkpoint can itself carry owner edits, and must remain represented.
    if pieces.iter().zip(&result).any(|(piece, line)| {
        line.is_none() && (piece.prior || (piece.group == 0 && piece.label == "U:"))
    }) {
        return Ok(None);
    }
    let mut lines = Vec::new();
    let mut gap = false;
    for line in result {
        match line {
            Some(s) => {
                lines.push(s);
                gap = false;
            }
            None if !gap && left >= MORE.len() + SEP => {
                lines.push(MORE.to_owned());
                left -= MORE.len() + SEP;
                gap = true;
            }
            None => {}
        }
    }
    Ok(lines.iter().any(|s| s != MORE).then(|| lines.join("\n")))
}

fn collect_prefix(
    db: &Connection,
    root: &Path,
    assistant: &str,
    keep: usize,
) -> Result<(i64, Vec<Message>, Vec<Piece>)> {
    if keep == 0 || keep > 4096 {
        return Err(Error::Invalid);
    }
    let (from, prior) = checkpoint(db, assistant)?;
    let mut prefix: Vec<_> = prior.as_deref().map(framed).into_iter().collect();
    let mut pieces = prior
        .as_deref()
        .map(prior_pieces)
        .transpose()?
        .unwrap_or_default();
    let mut group = pieces.len();
    let mut latest = VecDeque::new();
    let mut bytes = measure(&prefix)?;
    let mut through = from;
    each(db, root, assistant, i64::MAX, from, |entry| {
        if !entry.pinned {
            bytes += entry.cost;
            if bytes > 8 << 20 {
                return Err(Error::Budget);
            }
            latest.push_back(entry);
            if latest.len() > keep {
                let first = latest.pop_front().ok_or(Error::Storage)?;
                through = first.seq;
                pieces.extend(exchange_pieces(&first, group)?);
                group += 1;
                prefix.extend(first.messages);
            }
        }
        Ok(())
    })?;
    if through <= from {
        return Err(Error::Missing);
    }
    Ok((through, prefix, pieces))
}

impl Home {
    /// Preview never contains the tail, pinned exchanges or an unsubmitted user draft.
    /// The summarizer runs outside the connection mutex; committing uses an exact CAS.
    pub fn compression_preview(
        &self,
        owner: &Credential,
        target: &Target,
        keep: usize,
    ) -> Result<Compression> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        let assistant = &target.assistant;
        work::idle(db, assistant)?;
        let model = services::selection(db, assistant)?.ok_or(Error::Missing)?;
        let (through, prefix, pieces) = collect_prefix(db, &self.root, assistant, keep)?;
        let cap = ((model.model.input_bytes()) / 4)
            .min(16 << 10)
            .saturating_sub(frame_cost()?);
        let draft = if cap > 0 {
            condense(pieces, cap)?.unwrap_or_default()
        } else {
            String::new()
        };
        Ok(Compression {
            target: target.clone(),
            revision: history::epoch(db, assistant)?,
            selection: model.revision,
            through,
            keep,
            draft,
            prefix,
        })
    }

    /// `summary` replaces the previewed prefix, prior checkpoint included.
    pub fn apply_compression(
        &self,
        owner: &Credential,
        plan: &Compression,
        summary: &str,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, &plan.target)?;
        let assistant = &plan.target.assistant;
        work::idle(&tx, assistant)?;
        let model = services::selection(&tx, assistant)?.ok_or(Error::Stale)?;
        if model.revision != plan.selection || history::epoch(&tx, assistant)? != plan.revision {
            return Err(Error::Stale);
        }
        let (actual_through, actual_prefix, _) =
            collect_prefix(&tx, &self.root, assistant, plan.keep).map_err(|e| match e {
                Error::Missing => Error::Stale,
                other => other,
            })?;
        if actual_through != plan.through {
            return Err(Error::Stale);
        }
        let length = measure(&framed(summary))?;
        if summary.trim().is_empty()
            || length >= measure(&actual_prefix)?
            || length > model.model.input_bytes()
        {
            return Err(Error::Budget);
        }
        save(&tx, assistant, actual_through, summary)?;
        super::invalidate(&tx, assistant, false)?;
        tx.commit()?;
        Ok(())
    }
}

pub(super) fn fits(request: &Request, model: &Selection) -> Result<()> {
    if measure(request)? > model.model.input_bytes() {
        return Err(Error::Budget);
    }
    Ok(())
}

/// Mandatory input is decided first: the system context, tools, the pending
/// question with all its batches, and pinned exchanges. Only if that alone
/// exceeds the window is the request refused. History then fills newest to
/// oldest, after reserving room for a summary of whatever does not fit; the
/// older remainder is folded, with the prior checkpoint, into a local summary.
pub(super) fn project(
    db: &Connection,
    root: &Path,
    assistant: &str,
    seq: i64,
    request: &mut Request,
    model: &Selection,
) -> Result<()> {
    let limit = model.model.input_bytes();
    let (from, prior) = checkpoint(db, assistant)?;
    let mut pinned = vec![];
    let mut rows = vec![];
    each(db, root, assistant, seq, from, |entry| {
        if entry.pinned {
            pinned.push(entry);
        } else {
            rows.push(entry);
        }
        Ok(())
    })?;
    let mandatory = measure(request)? + pinned.iter().map(|p| p.cost).sum::<usize>();
    let room = limit.checked_sub(mandatory).ok_or(Error::Budget)?;
    let total: usize = rows.iter().map(|r| r.cost).sum();
    let prior_cost = prior
        .as_deref()
        .map(|s| cost(&[framed(s)]))
        .transpose()?
        .unwrap_or(0);
    let (summary, tail, through) = if total + prior_cost <= room {
        (prior, rows, from)
    } else {
        let cap = (limit / 2).min(16 << 10);
        let frame = frame_cost()?;
        let body_cap = cap.saturating_sub(frame);
        let prior_pieces = prior
            .as_deref()
            .map(prior_pieces)
            .transpose()?
            .unwrap_or_default();
        let base = prior_pieces.len();
        let folded: Vec<Vec<Piece>> = rows
            .iter()
            .enumerate()
            .map(|(i, row)| exchange_pieces(row, base + i))
            .collect::<Result<_>>()?;
        // Summary sizes of everything before each split: unclipped, and at minimal shares.
        let (mut full, mut least) = (vec![lines(&prior_pieces, false)], vec![]);
        least.push(lines(&prior_pieces, true));
        for pieces in &folded {
            full.push(full[full.len() - 1] + lines(pieces, false));
            least.push(least[least.len() - 1] + lines(pieces, true));
        }
        // Newest first. The newest exchange needs only room for a minimal summary of
        // the rest; older ones stay verbatim only while the rest still fits in full.
        let mut kept = 0;
        let mut start = rows.len();
        while start > 0 {
            let rest = start - 1;
            let summary = if start == rows.len() {
                least[rest]
            } else {
                full[rest]
            };
            let reserve = if summary == 0 {
                0
            } else {
                frame + summary.min(body_cap)
            };
            if kept + rows[rest].cost + reserve > room {
                break;
            }
            kept += rows[rest].cost;
            start = rest;
        }
        let tail = rows.split_off(start);
        let summary_cap = if tail.is_empty() {
            room.min(16 << 10)
        } else {
            cap.min(room - kept)
        };
        let budget = summary_cap.checked_sub(frame).ok_or(Error::Budget)?;
        let mut pieces = prior_pieces;
        pieces.extend(folded.into_iter().take(start).flatten());
        let summary = condense(pieces, budget)?.ok_or(Error::Budget)?;
        let through = rows.last().map_or(from, |r| r.seq);
        (Some(summary), tail, through)
    };
    let mut messages: Vec<_> = summary.as_deref().map(framed).into_iter().collect();
    let mut history = pinned;
    history.extend(tail);
    history.sort_by_key(|item| item.seq);
    for pair in history {
        messages.extend(pair.messages);
    }
    messages.append(&mut request.messages);
    request.messages = messages;
    fits(request, model)?;
    if through > from {
        save(
            db,
            assistant,
            through,
            summary.as_deref().ok_or(Error::Storage)?,
        )?;
        super::invalidate(db, assistant, false)?;
    }
    Ok(())
}
