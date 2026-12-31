//! One runner for every route. Model transports and tool hosts are injected by
//! the trusted process, never by the client. No database lock crosses either call.
use super::{
    ChatModel, Delta, Message, Request, Selection, ToolCall, ToolResult, Tools, Turn, context,
    effects, history, input,
    plan::{self, Tracker, code},
    reply, services,
};
use crate::{Error, Home, Phase, Result, Target, archive, channels, resources, work};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::Value;
use std::{
    borrow::Cow,
    collections::HashSet,
    sync::{Arc, atomic::AtomicBool},
    time::Duration,
};

enum Parallel<'a> {
    Readers(&'a [&'a (dyn Tools + Sync)]),
    Reviewed(&'a dyn super::ReviewedBatch),
}

const MAX_CALLS: usize = 128;
pub(super) const MAX_BYTES: usize = 1 << 20;
/// Waits before automatic retries of a model step the service confirmed it
/// did not perform (`Retryable`). Each wait is capped; a stop ends it.
pub(super) const RETRY_DELAYS: &[Duration] = &[
    Duration::from_secs(1),
    Duration::from_secs(2),
    Duration::from_secs(4),
];
const MAX_RETRY_DELAY: Duration = Duration::from_secs(30);
const STOP_POLL: Duration = Duration::from_millis(100);

#[derive(Debug, Clone, PartialEq)]
pub enum Progress {
    Reset,
    Draft(Delta),
    ToolConfirmed { call: String },
}

pub struct Runtime<'a> {
    summary: Option<(&'a str, i64, &'a dyn ChatModel)>,
    service: &'a str,
    model: &'a dyn ChatModel,
    vision: Option<&'a str>,
    preset_vision: bool,
    place: Option<&'a str>,
    meter: Option<&'a super::ContextMeter<'a>>,
    tools: Vec<&'a dyn Tools>,
    observer: Option<&'a dyn Fn(Progress)>,
    yield_signal: Option<&'a dyn Fn() -> bool>,
    interrupt: Option<Arc<AtomicBool>>,
    retry: &'a [Duration],
}
impl<'a> Runtime<'a> {
    pub fn new(service: &'a str, model: &'a dyn ChatModel) -> Self {
        Self {
            summary: None,
            service,
            model,
            vision: None,
            preset_vision: false,
            place: None,
            meter: None,
            tools: Vec::new(),
            observer: None,
            yield_signal: None,
            interrupt: None,
            retry: RETRY_DELAYS,
        }
    }
    /// Only the worker's own transport may be interrupted by an owner input.
    pub fn interactive(mut self, signal: Arc<AtomicBool>) -> Self {
        self.interrupt = Some(signal);
        self
    }
    pub fn with_summary(
        mut self,
        service: &'a str,
        revision: i64,
        model: &'a dyn ChatModel,
    ) -> Self {
        self.summary = Some((service, revision, model));
        self
    }
    pub fn with_context_meter(mut self, meter: &'a super::ContextMeter<'a>) -> Self {
        self.meter = Some(meter);
        self
    }
    pub(super) fn summary_model(
        &self,
        policy: &super::CompactionPolicy,
    ) -> Result<&'a dyn ChatModel> {
        let Some(t) = &policy.summary else {
            return Ok(self.model);
        };
        self.summary
            .filter(|(service, revision, _)| *service == t.service && *revision == t.revision)
            .map(|(_, _, m)| m)
            .ok_or(Error::Missing)
    }
    /// Ask the runner to yield a scheduled task at the next clean batch boundary
    /// (for example when a mobile/OS background wake window is about to close).
    pub fn yield_when(mut self, signal: &'a dyn Fn() -> bool) -> Self {
        self.yield_signal = Some(signal);
        self
    }
    fn should_yield(&self) -> bool {
        self.yield_signal.is_some_and(|cb| cb())
    }
    /// One automatic retry per entry, after waiting that long (capped at 30 s).
    /// An empty list leaves every `Retryable` step to the owner's Continue.
    pub fn retry_delays(mut self, delays: &'a [Duration]) -> Self {
        self.retry = delays;
        self
    }
    /// The device this host runs on, in words the model can relate to files and commands.
    pub fn at(mut self, place: &'a str) -> Self {
        self.place = Some(place);
        self
    }
    pub fn with_vision(mut self, model: &'a str) -> Self {
        self.vision = Some(model);
        self
    }
    /// Allow visual input whenever the selected model preset declares `vision: true`
    /// and the transport supports multimodal image parts.
    pub fn with_preset_vision(mut self) -> Self {
        self.preset_vision = true;
        self
    }
    pub fn with_tools(mut self, tools: &'a dyn Tools) -> Self {
        self.tools.push(tools);
        self
    }
    pub fn observe(mut self, observer: &'a dyn Fn(Progress)) -> Self {
        self.observer = Some(observer);
        self
    }
    fn emit(&self, event: Progress) {
        if let Some(cb) = self.observer {
            cb(event);
        }
    }
}

pub(super) struct Active {
    pub run: i64,
    pub(super) target: Target,
    pub(super) scoped: bool,
    pub(super) thread: Option<i64>,
    manual_epoch: Option<i64>,
    pub(super) compaction: Option<super::CompactionPolicy>,
    task: bool,
    pub(super) chosen: Selection,
}

