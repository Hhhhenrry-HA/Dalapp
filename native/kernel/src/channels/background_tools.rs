//! Management tools are offered only in the owner's direct conversation.
//! The resident handles scheduling and cancellation, never authorization.
use super::{background as jobs, tools::spec, *};
use crate::chat::{Message, ToolCall, ToolSpec};
use serde_json::{Value, json};
use std::time::{Duration, Instant};

pub trait WorkHost: Sync {
    fn external(&self) -> Option<&dyn RemoteJobs> {
        None
    }
    fn wake(&self) -> Result<()>;
    fn stop(&self, run: i64) -> Result<Phase>;
}

/// A host presents only links already authorized by both owners. No tool
/// argument can name a login, change the recipient or request a raw tunnel.
pub trait RemoteJobs: Send + Sync {
    fn links(&self, target: &Target) -> Result<Vec<(String, String)>>;
    fn submit(
        &self,
        target: &Target,
        op: &str,
        link: &str,
        text: &str,
        cancel: &dyn Fn() -> bool,
    ) -> Result<RemoteJobResult>;
    fn status(&self, target: &Target, receipt: &str) -> Result<RemoteJobResult>;
}

const START: &str = "spawn_agent";
const STATUS: &str = "agent_status";
const WAIT: &str = "wait_agent";
const RESUME: &str = "resume_agent";
const STOP: &str = "stop_agent";
const FIND: &str = "search_work";
const CALL_KEY: &str = "work:call:";

