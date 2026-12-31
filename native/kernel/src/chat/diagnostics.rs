//! Local diagnostics live only as long as their operation and the last
//! 200 model requests. Never store headers, wire bodies or generated text.
use super::{Selection, Usage};
use crate::{Credential, Error, Grant, Home, Result};
use rusqlite::{Connection, params};
use serde_json::{Value, json};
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

impl Home {
    pub fn diagnostics(&self, owner: &Credential) -> Result<Value> {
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
            logs.push(json!({"id":r.get::<_,String>(0)?,"createdAt":r.get::<_,i64>(1)?,
                "service":r.get::<_,String>(2)?,"model":r.get::<_,String>(3)?,
                "statusCode":r.get::<_,Option<u16>>(4)?,"durationMs":r.get::<_,Option<i64>>(5)?,
                "usage":counts,"outcome":r.get::<_,String>(7)?,"summary":r.get::<_,String>(8)?=="summary",
                "memory":r.get::<_,String>(8)?=="memory","translation":r.get::<_,String>(8)?=="translation",
                "error":r.get::<_,Option<String>>(9)?,"rejection":r.get::<_,Option<String>>(10)?}));
        }
        Ok(
            json!({"totalRequests":logs.len(),"totalPromptTokens":has_input.then_some(input),
            "totalCompletionTokens":has_output.then_some(output),
            "cacheHitRatio":(eligible>0).then(||cached as f64/eligible as f64),"logs":logs}),
        )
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