/// Capture the initial set before a host ingests any tool result. A later call
/// can verify the stamp, never replace it with a more recent authorization.
pub(crate) fn bind_resources(db: &Connection, assistant: &str, run: i64) -> Result<()> {
    let stamp = resources::authority(db, assistant, run)?;
    if db.execute(
        "UPDATE chat_turns SET resource_stamp=?1 WHERE run=?2 AND (resource_stamp IS NULL OR resource_stamp=?1)",
        params![stamp,run],
    )? != 1 {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(crate) fn check_resources(db: &Connection, assistant: &str, run: i64) -> Result<()> {
    let stamp = db.query_row(
        "SELECT resource_stamp FROM chat_turns WHERE run=?",
        [run],
        |r| r.get::<_, Option<i64>>(0),
    )?;
    if let Some(expected) = stamp
        && resources::authority(db, assistant, run)? != expected
    {
        return Err(Error::Stale);
    }
    Ok(())
}

impl Active {
    fn claim(home: &Home, run: i64, runtime: &Runtime<'_>) -> Result<Self> {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        if work::phase(&tx, run)? != Phase::Accepted {
            return Err(Error::Stale);
        }
        let (assistant, scoped, revision, expected, model_name, manual_epoch) = tx
            .query_row(
                "SELECT r.assistant,r.scope,c.selection,c.service,c.model,c.manual_epoch
                 FROM runs r JOIN chat_turns c ON c.run=r.id WHERE r.id=?",
                [run],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get::<_, String>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, Option<i64>>(5)?,
                    ))
                },
            )
            .optional()?
            .ok_or(Error::Stale)?;
        let service = runtime.service;
        if expected != service {
            return Err(Error::Denied);
        }
        resources::settled(&tx, run)?;
        let task = scoped && channels::is_task_run(&tx, run)?;
        let thread = channels::work_thread(&tx, run)?;
        let compaction = super::CompactionPolicy::read(&tx, run)?;
        let chosen_opt = if task {
            services::preset_for(&tx, service, revision, &model_name)?
        } else {
            services::selection(&tx, &assistant)?
                .filter(|s| s.revision == revision && s.service == service)
        };
        let Some(chosen) = chosen_opt else {
            work::transition(&tx, run, Phase::Accepted, Phase::Changed)?;
            tx.commit()?;
            return Err(Error::Stale);
        };
        if chosen.model.tools
            && let Err(error) = bind_resources(&tx, &assistant, run)
        {
            if matches!(error, Error::Stale) {
                work::transition(&tx, run, Phase::Accepted, Phase::Changed)?;
                tx.commit()?;
            }
            return Err(error);
        }
        work::transition(&tx, run, Phase::Accepted, Phase::Requesting)?;
        let token = if manual_epoch.is_none() && runtime.interrupt.is_some() {
            Self::window_token(&tx, run)?
        } else {
            None
        };
        tx.commit()?;
        if let (Some(token), Some(signal)) = (token, &runtime.interrupt) {
            state
                .inputs
                .entry(run)
                .or_default()
                .open(token, signal.clone());
        }
        Ok(Self {
            run,
            target: Target {
                home: home.id.clone(),
                assistant,
            },
            scoped,
            thread,
            manual_epoch,
            compaction,
            task,
            chosen,
        })
    }

    pub(super) fn check(&self, db: &Connection) -> Result<()> {
        let valid = if self.task {
            db.prepare(
                "SELECT 1 FROM runs r JOIN assistants a ON a.id=r.assistant
                 JOIN chat_services v ON v.id=? AND v.revision=? AND v.presets IS NOT NULL,
                 json_each(v.presets) j
                 WHERE r.id=? AND r.phase=? AND a.policy=r.policy
                   AND json_extract(j.value,'$.name')=?",
            )?
            .exists(params![
                self.chosen.service,
                self.chosen.revision,
                self.run,
                Phase::Requesting,
                self.chosen.model.name
            ])?
        } else {
            db.prepare(
                "SELECT 1 FROM runs r JOIN chat_selection s ON s.assistant=r.assistant
            JOIN assistants a ON a.id=r.assistant WHERE r.id=? AND r.phase=? AND s.revision=?
            AND s.service=? AND s.model=? AND a.policy=r.policy",
            )?
            .exists(params![
                self.run,
                Phase::Requesting,
                self.chosen.revision,
                self.chosen.service,
                self.chosen.model.name
            ])?
        };
        if !valid
            || (self.manual_epoch.is_some()
                && !self.scoped
                && self.manual_epoch != Some(history::epoch(db, &self.target.assistant)?))
        {
            return Err(Error::Stale);
        }
        if self.scoped {
            channels::validate_live(db, self.run)?;
        }
        Ok(())
    }

    pub(super) fn cancelled(&self, home: &Home) -> bool {
        home.state().and_then(|s| self.check(&s.db)).is_err()
    }

    fn catalog<'a>(
        &self,
        home: &Home,
        runtime: &Runtime<'a>,
    ) -> Result<(Vec<super::ToolSpec>, super::catalog::Catalog<'a>, bool)> {
        let mut tools = vec![];
        let mut catalog = super::catalog::Catalog::default();
        let mut delivery = false;
        if self.chosen.model.tools {
            if let Some(rules) = reply::selected(&home.state()?.db, self.run)? {
                delivery = true;
                catalog.install(&reply::Protocol, reply::specs(&rules), &mut tools)?;
            }
            for host in &runtime.tools {
                self.check(&home.state()?.db)?;
                catalog.install(*host, host.fixed(&self.target, self.run)?, &mut tools)?;
            }
            for host in &runtime.tools {
                self.check(&home.state()?.db)?;
                let remaining = super::catalog::remaining(&tools);
                catalog.install(
                    *host,
                    host.extensions(&self.target, self.run, remaining)?,
                    &mut tools,
                )?;
            }
            super::catalog::finish(&mut tools)?;
        }
        Ok((tools, catalog, delivery))
    }

    pub(super) fn manual_request(
        &self,
        home: &Home,
        runtime: &Runtime<'_>,
    ) -> Result<(Request, super::compact::Window)> {
        // Use the actual next-send meter. A maintenance job has no business
        // discovering a live MCP directory or minting a delivery receipt.
        let (mut request, extensions) = if self.scoped {
            (Request::default(), 0)
        } else if let Some(meter) = runtime.meter {
            let next = context::NextRequest::new(&home.state()?.db)?;
            next.frame(
                home,
                meter,
                &self.target,
                resources::Audience::Private,
                &self.chosen.model,
                false,
            )?
        } else {
            let (tools, _, _) = self.catalog(home, runtime)?;
            (
                super::prompt::frame(
                    &home.state()?.db,
                    &self.target.assistant,
                    super::prompt::Source::Run(self.run, false),
                    runtime.place,
                    &self.chosen.model,
                    tools,
                )?,
                0,
            )
        };
        let state = home.state()?;
        let db = &state.db;
        self.check(db)?;
        let mut window = if self.scoped && self.thread.is_none() {
            let projection = channels::context(db, self.run)?;
            request.messages = projection.messages;
            super::compact::Window::group(projection.through, projection.fold)
        } else {
            context::project(db, &home.root, self, i64::MAX, &mut request)?
        };
        window.current = request.messages.len();
        window.extension_bytes = extensions;
        Ok((request, window))
    }

    fn request<'a>(&self, home: &Home, runtime: &Runtime<'a>) -> Result<Step<'a>> {
        let (tools, catalog, delivery) = self.catalog(home, runtime)?;
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        self.check(&tx)?;
        let (seq, question, base): (i64, String, Option<i64>) = tx.query_row(
            "SELECT m.seq,m.content,r.base_run FROM chat_turns c
            JOIN messages m ON m.run=c.run AND m.reply=0
            JOIN runs r ON r.id=c.run WHERE c.run=?",
            [self.run],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        let projection = if self.scoped {
            channels::context(&tx, self.run)?
        } else {
            channels::Projection::default()
        };
        let mut messages = projection.messages;
        if !self.scoped
            && let Some(id) = base
        {
            let version = archive::version(&tx, id, &self.target.assistant)?;
            let text = String::from_utf8(archive::sealed(&home.root, &version)?)
                .map_err(|_| Error::Content)?;
            messages.push(Message::User(text));
        }
        let preset = Some(&self.chosen.model);
        if let Some(post) = projection.addressed {
            let items = super::attachments::list_at(&tx, None, None, Some(post))?;
            super::attachments::append_items(&tx, items, question, preset, &mut messages)?;
        } else {
            super::attachments::append(&tx, seq, None, question, preset, &mut messages)?;
        }
        if delivery {
            messages.extend(reply::prelude(self.run));
        }
        let mut prior = Vec::new();
        for part in history::parts(&tx, self.run, input::read(&tx, self.run)?)? {
            match part {
                history::Part::Input(line) => line.present(&tx, seq, preset, &mut prior)?,
                history::Part::Tools(batch) => prior.extend(batch.messages),
            }
        }
        let tail = prior.len();
        let tracker = Tracker::recover(&prior);
        messages.extend(prior);
        let mut request = super::prompt::frame(
            &tx,
            &self.target.assistant,
            super::prompt::Source::Run(self.run, self.scoped),
            runtime.place,
            &self.chosen.model,
            tools,
        )?;
        request.messages = messages;
        let mut window = if !self.scoped || self.thread.is_some() {
            context::project(&tx, &home.root, self, seq, &mut request)?
        } else {
            super::compact::Window::group(projection.through, projection.fold)
        };
        window.current = request.messages.len() - tail;
        window.seq = seq;
        let mut step = Step {
            window,
            catalog,
            replay: vec![None; request.messages.len()],
            request,
            count: 0,
            streak: Streak::default(),
            tracker,
            hold: None,
            pending_notices: Vec::new(),
            delivery,
            reminded: false,
        };
        {
            let mut stmt =
                tx.prepare("SELECT batch,replay FROM chat_batches WHERE run=? ORDER BY batch")?;
            let mut rows = stmt.query([self.run])?;
            for (index, message) in step
                .request
                .messages
                .iter()
                .enumerate()
                .skip(step.request.messages.len() - tail)
            {
                if matches!(message, Message::Assistant { calls,.. } if !calls.is_empty()) {
                    let row = rows.next()?.ok_or(Error::Storage)?;
                    if row.get::<_, i64>(0)? != step.count as i64 {
                        return Err(Error::Storage);
                    }
                    step.replay[index] = row
                        .get::<_, Option<String>>(1)?
                        .map(|s| serde_json::from_str(&s).map_err(|_| Error::Storage))
                        .transpose()?;
                    step.count += 1;
                }
            }
        }
        if self.compaction.is_some() {
            step.window
                .restore(&tx, self.run, &mut step.request, &mut step.replay)?;
        }
        tx.commit()?;
        Ok(step)
    }

    fn try_yield_task(&self, home: &Home) -> Result<bool> {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        self.check(&tx)?;
        check_resources(&tx, &self.target.assistant, self.run)?;
        resources::settled(&tx, self.run)?;
        if effects::unsettled(&tx, self.run)? {
            return Ok(false);
        }
        let yielded = channels::yield_runner_task(&tx, self.run)?;
        tx.commit()?;
        Ok(yielded)
    }

    fn finish(&self, home: &Home, turn: &Turn) -> Result<Option<Phase>> {
        let mut state = home.state()?;
        if self.changed(&state) {
            return Ok(None);
        }
        let tx = state.db.transaction()?;
        self.check(&tx)?;
        check_resources(&tx, &self.target.assistant, self.run)?;
        resources::settled(&tx, self.run)?;
        if !resources::preview_parts(&tx, self.run)?.is_empty() {
            resources::validate_release(&tx, self.run)?;
        }
        if effects::unsettled(&tx, self.run)? {
            return Err(Error::Unconfirmed);
        }
        work::transition(&tx, self.run, Phase::Requesting, Phase::Answered)?;
        if self.scoped {
            channels::complete(&tx, self.run, &turn.text)?;
        } else {
            tx.execute(
                "INSERT INTO chat_answers(run,text,reasoning) VALUES (?,?,?)",
                params![self.run, turn.text, turn.reasoning],
            )?;
            super::invalidate(&tx, &self.target.assistant)?;
        }
        tx.commit()?;
        input::advance(home, &mut state, self.run, &self.target)?;
        Ok(Some(Phase::Answered))
    }

    fn fail(&self, home: &Home, error: Error, pending: PendingStep) -> Result<Phase> {
        let mut state = home.state()?;
        state.inputs.remove(&self.run);
        let tx = state.db.transaction()?;
        let phase = work::phase(&tx, self.run)?;
        if !matches!(phase, Phase::Requesting | Phase::Stopping) {
            return Err(error);
        }
        tx.execute(
            "UPDATE chat_operations SET outcome='unknown' WHERE run=? AND outcome='sent'",
            [self.run],
        )?;
        let next = if effects::unsettled(&tx, self.run)? {
            Phase::Unconfirmed
        } else if phase == Phase::Stopping {
            Phase::Stopped
        } else if matches!(error, Error::Stale | Error::Denied) {
            Phase::Changed
        } else {
            Phase::Failed
        };
        if !self.scoped || self.thread.is_some() {
            pending.keep(&tx, self.run)?;
        }
        let resumable = next == Phase::Failed
            && matches!(error, Error::Retryable)
            && !self.scoped
            && !channels::has_handoff(&tx, self.run)?;
        if resumable {
            let epoch = history::epoch(&tx, &self.target.assistant)?;
            tx.execute(
                "UPDATE chat_turns SET resume_epoch=? WHERE run=?",
                params![epoch, self.run],
            )?;
        }
        work::transition(&tx, self.run, phase, next)?;
        tx.commit()?;
        if next == Phase::Failed && matches!(error, Error::Budget) {
            state
                .over_budget
                .insert(self.target.assistant.clone(), self.run);
        }
        match next {
            Phase::Stopped => Ok(next),
            Phase::Unconfirmed => Err(Error::Unconfirmed),
            _ => Err(error),
        }
    }
}

