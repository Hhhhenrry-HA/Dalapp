//! A cursor binds the occurrence, its question, grant revisions and every prior
//! call/receipt pair. It conveys no approval, process handle or new work request.
use super::*;
use crate::digest;
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Cursor {
    pub run: i64,
    pub digest: String,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Report {
    Completed,
    Matched(String),
    Clear,
    Failed,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Review {
    Pending,
    Verified,
    Returned,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum TaskAction {
    Read,
    Write,
    Review {
        goal: String,
        criteria: Vec<String>,
        state: Review,
    },
    Report(Report),
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct TaskCall {
    pub id: String,
    pub wire: String,
    pub action: TaskAction,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Effect {
    Confirmed(String),
    Failed(String),
    Unknown,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct TaskReceipt {
    pub call: String,
    pub effect: Effect,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct TaskBatch {
    pub number: i64,
    pub calls: Vec<TaskCall>,
    pub receipts: Vec<TaskReceipt>,
}

#[derive(Default)]
pub(super) struct Journal {
    pub plan: i64,
    pub baseline: Option<String>,
    pub is_check: bool,
    pub cursor: Option<String>,
    pub batches: Vec<TaskBatch>,
    pub unknown: bool,
    pub report: Option<Report>,
    chain: String,
    failed: bool,
    review: Option<(String, Vec<String>, Review)>,
}
impl Journal {
    pub(super) fn may_write(&self) -> bool {
        self.review
            .as_ref()
            .is_none_or(|(_, _, state)| *state == Review::Pending)
    }
    fn append(&mut self, batch: TaskBatch) -> Result<()> {
        if self.unknown
            || batch.number != self.batches.len() as i64 + 1
            || batch.calls.is_empty()
            || batch.calls.len() > 64
            || batch.calls.len() != batch.receipts.len()
        {
            return Err(Error::Invalid);
        }
        let mut ids = HashSet::new();
        let mut wires = HashSet::new();
        let mut failed = false;
        let mut report = None;
        let mut reviewed = false;
        let mut reported = false;
        let mut wrote = false;
        for (call, receipt) in batch.calls.iter().zip(&batch.receipts) {
            if call.id != receipt.call
                || !valid(&call.id, 256)
                || !valid(&call.wire, 256)
                || !ids.insert(&call.id)
                || !wires.insert(&call.wire)
            {
                return Err(Error::Invalid);
            }
            let ok = match &receipt.effect {
                Effect::Confirmed(value) if valid(value, 16384) => true,
                Effect::Failed(reason) if valid(reason, 16384) => {
                    failed = true;
                    false
                }
                Effect::Unknown => {
                    self.unknown = true;
                    false
                }
                _ => return Err(Error::Invalid),
            };
            match &call.action {
                TaskAction::Read => (),
                TaskAction::Write => {
                    if !self.may_write() || reviewed {
                        return Err(Error::Denied);
                    }
                    wrote = true;
                }
                TaskAction::Review {
                    goal,
                    criteria,
                    state,
                } => {
                    if reviewed
                        || wrote
                        || !valid(goal, 8192)
                        || criteria.is_empty()
                        || criteria.iter().any(|c| !valid(c, 2048))
                    {
                        return Err(Error::Invalid);
                    }
                    if self
                        .review
                        .as_ref()
                        .is_some_and(|(target, standards, last)| {
                            target != goal
                                || standards != criteria
                                || *last == Review::Returned
                                || (*last == Review::Verified && *state != Review::Verified)
                        })
                    {
                        return Err(Error::Denied);
                    }
                    reviewed = true;
                    if ok {
                        self.review = Some((goal.clone(), criteria.clone(), *state));
                    }
                }
                TaskAction::Report(observed) => {
                    if reported {
                        return Err(Error::Invalid);
                    }
                    reported = true;
                    match observed {
                        Report::Matched(key) if self.is_check && valid_event(key) => (),
                        Report::Clear if self.is_check => (),
                        Report::Completed if !self.is_check => (),
                        Report::Failed => (),
                        _ => return Err(Error::Invalid),
                    }
                    if ok {
                        report = Some(observed.clone());
                    }
                }
            }
        }
        // No report from a failed batch could have taken that failure into account.
        if failed || reviewed || wrote {
            self.failed |= failed || matches!(report, Some(Report::Failed));
            self.report = None;
        } else if let Some(report) = report {
            self.observe(report);
        }
        self.batches.push(batch);
        Ok(())
    }
    pub(super) fn observe(&mut self, report: Report) {
        // A successful write after an explicit failure is not evidence that the
        // failure was repaired. Only a later confirmed report can clear it.
        self.failed = matches!(report, Report::Failed);
        self.report = Some(report);
    }
    pub(super) fn blocks_success(&self) -> bool {
        self.failed
            || self.unknown
            || self
                .review
                .as_ref()
                .is_some_and(|(_, _, state)| *state != Review::Verified || self.report.is_none())
    }
    pub(super) fn verify_cut(&self, through: i64) -> Result<()> {
        if through < 0
            || through > self.batches.len() as i64
            || self.cursor.as_ref().is_some_and(|saved| {
                saved != &self.chain || through != self.batches.len() as i64 || !self.safe()
            })
        {
            return Err(Error::Content);
        }
        Ok(())
    }
    fn safe(&self) -> bool {
        !self.batches.is_empty()
            && !self.failed
            && !self.unknown
            && self.report.is_none()
            && self
                .review
                .as_ref()
                .is_none_or(|(_, _, state)| *state == Review::Verified)
    }
}

pub(super) fn load(db: &Connection, run: i64) -> Result<Journal> {
    let mut journal=db.query_row("SELECT o.plan,o.baseline,p.is_check,o.cursor,
        json_array(r.id,r.assistant,r.policy,c.selection,c.mode_revision,o.plan,o.revision,o.due,o.manual,o.baseline,p.is_check,q.content)
        FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan JOIN ch_runs c ON c.run=o.run
        JOIN runs r ON r.id=o.run AND r.assistant=p.assistant JOIN messages q ON q.run=o.run AND q.reply=0
        WHERE o.run=? AND q.content=p.instruction",[run],|r| Ok(Journal {plan:r.get(0)?,baseline:r.get(1)?,is_check:r.get(2)?,
            cursor:r.get(3)?,chain:digest(r.get::<_,String>(4)?.as_bytes()),..Journal::default()})).optional()?.ok_or(Error::Missing)?;
    let mut q =
        db.prepare("SELECT number,body,digest FROM ch_batches WHERE run=? ORDER BY number")?;
    let mut rows = q.query([run])?;
    while let Some(row) = rows.next()? {
        let body: String = row.get(1)?;
        let batch: TaskBatch = decode(&body)?;
        if row.get::<_, i64>(0)? != batch.number {
            return Err(Error::Content);
        }
        journal.chain = digest(format!("{}:{body}", journal.chain).as_bytes());
        if journal.chain != row.get::<_, String>(2)? {
            return Err(Error::Content);
        }
        journal.append(batch).map_err(|_| Error::Content)?;
    }
    Ok(journal)
}

fn active_task(db: &Connection, run: i64) -> Result<()> {
    let (who, _) = check_run(db, run)?;
    crate::resources::settled(db, run)?;
    crate::chat::check_resources(db, &who, run)?;
    Ok(())
}

pub(super) fn verify(db: &Connection, run: i64) -> Result<()> {
    active_task(db, run)?;
    let journal = load(db, run)?;
    let through=db.query_row("SELECT o.handed_through FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan AND p.revision=o.revision WHERE o.run=?",[run],|r|r.get(0)).optional()?.ok_or(Error::Stale)?;
    journal.verify_cut(through)?;
    if !journal.safe() || journal.cursor.as_ref() != Some(&journal.chain) {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(crate) fn record_runner_batch(
    db: &Connection,
    run: i64,
    calls: Vec<(TaskCall, TaskReceipt)>,
) -> Result<()> {
    let mut journal = load(db, run)?;
    if journal.cursor.is_some() {
        return Err(Error::Stale);
    }
    for chunk in calls.chunks(64) {
        let number = journal.batches.len() as i64 + 1;
        let batch = TaskBatch {
            number,
            calls: chunk.iter().map(|(c, _)| c.clone()).collect(),
            receipts: chunk.iter().map(|(_, r)| r.clone()).collect(),
        };
        let body = encode(&batch)?;
        if body.len() > 65536 {
            return Err(Error::Budget);
        }
        journal.append(batch)?;
        let hash = digest(format!("{}:{body}", journal.chain).as_bytes());
        journal.chain = hash.clone();
        db.execute(
            "INSERT INTO ch_batches(run,number,body,digest) VALUES(?,?,?,?)",
            params![run, number, body, hash],
        )?;
    }
    Ok(())
}

pub(crate) fn yield_runner_task(db: &Connection, run: i64) -> Result<bool> {
    if !db
        .prepare("SELECT 1 FROM ch_occurrences WHERE run=?")?
        .exists([run])?
    {
        return Ok(false);
    }
    active_task(db, run)?;
    let journal = load(db, run)?;
    if !journal.safe() || journal.cursor.is_some() {
        return Ok(false);
    }
    let through = journal.batches.len() as i64;
    if db.execute(
        "UPDATE ch_occurrences SET cursor=?,handed_through=? WHERE run=? AND handed_through<?
            AND revision=(SELECT revision FROM ch_plans WHERE id=ch_occurrences.plan)",
        params![journal.chain, through, run, through],
    )? != 1
    {
        return Ok(false);
    }
    work::transition(db, run, Phase::Requesting, Phase::Suspended)?;
    Ok(true)
}

impl Home {
    /// Host-only ingestion of one completed tool batch, not a way to invoke tools.
    /// Acknowledging the same batch twice is harmless; changing it is a conflict.
    pub fn record_task_batch(&self, owner: &Credential, run: i64, batch: &TaskBatch) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let body = encode(batch)?;
        if body.len() > 65536 {
            return Err(Error::Invalid);
        }
        let mut journal = load(&tx, run)?;
        if let Some(saved) = journal.batches.iter().find(|b| b.number == batch.number) {
            return if saved == batch {
                Ok(())
            } else {
                Err(Error::Conflict)
            };
        }
        active_task(&tx, run)?;
        if work::phase(&tx, run)? != Phase::Accepted || journal.cursor.is_some() {
            return Err(Error::Stale);
        }
        journal.append(batch.clone())?;
        let hash = digest(format!("{}:{body}", journal.chain).as_bytes());
        tx.execute(
            "INSERT INTO ch_batches(run,number,body,digest) VALUES(?,?,?,?)",
            params![run, batch.number, body, hash],
        )?;
        if journal.unknown {
            for receipt in &batch.receipts {
                if receipt.effect == Effect::Unknown {
                    let call = format!("task:{}:{}", batch.number, receipt.call);
                    crate::chat::register_unknown(&tx, run, &call)?;
                }
            }
            work::transition(&tx, run, Phase::Accepted, Phase::Unconfirmed)?;
            tx.execute(
                "UPDATE ch_occurrences SET outcome='unknown' WHERE run=?",
                [run],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn suspend_task(&self, owner: &Credential, run: i64) -> Result<Cursor> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        active_task(&tx, run)?;
        let journal = load(&tx, run)?;
        if !journal.safe() || journal.cursor.is_some() {
            return Err(Error::Stale);
        }
        work::transition(&tx, run, Phase::Accepted, Phase::Suspended)?;
        let through = journal.batches.len() as i64;
        if tx.execute(
            "UPDATE ch_occurrences SET cursor=?,handed_through=? WHERE run=? AND handed_through<?
                AND revision=(SELECT revision FROM ch_plans WHERE id=ch_occurrences.plan)",
            params![journal.chain, through, run, through],
        )? != 1
        {
            return Err(Error::Stale);
        }
        tx.commit()?;
        Ok(Cursor {
            run,
            digest: journal.chain,
        })
    }

    pub fn resume_task(&self, owner: &Credential, cursor: &Cursor) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let run = cursor.run;
        verify(&tx, run)?;
        if tx.execute(
            "UPDATE ch_occurrences SET cursor=NULL WHERE run=? AND cursor=?",
            params![run, cursor.digest],
        )? != 1
        {
            return Err(Error::Stale);
        }
        work::transition(&tx, run, Phase::Suspended, Phase::Accepted)?;
        live(&tx)?;
        tx.execute("INSERT OR IGNORE INTO ch_resumed(run) VALUES(?)", [run])?;
        tx.commit()?;
        Ok(run)
    }
}
