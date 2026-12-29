//! An assistant owns a private chat and may run independent work threads.
//! Runtime effects are performed by the platform, with a separate lease per run.
use crate::{Credential, Error, Grant, Home, Result, unique};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Command {
    Start {
        title: String,
        question: Value,
        binding: i64,
        origin: Option<Origin>,
    },
    Follow {
        id: String,
        previous: String,
        #[serde(default)]
        from_editor: bool,
        question: Value,
        binding: i64,
    },
    List {
        after: Option<i64>,
        #[serde(default)]
        pending_only: bool,
    },
    Received {
        id: String,
        message: String,
    },
    Transcript {
        id: String,
        after: Option<i64>,
        context: Option<String>,
    },
    Search {
        text: String,
        id: Option<String>,
        before: Option<i64>,
    },
    Record {
        id: String,
        run: String,
        message: Value,
        #[serde(default)]
        draft: bool,
        #[serde(default)]
        reviewed: Vec<String>,
    },
    Signal {
        id: String,
        run: String,
        signal: Signal,
    },
    Remove {
        id: String,
        run: String,
    },
    Editor {
        id: String,
    },
    Edit {
        id: String,
        text: String,
        files: Value,
        receipt: Option<String>,
    },
    Attachments {
        id: Option<String>,
    },
    Input {
        id: String,
        run: String,
        message: Value,
    },
    Retire,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Origin {
    pub assistant: String,
    pub handoff: String,
}

#[derive(Deserialize, Clone, Copy)]
#[serde(rename_all = "snake_case")]
pub enum Signal {
    Approval,
    Resume,
    Stop,
    Success,
    Failure,
    Stopped,
    Interrupted,
}

#[derive(Serialize, Debug)]
struct Job {
    id: String,
    owner: String,
    issuer: String,
    handoff: Option<String>,
    title: String,
    state: String,
    run: String,
    binding: i64,
    updated: i64,
}

impl Job {
    fn active(&self) -> bool {
        matches!(self.state.as_str(), "running" | "approval" | "stopping")
    }
    fn authorize(&self, run: &str) -> Result<()> {
        if self.run != run || !self.active() {
            return Err(Error::Stale);
        }
        Ok(())
    }
}

fn row(r: &rusqlite::Row<'_>) -> rusqlite::Result<Job> {
    Ok(Job {
        id: r.get("id")?,
        owner: r.get("owner")?,
        issuer: r.get("issuer")?,
        handoff: r.get("handoff")?,
        title: r.get("title")?,
        state: r.get("state")?,
        run: r.get("run")?,
        binding: r.get("binding")?,
        updated: r.get("updated")?,
    })
}

fn find(db: &Connection, owner: &str, id: &str) -> Result<Job> {
    db.query_row(
        "SELECT * FROM jobs WHERE id=? AND owner=?",
        params![id, owner],
        row,
    )
    .optional()?
    .ok_or(Error::Missing)
}

fn message(
    db: &Connection,
    job: &Job,
    body: Value,
    draft: bool,
    assigned: Option<bool>,
) -> Result<()> {
    let id = body["id"]
        .as_str()
        .filter(|id| !id.is_empty() && id.len() <= 128)
        .ok_or(Error::Invalid)?;
    let role = body["role"].as_str().ok_or(Error::Invalid)?;
    if assigned.is_some() != (role == "USER") || (draft && role != "ASSISTANT") {
        return Err(Error::Invalid);
    }
    if !draft {
        db.execute(
            "DELETE FROM entries WHERE job=? AND run=? AND draft",
            params![job.id, job.run],
        )?;
    }
    if db.execute(
        "INSERT INTO entries(job,run,id,body,draft,assigned) VALUES (?,?,?,?,?,?)
        ON CONFLICT(job,id) DO UPDATE SET body=excluded.body
        WHERE entries.draft AND excluded.draft AND entries.run=excluded.run",
        params![
            job.id,
            job.run,
            id,
            body.to_string(),
            draft,
            assigned.unwrap_or_default()
        ],
    )? != 1
    {
        return Err(Error::Conflict);
    }
    Ok(())
}

fn changed(db: &Connection) -> Result<i64> {
    Ok(
        db.query_row("SELECT COALESCE(MAX(updated),0)+1 FROM jobs", [], |r| {
            r.get(0)
        })?,
    )
}

fn page(mut rows: rusqlite::Rows<'_>) -> Result<Value> {
    let mut result = Vec::new();
    let mut size = 0;
    while let Some(row) = rows.next()? {
        let body: String = row.get(2)?;
        size += body.len();
        if size > 2 << 20 && !result.is_empty() {
            break;
        }
        let event: Value = serde_json::from_str(&body).map_err(|_| Error::Storage)?;
        result.push(
            json!({"position":row.get::<_,i64>(0)?,"job":row.get::<_,String>(1)?,"message":event,"assigned":row.get::<_,bool>(3)?}),
        );
    }
    Ok(json!(result))
}

impl Home {
    pub fn jobs(
        &self,
        key: &Credential,
        target: &crate::Target,
        command: Command,
    ) -> Result<Value> {
        let mut inner = self.state()?;
        Grant::owner(&inner.db, key)?;
        self.check_target(&inner.db, target)?;
        let owner = &target.assistant;
        if let Command::Start {
            origin: Some(origin),
            ..
        } = &command
        {
            if origin.assistant == *owner || origin.handoff.is_empty() {
                return Err(Error::Invalid);
            }
            self.check_target(
                &inner.db,
                &crate::Target {
                    home: target.home.clone(),
                    assistant: origin.assistant.clone(),
                },
            )?;
        }
        if let Command::Start { binding, .. } | Command::Follow { binding, .. } = &command {
            let valid: bool = inner.db.query_row(
                "SELECT EXISTS(SELECT 1 FROM chat_selection
                WHERE assistant=? AND revision=? AND model IS NOT NULL)",
                params![owner, binding],
                |r| r.get(0),
            )?;
            if !valid {
                return Err(Error::Stale);
            }
        }
        let db = inner.device(self)?;
        let tx = db.transaction()?;
        let answer = match command {
            Command::Start {
                title,
                question,
                binding,
                origin,
            } => {
                if title.trim().is_empty() || title.len() > 1024 {
                    return Err(Error::Invalid);
                }
                let (issuer, handoff) =
                    origin.map_or((owner.clone(), None), |o| (o.assistant, Some(o.handoff)));
                if let Some(ref ticket) = handoff
                    && tx.query_row(
                        "SELECT EXISTS(SELECT 1 FROM jobs WHERE handoff=?)",
                        [ticket],
                        |r| r.get::<_, bool>(0),
                    )?
                {
                    return Err(Error::Conflict);
                }
                let id = format!("work:{}", unique()?);
                tx.execute(
                    "INSERT INTO jobs(id,owner,issuer,handoff,title,state,run,binding,updated)
                    VALUES(?,?,?,?,?,'running',?,?,?)",
                    params![
                        id,
                        owner,
                        issuer,
                        handoff,
                        title,
                        unique()?,
                        binding,
                        changed(&tx)?
                    ],
                )?;
                let job = find(&tx, owner, &id)?;
                message(&tx, &job, question, false, Some(true))?;
                json!(job)
            }
            Command::Follow {
                id,
                previous,
                from_editor,
                question,
                binding,
            } => {
                let job = find(&tx, owner, &id)?;
                if job.active() {
                    return Err(Error::Busy);
                }
                if from_editor {
                    tx.execute("UPDATE jobs SET editor=NULL WHERE id=?", [&id])?;
                }
                if previous != job.run {
                    return Err(Error::Stale);
                }
                tx.execute(
                    "UPDATE jobs SET state='running',run=?,binding=?,updated=? WHERE id=?",
                    params![unique()?, binding, changed(&tx)?, id],
                )?;
                let job = find(&tx, owner, &id)?;
                message(&tx, &job, question, false, Some(!from_editor))?;
                json!(job)
            }
            Command::List {
                after,
                pending_only,
            } => {
                let mut read = tx.prepare(if pending_only {
                    "SELECT * FROM jobs WHERE id IN (SELECT address FROM outgoing)
                     AND owner=?1 AND updated<?2 ORDER BY updated DESC LIMIT 100"
                } else {
                    "SELECT * FROM jobs WHERE (owner=?1 OR issuer=?1) AND updated<?2
                     ORDER BY updated DESC LIMIT 100"
                })?;
                let jobs = read
                    .query_map(params![owner, after.unwrap_or(i64::MAX)], row)?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                json!(jobs)
            }
            Command::Received { id, message } => {
                find(&tx, owner, &id)?;
                let received: bool = tx.query_row(
                    "SELECT EXISTS(SELECT 1 FROM entries WHERE job=? AND id=? AND NOT draft)",
                    params![id, message],
                    |row| row.get(0),
                )?;
                json!(received)
            }
            Command::Transcript { id, after, context } => {
                let job = find(&tx, owner, &id)?;
                if let Some(token) = context {
                    job.authorize(&token)?;
                    if job.state != "running" {
                        return Err(Error::Stale);
                    }
                }
                // The job cursor must not scan or sort unrelated transcripts.
                let mut read = tx.prepare(
                    "SELECT position,job,body,assigned FROM entries
                     WHERE job=?1 AND position>?2 AND NOT draft ORDER BY position LIMIT 64",
                )?;
                page(read.query(params![id, after.unwrap_or(0)])?)?
            }
            Command::Search { text, id, before } => {
                if text.trim().is_empty() {
                    return Err(Error::Invalid);
                }
                let mut read = tx.prepare(
                    "SELECT e.position,e.job,e.body,e.assigned FROM entries e JOIN jobs j ON j.id=e.job
                     WHERE NOT e.draft AND j.owner=?1 AND (?2 IS NULL OR j.id=?2) AND e.position<?3
                     AND instr(lower(json_extract(e.body,'$.content')),lower(?4))
                     ORDER BY e.position DESC LIMIT 64",
                )?;
                page(read.query(params![owner, id, before.unwrap_or(i64::MAX), text])?)?
            }
            Command::Record {
                id,
                run,
                message: body,
                draft,
                reviewed,
            } => {
                let job = find(&tx, owner, &id)?;
                job.authorize(&run)?;
                if draft && job.state != "running" {
                    return Err(Error::Stale);
                }
                for old in reviewed {
                    let raw: String = tx
                        .query_row(
                            "SELECT body FROM entries WHERE job=? AND run=? AND id=? AND NOT draft",
                            params![id, run, old],
                            |r| r.get(0),
                        )
                        .optional()?
                        .ok_or(Error::Missing)?;
                    let mut original: Value =
                        serde_json::from_str(&raw).map_err(|_| Error::Storage)?;
                    if original["role"] != "TOOL" || body["role"] != "TOOL" {
                        return Err(Error::Invalid);
                    }
                    for file in original["attachments"]
                        .as_array_mut()
                        .ok_or(Error::Invalid)?
                    {
                        if file["awaitingReview"] != true {
                            return Err(Error::Stale);
                        }
                        file["awaitingReview"] = json!(false);
                    }
                    tx.execute(
                        "UPDATE entries SET body=? WHERE job=? AND id=?",
                        params![original.to_string(), id, old],
                    )?;
                }
                message(&tx, &job, body, draft, None)?;
                json!(true)
            }

            Command::Signal { id, run, signal } => {
                let job = find(&tx, owner, &id)?;
                job.authorize(&run)?;
                let next = match (job.state.as_str(), signal) {
                    ("running", Signal::Approval) => "approval",
                    ("approval", Signal::Resume) => "running",
                    ("running" | "approval", Signal::Stop) => "stopping",
                    ("running", Signal::Success) => "done",
                    (_, Signal::Failure) => "failed",
                    (_, Signal::Stopped) => "stopped",
                    (_, Signal::Interrupted) => "interrupted",
                    _ => return Err(Error::Stale),
                };
                if matches!(next, "done" | "failed" | "stopped" | "interrupted") {
                    freeze(&tx, &id)?;
                }
                tx.execute(
                    "UPDATE jobs SET state=?,updated=? WHERE id=?",
                    params![next, changed(&tx)?, id],
                )?;
                json!(find(&tx, owner, &id)?)
            }
            Command::Editor { id } => {
                find(&tx, owner, &id)?;
                let (draft, receipts): (Option<String>, String) =
                    tx.query_row("SELECT editor,receipts FROM jobs WHERE id=?", [id], |r| {
                        Ok((r.get(0)?, r.get(1)?))
                    })?;
                let mut value: Value = serde_json::from_str(draft.as_deref().unwrap_or("{}"))
                    .map_err(|_| Error::Storage)?;
                value["receipts"] = serde_json::from_str(&receipts).map_err(|_| Error::Storage)?;
                value
            }
            Command::Edit {
                id,
                text,
                files,
                receipt,
            } => {
                find(&tx, owner, &id)?;
                if !files.is_array() {
                    return Err(Error::Invalid);
                }
                let raw: String =
                    tx.query_row("SELECT receipts FROM jobs WHERE id=?", [&id], |r| r.get(0))?;
                let mut seen: Vec<String> =
                    serde_json::from_str(&raw).map_err(|_| Error::Storage)?;
                if let Some(token) = receipt {
                    if seen.contains(&token) {
                        return Err(Error::Conflict);
                    }
                    seen.insert(0, token);
                    seen.truncate(16);
                }
                tx.execute(
                    "UPDATE jobs SET editor=?,receipts=? WHERE id=?",
                    params![
                        json!({"text":text,"files":files}).to_string(),
                        json!(seen).to_string(),
                        id
                    ],
                )?;
                json!(true)
            }
            Command::Attachments { id } => {
                let mut stmt=tx.prepare("SELECT DISTINCT a.value ->> '$.localPath' FROM (
                    SELECT e.body -> '$.attachments' AS files FROM entries e JOIN jobs j ON j.id=e.job WHERE j.owner=?1 AND (?2 IS NULL OR j.id=?2)
                    UNION ALL SELECT editor -> '$.files' FROM jobs WHERE owner=?1 AND (?2 IS NULL OR id=?2)
                ) f, json_each(f.files) a WHERE a.value ->> '$.localPath' IS NOT NULL")?;
                let files = stmt
                    .query_map(params![owner, id], |row| row.get::<_, String>(0))?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                json!(files)
            }
            Command::Remove { id, run } => {
                let job = find(&tx, owner, &id)?;
                if job.active() {
                    return Err(Error::Busy);
                }
                if job.run != run {
                    return Err(Error::Stale);
                }
                tx.execute("DELETE FROM jobs WHERE id=?", [id])?;
                json!(true)
            }
            Command::Input {
                id,
                run,
                message: input,
            } => {
                let job = find(&tx, owner, &id)?;
                job.authorize(&run)?;
                if job.state != "running" {
                    return Err(Error::Stale);
                }
                message(&tx, &job, input, false, Some(false))?;
                json!(true)
            }
            Command::Retire => {
                if tx.query_row("SELECT EXISTS(SELECT 1 FROM jobs WHERE owner=? AND state IN ('running','approval','stopping'))",
                    [owner],|r|r.get::<_,bool>(0))? {return Err(Error::Busy)}
                tx.execute("DELETE FROM jobs WHERE owner=?", [owner])?;
                json!(true)
            }
        };
        tx.commit()?;
        Ok(answer)
    }
}

pub(crate) fn require_run(db: &Connection, owner: &str, id: &str, run: &str) -> Result<()> {
    find(db, owner, id)?.authorize(run)
}

fn freeze(db: &Connection, id: &str) -> Result<()> {
    db.execute("UPDATE entries SET body=json_set(body,'$.isStreaming',json('false'),'$.isError',json('true')),draft=0
        WHERE job=? AND draft",[id])?;
    Ok(())
}