enum Generation {
    Completed(Turn, Option<Value>),
    Interrupted,
}

// Only the open step. Completed batches already belong to the transcript.
// On interruption, commit visible output together with the terminal phase.
#[derive(Default)]
struct PendingStep {
    text: String,
    reasoning: String,
    batch: Vec<Message>,
}

impl PendingStep {
    fn keep(mut self, db: &Connection, run: i64) -> Result<()> {
        if self.batch.len() > 1 {
            // A later tool may have failed or been stopped. Pair only results
            // actually received, never synthesize receipts for the other calls.
            let (head, replies) = self.batch.split_first_mut().ok_or(Error::Storage)?;
            let Message::Assistant { calls, .. } = head else {
                return Err(Error::Storage);
            };
            calls.retain(|call| {
                replies
                    .iter()
                    .any(|m| matches!(m, Message::Tool { id, .. } if id == &call.id))
            });
            let messages = serde_json::to_string(&self.batch).map_err(|_| Error::Invalid)?;
            db.execute(
                "INSERT INTO chat_batches(run,batch,messages) SELECT ?1,count(*),?2 FROM chat_batches WHERE run=?1",
                params![run, messages],
            )?;
        } else if !self.text.is_empty() || !self.reasoning.is_empty() {
            db.execute(
                "UPDATE chat_turns SET partial=?,partial_reasoning=nullif(?,'') WHERE run=?",
                params![self.text, self.reasoning, run],
            )?;
        }
        Ok(())
    }
}

