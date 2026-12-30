//! Projection and compaction change model input, never the original transcript.
use super::{Message, Request, Selection, history, plan, services};
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, archive};
use crate::{
    channels::ChannelTools,
    resources::{Audience, Resources},
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::path::Path;

fn checkpoint(
    db: &Connection,
    assistant: &str,
    thread: Option<i64>,
) -> Result<(i64, Option<String>)> {
    Ok(super::Checkpoint::latest(db, assistant, thread)?
        .map(|c| (c.through, (!c.text.is_empty()).then_some(c.text)))
        .unwrap_or_default())
}

pub(super) fn save(
    db: &Connection,
    assistant: &str,
    thread: Option<i64>,
    through: i64,
    summary: &str,
) -> Result<()> {
    db.execute(
        "INSERT INTO chat_checkpoints(assistant,thread,through_seq,summary) VALUES (?,?,?,?)",
        params![assistant, thread, through, summary],
    )?;
    Ok(())
}

struct Exchange {
    seq: i64,
    run: Option<i64>,
    pinned: bool,
    messages: Vec<Message>,
    cost: usize,
    prelude: std::ops::Range<usize>,
    covered: usize,
}

const MORE: &str = "…";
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
    let batches: Vec<_> = history::batches(db, run)?
        .into_iter()
        .flat_map(|batch| batch.messages)
        .collect();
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
    selected: &Selection,
    before: i64,
    from: i64,
    thread: Option<i64>,
    mut emit: impl FnMut(Exchange) -> Result<()>,
) -> Result<()> {
    // A single "pinned OR seq>?" scans the whole archive even when the
    // checkpoint is fresh. Both ranges below have a matching index.
    let mut stmt = db.prepare_cached(if thread.is_some() {
        "SELECT h.seq,h.run,h.question,h.answer,0,h.phase,h.tool_run,h.has_inputs,h.review_reply
         FROM ch_work_turns w JOIN chat_journal h ON h.run=w.run
         WHERE w.thread=?6 AND h.assistant=?1 AND h.seq<?2 AND h.seq>?3
           AND w.run>coalesce((SELECT run FROM messages WHERE seq=?3),0)
         ORDER BY w.run"
    } else {
        "SELECT seq,run,question,answer,pinned,phase,tool_run,has_inputs,review_reply
         FROM chat_history WHERE assistant=?1 AND pinned AND seq<=?3 AND seq<?2
           AND seq>coalesce((SELECT max(through_seq) FROM chat_checkpoints INDEXED BY chat_topics
               WHERE assistant=?1 AND thread IS NULL AND summary=''),0)
           AND (run IS NULL OR phase IN (?4,?5))
         UNION ALL
         SELECT position,run,question,answer,pinned,phase,tool_run,has_inputs,review_reply
         FROM private_page WHERE owner=?1 AND position>?3 AND position<?2 AND ?6 IS NULL
           AND (run IS NULL OR phase IN (?4,?5)) ORDER BY 1"
    })?;
    let mut rows = stmt.query(params![
        assistant,
        before,
        from,
        Phase::Answered,
        Phase::Delivered,
        thread
    ])?;
    while let Some(r) = rows.next()? {
        let run: Option<i64> = r.get(1)?;
        let phase: Option<Phase> = r.get(5)?;
        let incomplete = thread.is_some() && phase != Some(Phase::Answered);
        // The original assignment lives outside the foldable prefix.
        let mut messages = vec![];
        if thread.is_none() || run != thread {
            super::attachments::append(db, r.get(0)?, None, r.get(2)?, None, &mut messages)?;
        }
        let prelude_start = messages.len();
        if r.get::<_, bool>(8)?
            && let Some(id) = run
        {
            messages.extend(super::reply::prelude(id));
        }
        let prelude = prelude_start..messages.len();
        let mut covered = 0;
        let tool_run: Option<i64> = r.get(6)?;
        if let Some(id) = run {
            let additions = if r.get::<_, bool>(7)? {
                super::input::read(db, id)?
            } else {
                vec![]
            };
            if thread.is_none() && tool_run.is_some() {
                covered = super::compact::append_history(
                    db,
                    id,
                    r.get(0)?,
                    additions,
                    selected,
                    &mut messages,
                )?;
            } else {
                for mut item in additions {
                    if incomplete {
                        item.fragment = None;
                    }
                    item.present(db, r.get(0)?, None, &mut messages)?;
                }
            }
        }
        if incomplete && let Some(id) = tool_run {
            let (confirmed, plan) = extract_batch_highlights(db, id)?;
            if !confirmed.is_empty() || plan.is_some() {
                messages.push(Message::Summary(
                    serde_json::json!({
                        "unfinished":true, "confirmed_tools":confirmed, "plan":plan,
                    })
                    .to_string(),
                ));
            }
        }
        let answer = if phase == Some(Phase::Delivered) {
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
        let cost = cost(&messages)?;
        emit(Exchange {
            seq: r.get(0)?,
            run,
            pinned: r.get(4)?,
            messages,
            cost,
            prelude,
            covered,
        })?;
    }
    Ok(())
}

pub(crate) fn measure<T: serde::Serialize>(input: &T) -> Result<usize> {
    // Measuring a long request must not allocate another copy of the request.
    #[derive(Default)]
    struct Counter(usize);
    impl std::io::Write for Counter {
        fn write(&mut self, data: &[u8]) -> std::io::Result<usize> {
            self.0 += data.len();
            Ok(data.len())
        }
        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }
    let mut bytes = Counter::default();
    serde_json::to_writer(&mut bytes, input).map_err(|_| Error::Invalid)?;
    Ok(bytes.0)
}

/// Exact growth of a non-empty message array: each element plus its comma.
pub(crate) fn cost(messages: &[Message]) -> Result<usize> {
    messages.iter().map(|m| Ok(measure(m)? + 1)).sum()
}

const HEADER: &str = "Notes on the earlier conversation, written when it was compacted. Each entry cites record numbers that history tools can open.
The approaches taken so far are part of the record, not a plan. Each new message is a fresh start for your own judgment and ideas.";

pub(crate) fn framed(body: &str) -> Message {
    Message::Summary(format!("{HEADER}\n{body}"))
}

/// The resident installs these same hosts for dispatch. Looking up the
/// local tool menu must never acquire the home lock while calling the host.
pub struct ContextMeter<'a> {
    pub resources: Resources<'a>,
    pub channels: ChannelTools<'a>,
    pub place: Option<&'a str>,
}