/// Only the confirmed dispatch can identify which work this particular
/// conversation started. Neither a title nor a model-written summary can.
pub(crate) fn work_summary(db: &Connection, caller: i64, note: &str) -> Result<String> {
    let routes = db
        .prepare_cached(
            "SELECT w.thread,w.run FROM chat_operations op
         JOIN runs child ON child.scope=1 AND child.request=?2 || op.id
             AND child.origin=(SELECT id FROM grants WHERE scope='owner')
         JOIN ch_work w ON w.run=child.id
         WHERE op.run=?1 AND op.kind='tool' AND op.outcome='confirmed' ORDER BY w.run",
        )?
        .query_map(params![caller, CALL_KEY], |r| {
            let thread: i64 = r.get(0)?;
            let run: i64 = r.get(1)?;
            Ok(json!({"id": thread.to_string(), "run": run.to_string()}))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(if routes.is_empty() {
        note.into()
    } else {
        json!({"summary":note,"assignments":routes,
            "delivery":"Use wait_agent with these exact id and run pairs for outstanding work. Integrate the deliverables, evidence and gaps."}).to_string()
    })
}

pub(super) fn reads(name: &str) -> bool {
    matches!(name, STATUS | WAIT | FIND)
}
fn definition(name: &str, description: &str, keys: &[&str]) -> ToolSpec {
    let properties = keys
        .iter()
        .map(|&key| (key.into(), json!({"type":"string","minLength":1})))
        .collect::<serde_json::Map<_, _>>();
    spec(name, description, Value::Object(properties), keys)
}
pub(super) fn specs() -> [ToolSpec; 6] {
    [
        definition(
            START,
            "Parallel work as yourself. Give goal, context, constraints and deliverable; no chat is copied. Collect with wait_agent(id,run); integrate results, evidence and gaps.",
            &["title", "instruction"],
        ),
        spec(
            STATUS,
            "List work (id '*') or read progress and results by id. For more, pass next as offset with the same id and run.",
            json!({"id":{"type":"string"},"run":{"type":"string"},"offset":{"type":"integer","minimum":0}}),
            &["id"],
        ),
        spec(
            WAIT,
            "Wait for approval or result. Specify run for that exact attempt. Read remaining pages with agent_status.",
            json!({"id":{"type":"string"},"run":{"type":"string"}}),
            &["id"],
        ),
        definition(
            RESUME,
            "Continue finished work with its own history. Use the latest run.",
            &["id", "run", "instruction"],
        ),
        definition(STOP, "Stop only this work's latest run.", &["id", "run"]),
        definition(
            FIND,
            "Search work and assignments by literal text. Inspect a hit with agent_status(id,run).",
            &["query"],
        ),
    ]
}

fn summary(w: &WorkHead) -> Value {
    let status = match w.phase {
        Phase::Requesting if w.approval => "approval",
        Phase::Requesting | Phase::Accepted => "running",
        Phase::Stopping => "stopping",
        Phase::Answered => "done",
        Phase::Stopped => "stopped",
        Phase::Unconfirmed => "unconfirmed",
        Phase::Interrupted => "interrupted",
        _ => "failed",
    };
    json!({"id":w.id.to_string(),"run":w.run.to_string(),"title":w.title,"status":status})
}
fn report(db: &Connection, w: WorkHead, offset: Option<usize>) -> Result<Value> {
    let first: String = db.query_row(
        "SELECT content FROM messages WHERE run=? AND reply=0",
        [w.id],
        |r| r.get(0),
    )?;
    if w.phase == Phase::Answered {
        // Deliver the result, not the worker's potentially enormous tool log.
        // The work page retains that log. Split long answers without losing
        // the continuation address or silently handing back a truncated result.
        let text: String =
            db.query_row("SELECT answer FROM ch_runs WHERE run=?", [w.run], |r| {
                r.get(0)
            })?;
        let start = offset.unwrap_or(0);
        let mut chars = text.chars().skip(start);
        let result: String = chars.by_ref().take(3200).collect();
        if start > 0 && result.is_empty() {
            return Err(Error::Stale);
        }
        let next = chars.next().map(|_| start + 3200);
        let parts = crate::resources::preview_parts(db, w.run)?;
        return Ok(
            json!({"work":summary(&w),"instruction":first,"recent":[{"role":"ASSISTANT","text":result}],
            "next":next,"parts":parts}),
        );
    }
    if offset.is_some() {
        return Err(Error::Stale);
    }
    // A stopped or failed attempt can have a newer, successful successor.
    // Its progress must never include text from that successor.
    let before = w.run.saturating_add(1);
    let page = jobs::transcript(db, w, before, 1)?;
    let mut recent = vec![];
    for line in page.turns.iter().flat_map(|t| t.lines.iter().rev()) {
        let (role, text) = match &line.message {
            Message::User(t) => ("USER", t.clone()),
            Message::Assistant { text, .. } => ("ASSISTANT", text.clone()),
            Message::Tool { .. } => ("TOOL", line.tool.clone().ok_or(Error::Storage)?),
            _ => continue,
        };
        if text.is_empty() {
            continue;
        }
        recent.push(json!({"role":role,"text":text.chars().take(3200).collect::<String>(),"tool":line.tool}));
        if recent.len() == 6 {
            break;
        }
    }
    recent.reverse();
    Ok(json!({"work":summary(&page.work),"instruction":first,"recent":recent}))
}
pub(super) enum Action {
    Ready(Value),
    Dispatched(WorkHead),
    Stop(i64),
    Wait {
        thread: i64,
        expected: i64,
        caller: i64,
    },
}

pub(super) fn prepare(
    db: &mut Connection,
    who: &str,
    run: i64,
    op: &str,
    call: &ToolCall,
) -> Result<Action> {
    let args = call.arguments.as_object().ok_or(Error::Invalid)?;
    let arg = |key: &str| {
        args.get(key)
            .and_then(Value::as_str)
            .filter(|s| !s.trim().is_empty())
            .ok_or(Error::Invalid)
    };
    let number = |key: &str| arg(key)?.parse::<i64>().map_err(|_| Error::Invalid);
    let tx = db.transaction()?;
    let action = match (call.name.as_str(), args.len()) {
        (START, 2) => Action::Dispatched(jobs::start(
            &tx,
            who,
            None,
            Some(arg("title")?),
            &format!("{CALL_KEY}{op}"),
            arg("instruction")?,
            false,
        )?),
        (RESUME, 3) => Action::Dispatched(jobs::start(
            &tx,
            who,
            Some((number("id")?, number("run")?)),
            None,
            &format!("{CALL_KEY}{op}"),
            arg("instruction")?,
            false,
        )?),
        (STATUS, 1) if arg("id")? == "*" => Action::Ready(Value::Array(
            jobs::list(&tx, who, i64::MAX, 60, false)?
                .iter()
                .map(summary)
                .collect(),
        )),
        (STATUS, 1..=3) | (WAIT, 1..=2) => {
            let expected = (args.len() >= 2).then(|| number("run")).transpose()?;
            let w = jobs::attempt(&tx, who, number("id")?, expected)?;
            if call.name == WAIT {
                Action::Wait {
                    thread: w.id,
                    expected: w.run,
                    caller: run,
                }
            } else {
                let offset = (args.len() == 3)
                    .then(|| {
                        args.get("offset")
                            .and_then(Value::as_u64)
                            .and_then(|v| usize::try_from(v).ok())
                            .ok_or(Error::Invalid)
                    })
                    .transpose()?;
                Action::Ready(report(&tx, w, offset)?)
            }
        }
        (STOP, 2) => {
            let w = jobs::head(&tx, who, number("id")?, false)?;
            if w.handoff.is_some()
                || w.run != number("run")?
                || !matches!(w.phase, Phase::Requesting | Phase::Accepted)
            {
                return Err(Error::Stale);
            }
            Action::Stop(w.run)
        }
        (FIND, 1) => Action::Ready(Value::Array(
            jobs::search(&tx, who, arg("query")?, i64::MAX, 20)?
                .into_iter()
                .map(|h| json!({"id":h.id.to_string(),"run":h.run.to_string(),"text":h.text}))
                .collect(),
        )),
        _ => return Err(Error::Invalid),
    };
    if let Action::Dispatched(w) = &action {
        crate::chat::inherit_compaction(&tx, w.run, run)?;
    }
    tx.commit()?;
    Ok(action)
}

impl Action {
    pub(super) fn finish(
        self,
        home: &Home,
        host: &dyn WorkHost,
        who: &str,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<Value> {
        match self {
            Self::Ready(value) => Ok(value),
            Self::Dispatched(w) => {
                host.wake()?;
                Ok(summary(&w))
            }
            Self::Stop(run) => Ok(json!({"run":run.to_string(),"phase":host.stop(run)?})),
            Self::Wait {
                thread: id,
                expected: run,
                caller,
            } => {
                let deadline = Instant::now() + Duration::from_secs(60);
                loop {
                    if cancelled() {
                        return Err(Error::Stale);
                    }
                    {
                        let state = home.state()?;
                        let w = jobs::attempt(&state.db, who, id, Some(run))?;
                        if w.approval
                            || state
                                .inputs
                                .get(&caller)
                                .is_some_and(crate::chat::input::Window::changed)
                            || !matches!(w.phase, Phase::Accepted | Phase::Requesting)
                            || Instant::now() >= deadline
                        {
                            return report(&state.db, w, None);
                        }
                    }
                    std::thread::park_timeout(Duration::from_millis(100));
                }
            }
        }
    }
}