struct Step<'a> {
    delivery: bool,
    reminded: bool,
    window: super::compact::Window,
    catalog: super::catalog::Catalog<'a>,
    request: Request,
    replay: Vec<Option<Value>>,
    count: usize,
    streak: Streak,
    tracker: Tracker,
    /// Set after a withheld final reply; explains the hold in the next request only.
    hold: Option<u32>,
    /// One-shot repetition notices keyed by message index; applied only when
    /// projecting the immediately following request and never stored in `request`.
    pending_notices: Vec<(usize, &'static str)>,
}

/// Argument refusals have no receipt. A completed read, including a failed
/// lookup over an unavailable connection, instead carries its own report.
fn error_code(error: &Error) -> &'static str {
    match error {
        Error::Missing => "not_found",
        _ => "invalid_arguments",
    }
}

/// A paired result the kernel or a host refused before anything ran.
pub(super) fn is_refusal(value: &Value) -> bool {
    if value["ok"] == false && value["error"] == reply::INVALID_BODY {
        return true;
    }
    value.as_object().is_some_and(|o| {
        o.len() == 1
            && o.get("error").and_then(Value::as_str).is_some_and(|code| {
                matches!(code, "not_found" | "invalid_arguments" | input::PENDING)
                    || code::ALL.contains(&code)
            })
    })
}

/// Run-local repetition feedback (decision #61). A notice accompanies one result
/// in the next request only; the stored pair and its receipt never contain it.
#[derive(Default)]
struct Streak {
    last: Option<(String, Value, bool)>,
    count: u32,
    warned: Option<(String, Value)>,
    pending: Option<&'static str>,
}

impl Streak {
    fn observe(&mut self, key: (String, Value, bool)) -> u32 {
        self.count = if self.last.as_ref() == Some(&key) {
            self.count + 1
        } else {
            1
        };
        self.last = Some(key);
        self.count
    }
    fn success(&mut self, call: &super::ToolCall) {
        let count = self.observe((call.name.clone(), call.arguments.clone(), true));
        self.pending = matches!(count, 3 | 5 | 8).then_some(
            "This tool has returned the same successful result for identical arguments several times in a row. Use the results you already have; if something is still missing, change the arguments or take another approach.",
        );
    }
    fn failure(&mut self, call: &super::ToolCall, code: &str) {
        let key = (call.name.clone(), Value::from(code));
        let count = self.observe((key.0.clone(), key.1.clone(), false));
        self.pending = None;
        if count == 3 && self.warned.as_ref() != Some(&key) {
            self.warned = Some(key);
            self.pending = Some(
                "This tool has refused the same kind of call three times in a row. Correct the arguments, narrow the request or use another method; ask the user when required information is missing.",
            );
        }
    }
    fn notice(&mut self) -> Option<&'static str> {
        self.pending.take()
    }
}

