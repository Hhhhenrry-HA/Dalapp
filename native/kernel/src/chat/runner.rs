//! One runner for every route. Model transports and tool hosts are injected by
//! the trusted process, never by the client. No database lock crosses either call.
use super::{
    ChatModel, Delta, Message, Request, Selection, ToolCall, ToolResult, Tools, Turn, context,
    effects, history,
    plan::{self, Tracker, code},
    services, versions,
};
use crate::{Error, Home, Phase, Result, Target, archive, channels, resources, work};
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::Value;
use std::{borrow::Cow, collections::HashSet, time::Duration};

const MAX_CALLS: usize = 128;
const MAX_BYTES: usize = 1 << 20;
/// Waits before automatic retries of a model step the service confirmed it
/// did not perform (`Retryable`). Each wait is capped; a stop ends it.
const RETRY_DELAYS: &[Duration] = &[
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
    service: &'a str,
    model: &'a dyn ChatModel,
    vision: Option<&'a str>,
    preset_vision: bool,
    place: Option<&'a str>,
    tools: Vec<&'a dyn Tools>,
    observer: Option<&'a dyn Fn(Progress)>,
    yield_signal: Option<&'a dyn Fn() -> bool>,
    retry: &'a [Duration],
}
impl<'a> Runtime<'a> {
    pub fn new(service: &'a str, model: &'a dyn ChatModel) -> Self {
        Self {
            service,
            model,
            vision: None,
            preset_vision: false,
            place: None,
            tools: Vec::new(),
            observer: None,
            yield_signal: None,
            retry: RETRY_DELAYS,
        }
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
    scoped: bool,
    task: bool,
    based_on: Option<i64>,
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
    fn claim(home: &Home, run: i64, service: &str) -> Result<Self> {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        if work::phase(&tx, run)? != Phase::Accepted {
            return Err(Error::Stale);
        }
        let (assistant, scoped, based_on, revision, expected, model_name): (
            String,
            bool,
            Option<i64>,
            i64,
            String,
            String,
        ) = tx
            .query_row(
                "SELECT r.assistant,r.scope,c.based_on,c.selection,c.service,c.model FROM runs r JOIN chat_turns c ON c.run=r.id WHERE r.id=?",
                [run],
                |r| {
                    Ok((
                        r.get(0)?,
                        r.get(1)?,
                        r.get(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                    ))
                },
            )
            .optional()?
            .ok_or(Error::Stale)?;
        if expected != service {
            return Err(Error::Denied);
        }
        resources::settled(&tx, run)?;
        let task = scoped && channels::is_task_run(&tx, run)?;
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
        tx.commit()?;
        Ok(Self {
            run,
            target: Target {
                home: home.id.clone(),
                assistant,
            },
            scoped,
            task,
            based_on,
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
        if !valid {
            return Err(Error::Stale);
        }
        if self.scoped {
            channels::validate_live(db, self.run)?;
        }
        Ok(())
    }

    fn cancelled(&self, home: &Home) -> bool {
        home.state().and_then(|s| self.check(&s.db)).is_err()
    }

    fn request<'a>(&self, home: &Home, runtime: &Runtime<'a>) -> Result<Step<'a>> {
        let mut tools = vec![];
        let mut catalog = super::catalog::Catalog::default();
        if self.chosen.model.tools {
            for host in &runtime.tools {
                self.check(&home.state()?.db)?;
                catalog.install(*host, host.fixed(&self.target, self.run)?, &mut tools)?;
            }
            for host in &runtime.tools {
                self.check(&home.state()?.db)?;
                // One slot stays reserved for the run's plan tool.
                let remaining = super::MAX_TOOLS.saturating_sub(tools.len() + 1);
                catalog.install(
                    *host,
                    host.extensions(&self.target, self.run, remaining)?,
                    &mut tools,
                )?;
            }
            if !tools.is_empty() {
                if tools.len() >= super::MAX_TOOLS {
                    return Err(Error::Budget);
                }
                if tools.iter().any(|t| t.name == plan::NAME) {
                    return Err(Error::Invalid);
                }
                tools.push(plan::spec());
            }
        }
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        self.check(&tx)?;
        let (seq,question,base):(i64,String,Option<i64>)=tx.query_row("SELECT q.seq,m.content,r.base_run FROM chat_turns c
            JOIN messages q ON q.run=c.root AND q.reply=0 JOIN messages m ON m.run=c.run AND m.reply=0
            JOIN runs r ON r.id=c.run WHERE c.run=?",[self.run],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?)))?;
        let mut messages = vec![];
        if self.scoped {
            for (answer, text) in channels::context(&tx, self.run)? {
                if answer && text.trim().is_empty() {
                    continue;
                }
                messages.push(if answer {
                    Message::Assistant {
                        text,
                        reasoning: None,
                        calls: vec![],
                    }
                } else {
                    Message::User(text)
                });
            }
        } else if let Some(id) = base {
            let version = archive::version(&tx, id, &self.target.assistant)?;
            let text = String::from_utf8(archive::sealed(&home.root, &version)?)
                .map_err(|_| Error::Content)?;
            messages.push(Message::User(text));
        }
        messages.push(Message::User(question));
        let prior = history::batch_messages(&tx, self.run)?;
        let tail = prior.len();
        let tracker = Tracker::recover(&prior);
        messages.extend(prior);
        let mut request = Request {
            model: self.chosen.model.name.clone(),
            system: super::prompt::system(
                &tx,
                &self.target.assistant,
                self.run,
                self.scoped,
                runtime.place,
                &tools,
            )?,
            messages,
            tools,
            settings: self.chosen.model.settings(),
        };
        if !self.scoped {
            context::project(
                &tx,
                &home.root,
                &self.target.assistant,
                seq,
                &mut request,
                &self.chosen,
            )?;
        }
        let mut step = Step {
            catalog,
            replay: vec![None; request.messages.len()],
            request,
            count: 0,
            streak: Streak::default(),
            tracker,
            hold: None,
            pending_notices: Vec::new(),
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
                if let Message::Assistant { .. } = message {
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

    fn finish(&self, home: &Home, turn: Turn) -> Result<Phase> {
        let mut state = home.state()?;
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
            versions::activate(&tx, &self.target.assistant, self.run, self.based_on)?;
        }
        tx.execute(
            "UPDATE chat_batches SET replay=NULL WHERE run=?",
            [self.run],
        )?;
        tx.commit()?;
        Ok(Phase::Answered)
    }

    fn fail(&self, home: &Home, error: Error) -> Result<Phase> {
        let mut state = home.state()?;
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
        } else {
            tx.execute(
                "UPDATE chat_batches SET replay=NULL WHERE run=?",
                [self.run],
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

struct Step<'a> {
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

/// The only tool errors returned to the model: the call was refused before any
/// effect, so the model may correct its arguments. Other errors end the run; a
/// changed base (`Stale`) may follow an owner review and must end it as Changed.
fn error_code(error: &Error) -> &'static str {
    match error {
        Error::Missing => "not_found",
        _ => "invalid_arguments",
    }
}

/// A paired result the kernel or a host refused before anything ran.
pub(super) fn is_refusal(value: &Value) -> bool {
    value.as_object().is_some_and(|o| {
        o.len() == 1
            && o.get("error").and_then(Value::as_str).is_some_and(|code| {
                matches!(code, "not_found" | "invalid_arguments") || code::ALL.contains(&code)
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
    fn check_calls(&self, db: &Connection, active: &Active, turn: &Turn) -> Result<()> {
        if turn.calls.len() > MAX_CALLS
            || turn.text.len() + turn.reasoning.as_ref().map_or(0, String::len) > MAX_BYTES
            || (turn.calls.is_empty()
                && turn.text.trim().is_empty()
                && resources::preview_parts(db, active.run)?.is_empty())
            || (turn.reasoning.is_some() && !active.chosen.model.reasoning)
        {
            return Err(Error::Invalid);
        }
        let mut ids = HashSet::new();
        let mut seen = db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND call_id=?")?;
        for call in &turn.calls {
            if !call.arguments.is_object()
                || call.id.trim().is_empty()
                || call.id.len() > 256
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

    fn generate(
        &self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
    ) -> Result<(Turn, Option<Value>)> {
        let base = if self.hold.is_some() || !self.pending_notices.is_empty() {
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
        };
        context::fits(&base, &active.chosen)?;
        let mut corrected = false;
        let mut retries = runtime.retry.iter();
        loop {
            let visual;
            let vision_allowed = (runtime.preset_vision && active.chosen.model.vision)
                || runtime.vision == Some(self.request.model.as_str());
            let (request, replay) = if vision_allowed && self.count > 0 {
                visual = self.catalog.visual_request(active, &base, &self.replay)?;
                (&visual.0, &visual.1)
            } else {
                (&*base, &self.replay)
            };
            let op = effects::dispatch(home, active, None)?;
            let mut bytes = 0usize;
            let generated = runtime
                .model
                .generate_reported(&op, request, replay, &mut |delta| {
                    if active.cancelled(home) {
                        return false;
                    }
                    bytes = bytes.saturating_add(match &delta {
                        Delta::Text(t) | Delta::Reasoning(t) => t.len(),
                    });
                    if bytes > MAX_BYTES
                        || (matches!(&delta, Delta::Reasoning(_)) && !active.chosen.model.reasoning)
                    {
                        return false;
                    }
                    runtime.emit(Progress::Draft(delta));
                    !active.cancelled(home)
                });
            match generated {
                Ok((turn, replay, usage)) => {
                    effects::record(home, active, &op, Ok(&turn.receipt))?;
                    if let Some(usage) = usage.filter(|u| !u.is_empty()) {
                        record_usage(home, active.run, usage)?;
                    }
                    if bytes > MAX_BYTES
                        || replay
                            .as_ref()
                            .is_some_and(|r| r.to_string().len() > MAX_BYTES)
                    {
                        return Err(Error::Budget);
                    }
                    self.check_calls(&home.state()?.db, active, &turn)?;
                    return Ok((turn, replay));
                }
                Err(e) => match (effects::record(home, active, &op, Err(e)), corrected) {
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
        }
    }

    fn tools(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        turn: Turn,
        replay: Option<Value>,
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
        context::fits(&self.request, &active.chosen)?;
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
        let mut saved = vec![self.request.messages[offset].clone()];
        let mut index = 0;
        while index < calls.len() {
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
                self.pair(active, &mut saved, &calls[index], value)?;
            } else {
                let group: Vec<_> = (index..index + run)
                    .map(|i| (&calls[i], shared[i].ok_or(Error::Storage)))
                    .map(|(c, v)| v.map(|v| (c, v)))
                    .collect::<Result<_>>()?;
                self.parallel(home, active, runtime, &mut saved, &group)?;
            }
            index += run;
        }
        let messages = serde_json::to_string(&saved).map_err(|_| Error::Invalid)?;
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        active.check(&tx)?;
        tx.execute(
            "INSERT INTO chat_batches(run,batch,messages,replay) VALUES (?,?,?,?)",
            params![
                active.run,
                self.count as i64,
                messages,
                self.replay[offset].as_ref().map(Value::to_string)
            ],
        )?;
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
        self.request.system = super::prompt::system(
            &tx,
            &active.target.assistant,
            active.run,
            active.scoped,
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
        let op = effects::dispatch(home, active, Some(&call.id))?;
        if let Some(code) = gated {
            return self.refuse(home, active, call, &op, code);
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
        let result = executor.execute(&op, &active.target, active.run, call, &|| {
            active.cancelled(home)
        });
        self.settle(home, active, runtime, call, &op, result)
    }

    /// Adjacent pure reads run at once. Every thread is joined before any
    /// result is recorded, and results are recorded and paired in call order.
    fn parallel(
        &mut self,
        home: &Home,
        active: &Active,
        runtime: &Runtime<'_>,
        saved: &mut Vec<Message>,
        group: &[(&ToolCall, &(dyn Tools + Sync))],
    ) -> Result<()> {
        let mut ops = Vec::with_capacity(group.len());
        for (call, _) in group {
            match effects::dispatch(home, active, Some(&call.id)) {
                Ok(op) => ops.push(op),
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
        let results: Vec<Result<ToolResult>> = std::thread::scope(|scope| {
            let workers: Vec<_> = group
                .iter()
                .zip(&ops)
                .map(|((call, view), op)| {
                    scope.spawn(move || {
                        view.execute(op, &active.target, active.run, call, &|| {
                            active.cancelled(home)
                        })
                    })
                })
                .collect();
            workers
                .into_iter()
                .map(|w| {
                    w.join()
                        .unwrap_or_else(|panic| std::panic::resume_unwind(panic))
                })
                .collect()
        });
        // Every operation gets its outcome even after the first failure.
        let mut failure = None;
        for (((call, _), op), result) in group.iter().zip(&ops).zip(results) {
            let paired = self
                .settle(home, active, runtime, call, op, result)
                .and_then(|value| match failure {
                    None => self.pair(active, saved, call, value),
                    Some(_) => Ok(()),
                });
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
                self.streak.success(call);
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
            value: value.clone(),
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
        context::fits(&self.request, &active.chosen)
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

/// Wait before a retry, ending early when the run is stopped or loses authority.
fn wait(home: &Home, active: &Active, delay: Duration) -> Result<()> {
    let until = std::time::Instant::now() + delay;
    loop {
        active.check(&home.state()?.db)?;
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
             AND r.scope=0 AND g.scope='owner' AND t.current=1 AND t.resource_stamp IS NOT NULL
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
        let active = Active::claim(self, run, runtime.service)?;
        let execute = || {
            let mut step = active.request(self, runtime)?;
            loop {
                let (turn, replay) = step.generate(self, &active, runtime)?;
                if turn.calls.is_empty() {
                    if step.tracker.open() {
                        step.withhold(runtime)?;
                        continue;
                    }
                    return active.finish(self, turn);
                }
                step.tools(self, &active, runtime, turn, replay)?;
                if active.scoped && runtime.should_yield() && active.try_yield_task(self)? {
                    return Ok(Phase::Suspended);
                }
            }
        };
        execute().or_else(|error| active.fail(self, error))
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

fn record_usage(home: &Home, run: i64, usage: super::Usage) -> Result<()> {
    let state = home.state()?;
    let (input, output, cached, reasoning): (Option<i64>, Option<i64>, Option<i64>, Option<i64>) =
        state.db.query_row(
            "SELECT input_tokens,output_tokens,cached_tokens,reasoning_tokens FROM chat_turns WHERE run=?",
            [run],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )?;
    state.db.execute(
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
