//! A remote command and a read of its output have distinct lifetimes. The
//! launch receipt binds a server handle to one run and one exact SSH grant.
use super::{
    Control, Item, Kind, Resources,
    access::{self, Permit},
    catalog::{self, spec},
};
use crate::{
    Error, Result, Target,
    chat::{ToolCall, ToolResult, ToolSpec},
    digest,
};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

pub(super) const START: &str = "shell";
pub(super) const OUTPUT: &str = "shell_output";
pub(super) const STOP: &str = "shell_stop";
const DEFAULT_TIMEOUT: u64 = 120_000;
const DEFAULT_WAIT: u64 = 5_000;
const MAX_WAIT: u64 = 30_000;
const MAX_TIMEOUT: u64 = 600_000;
const PAGE: u64 = 16_384;

/// A transport returns a report even when the connection fails. Only the
/// transport knows whether a launch was sent; it must never retry a sent launch.
pub trait RemoteShell: Sync {
    fn exchange(&self, item: &Item, frame: &Value, control: &Control<'_>) -> Result<Value>;
}

pub(super) fn specs(service: Value) -> [ToolSpec; 3] {
    let wait = json!({"type":"integer","minimum":0,"maximum":MAX_WAIT});
    let id = json!({"type":"string"});
    [
        spec(
            START,
            "Run one command as the selected SSH login from its home directory. If running or uncertain, check the same command_id with shell_output; never repeat a launch to recover output.",
            json!({"service":service,"command":{"type":"string"},"timeout_ms":{"type":"integer","minimum":1000,"maximum":MAX_TIMEOUT},"wait_ms":wait}),
            &["service", "command"],
        ),
        spec(
            OUTPUT,
            "Read stdout or stderr and check the state of this run's SSH command. Use nextOffset for the same stream. On connection loss retry this read at the same offset, never the command.",
            json!({"service":service,"command_id":id,"stream":{"type":"string","enum":["stdout","stderr"]},"offset":{"type":"integer","minimum":0},"limit_bytes":{"type":"integer","minimum":4,"maximum":PAGE},"wait_ms":wait}),
            &["service", "command_id"],
        ),
        spec(
            STOP,
            "Request termination of this run's SSH command. If uncertain, check shell_output.",
            json!({"service":service,"command_id":id}),
            &["service", "command_id"],
        ),
    ]
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    service: String,
    command: String,
    timeout_ms: Option<u64>,
    wait_ms: Option<u64>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Stop {
    service: String,
    command_id: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Page {
    service: String,
    command_id: String,
    stream: Option<String>,
    offset: Option<u64>,
    limit_bytes: Option<u64>,
    wait_ms: Option<u64>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(crate) enum ShellTool {
    Run,
    Read,
    Stop,
}

impl ShellTool {
    pub(crate) fn named(name: &str) -> Option<Self> {
        match name {
            START => Some(Self::Run),
            OUTPUT => Some(Self::Read),
            STOP => Some(Self::Stop),
            _ => None,
        }
    }
}

// The old history reader read primitive content (including numeric strings),
// not the stricter input that authorizes a command. Keep that display behavior.
fn history_primitive<'de, D, T>(de: D) -> std::result::Result<Option<T>, D::Error>
where
    D: serde::Deserializer<'de>,
    T: std::str::FromStr,
{
    match Value::deserialize(de)? {
        Value::Null => return Ok(None),
        Value::String(text) => text,
        value @ (Value::Bool(_) | Value::Number(_)) => value.to_string(),
        _ => return Err(serde::de::Error::custom("expected a history primitive")),
    }
    .parse()
    .map(Some)
    .map_err(|_| serde::de::Error::custom("invalid history primitive"))
}

fn history_bool<'de, D: serde::Deserializer<'de>>(
    de: D,
) -> std::result::Result<Option<bool>, D::Error> {
    match history_primitive::<_, String>(de)? {
        None => Ok(None),
        Some(text) if text.eq_ignore_ascii_case("true") => Ok(Some(true)),
        Some(text) if text.eq_ignore_ascii_case("false") => Ok(Some(false)),
        _ => Err(serde::de::Error::custom("invalid history boolean")),
    }
}

#[derive(Deserialize)]
struct ShellHistoryArguments {
    #[serde(default, deserialize_with = "history_primitive")]
    service: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    command: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    command_id: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    timeout_ms: Option<i64>,
    #[serde(default, deserialize_with = "history_primitive")]
    stream: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    offset: Option<i64>,
    #[serde(default, deserialize_with = "history_primitive")]
    limit_bytes: Option<i64>,
    #[serde(default, deserialize_with = "history_primitive")]
    wait_ms: Option<i64>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ShellOutputInfo {
    pub total_bytes: Option<u64>,
    pub stored_bytes: Option<u64>,
    pub omitted_bytes: Option<u64>,
}

fn history_output_info<'de, D: serde::Deserializer<'de>>(
    de: D,
) -> std::result::Result<Option<ShellOutputInfo>, D::Error> {
    let value = Value::deserialize(de)?;
    if value.is_null() {
        return Ok(None);
    }
    if !value.is_object() {
        return Err(serde::de::Error::custom("expected history output metadata"));
    }
    let bytes = |key: &str| -> std::result::Result<Option<u64>, D::Error> {
        history_primitive(&value[key]).map_err(serde::de::Error::custom)
    };
    Ok(Some(ShellOutputInfo {
        total_bytes: bytes("totalBytes")?,
        stored_bytes: bytes("storedBytes")?,
        omitted_bytes: bytes("omittedBytes")?,
    }))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub(crate) struct ShellHistoryReceipt {
    #[serde(default, deserialize_with = "history_bool")]
    pub ok: Option<bool>,
    #[serde(default, deserialize_with = "history_bool")]
    pub sent: Option<bool>,
    #[serde(default, deserialize_with = "history_primitive")]
    account: Option<String>,
    #[serde(default, rename = "command_id", deserialize_with = "history_primitive")]
    command_id: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    state: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    message: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    error: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    exit_code: Option<i64>,
    #[serde(default, deserialize_with = "history_primitive")]
    code: Option<i64>,
    #[serde(default, deserialize_with = "history_bool")]
    timed_out: Option<bool>,
    #[serde(default, deserialize_with = "history_bool")]
    termination_confirmed: Option<bool>,
    #[serde(default, deserialize_with = "history_bool")]
    pub output_read: Option<bool>,
    #[serde(default, deserialize_with = "history_primitive")]
    stream: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    offset: Option<u64>,
    #[serde(default, deserialize_with = "history_primitive")]
    next_offset: Option<u64>,
    #[serde(default, deserialize_with = "history_primitive")]
    total_bytes: Option<u64>,
    #[serde(default, deserialize_with = "history_primitive")]
    skipped_bytes: Option<u64>,
    #[serde(default, deserialize_with = "history_primitive")]
    text: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    stdout: Option<String>,
    #[serde(default, deserialize_with = "history_primitive")]
    stderr: Option<String>,
    #[serde(default, deserialize_with = "history_output_info")]
    stdout_info: Option<ShellOutputInfo>,
    #[serde(default, deserialize_with = "history_output_info")]
    stderr_info: Option<ShellOutputInfo>,
    #[serde(
        default,
        rename = "shortened_at_ms",
        deserialize_with = "history_primitive"
    )]
    pub shortened_at_ms: Option<i64>,
}

impl ShellHistoryReceipt {
    pub(crate) fn read(value: &Value) -> Option<Self> {
        value.as_object()?;
        Self::deserialize(value).ok()
    }

    pub(crate) fn state(&self) -> Option<ShellHistoryState> {
        use ShellHistoryState::*;
        Some(match self.state.as_deref()? {
            "running" => Running,
            "exited" => Exited,
            "stopped" => Stopped,
            "timed_out" => TimedOut,
            "failed_to_start" => StartFailed,
            "unconfirmed" => Unconfirmed,
            "not_sent" => NotSent,
            _ => return None,
        })
    }

    pub(crate) fn summary_exit_code(&self) -> Option<i64> {
        self.exit_code.or(self.code)
    }

    pub(crate) fn details(self, tool: ShellTool, arguments: &Value) -> Option<ShellHistoryDetails> {
        if self.shortened_at_ms.is_some() || !arguments.is_object() {
            return None;
        }
        let args = ShellHistoryArguments::deserialize(arguments).ok()?;
        let state = self.state();
        Some(ShellHistoryDetails {
            service: self.account.is_none().then_some(args.service).flatten(),
            account: self.account,
            command_id: self.command_id.or(args.command_id),
            message: self.message,
            error: self.error,
            show_arguments: args.command.is_some()
                || args.stream.is_some()
                || args.offset.is_some()
                || args.limit_bytes.is_some()
                || args.wait_ms.is_some(),
            command: args.command,
            timeout_ms: args.timeout_ms,
            stream: args.stream,
            offset: args.offset,
            limit_bytes: args.limit_bytes,
            wait_ms: args.wait_ms,
            state,
            exit_code: self.exit_code,
            show_timeout: self.timed_out == Some(true)
                && state != Some(ShellHistoryState::TimedOut),
            termination: match self.termination_confirmed {
                Some(true) => Some(ShellHistoryTermination::Confirmed),
                Some(false) if state == Some(ShellHistoryState::Stopped) => {
                    Some(ShellHistoryTermination::Unknown)
                }
                _ => None,
            },
            output: if tool == ShellTool::Read || self.output_read == Some(true) {
                ShellHistoryOutput::Read {
                    failed: self.output_read == Some(false),
                    stream: self.stream,
                    offset: self.offset,
                    next_offset: self.next_offset,
                    total_bytes: self.total_bytes,
                    skipped_bytes: self.skipped_bytes,
                    text: self.text,
                }
            } else {
                ShellHistoryOutput::Streams {
                    stdout: self.stdout,
                    stdout_info: self.stdout_info,
                    stderr: self.stderr,
                    stderr_info: self.stderr_info,
                }
            },
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ShellHistoryState {
    Running,
    Exited,
    Stopped,
    TimedOut,
    StartFailed,
    Unconfirmed,
    NotSent,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ShellHistoryTermination {
    Confirmed,
    Unknown,
}

#[derive(Debug, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ShellHistoryOutput {
    Read {
        failed: bool,
        stream: Option<String>,
        offset: Option<u64>,
        next_offset: Option<u64>,
        total_bytes: Option<u64>,
        skipped_bytes: Option<u64>,
        text: Option<String>,
    },
    Streams {
        stdout: Option<String>,
        stdout_info: Option<ShellOutputInfo>,
        stderr: Option<String>,
        stderr_info: Option<ShellOutputInfo>,
    },
}

/// Formatted history only; stored arguments and receipts are unchanged.
#[derive(Debug, Serialize)]
pub struct ShellHistoryDetails {
    account: Option<String>,
    service: Option<String>,
    command_id: Option<String>,
    message: Option<String>,
    error: Option<String>,
    show_arguments: bool,
    command: Option<String>,
    timeout_ms: Option<i64>,
    stream: Option<String>,
    offset: Option<i64>,
    limit_bytes: Option<i64>,
    wait_ms: Option<i64>,
    state: Option<ShellHistoryState>,
    exit_code: Option<i64>,
    show_timeout: bool,
    termination: Option<ShellHistoryTermination>,
    output: ShellHistoryOutput,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "operation", rename_all = "snake_case")]
pub enum ShellReview {
    Launch {
        account: String,
        command: String,
        timeout_ms: Option<u64>,
        wait_ms: Option<u64>,
    },
    Stop {
        account: String,
        command_id: String,
    },
}

#[derive(Serialize)]
#[serde(tag = "op", rename_all = "snake_case")]
enum ShellFrame<'a> {
    Shell {
        command_id: &'a str,
        command: &'a str,
        timeout_ms: u64,
        wait_ms: u64,
    },
    ShellStop {
        command_id: &'a str,
    },
    ShellOutput {
        command_id: &'a str,
        stream: &'a str,
        offset: u64,
        limit_bytes: u64,
        wait_ms: u64,
    },
}

impl ShellFrame<'_> {
    fn wire(&self) -> Result<Value> {
        serde_json::to_value(self).map_err(|_| Error::Invalid)
    }
}

enum Request {
    Launch {
        command: String,
        timeout_ms: Option<u64>,
        wait_ms: Option<u64>,
        id: Option<String>,
    },
    Stop(String),
}

pub(super) struct Action {
    pub service: String,
    request: Request,
}

impl Action {
    pub fn duplicate(&self, db: &Connection, run: i64, p: &Permit) -> Result<Option<Value>> {
        let Request::Launch { command, .. } = &self.request else {
            return Ok(None);
        };
        let command = digest(command.as_bytes());
        let mut prior=db.prepare_cached("SELECT receipt FROM res_actions WHERE run=? AND tool=? AND state='done' AND receipt GLOB ?")?;
        let mut completed = db.prepare_cached(
            "SELECT 1 FROM chat_operations WHERE run=? AND outcome='confirmed' AND receipt=?",
        )?;
        let tag = binding(p);
        for row in prior.query_map(params![run, START, format!("{tag}:*:{command}")], |r| {
            r.get::<_, String>(0)
        })? {
            let receipt = row?;
            let id = receipt.split(':').nth(1).ok_or(Error::Storage)?;
            if !completed.exists(params![run, format!("{tag}:{id}:closed")])? {
                return Ok(Some(json!({
                    "ok":false,"error":"command_pending","message":"上一次命令还没有结束回执，未重复执行。请用原命令号读取输出。",
                    "account":p.item.name,"command_id":id,"state":"unconfirmed","terminationConfirmed":false})));
            }
        }
        Ok(None)
    }
    pub fn parse(call: &ToolCall) -> Result<Self> {
        if call.name == STOP {
            let s: Stop =
                serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
            return Ok(Self {
                service: s.service,
                request: Request::Stop(s.command_id),
            });
        }
        let l: Launch =
            serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
        let timeout = l.timeout_ms.unwrap_or(DEFAULT_TIMEOUT);
        let wait = l.wait_ms.unwrap_or(DEFAULT_WAIT);
        if !(1000..=MAX_TIMEOUT).contains(&timeout)
            || wait > MAX_WAIT
            || l.command.trim().is_empty()
            || l.command.contains('\0')
            || l.command.len() > 65536
        {
            return Err(Error::Invalid);
        }
        Ok(Self {
            service: l.service,
            request: Request::Launch {
                command: l.command,
                timeout_ms: l.timeout_ms,
                wait_ms: l.wait_ms,
                id: None,
            },
        })
    }

    pub fn prepare(&mut self, db: &Connection, run: i64, permit: &Permit) -> Result<()> {
        match &mut self.request {
            Request::Stop(id) => check_handle(db, run, permit, id),
            Request::Launch { id, .. } => {
                *id = Some(format!("{}{}", crate::unique()?, crate::unique()?));
                Ok(())
            }
        }
    }

    pub(super) fn review(self, resources: &[Item]) -> Result<ShellReview> {
        let mut matches = resources
            .iter()
            .filter(|r| r.kind == Kind::Command && r.id == self.service);
        let item = matches.next().ok_or(Error::Stale)?;
        if matches.next().is_some() || item.name.trim().is_empty() {
            return Err(Error::Stale);
        }
        let account = item.name.clone();
        Ok(match self.request {
            Request::Launch {
                command,
                timeout_ms,
                wait_ms,
                ..
            } => ShellReview::Launch {
                account,
                command,
                timeout_ms,
                wait_ms,
            },
            Request::Stop(command_id) => ShellReview::Stop {
                account,
                command_id,
            },
        })
    }
}

fn binding(p: &Permit) -> String {
    digest(format!("{}:{}:{}", p.item.id, p.item.revision, p.epoch).as_bytes())
}

fn check_handle(db: &Connection, run: i64, p: &Permit, id: &str) -> Result<()> {
    if id.len() != 64 || !id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Invalid);
    }
    if !db
        .prepare_cached(
            "SELECT 1 FROM res_actions WHERE run=? AND tool=? AND state='done' AND receipt GLOB ?",
        )?
        .exists(params![run, START, format!("{}:{id}:*", binding(p))])?
    {
        return Err(Error::Missing);
    }
    Ok(())
}

impl Resources<'_> {
    pub(super) fn invoke_shell(
        &self,
        action: &Action,
        p: &Permit,
        control: &Control<'_>,
    ) -> Result<super::Outcome> {
        let host = self.host.shell(&p.item).ok_or(Error::Denied)?;
        let tag = binding(p);
        let (id, frame, hash) = match &action.request {
            Request::Launch {
                command,
                timeout_ms,
                wait_ms,
                id,
            } => {
                let command_id = id.as_deref().ok_or(Error::Invalid)?;
                (
                    command_id,
                    ShellFrame::Shell {
                        command_id,
                        command,
                        timeout_ms: timeout_ms.unwrap_or(DEFAULT_TIMEOUT),
                        wait_ms: wait_ms.unwrap_or(DEFAULT_WAIT),
                    },
                    Some(digest(command.as_bytes())),
                )
            }
            Request::Stop(id) => (id.as_str(), ShellFrame::ShellStop { command_id: id }, None),
        };
        let key = format!("{tag}:{id}");
        let mut receipt = match hash {
            Some(hash) => format!("{key}:{hash}"),
            None => key.clone(),
        };
        let mut value = host.exchange(&p.item, &frame.wire()?, control)?;
        value["account"] = json!(p.item.name);
        if value["state"] == "not_sent" {
            receipt = "not_sent".into();
        } else if value["terminationConfirmed"] == true {
            receipt = format!("{key}:closed");
        }
        Ok(super::Outcome::Data { receipt, value })
    }

    pub(super) fn shell_output(
        &self,
        target: &Target,
        run: i64,
        call: &ToolCall,
        operation: &str,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        let page: Page =
            serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
        let limit = page.limit_bytes.unwrap_or(PAGE);
        let wait = page.wait_ms.unwrap_or(0);
        let stream = page.stream.as_deref().unwrap_or("stdout");
        if !matches!(stream, "stdout" | "stderr") || !(4..=PAGE).contains(&limit) || wait > MAX_WAIT
        {
            return Err(Error::Invalid);
        }
        let permit = || -> Result<Permit> {
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, true)?;
            super::settled(db, run)?;
            let scope = catalog::scope(db, run)?;
            if !scope.personal || !scope.outbound || !scope.write {
                return Err(Error::Denied);
            }
            access::permit(db, target, run, &page.service, Kind::Command, true)
        };
        let p = permit()?;
        check_handle(&self.home.state()?.db, run, &p, &page.command_id)?;
        let host = self.host.shell(&p.item).ok_or(Error::Denied)?;
        let stopped =
            || cancelled() || permit().as_ref().ok() != Some(&p) || !self.host.available(&p.item);
        let frame = ShellFrame::ShellOutput {
            command_id: &page.command_id,
            stream,
            offset: page.offset.unwrap_or(0),
            limit_bytes: limit,
            wait_ms: wait,
        }
        .wire()?;
        let mut value = host.exchange(&p.item, &frame, &Control::preview(&stopped))?;
        if stopped() {
            return Err(Error::Stale);
        }
        value["account"] = json!(p.item.name);
        let receipt = if value["terminationConfirmed"] == true {
            format!("{}:{}:closed", binding(&p), page.command_id)
        } else {
            operation.to_owned()
        };
        Ok(ToolResult { receipt, value })
    }
}