impl Step<'_> {
    fn compact(&mut self, home: &Home, active: &Active, runtime: &Runtime<'_>) -> Result<()> {
        let Some(policy) = &active.compaction else {
            return Ok(());
        };
        if policy.percent == 0 {
            return Ok(());
        }
        let model = &active.chosen.model;
        let raw_size = context::measure(&self.request)?;
        let size = if self.hold.is_some() || !self.pending_notices.is_empty() {
            context::measure(&*self.projected())?
        } else {
            raw_size
        };
        self.window.extension_bytes = size - raw_size;
        let required = size > policy.trigger(model);
        let due = !active.scoped
            && self.count == 0
            && size <= model.input_bytes()
            && home
                .state()?
                .compression
                .due(&active.target.assistant, model, model.units(size));
        if due && super::idle::catch_up(home, active.run)? {
            // A best-effort catch-up has no authority to interrupt the new
            // question. Keep the exact unmodified request if it fails.
            let mut request = self.request.clone();
            let mut replay = self.replay.clone();
            let mut window = self.window.clone();
            return match window.compact(
                home,
                active,
                runtime,
                &mut request,
                &mut replay,
                0,
                false,
                true,
            ) {
                Ok(_) => {
                    self.window = window;
                    self.request = request;
                    self.replay = replay;
                    Ok(())
                }
                Err(_) => active.check(&home.state()?.db),
            };
        }
        if !required {
            return Ok(());
        }
        let protect_last = !self.pending_notices.is_empty()
            || (model.vision
                && self.request.messages[self.window.current..]
                    .iter()
                    .rev()
                    .find_map(|m| match m {
                        Message::Assistant { calls, .. } if !calls.is_empty() => {
                            Some(calls.iter().any(resources::vision_evidence))
                        }
                        _ => None,
                    })
                    .unwrap_or(false));
        let through = self.count.saturating_sub(usize::from(protect_last));
        let before = self.request.messages.len();
        self.window.compact(
            home,
            active,
            runtime,
            &mut self.request,
            &mut self.replay,
            through,
            false,
            false,
        )?;
        let removed = before - self.request.messages.len();
        for (index, _) in &mut self.pending_notices {
            *index -= removed;
        }
        Ok(())
    }

    fn check_calls(&self, db: &Connection, active: &Active, turn: &Turn) -> Result<()> {
        if turn.calls.len() > MAX_CALLS
            || turn.text.len() + turn.reasoning.as_ref().map_or(0, String::len) > MAX_BYTES
            || (turn.calls.is_empty()
                && turn.text.trim().is_empty()
                && !self.delivery
                && resources::preview_parts(db, active.run)?.is_empty())
        {
            return Err(Error::Invalid);
        }
        let mut ids = HashSet::new();
        let mut seen = db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND call_id=?")?;
        for call in &turn.calls {
            if !call.arguments.is_object()
                || call.id.trim().is_empty()
                || call.id.len() > 256
                || self.delivery && call.id.starts_with("delivery-")
                || !ids.insert(&call.id)
            {
                return Err(Error::Invalid);
            }
            if !self.request.tools.iter().any(|spec| spec.name == call.name) {
                return Err(Error::Denied);
            }
            if seen.exists(params![active.run, call.id])? {
                return Err(Error::Conflict);
            }
        }
        Ok(())
    }

    fn projected(&self) -> Cow<'_, Request> {
        if self.hold.is_some() || !self.pending_notices.is_empty() {
            let mut projected = self.request.clone();
            if let Some(holds) = self.hold {
                projected.system.push_str(&plan::hold_notice(holds));
            }
            for &(idx, notice) in &self.pending_notices {
                if let Some(Message::Tool { value, .. }) = projected.messages.get_mut(idx) {
                    let raw = std::mem::replace(value, Value::Null);
                    *value = serde_json::json!({ "result": raw, "notice": notice });
                }
            }
            Cow::Owned(projected)
        } else {
            Cow::Borrowed(&self.request)
        }
    }

    fn generate(
        &self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        pending: &mut PendingStep,
    ) -> Result<Generation> {
        let base = self.projected();
        context::fits(&base, &active.chosen)?;
        let mut corrected = false;
        let mut retries = runtime.retry.iter();
        loop {
            let visual;
            let vision_allowed = (runtime.preset_vision && active.chosen.model.vision)
                || runtime.vision == Some(self.request.model.as_str());
            let (request, replay) = if vision_allowed && self.count > 0 {
                visual = self.catalog.visual_request(
                    active,
                    &base,
                    &self.replay,
                    self.window.current,
                )?;
                (&visual.0, &visual.1)
            } else {
                (&*base, &self.replay)
            };
            let Some(op) = effects::dispatch(home, active, None)? else {
                return Ok(Generation::Interrupted);
            };
            let mut bytes = 0usize;
            let started = std::time::Instant::now();
            let generated = runtime
                .model
                .generate_reported(&op, request, replay, &mut |delta| {
                    if active.cancelled(home)
                        || runtime
                            .interrupt
                            .as_ref()
                            .is_some_and(|v| v.load(std::sync::atomic::Ordering::Acquire))
                    {
                        return false;
                    }
                    bytes = bytes.saturating_add(match &delta {
                        Delta::Text(t) | Delta::Reasoning(t) => t.len(),
                    });
                    // A preset controls which options we send. A provider can
                    // still send reasoning by default; do not interrupt a paid
                    // response merely because this preset offers no switch.
                    if bytes > MAX_BYTES {
                        return false;
                    }
                    if !active.scoped || active.thread.is_some() {
                        match &delta {
                            Delta::Text(t) => pending.text.push_str(t),
                            Delta::Reasoning(t) => pending.reasoning.push_str(t),
                        }
                    }
                    runtime.emit(Progress::Draft(delta));
                    !active.cancelled(home)
                });
            let redirected = active.end_read(home)?;
            let report = super::diagnostics::Report::capture(started, runtime.model, &generated);
            match generated {
                Ok((turn, replay, _)) => {
                    effects::record_model(home, active, &op, Ok(&turn.receipt), report, false)?;
                    if bytes > MAX_BYTES
                        || replay
                            .as_ref()
                            .is_some_and(|r| r.to_string().len() > MAX_BYTES)
                    {
                        return Err(Error::Budget);
                    }
                    if redirected {
                        return Ok(Generation::Interrupted);
                    }
                    self.check_calls(&home.state()?.db, active, &turn)?;
                    return Ok(Generation::Completed(turn, replay));
                }
                Err(Error::Unconfirmed) if redirected => {
                    effects::supersede(home, active, &op, report)?;
                    return Ok(Generation::Interrupted);
                }
                Err(e) => match (
                    effects::record_model(home, active, &op, Err(e), report, false),
                    corrected,
                ) {
                    (Err(Error::Format), false) => {
                        corrected = true;
                        runtime.emit(Progress::Reset);
                    }
                    // The service confirmed this step had no effect. Only the
                    // model step repeats; tools and the question stay as they are.
                    (Err(Error::Retryable), _) => {
                        let delay = retries.next().ok_or(Error::Retryable)?;
                        runtime.emit(Progress::Reset);
                        wait(home, active, (*delay).min(MAX_RETRY_DELAY))?;
                    }
                    (Err(e), _) => return Err(e),
                    (Ok(()), _) => return Err(Error::Storage),
                },
            }
            *pending = PendingStep::default();
        }
    }

    fn tools(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        turn: Turn,
        replay: Option<Value>,
        saved: &mut Vec<Message>,
    ) -> Result<()> {
        self.hold = None;
        self.pending_notices.clear();
        let offset = self.request.messages.len();
        self.request.messages.push(Message::Assistant {
            text: turn.text,
            reasoning: turn.reasoning,
            calls: turn.calls.clone(),
        });
        self.replay.push(replay);
        if active.compaction.is_none() {
            context::fits(&self.request, &active.chosen)?;
        }
        let calls = turn.calls;
        // The plan tool belongs to the kernel; every other call has one host.
        let owners = calls
            .iter()
            .map(|c| {
                (c.name != plan::NAME)
                    .then(|| self.catalog.owner(c))
                    .transpose()
            })
            .collect::<Result<Vec<_>>>()?;
        let shared: Vec<_> = owners
            .iter()
            .zip(&calls)
            .map(|(owner, call)| owner.and_then(|o| o.concurrent(call)))
            .collect();
        let mut batch = Batch {
            changes: owners
                .iter()
                .zip(&shared)
                .zip(&calls)
                .any(|((owner, view), call)| {
                    owner.is_some_and(|o| view.is_none() && !o.delivers(call))
                }),
            checks: self.tracker.open()
                || self.tracker.verified()
                || calls.iter().any(Tracker::declares_checks),
            last_plan: calls.iter().rposition(|c| c.name == plan::NAME),
            plan_refused: false,
        };
        // The journal keeps exact results; notices exist only in this process's requests.
        saved.push(self.request.messages[offset].clone());
        let mut index = 0;
        while index < calls.len() {
            let approved = owners[index]
                .and_then(Tools::reviewed_batch)
                .filter(|_| {
                    !self.tracker.handed_back()
                        && !self.tracker.verified()
                        && shared[index].is_none()
                })
                .and_then(|executor| {
                    let same = owners[index..]
                        .iter()
                        .take_while(|owner| {
                            owner
                                .and_then(Tools::reviewed_batch)
                                .is_some_and(|v| std::ptr::eq(v, executor))
                        })
                        .count();
                    let width = executor.width(&active.target, &calls[index..index + same]);
                    (width > 1 && width <= same).then_some((executor, width))
                });
            if let Some((executor, width)) = approved {
                self.parallel(
                    home,
                    active,
                    runtime,
                    saved,
                    &calls[index..index + width],
                    Parallel::Reviewed(executor),
                )?;
                index += width;
                continue;
            }
            let run = if shared[index].is_some() && !self.tracker.handed_back() {
                shared[index..].iter().take_while(|v| v.is_some()).count()
            } else {
                1
            };
            if run == 1 {
                let value =
                    self.single(home, active, runtime, &batch, index, &calls, owners[index])?;
                if owners[index].is_none() {
                    batch.plan_refused = is_refusal(&value);
                }
                self.pair(active, saved, &calls[index], value)?;
            } else {
                let readers = shared[index..index + run]
                    .iter()
                    .copied()
                    .collect::<Option<Vec<_>>>()
                    .ok_or(Error::Storage)?;
                self.parallel(
                    home,
                    active,
                    runtime,
                    saved,
                    &calls[index..index + run],
                    Parallel::Readers(&readers),
                )?;
            }
            index += run;
        }
        let messages = serde_json::to_string(saved).map_err(|_| Error::Invalid)?;
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        active.check(&tx)?;
        let replay = self.replay[offset].as_ref().map(Value::to_string);
        tx.execute(
            "INSERT INTO chat_batches(run,batch,messages,replay) VALUES (?,?,?,?)",
            params![active.run, self.count as i64, messages, replay],
        )?;
        if !active.scoped
            || active.thread.is_some()
            || (!active.task && channels::has_group_post(&tx, active.run)?)
        {
            super::retention::track(
                &tx,
                active.run,
                self.count as i64,
                saved,
                shared.iter().map(Option::is_some),
                replay.as_deref(),
            )?;
        }
        if active.scoped
            && let Some(is_check) = channels::is_task_check(&tx, active.run)?
        {
            let mut entries = Vec::with_capacity(calls.len());
            let mut saw_report = false;
            for (idx, (call, msg)) in calls.iter().zip(saved.iter().skip(1)).enumerate() {
                let Message::Tool { value, .. } = msg else {
                    return Err(Error::Storage);
                };
                let refused = is_refusal(value);
                let action = if !refused && !saw_report && call.name == "report_task_result" {
                    match task_report(&call.arguments, is_check) {
                        Some(report) => {
                            saw_report = true;
                            channels::TaskAction::Report(report)
                        }
                        None => channels::TaskAction::Read,
                    }
                } else if owners[idx].is_some_and(|o| shared[idx].is_none() && !o.delivers(call)) {
                    channels::TaskAction::Write
                } else {
                    channels::TaskAction::Read
                };
                let call_id = format!("b{}:{}", self.count, call.id);
                let call_id = if call_id.len() <= 256 {
                    call_id
                } else {
                    call.id.clone()
                };
                let receipt = if refused {
                    channels::Effect::Failed(
                        value
                            .get("error")
                            .and_then(Value::as_str)
                            .unwrap_or("refused")
                            .to_owned(),
                    )
                } else {
                    channels::Effect::Confirmed("ok".to_owned())
                };
                entries.push((
                    channels::TaskCall {
                        id: call_id.clone(),
                        wire: call.id.clone(),
                        action,
                    },
                    channels::TaskReceipt {
                        call: call_id,
                        effect: receipt,
                    },
                ));
            }
            channels::record_runner_batch(&tx, active.run, entries)?;
        }
        // Recompute standing system context so newly confirmed `skill_read` receipts
        // project into `# Active skills` (and any revoked skill drops immediately).
        resources::record_skill_reads(&tx, active.run, saved)?;
        self.request.system = super::prompt::system(
            &tx,
            &active.target.assistant,
            super::prompt::Source::Run(active.run, active.scoped),
            runtime.place,
            &self.request.tools,
        )?;
        tx.commit()?;
        self.count += 1;
        Ok(())
    }

    /// The plan's verdict on one call, read at the moment it would run: a plan
    /// call earlier in the same batch already counts.
    fn gate(
        &self,
        batch: &Batch,
        index: usize,
        call: &ToolCall,
        owner: Option<&dyn Tools>,
    ) -> Option<&'static str> {
        let tracker = &self.tracker;
        let Some(owner) = owner else {
            return if tracker.handed_back() {
                Some(code::HANDED_BACK)
            } else if Tracker::completes(call) && batch.checks && batch.changes {
                Some(code::UNCHECKED_CHANGES)
            } else {
                None
            };
        };
        if owner.delivers(call) {
            let held =
                tracker.open() || batch.plan_refused || batch.last_plan.is_some_and(|p| p > index);
            return if held {
                Some(code::DELIVERY_HELD)
            } else if batch.checks && batch.changes {
                Some(code::UNCHECKED_CHANGES)
            } else {
                None
            };
        }
        if tracker.handed_back() {
            return Some(code::HANDED_BACK);
        }
        (tracker.verified() && owner.concurrent(call).is_none()).then_some(code::REOPEN_PLAN)
    }

    #[allow(clippy::too_many_arguments)]
    fn single(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        batch: &Batch,
        index: usize,
        calls: &[ToolCall],
        owner: Option<&dyn Tools>,
    ) -> Result<Value> {
        let call = &calls[index];
        let gated = self.gate(batch, index, call, owner);
        let op = effects::dispatch(home, active, Some(&call.id))?.ok_or(Error::Storage)?;
        if active.changed(&*home.state()?) {
            return self.refuse(home, active, call, &op, input::PENDING);
        }
        if let Some(code) = gated {
            return self.refuse(home, active, call, &op, code);
        }
        if self.delivery && reply::is_reply(call) {
            if reply::body(call).is_none() {
                let mut value = self.refuse(home, active, call, &op, reply::INVALID_BODY)?;
                value["ok"] = Value::Bool(false);
                return Ok(value);
            }
            if calls[..index]
                .iter()
                .any(|other| reply::is_reply(other) && reply::body(other).is_some())
            {
                return self.refuse(home, active, call, &op, "invalid_arguments");
            }
        }
        let Some(executor) = owner else {
            return match self.tracker.update(&call.arguments) {
                Ok(value) => self.settle(
                    home,
                    active,
                    runtime,
                    call,
                    &op,
                    Ok(ToolResult {
                        receipt: op.clone(),
                        value,
                    }),
                ),
                Err(code) => self.refuse(home, active, call, &op, code),
            };
        };
        let result = match executor.concurrent(call) {
            Some(reader) => read_tool(home, active, reader, call, &op, runtime.retry),
            None => executor.execute(&op, &active.target, active.run, call, &|| {
                active.cancelled(home)
            }),
        };
        self.settle(home, active, runtime, call, &op, result)
    }

    /// Adjacent reads or reviewed pages. Every thread is joined before any
    /// result is recorded, and results are recorded and paired in call order.
    fn parallel(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        saved: &mut Vec<Message>,
        group: &[ToolCall],
        group_type: Parallel<'_>,
    ) -> Result<()> {
        let mut ops = Vec::with_capacity(group.len());
        for call in group {
            match effects::dispatch(home, active, Some(&call.id)) {
                Ok(Some(op)) => ops.push(op),
                Ok(None) => return Err(Error::Storage),
                Err(error) => {
                    // Nothing has run; close the operations already opened.
                    for op in &ops {
                        match effects::record(home, active, op, Err(Error::Stale)) {
                            Err(Error::Stale) => {}
                            Err(other) => return Err(other),
                            Ok(()) => return Err(Error::Storage),
                        }
                    }
                    return Err(error);
                }
            }
        }
        if active.changed(&*home.state()?) {
            for (call, op) in group.iter().zip(ops) {
                let value = self.refuse(home, active, call, &op, input::PENDING)?;
                self.pair(active, saved, call, value)?;
            }
            return Ok(());
        }
        let delays = runtime.retry;
        let results: Vec<Result<ToolResult>> = match group_type {
            Parallel::Reviewed(owner) => {
                owner.execute_reviewed(&active.target, active.run, group, &ops, &|| {
                    active.cancelled(home)
                })
            }
            Parallel::Readers(readers) => std::thread::scope(|scope| {
                let workers: Vec<_> = group
                    .iter()
                    .zip(readers)
                    .zip(&ops)
                    .map(|((call, &view), op)| {
                        scope.spawn(move || read_tool(home, active, view, call, op, delays))
                    })
                    .collect();
                workers
                    .into_iter()
                    .map(|w| {
                        w.join()
                            .unwrap_or_else(|panic| std::panic::resume_unwind(panic))
                    })
                    .collect()
            }),
        };
        if results.len() != group.len() {
            return Err(Error::Storage);
        }
        // Every operation gets its outcome even after the first failure.
        let mut failure = None;
        for ((call, op), result) in group.iter().zip(&ops).zip(results) {
            let paired = self
                .settle(home, active, runtime, call, op, result)
                .and_then(|value| self.pair(active, saved, call, value));
            if let Err(error) = paired {
                failure.get_or_insert(error);
            }
        }
        failure.map_or(Ok(()), Err)
    }

    /// Record one executed call and return the value the model reads.
    fn settle(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        call: &ToolCall,
        op: &str,
        result: Result<ToolResult>,
    ) -> Result<Value> {
        match result {
            Ok(result) => {
                effects::record(home, active, op, Ok(&result.receipt))?;
                runtime.emit(Progress::ToolConfirmed {
                    call: call.id.clone(),
                });
                if result.value["ok"] == false {
                    self.streak.failure(
                        call,
                        result.value["error"].as_str().unwrap_or("tool_failed"),
                    );
                } else {
                    self.streak.success(call);
                }
                Ok(result.value)
            }
            // A definitive refusal of these arguments before any reviewed or
            // external effect. If the run itself was stopped or lost authority,
            // the check in `refuse` ends it instead.
            Err(err @ (Error::Invalid | Error::Missing))
                if resources::untouched(&home.state()?.db, op)? =>
            {
                let code = error_code(&err);
                match effects::record(home, active, op, Err(err)) {
                    Err(Error::Invalid | Error::Missing) => {}
                    Err(other) => return Err(other),
                    Ok(()) => return Err(Error::Storage),
                }
                active.check(&home.state()?.db)?;
                self.streak.failure(call, code);
                Ok(serde_json::json!({ "error": code }))
            }
            Err(err) => {
                // An interrupted tool is never a resumable *model* failure.
                let err = if matches!(err, Error::Retryable) {
                    Error::Invalid
                } else {
                    err
                };
                Err(effects::record(home, active, op, Err(err))
                    .err()
                    .unwrap_or(Error::Storage))
            }
        }
    }

    /// A call the kernel refused before it ran. It is paired with its code only.
    fn refuse(
        &mut self,
        home: &Home,
        active: &Active,
        call: &ToolCall,
        op: &str,
        code: &'static str,
    ) -> Result<Value> {
        match effects::record(home, active, op, Err(Error::Invalid)) {
            Err(Error::Invalid) => {}
            Err(other) => return Err(other),
            Ok(()) => return Err(Error::Storage),
        }
        active.check(&home.state()?.db)?;
        self.streak.failure(call, code);
        Ok(serde_json::json!({ "error": code }))
    }

    fn pair(
        &mut self,
        active: &Active,
        saved: &mut Vec<Message>,
        call: &ToolCall,
        value: Value,
    ) -> Result<()> {
        saved.push(Message::Tool {
            id: call.id.clone(),
            value: if call.name==super::attachments::reader::READ && value.get("data").is_some(){
                serde_json::json!({"ok":true,"retained":false,"nextOffset":value["nextOffset"],"eof":value["eof"]})
            }else{value.clone()},
        });
        let idx = self.request.messages.len();
        self.request.messages.push(Message::Tool {
            id: call.id.clone(),
            value,
        });
        if let Some(notice) = self.streak.notice() {
            self.pending_notices.push((idx, notice));
        }
        self.replay.push(None);
        if active.compaction.is_some() {
            Ok(())
        } else {
            context::fits(&self.request, &active.chosen)
        }
    }

    /// A final answer while checks are open is not committed. The next request
    /// explains the hold in its system text; repeated holds end the run.
    fn withhold(&mut self, runtime: &Runtime<'_>) -> Result<()> {
        self.tracker.holds += 1;
        if self.tracker.holds > plan::MAX_HOLDS {
            return Err(Error::Invalid);
        }
        runtime.emit(Progress::Reset);
        self.pending_notices.clear();
        self.hold = Some(self.tracker.holds);
        Ok(())
    }
}