pub(crate) struct NextRequest {
    pub run: i64,
    delivery: Option<(i64, String)>,
}

impl NextRequest {
    pub(crate) fn new(db: &Connection) -> Result<Self> {
        Ok(Self {
            run: db.query_row(
                "SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name='runs'),0)+1",
                [],
                |r| r.get(0),
            )?,
            delivery: super::reply::preview(db)?,
        })
    }

    fn delivery(&self, model: &super::Preset) -> Option<&(i64, String)> {
        self.delivery.as_ref().filter(|_| model.tools)
    }

    pub(crate) fn units(
        &self,
        home: &Home,
        meter: &ContextMeter<'_>,
        target: &Target,
        audience: Audience,
        model: &super::Preset,
        files: bool,
        messages: usize,
    ) -> Result<usize> {
        let (mut frame, extensions) = self.frame(home, meter, target, audience, model, files)?;
        let messages = messages.saturating_add(cost(&frame.messages)?);
        frame.messages.clear();
        // Empty brackets are already in the frame. Only a nonempty
        // sequence has a final comma to remove from cost().
        Ok(model.units(
            measure(&frame)?
                .saturating_add(extensions)
                .saturating_add(messages.saturating_sub(1)),
        ))
    }

    pub(super) fn frame(
        &self,
        home: &Home,
        meter: &ContextMeter<'_>,
        target: &Target,
        audience: Audience,
        model: &super::Preset,
        files: bool,
    ) -> Result<(Request, usize)> {
        let mut tools = Vec::new();
        let mut prelude = Vec::new();
        let mut extensions = 0;
        if model.tools {
            let mut catalog = super::catalog::Catalog::default();
            if let Some((_, rules)) = self.delivery(model) {
                catalog.install(
                    &super::reply::Protocol,
                    super::reply::specs(rules),
                    &mut tools,
                )?;
                prelude = super::reply::prelude(self.run);
            }
            let channels = meter.channels.draft_specs(target, audience)?;
            let slots = super::catalog::remaining(&tools).saturating_sub(channels.len());
            let (resources, bytes) = meter
                .resources
                .draft_specs(target, audience, files, slots)?;
            extensions = bytes;
            catalog.install(&meter.resources, resources, &mut tools)?;
            catalog.install(&meter.channels, channels, &mut tools)?;
            super::catalog::finish(&mut tools)?;
        }
        let mut frame = super::prompt::frame(
            &home.state()?.db,
            &target.assistant,
            super::prompt::Source::Draft(audience),
            meter.place,
            model,
            tools,
        )?;
        frame.messages = prelude;
        Ok((frame, extensions))
    }
}

