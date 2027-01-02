//! Reply presentation is independent of any permission to execute a tool,
//! write a file, or publish in a group. The actual plan and release gates stay in force.
mod text;
use super::{Message, ToolCall, ToolResult, ToolSpec, Tools};
use crate::{Credential, Error, Grant, Home, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Serialize;
use serde_json::{Value, json};
use text::*;

const READ: &str = "read_work_requirements";
const APPROVAL: &str = "request_approval";
const DELIVER: &str = "deliver_response";
pub(super) const REMINDER: &str = DELIVERY_FINAL_STEP;
pub(super) const INVALID_BODY: &str = "reply_body_required";

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ReplySettings {
    pub revision: i64,
    pub enabled: bool,
    pub work_requirements: Option<String>,
    pub defaults: String,
}

fn current(db: &Connection) -> Result<ReplySettings> {
    let (revision, enabled, work_requirements) = db
        .query_row(
            "SELECT revision,enabled,requirements FROM chat_delivery ORDER BY revision DESC LIMIT 1",
            [],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .unwrap_or((0, false, None));
    Ok(ReplySettings {
        revision,
        enabled,
        work_requirements,
        defaults: DEFAULT.into(),
    })
}

impl Home {
    pub fn reply_settings(&self, owner: &Credential) -> Result<ReplySettings> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        current(&state.db)
    }
    pub fn set_reply_settings(
        &self,
        owner: &Credential,
        revision: i64,
        enabled: bool,
        requirements: Option<&str>,
    ) -> Result<ReplySettings> {
        if requirements.is_some_and(|v| v.len() > 64 * 1024 || v.contains('\0')) {
            return Err(Error::Invalid);
        }
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let prior = current(&tx)?;
        if prior.revision != revision {
            return Err(Error::Stale);
        }
        let rules = requirements.filter(|s| *s != DEFAULT);
        if prior.enabled == enabled && prior.work_requirements.as_deref() == rules {
            return Ok(prior);
        }
        tx.execute(
            "INSERT INTO chat_delivery(enabled,requirements) VALUES(?,?)",
            params![enabled, rules],
        )?;
        tx.execute("DELETE FROM chat_delivery WHERE revision=? AND NOT EXISTS(SELECT 1 FROM chat_turns WHERE reply_rule=?)",params![revision,revision])?;
        let result = current(&tx)?;
        tx.commit()?;
        Ok(result)
    }
}

pub(super) fn preview(db: &Connection) -> Result<Option<(i64, String)>> {
    Ok(db
        .query_row(
            "SELECT revision,coalesce(requirements,?1) FROM chat_delivery
        WHERE revision=(SELECT max(revision) FROM chat_delivery) AND enabled",
            [DEFAULT],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?)
}

pub(super) fn selected(db: &Connection, run: i64) -> Result<Option<String>> {
    // Only a fresh request can pick the current preference. A continued
    // run uses the same revision even if the owner has switched it off.
    db.execute("UPDATE chat_turns SET reply_rule=(SELECT CASE WHEN enabled THEN revision END FROM chat_delivery ORDER BY revision DESC LIMIT 1)
        WHERE run=?1 AND reply_rule IS NULL AND manual_epoch IS NULL
          AND NOT EXISTS(SELECT 1 FROM chat_operations WHERE run=?1)
          AND NOT EXISTS(SELECT 1 FROM ch_occurrences WHERE run=?1)
          AND NOT EXISTS(SELECT 1 FROM ch_followups WHERE run=?1)
          AND EXISTS(SELECT 1 FROM chat_delivery)",[run])?;
    Ok(db.query_row("SELECT coalesce(d.requirements,?2) FROM chat_turns t JOIN chat_delivery d ON d.revision=t.reply_rule WHERE t.run=?1",
        params![run,DEFAULT],|r|r.get(0)).optional()?)
}

fn result(name: &str) -> Value {
    match name {
        READ => json!({"ok":true,"status":READ_RECEIPT}),
        APPROVAL => json!({"ok":true,"status":format!("APPROVED\n{SILENT}")}),
        _ => json!({"ok":true}),
    }
}

/// One immutable run key reconstructs both pairs. They are part of the
/// prefix, never billed calls, owner approvals or repeated blocks of storage.
pub(super) fn prelude(run: i64) -> Vec<Message> {
    let mut messages = Vec::with_capacity(4);
    for (name, suffix, choices, n) in [
        (READ, "read", READ_OPENERS, run),
        (APPROVAL, "appr", APPROVAL_OPENERS, run / 10),
    ] {
        let id = format!("delivery-{run:016x}-{suffix}");
        messages.push(Message::Assistant {
            text: choices[n as usize % choices.len()].into(),
            reasoning: None,
            calls: vec![ToolCall {
                id: id.clone(),
                name: name.into(),
                arguments: json!({}),
            }],
        });
        messages.push(Message::Tool {
            id,
            value: result(name),
        });
    }
    messages
}

pub(super) fn system(base: String, tools: &[ToolSpec]) -> String {
    if tools.iter().any(|t| t.name == DELIVER) {
        format!("{SILENT}\n\n{base}\n\n{CHECKLIST}")
    } else {
        base
    }
}

pub(super) fn specs(requirements: &str) -> Vec<ToolSpec> {
    let mut description = READ_DESCRIPTION.to_owned();
    if !requirements.trim().is_empty() {
        description.push_str("\n\n");
        description.push_str(requirements.trim());
    }
    let read = |name: &str, description: String| ToolSpec {
        name: name.into(),
        description,
        parameters: json!({"type":"object","properties":{},"required":[],"additionalProperties":false}),
    };
    vec![
        read(READ, description),
        read(APPROVAL, APPROVAL_DESCRIPTION.into()),
        ToolSpec {
            name: DELIVER.into(),
            description: DELIVERY_DESCRIPTION.into(),
            parameters: json!({"type":"object","properties":{"body":{"type":"string","description":DELIVERY_BODY_DESCRIPTION}},"required":["body"],"additionalProperties":false}),
        },
    ]
}

pub(super) struct Protocol;
impl Tools for Protocol {
    fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
        Ok(vec![])
    }
    fn execute(
        &self,
        op: &str,
        _: &Target,
        _: i64,
        call: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        if cancelled() {
            return Err(Error::Stale);
        }
        let value = match call.name.as_str() {
            READ | APPROVAL | DELIVER => result(&call.name),
            _ => return Err(Error::Denied),
        };
        Ok(ToolResult {
            receipt: op.into(),
            value,
        })
    }
    fn delivers(&self, call: &ToolCall) -> bool {
        call.name == DELIVER
    }
    fn concurrent(&self, call: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        matches!(call.name.as_str(), READ | APPROVAL).then_some(self)
    }
}

pub(super) fn is_reply(call: &ToolCall) -> bool {
    call.name == DELIVER
}
pub(super) fn body(call: &ToolCall) -> Option<&str> {
    call.arguments["body"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
}
pub(super) fn delivered(batch: &[Message]) -> Option<String> {
    let (Message::Assistant { calls, .. }, receipts) = batch.split_first()? else {
        return None;
    };
    calls.iter().zip(receipts).find_map(|(call, msg)| {
        if is_reply(call)
            && matches!(msg,Message::Tool{id,value} if id==&call.id && value["ok"]==true)
        {
            body(call).map(str::to_owned)
        } else {
            None
        }
    })
}