/// Facts about one model batch, fixed before its first call runs.
struct Batch {
    changes: bool,
    checks: bool,
    last_plan: Option<usize>,
    /// A plan call in this batch was refused; its deliveries wait for a valid plan.
    plan_refused: bool,
}

/// Only Tools::concurrent certifies a side-effect-free operation. Never infer
/// that from the tool name, an error string, or an empty receipt.
fn read_tool(
    home: &Home,
    active: &Active,
    reader: &dyn Tools,
    call: &ToolCall,
    op: &str,
    delays: &[Duration],
) -> Result<ToolResult> {
    let mut retries = delays.iter();
    loop {
        let result = reader.execute(op, &active.target, active.run, call, &|| {
            active.cancelled(home)
        });
        let (code, message) = match result {
            Err(Error::Retryable) => ("read_unavailable", "读取服务暂时不可用。"),
            Err(Error::Unconfirmed) => ("read_interrupted", "连接中断，未收到完整的读取结果。"),
            Err(Error::Io(ref e)) if e.kind() == std::io::ErrorKind::TimedOut => {
                ("read_timeout", "等待读取结果超时。")
            }
            Err(Error::Io(ref e))
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::ConnectionAborted
                        | std::io::ErrorKind::ConnectionRefused
                        | std::io::ErrorKind::NotConnected
                        | std::io::ErrorKind::BrokenPipe
                        | std::io::ErrorKind::UnexpectedEof
                ) =>
            {
                ("read_disconnected", "读取时连接断开。")
            }
            _ => return result,
        };
        let redirected = {
            let state = home.state()?;
            active.check(&state.db)?;
            check_resources(&state.db, &active.target.assistant, active.run)?;
            active.changed(&state)
        };
        if !redirected && let Some(delay) = retries.next() {
            wait(home, active, (*delay).min(MAX_RETRY_DELAY))?;
            if !active.changed(&*home.state()?) {
                continue;
            }
        }
        return Ok(ToolResult {
            receipt: op.to_owned(),
            value: serde_json::json!({"ok":false,"error":code,"message":message,"retryable":true}),
        });
    }
}