// One estimate of the current window, separate from summed usage across calls.
// A draft edit carries the last reading; no archived queries on each keystroke.
#[derive(Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Reading {
    target: Target,
    thread: Option<i64>,
    latest: Option<i64>,
    phase: Option<Phase>,
    rule: Option<i64>,
    policy: i64,
    through: i64,
    selection: i64,
    history: i64,
    history_bytes: usize,
    cache: Option<f64>,
    units: usize,
}

impl Reading {
    pub(crate) fn units(&self) -> usize {
        self.units
    }
}

impl Home {
    pub fn context_reading(
        &self,
        owner: &Credential,
        target: &Target,
        thread: Option<i64>,
        draft: crate::inbox::Draft,
        base: Option<Reading>,
        inputs: &ContextMeter<'_>,
    ) -> Result<Option<Reading>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        let who = &target.assistant;
        let Some(selected) = services::selection(db, who)? else {
            return Ok(None);
        };
        let model = &selected.model;
        let next = NextRequest::new(db)?;
        let rule = next.delivery(model).map(|(id, _)| *id);
        let policy: i64 =
            db.query_row("SELECT policy FROM assistants WHERE id=?", [who], |row| {
                row.get(0)
            })?;
        let history = history::epoch(db, who)?;
        let (latest, phase): (Option<i64>, Option<Phase>) = if let Some(id) = thread {
            db.query_row(
                "SELECT run,phase FROM ch_inbox WHERE thread=? AND assistant=?",
                params![id, who],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Denied)?
        } else {
            db.query_row(
                "SELECT run,phase FROM private_page WHERE owner=? ORDER BY position DESC LIMIT 1",
                [who],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .unwrap_or_default()
        };
        let through=db.query_row("SELECT coalesce(max(through_seq),0) FROM chat_checkpoints WHERE assistant=? AND thread IS ?",params![who,thread],|r|r.get::<_,i64>(0))?;
        let mut meter = if let Some(old) = base.filter(|r| {
            r.target == *target
                && r.thread == thread
                && r.latest == latest
                && r.phase == phase
                && r.rule == rule
                && r.policy == policy
                && !phase.is_some_and(Phase::running)
                && r.through == through
                && r.selection == selected.revision
                && r.history == history
                && r.history_bytes <= 1 << 30
        }) {
            old
        } else {
            let (from, prior) = checkpoint(db, who, thread)?;
            let cache: Option<f64> = db.query_row(
                "SELECT 1.0*cached_tokens/nullif(input_tokens,0) FROM chat_turns t JOIN runs r ON r.id=t.run
                 WHERE t.run=? AND selection=? AND service=? AND model=? AND reply_rule IS ? AND r.policy=?",
                params![latest,selected.revision,selected.service,model.name,rule,policy], |r| r.get(0)).optional()?.flatten();
            let mut bytes = 0usize;
            if let Some(summary) = prior {
                bytes += cost(&[framed(&summary)])?;
                if thread.is_none() {
                    bytes += cost(&preserved(db, who, from)?)?;
                }
            }
            if let Some(id) = thread {
                let (_, goal) = assignment(db, who, id)?;
                bytes += cost(&[Message::User(goal)])?;
            }
            each(
                db,
                &self.root,
                who,
                &selected,
                i64::MAX,
                from,
                thread,
                |exchange| {
                    bytes = bytes.saturating_add(exchange.cost);
                    Ok(())
                },
            )?;
            let cache = cache.filter(|v| (0.0..=1.0).contains(v));
            Reading {
                target: target.clone(),
                thread,
                latest,
                phase,
                rule,
                policy,
                through,
                selection: selected.revision,
                history,
                history_bytes: bytes,
                cache,
                units: 0,
            }
        };
        drop(state);
        let audience = thread.map_or(Audience::Private, Audience::Work);
        meter.units = next.units(
            self,
            inputs,
            target,
            audience,
            model,
            !draft.files.is_empty(),
            meter
                .history_bytes
                .saturating_add(super::attachments::draft_bytes(self, model, draft)?),
        )?;
        Ok(Some(meter))
    }
}

pub(super) fn fits(request: &Request, model: &Selection) -> Result<()> {
    if measure(request)? > model.model.input_bytes() {
        return Err(Error::Budget);
    }
    Ok(())
}

