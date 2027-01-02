//! A host can install this catalog alongside the resource catalog. Group routing
//! and task reports are not private chat tools; delegatees cannot redelegate.
use super::*;
use crate::chat::{Message, ToolCall, ToolResult, ToolSpec, Tools};
use serde::Deserialize;
use serde_json::{Value, json};

const REPORT: &str = "report_task_result";
const MENTION: &str = "address_group_reply";
const SEND: &str = "delegate_task";
const STATUS: &str = "delegation_status";
const CANCEL: &str = "cancel_delegation_followups";
const REMOTE: &str = "delegate_remote";
const REMOTE_STATUS: &str = "remote_result";

pub struct ChannelTools<'a> {
    home: &'a Home,
    owner: &'a Credential,
    work: Option<&'a dyn WorkHost>,
}
impl<'a> ChannelTools<'a> {
    pub fn new(home: &'a Home, owner: &'a Credential) -> Self {
        Self {
            home,
            owner,
            work: None,
        }
    }
    pub fn with_background(mut self, host: &'a dyn WorkHost) -> Self {
        self.work = Some(host);
        self
    }
    fn available(&self, db: &Connection, target: &Target, run: i64) -> Result<Vec<ToolSpec>> {
        Grant::owner(db, self.owner)?;
        self.home.check_target(db, target)?;
        let (scoped, own): (bool, bool) = db
            .query_row(
                "SELECT r.scope,g.scope='owner' FROM runs r JOIN grants g ON g.id=r.origin
            WHERE r.id=? AND r.assistant=? AND r.phase=?",
                params![run, target.assistant, Phase::Requesting],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        if !own {
            return Ok(Vec::new());
        }
        if !scoped {
            return self.private_specs(db, target);
        }
        check_run(db, run)?;
        match route(db, run)? {
            Route::Group => Ok(group_specs()),
            Route::Task => {
                let is_check:bool=db.query_row("SELECT p.is_check FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan WHERE o.run=?",[run],|r|r.get(0))?;
                let props = if is_check {
                    json!({"outcome":{"enum":["matched","clear","failed"]},
                    "event":{"type":"string","maxLength":160,"description":"Stable event ID, required only for matched."}})
                } else {
                    json!({"outcome":{"enum":["completed","failed"]}})
                };
                Ok(vec![spec(
                    REPORT,
                    if is_check {
                        "Record the observed check result before the final reply. Use clear for a confirmed absence and failed if verification was not possible. Returns recorded."
                    } else {
                        "Record whether this occurrence completed, including after a repair. Returns recorded."
                    },
                    props,
                    &["outcome"],
                )])
            }
            Route::Delegate | Route::Follow | Route::Work => Ok(Vec::new()),
        }
    }
    pub(crate) fn draft_specs(
        &self,
        target: &Target,
        audience: crate::resources::Audience,
    ) -> Result<Vec<ToolSpec>> {
        use crate::resources::Audience;
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        self.home.check_target(&state.db, target)?;
        match audience {
            Audience::Private => self.private_specs(&state.db, target),
            Audience::Group(_) => Ok(group_specs()),
            Audience::Work(_) => Ok(Vec::new()),
            _ => Err(Error::Invalid),
        }
    }
    fn private_specs(&self, db: &Connection, target: &Target) -> Result<Vec<ToolSpec>> {
        let peers = db
            .prepare(
                "SELECT a.id,a.name FROM assistants a JOIN chat_selection s ON s.assistant=a.id
                WHERE a.id<>? AND s.service IS NOT NULL ORDER BY a.id",
            )?
            .query_map([&target.assistant], |r| {
                Ok(json!({"const":r.get::<_,String>(0)?,"title":r.get::<_,String>(1)?}))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        let mut specs = vec![spec(
            STATUS,
            "Look up your own delegation receipt. Returns status, a worker phase when admitted, and the text result when available.",
            json!({"receipt":{"type":"integer"}}),
            &["receipt"],
        )];
        if !peers.is_empty() {
            specs.push(spec(SEND,"Ask another assistant to handle a self-contained instruction in its own journal. Returns a receipt and whether approval is pending. Set follow to request a new turn after the workers finish; the default is false.",
                    json!({"target":{"oneOf":peers},"instruction":{"type":"string"},"follow":{"type":"boolean"}}),&["target","instruction"]));
        }
        live(db)?;
        if db
            .prepare("SELECT 1 FROM ch_waiting w JOIN runs s ON s.id=w.source WHERE s.assistant=?")?
            .exists([&target.assistant])?
        {
            specs.push(spec(CANCEL,"Cancel all your pending follow-up turns when the user no longer wants them. The other assistants keep working and their results stay on the receipts. Returns the number cancelled.",
                    json!({}),&[]));
        }
        if self.work.is_some() {
            specs.extend(background_tools::specs());
        }
        if let Some(remote) = self.work.and_then(|w| w.external()) {
            let links = remote.links(target)?;
            if !links.is_empty() {
                let options: Vec<_> = links
                    .into_iter()
                    .map(|(id, title)| json!({"const":id,"title":title}))
                    .collect();
                specs.push(spec(REMOTE,"Send a standalone text task to a linked assistant only on the owner's explicit request. Never send credentials, private history or attachments. Use remote_result to check the receipt, never submit again.",
                    json!({"link":{"oneOf":options},"instruction":{"type":"string","maxLength":32000}}),&["link","instruction"]));
                specs.push(spec(REMOTE_STATUS,"Read the status and final text of an existing remote delegation by receipt, without resubmitting.",
                    json!({"receipt":{"type":"string"}}),&["receipt"]));
            }
        }
        Ok(specs)
    }
}

fn group_specs() -> Vec<ToolSpec> {
    vec![spec(
        MENTION,
        "Address your next public reply to group members whose response is needed. Use visible member IDs and a visible post ID. Returns recorded; publication and approval happen after the final reply.",
        json!({"mentions":{"type":"array","items":{"type":"string"},"minItems":1,"uniqueItems":true},"replyTo":{"type":"integer"}}),
        &["mentions", "replyTo"],
    )]
}
pub(super) fn spec(
    name: &str,
    description: &str,
    properties: Value,
    required: &[&str],
) -> ToolSpec {
    ToolSpec {
        name: name.into(),
        description: description.into(),
        parameters: json!({"type":"object","properties":properties,
        "required":required,"additionalProperties":false}),
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Address {
    mentions: Vec<String>,
    #[serde(rename = "replyTo")]
    reply_to: i64,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Assignment {
    target: String,
    instruction: String,
    #[serde(default)]
    follow: bool,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Lookup {
    receipt: i64,
}
fn args<T: DeserializeOwned>(value: &Value) -> Result<T> {
    serde_json::from_value(value.clone()).map_err(|_| Error::Invalid)
}

fn report(args: &Value, check: bool) -> Result<Report> {
    let fields = args.as_object().ok_or(Error::Invalid)?;
    match (
        check,
        fields.get("outcome").and_then(Value::as_str),
        fields.len(),
    ) {
        (true, Some("matched"), 2) => {
            let key = fields
                .get("event")
                .and_then(Value::as_str)
                .ok_or(Error::Invalid)?;
            if !super::tasks::valid_event(key) {
                return Err(Error::Invalid);
            }
            Ok(Report::Matched(key.into()))
        }
        (true, Some("clear"), 1) => Ok(Report::Clear),
        (false, Some("completed"), 1) => Ok(Report::Completed),
        (_, Some("failed"), 1) => Ok(Report::Failed),
        _ => Err(Error::Invalid),
    }
}

/// Recover reports only from this invocation's *committed* pairs; a sent call
/// or prose claiming success cannot change a baseline.
pub(super) fn model_reports(db: &Connection, run: i64, check: bool) -> Result<Vec<Report>> {
    let messages = crate::chat::batch_messages(db, run)?;
    let mut reports = Vec::new();
    for (index, message) in messages.iter().enumerate() {
        let Message::Assistant { calls, .. } = message else {
            continue;
        };
        let mut seen = false;
        for (i, call) in calls.iter().enumerate().filter(|(_, c)| c.name == REPORT) {
            let Some(Message::Tool { id, value }) = messages.get(index + 1 + i) else {
                return Err(Error::Content);
            };
            if crate::chat::refused_pair(db, run, call, id, value)? {
                continue;
            }
            if seen || id!=&call.id || value.get("recorded")!=Some(&Value::Bool(true)) || !db.prepare(
                "SELECT 1 FROM chat_operations WHERE run=? AND call_id=? AND kind='tool' AND outcome='confirmed' AND receipt=id")?
                .exists(params![run,id])? {return Err(Error::Content);}
            reports.push(report(&call.arguments, check)?);
            seen = true;
        }
    }
    Ok(reports)
}

impl Tools for ChannelTools<'_> {
    fn fixed(&self, target: &Target, run: i64) -> Result<Vec<ToolSpec>> {
        self.available(&self.home.state()?.db, target, run)
    }
    fn execute(
        &self,
        operation: &str,
        target: &Target,
        run: i64,
        call: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        if cancelled() {
            return Err(Error::Stale);
        }
        let mut state = self.home.state()?;
        let db = &mut state.db;
        if !self.available(db,target,run)?.iter().any(|s|s.name==call.name) || !db.prepare(
            "SELECT 1 FROM chat_operations WHERE id=? AND run=? AND call_id=? AND outcome='sent' AND kind='tool'")?
            .exists(params![operation,run,call.id])? {return Err(Error::Denied);}
        let value = match call.name.as_str() {
            REPORT => {
                let check=db.query_row("SELECT p.is_check FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan WHERE o.run=?",[run],|r|r.get(0))?;
                report(&call.arguments, check)?;
                json!({"recorded":true})
            }
            MENTION => {
                let address: Address = args(&call.arguments)?;
                if address.mentions.is_empty() {
                    return Err(Error::Invalid);
                }
                groups::address(db, run, &address.mentions, address.reply_to)?;
                json!({"recorded":true})
            }
            REMOTE | REMOTE_STATUS => {
                let host = self.work.and_then(|w| w.external()).ok_or(Error::Denied)?;
                drop(state);
                let arg = |key: &str| call.arguments[key].as_str().ok_or(Error::Invalid);
                let outcome = if call.name == REMOTE {
                    let instruction = arg("instruction")?;
                    if !valid(instruction, 32000) {
                        return Err(Error::Invalid);
                    }
                    host.submit(target, operation, arg("link")?, instruction, cancelled)?
                } else {
                    host.status(target, arg("receipt")?)?
                };
                serde_json::to_value(outcome).map_err(|_| Error::Content)?
            }
            SEND => {
                let request: Assignment = args(&call.arguments)?;
                let destination = Target {
                    home: target.home.clone(),
                    assistant: request.target,
                };
                drop(state);
                let mut card = self.home.delegate(
                    self.owner,
                    run,
                    &destination,
                    operation,
                    &request.instruction,
                    request.follow,
                )?;
                // An interactive worker must not race past the owner's card.
                // A correction offered here belongs after the tool receipt.
                if let Some(host) = self.work {
                    while card.status == HandoffStatus::Pending {
                        if cancelled() {
                            delegation::expire_pending(&self.home.state()?.db, card.id)?;
                            return Err(Error::Stale);
                        }
                        std::thread::park_timeout(std::time::Duration::from_millis(80));
                        card = self.home.handoff(self.owner, target, card.id)?;
                    }
                    if card.worker.is_some() {
                        host.wake()?;
                    }
                }
                json!({"receipt":card.id,"pending":card.status==HandoffStatus::Pending,"status":card.status})
            }
            STATUS => {
                let query: Lookup = args(&call.arguments)?;
                drop(state);
                let item = self.home.handoff(self.owner, target, query.receipt)?;
                match item.status {
                    HandoffStatus::Worker(phase) => {
                        json!({"status":"admitted","phase":phase,"result":item.answer})
                    }
                    HandoffStatus::Pending => json!({"status":"pending"}),
                    HandoffStatus::Denied => json!({"status":"denied"}),
                    HandoffStatus::Expired => json!({"status":"expired"}),
                    HandoffStatus::Revoked => json!({"status":"revoked"}),
                }
            }
            CANCEL => {
                if call.arguments.as_object().is_none_or(|a| !a.is_empty()) {
                    return Err(Error::Invalid);
                }
                drop(state);
                json!({"cancelled":self.home.cancel_followups(self.owner, target)?})
            }
            _ => {
                let host = self.work.ok_or(Error::Denied)?;
                let effect =
                    background_tools::prepare(db, &target.assistant, run, operation, call)?;
                drop(state);
                effect.finish(self.home, host, &target.assistant, cancelled)?
            }
        };
        Ok(ToolResult {
            receipt: operation.into(),
            value,
        })
    }

    /// A status lookup reads one receipt and changes nothing.
    fn concurrent(&self, call: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        (call.name == STATUS || background_tools::reads(&call.name)).then_some(self)
    }

    fn delivers(&self, call: &ToolCall) -> bool {
        call.name == REPORT
    }
}