/// Wait before a retry, ending early when the run is stopped or loses authority.
fn wait(home: &Home, active: &Active, delay: Duration) -> Result<()> {
    let until = std::time::Instant::now() + delay;
    loop {
        {
            let state = home.state()?;
            active.check(&state.db)?;
            if active.changed(&state) {
                return Ok(());
            }
        }
        let left = until.saturating_duration_since(std::time::Instant::now());
        if left.is_zero() {
            return Ok(());
        }
        std::thread::sleep(left.min(STOP_POLL));
    }
}

impl Home {
    /// A foreground resource is borrowed by one live, owner-initiated private
    /// step, not by every job that happens to use this assistant. A resume can
    /// keep the run number but never the dispatched model operation.
    pub fn check_private_step(
        &self,
        owner: &crate::Credential,
        target: &Target,
        run: i64,
        step: &str,
    ) -> Result<()> {
        let state = self.state()?;
        let db = &state.db;
        crate::Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        if !db.prepare(
            "SELECT 1 FROM runs r JOIN grants g ON g.id=r.origin
             JOIN assistants a ON a.id=r.assistant JOIN chat_turns t ON t.run=r.id
             JOIN chat_selection s ON s.assistant=r.assistant
             JOIN chat_operations op ON op.run=r.id AND op.id=r.operation
             WHERE r.id=? AND r.assistant=? AND r.operation=? AND r.phase=?
             AND op.kind='model' AND op.outcome IN ('sent','confirmed')
             AND r.scope=0 AND g.scope='owner' AND t.resource_stamp IS NOT NULL
             AND a.policy=r.policy AND t.selection=s.revision AND t.service=s.service AND t.model=s.model",
        )?.exists(params![run, target.assistant, step, Phase::Requesting])? {
            return Err(Error::Stale);
        }
        check_resources(db, &target.assistant, run)
    }