pub(super) fn assignment(db: &Connection, assistant: &str, id: i64) -> Result<(i64, String)> {
    Ok(db.query_row(
        "SELECT seq,content FROM messages WHERE run=? AND assistant=? AND reply=0",
        params![id, assistant],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?)
}

/// A final checkpoint leaves the owner's last input outside its text. Read
/// the actual stored line (including a mid-turn correction), never infer it
/// from the assistant's notes. Empty checkpoints start new topics.
fn preserved(db: &Connection, who: &str, through: i64) -> Result<Vec<Message>> {
    let Some((run, question)) = db
        .query_row(
            "SELECT run,question FROM chat_history WHERE assistant=?1 AND seq=?2 AND NOT pinned AND run IS NOT NULL",
            params![who, through],
            |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)),
        )
        .optional()?
    else {
        return Ok(vec![]);
    };
    // A later answer does not consume this line. Only the next successful
    // checkpoint can do that. A rejected tail may have a confirmed first
    // attempt and a separately accepted earlier checkpoint in the same run.
    if !db
        .prepare_cached(
            "SELECT 1 FROM chat_operations o CROSS JOIN runs r ON o.run=r.id
         WHERE r.assistant=?1 AND r.phase=?2 AND r.id>?3 AND o.summary_key=?4
           AND o.outcome='confirmed' AND NOT EXISTS (
              SELECT 1 FROM chat_operations retry WHERE retry.run=r.id
              AND retry.summary_key=?4 AND retry.summary_rejection IS NOT NULL)",
        )?
        .exists(params![
            who,
            Phase::Compacted,
            run,
            super::compact::terminal_key(who, run)
        ])?
    {
        return Ok(vec![]);
    }
    let mut message = Vec::new();
    if let Some(mut last) = super::input::read(db, run)?.pop() {
        last.fragment = None;
        last.present(db, through, None, &mut message)?;
    } else {
        super::attachments::append(db, through, None, question, None, &mut message)?;
    }
    Ok(message)
}

/// Project real history before choosing any summary. Pins, the work contract
/// and the latest owner's input are outside the replaceable ranges.
pub(super) fn project(
    db: &Connection,
    root: &Path,
    active: &super::runner::Active,
    seq: i64,
    request: &mut Request,
) -> Result<super::compact::Window> {
    let assistant = &active.target.assistant;
    let thread = active.thread;
    let (from, prior) = checkpoint(db, assistant, thread)?;
    let manual = seq == i64::MAX;
    let mut messages = Vec::new();
    let mut rows = Vec::new();
    let mut pinned = Vec::new();
    if let Some(id) = thread {
        let (first, goal) = assignment(db, assistant, id)?;
        if first < seq {
            messages.push(Message::User(goal));
        }
    }
    let start = messages.len();
    let mut carry = None;
    if let Some(text) = prior.as_deref() {
        messages.push(framed(text));
        if thread.is_none() {
            let owner = preserved(db, assistant, from)?;
            if !owner.is_empty() {
                messages.extend(owner);
                carry = Some((from, messages.len()));
            }
        }
    }
    each(
        db,
        root,
        assistant,
        &active.chosen,
        seq,
        from,
        thread,
        |entry| {
            rows.push(entry);
            Ok(())
        },
    )?;
    let final_seq = manual.then(|| rows.last().map(|r| r.seq)).flatten();
    let mut spans = vec![];
    for mut row in rows {
        if row.pinned || (thread.is_some() && final_seq == Some(row.seq)) {
            pinned.extend(row.messages);
            continue;
        }
        let terminal = final_seq == Some(row.seq);
        if terminal
            && let Some(index) = row
                .messages
                .iter()
                .rposition(|m| matches!(m, Message::User(_)))
        {
            if index < row.prelude.start {
                row.prelude.start -= 1;
                row.prelude.end -= 1;
            }
            pinned.push(row.messages.remove(index));
        }
        if row.messages.is_empty() {
            continue;
        }
        messages.extend(row.messages);
        spans.push(super::compact::Span {
            seq: row.seq,
            end: messages.len(),
            terminal: row.run.filter(|_| terminal),
            prelude: row.prelude,
            covered: row.covered,
        });
    }
    messages.extend(pinned);
    let current = messages.len();
    messages.append(&mut request.messages);
    request.messages = messages;
    Ok(super::compact::Window::history(
        start, spans, current, seq, prior, carry,
    ))
}
