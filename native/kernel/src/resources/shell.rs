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
use serde::Deserialize;
use serde_json::{Value, json};

pub(super) const START: &str = "shell";
pub(super) const OUTPUT: &str = "shell_output";
pub(super) const STOP: &str = "shell_stop";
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

pub(super) struct Action {
    pub service: String,
    frame: Value,
}

impl Action {
    pub fn duplicate(&self, db: &Connection, run: i64, p: &Permit) -> Result<Option<Value>> {
        if self.frame["op"] != START {
            return Ok(None);
        }
        let command = digest(
            self.frame["command"]
                .as_str()
                .ok_or(Error::Invalid)?
                .as_bytes(),
        );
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
                frame: json!({"op":STOP,"command_id":s.command_id}),
            });
        }
        let l: Launch =
            serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
        let timeout = l.timeout_ms.unwrap_or(120_000);
        let wait = l.wait_ms.unwrap_or(5_000);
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
            frame: json!({"op":START,"command":l.command,"timeout_ms":timeout,"wait_ms":wait}),
        })
    }

    pub fn prepare(&mut self, db: &Connection, run: i64, permit: &Permit) -> Result<()> {
        if self.frame["op"] == STOP {
            return check_handle(
                db,
                run,
                permit,
                self.frame["command_id"].as_str().ok_or(Error::Invalid)?,
            );
        }
        self.frame["command_id"] = json!(format!("{}{}", crate::unique()?, crate::unique()?));
        Ok(())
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
        let frame = &action.frame;
        let id = frame["command_id"].as_str().ok_or(Error::Invalid)?;
        let tag = binding(p);
        let key = format!("{tag}:{id}");
        let mut receipt = key.clone();
        if frame["op"] == START {
            let command = digest(frame["command"].as_str().ok_or(Error::Invalid)?.as_bytes());
            receipt = format!("{key}:{command}");
        }
        let mut value = host.exchange(&p.item, frame, control)?;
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
        let frame = json!({"op":OUTPUT,"command_id":page.command_id,"stream":stream,
            "offset":page.offset.unwrap_or(0),"limit_bytes":limit,"wait_ms":wait});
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