    /// The host supplies the adapter for the selected service. It cannot choose the
    /// model, conversation, or audience from the visible window or a tool argument.
    /// The loop ends when the model answers, the owner stops, authority changes,
    /// a step fails, or the context budget is really exhausted (decision #61).
    pub fn converse(&self, run: i64, runtime: &Runtime<'_>) -> Result<Phase> {
        let active = Active::claim(self, run, runtime)?;
        let mut pending = PendingStep::default();
        let mut execute = || {
            if active.manual_epoch.is_some() {
                return super::compact::manual(self, &active, runtime);
            }
            let mut step = active.request(self, runtime)?;
            let mut fragment = None;
            loop {
                let added = active.consume(self, step.count, fragment.take())?;
                if !added.is_empty() {
                    {
                        let state = self.state()?;
                        let seq: i64 = state.db.query_row(
                            "SELECT seq FROM messages WHERE run=? AND reply=0",
                            [active.run],
                            |r| r.get(0),
                        )?;
                        for line in added {
                            line.present(
                                &state.db,
                                seq,
                                Some(&active.chosen.model),
                                &mut step.request.messages,
                            )?;
                        }
                    }
                    step.replay.resize(step.request.messages.len(), None);
                    step.hold = None;
                    runtime.emit(Progress::Reset);
                }
                pending = PendingStep::default();
                step.compact(self, &active, runtime)?;
                let (turn, replay) = match step.generate(self, &active, runtime, &mut pending)? {
                    Generation::Interrupted => {
                        fragment = Some(std::mem::take(&mut pending.text));
                        continue;
                    }
                    Generation::Completed(turn, replay) => (turn, replay),
                };
                if turn.calls.is_empty() {
                    if step.tracker.open() {
                        step.withhold(runtime)?;
                        continue;
                    }
                    if step.delivery {
                        if step.reminded {
                            return Err(Error::Invalid);
                        }
                        step.reminded = true;
                        step.request.system.push('\n');
                        step.request.system.push_str(reply::REMINDER);
                        runtime.emit(Progress::Reset);
                        continue;
                    }
                    if let Some(phase) = active.finish(self, &turn)? {
                        return Ok(phase);
                    }
                    fragment = Some(turn.text);
                    continue;
                }
                let receipt = turn.receipt.clone();
                step.tools(self, &active, runtime, turn, replay, &mut pending.batch)?;
                let delivered = step
                    .delivery
                    .then(|| reply::delivered(&pending.batch))
                    .flatten();
                pending = PendingStep::default();
                if let Some(text) = delivered
                    && !step.tracker.open()
                {
                    let answer = Turn {
                        text,
                        receipt,
                        reasoning: None,
                        calls: Vec::new(),
                    };
                    if let Some(phase) = active.finish(self, &answer)? {
                        return Ok(phase);
                    }
                    fragment = Some(answer.text);
                    continue;
                }
                if active.scoped && runtime.should_yield() && active.try_yield_task(self)? {
                    return Ok(Phase::Suspended);
                }
            }
        };
        execute().or_else(|error| active.fail(self, error, pending))
    }
}

fn add_opt(existing: Option<i64>, added: Option<u32>) -> Option<i64> {
    match (existing, added) {
        (Some(a), Some(b)) => a.checked_add(i64::from(b)),
        (Some(a), None) => Some(a),
        (None, Some(b)) => Some(i64::from(b)),
        (None, None) => None,
    }
}

pub(super) fn record_usage(db: &Connection, run: i64, usage: super::Usage) -> Result<()> {
    let (input, output, cached, reasoning): (Option<i64>, Option<i64>, Option<i64>, Option<i64>) =
        db.query_row(
            "SELECT input_tokens,output_tokens,cached_tokens,reasoning_tokens FROM chat_turns WHERE run=?",
            [run],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )?;
    db.execute(
        "UPDATE chat_turns SET usage_source=?,input_tokens=?,output_tokens=?,cached_tokens=?,reasoning_tokens=? WHERE run=?",
        params![
            super::UsageSource::Reported.as_str(),
            add_opt(input, usage.input),
            add_opt(output, usage.output),
            add_opt(cached, usage.cached),
            add_opt(reasoning, usage.reasoning),
            run,
        ],
    )?;
    Ok(())
}

fn task_report(args: &Value, is_check: bool) -> Option<channels::Report> {
    match args.get("outcome")?.as_str()? {
        "completed" if !is_check => Some(channels::Report::Completed),
        "clear" if is_check => Some(channels::Report::Clear),
        "failed" => Some(channels::Report::Failed),
        "matched" if is_check => {
            let event = args.get("event")?.as_str()?.to_owned();
            (!event.trim().is_empty()
                && event.trim() == event
                && event.chars().count() <= 160
                && !event.chars().any(char::is_control))
            .then_some(channels::Report::Matched(event))
        }
        _ => None,
    }
}
