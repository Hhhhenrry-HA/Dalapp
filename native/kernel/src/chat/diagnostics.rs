//! Local diagnostics live only as long as their operation and the last
//! 200 model requests. Never store headers, wire bodies or generated text.
use super::{Selection, Usage, compact::SummaryRejection};
use crate::{Credential, Error, Grant, Home, Result};
use rusqlite::{Connection, params};
use serde::Serialize;
use serde_json::Value;
use std::time::Instant;

pub(super) fn begin(db: &Connection, op: &str, selected: &Selection) -> Result<()> {
    db.execute(
        "INSERT INTO request_log(op,created,service,model)
        VALUES(?1,CAST(unixepoch('subsec') * 1000 AS INTEGER),?2,?3)",
        params![op, selected.service, selected.model.name],
    )?;
    prune(db)
}

fn prune(db: &Connection) -> Result<()> {
    db.execute(
        "DELETE FROM request_log WHERE rowid <=
        (SELECT rowid FROM request_log ORDER BY rowid DESC LIMIT 1 OFFSET 200)",
        [],
    )?;
    Ok(())
}

pub(super) fn begin_memory(
    db: &Connection,
    id: &str,
    selected: &Selection,
    job: &super::MemoryJob,
) -> Result<()> {
    db.execute("INSERT INTO request_log(memory_id,memory_owner,memory_through,memory_outcome,created,service,model)
        VALUES(?,?,?,'sent',CAST(unixepoch('subsec')*1000 AS INTEGER),?,?)",
        params![id,job.assistant,job.through,selected.service,selected.model.name])?;
    prune(db)
}

pub(super) struct Report {
    pub started: Instant,
    pub status: Option<u16>,
    pub detail: Option<String>,
    pub usage: Option<Usage>,
}

impl Report {
    pub(super) fn capture(
        started: Instant,
        model: &dyn super::ChatModel,
        result: &Result<(super::Turn, Option<Value>, Option<Usage>)>,
    ) -> Self {
        Self {
            started,
            status: model.response_status(),
            detail: result.as_ref().err().and_then(|_| model.response_error()),
            usage: result.as_ref().ok().and_then(|t| t.2),
        }
    }
    pub(super) fn memory(&self, db: &Connection, id: &str, outcome: &str) -> Result<()> {
        let usage = self
            .usage
            .filter(|u| !u.is_empty())
            .map(|v| serde_json::to_string(&v))
            .transpose()
            .map_err(|_| Error::Storage)?;
        db.execute("UPDATE request_log SET status=?,duration=?,usage=?,provider_error=?,memory_outcome=? WHERE memory_id=?",
            params![self.status,self.started.elapsed().as_millis() as i64,usage,self.detail,outcome,id])?;
        Ok(())
    }
    pub(super) fn save(&self, db: &Connection, op: &str, run: i64, summary: bool) -> Result<()> {
        let counts = self.usage.filter(|v| !v.is_empty());
        let encoded = counts
            .map(|v| serde_json::to_string(&v))
            .transpose()
            .map_err(|_| Error::Storage)?;
        // A clear during flight removes only the log. Never recreate that row.
        db.execute(
            "UPDATE request_log SET status=?,duration=?,usage=?,provider_error=? WHERE op=?",
            params![
                self.status,
                self.started.elapsed().as_millis() as i64,
                if summary { None } else { encoded.as_ref() },
                self.detail,
                op
            ],
        )?;
        if let Some(usage) = counts {
            if summary {
                db.execute(
                    "UPDATE chat_operations SET summary_usage=? WHERE id=?",
                    params![encoded, op],
                )?;
            } else {
                super::runner::record_usage(db, run, usage)?;
            }
        }
        Ok(())
    }
}

/// The diagnostics journal combines model, memory and translation records.
/// Its lower-case spellings are also the existing SQLite operation names.
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum LogOutcome {
    Sent,
    Confirmed,
    Failed,
    Unknown,
    Reconciled,
    Superseded,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticsLogEntry {
    pub id: String,
    pub created_at: i64,
    pub service: String,
    pub model: String,
    pub status_code: Option<u16>,
    pub duration_ms: Option<i64>,
    pub usage: Option<Usage>,
    pub outcome: LogOutcome,
    pub summary: bool,
    pub memory: bool,
    pub translation: bool,
    pub error: Option<String>,
    pub rejection: Option<SummaryRejection>,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticsReport {
    pub total_requests: usize,
    pub total_prompt_tokens: Option<u64>,
    pub total_completion_tokens: Option<u64>,
    pub cache_hit_ratio: Option<f64>,
    pub logs: Vec<DiagnosticsLogEntry>,
}

impl Home {
    pub fn diagnostics(&self, owner: &Credential) -> Result<DiagnosticsReport> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut stmt=state.db.prepare(
            "SELECT coalesce(l.op,l.memory_id),l.created,l.service,l.model,l.status,l.duration,
            coalesce(l.usage,o.summary_usage),coalesce(o.outcome,l.memory_outcome),coalesce(o.kind,'memory'),l.provider_error,o.summary_rejection
            FROM request_log l LEFT JOIN chat_operations o ON o.id=l.op
            UNION ALL SELECT operation,created,service,model,status,duration,usage,outcome,'translation',detail,NULL
            FROM chat_translations WHERE created IS NOT NULL ORDER BY 2 DESC LIMIT 200")?;
        let mut rows = stmt.query([])?;
        let (mut input, mut output, mut cached, mut eligible) = (0u64, 0u64, 0u64, 0u64);
        let mut logs = vec![];
        let (mut has_input, mut has_output) = (false, false);
        while let Some(r) = rows.next()? {
            let counts = r
                .get::<_, Option<String>>(6)?
                .map(|v| serde_json::from_str::<Usage>(&v))
                .transpose()
                .map_err(|_| Error::Storage)?;
            if let Some(usage) = counts {
                if let Some(n) = usage.output {
                    output += u64::from(n);
                    has_output = true;
                }
                if let Some(n) = usage.input {
                    input += u64::from(n);
                    has_input = true;
                    if let Some(hit) = usage.cached {
                        eligible += u64::from(n);
                        cached += u64::from(hit);
                    }
                }
            }
            let kind: String = r.get(8)?;
            logs.push(DiagnosticsLogEntry {
                id: r.get(0)?,
                created_at: r.get(1)?,
                service: r.get(2)?,
                model: r.get(3)?,
                status_code: r.get(4)?,
                duration_ms: r.get(5)?,
                usage: counts,
                outcome: crate::stored_variant(r.get_ref(7)?.as_str().map_err(|_| Error::Storage)?)?,
                summary: kind == "summary",
                memory: kind == "memory",
                translation: kind == "translation",
                error: r.get(9)?,
                rejection: r.get(10)?,
            });
        }
        Ok(DiagnosticsReport {
            total_requests: logs.len(),
            total_prompt_tokens: has_input.then_some(input),
            total_completion_tokens: has_output.then_some(output),
            cache_hit_ratio: (eligible > 0).then(|| cached as f64 / eligible as f64),
            logs,
        })
    }
    pub fn clear_diagnostics(&self, owner: &Credential) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let tx = state.db.transaction()?;
        tx.execute("DELETE FROM request_log", [])?;
        tx.execute(
            "UPDATE chat_translations SET service=NULL,model=NULL,created=NULL,detail=NULL,
            status=NULL,duration=NULL,usage=NULL WHERE created IS NOT NULL",
            [],
        )?;
        tx.commit()?;
        Ok(())
    }
}
