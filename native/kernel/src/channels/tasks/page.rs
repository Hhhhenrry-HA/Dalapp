//! Bounded reads for the owner's task center. Never load a model transcript
//! merely to list the activity that owns it.
use super::*;
use serde::Deserialize;

#[derive(Serialize)]
#[serde(untagged)]
enum Calendar {
    Agent(Plan),
    Clock(ClockPlan),
}

#[derive(Serialize)]
pub struct PlanCard {
    #[serde(flatten)]
    plan: Calendar,
    can_resume: bool,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BeforeTask {
    agent: i64,
    clock: i64,
}

#[derive(Serialize)]
#[serde(untagged)]
pub enum EntryStatus {
    Agent(TaskOutcome),
    Clock(String),
}

#[derive(Serialize)]
pub struct TaskEntry {
    pub plan: i64,
    pub run: Option<i64>,
    pub clock: Option<i64>,
    pub assistant: Option<String>,
    pub workspace: Option<crate::resources::TaskSpace>,
    pub title: String,
    pub kind: &'static str,
    pub instruction: String,
    pub started: i64,
    pub status: EntryStatus,
    pub answer: Option<String>,
    pub active: bool,
}

#[derive(Serialize)]
pub struct TaskPage {
    pub entries: Vec<TaskEntry>,
    pub more: Option<BeforeTask>,
}

const AGENT_ROW:&str="SELECT o.run,o.plan,o.title,o.is_check,m.content,m.created_ms,r.assistant,r.phase,substr(c.answer,1,360),o.workspace
             FROM ch_occurrences o JOIN runs r ON r.id=o.run JOIN messages m ON m.run=r.id AND m.reply=0
             JOIN ch_runs c ON c.run=r.id";
const CLOCK_ROW: &str =
    "SELECT id,plan,title,kind,instruction,started,coalesce(outcome,'Active'),result
             FROM ch_clock_runs";

pub(super) fn workspace(
    row: &rusqlite::Row<'_>,
    index: usize,
) -> rusqlite::Result<Option<crate::resources::TaskSpace>> {
    row.get::<_, Option<String>>(index)?
        .map(|s| {
            serde_json::from_str(&s).map_err(|e| {
                rusqlite::Error::FromSqlConversionFailure(
                    index,
                    rusqlite::types::Type::Text,
                    Box::new(e),
                )
            })
        })
        .transpose()
}

fn agent_entry(db: &Connection, row: &rusqlite::Row<'_>) -> Result<TaskEntry> {
    let run = row.get(0)?;
    let phase: Phase = row.get(7)?;
    let outcome = outcome(db, run)?;
    Ok(TaskEntry {
        run: Some(run),
        clock: None,
        plan: row.get(1)?,
        title: row.get(2)?,
        kind: if row.get(3)? { "Check" } else { "Work" },
        instruction: row.get(4)?,
        started: row.get(5)?,
        assistant: Some(row.get(6)?),
        workspace: workspace(row, 9)?,
        status: EntryStatus::Agent(outcome),
        answer: row.get(8)?,
        active: phase.occupies_slot(),
    })
}

fn clock_entry(row: &rusqlite::Row<'_>) -> Result<TaskEntry> {
    let kind: String = row.get(3)?;
    let status: String = row.get(6)?;
    Ok(TaskEntry {
        clock: Some(row.get(0)?),
        run: None,
        plan: row.get(1)?,
        title: row.get(2)?,
        kind: match kind.as_str() {
            "Reminder" => "Reminder",
            "Release" => "Release",
            _ => return Err(Error::Storage),
        },
        instruction: row.get(4)?,
        started: row.get(5)?,
        assistant: None,
        workspace: None,
        active: status == "Active",
        status: EntryStatus::Clock(status),
        answer: row.get(7)?,
    })
}

impl Home {
    pub fn task_transcript(&self, owner: &Credential, run: i64) -> Result<crate::chat::Transcript> {
        use crate::chat::{Record, project_turn};
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let who: String = db
            .query_row(
                "SELECT r.assistant FROM ch_occurrences o JOIN runs r ON r.id=o.run WHERE o.run=?",
                [run],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Missing)?;
        let query = format!(
            "{} WHERE h.run=? AND h.scope=1",
            Record::select("chat_journal h")
        );
        let mut stmt = db.prepare_cached(&query)?;
        let mut rows = stmt.query([run])?;
        project_turn(
            db,
            Record::read(db, &who, rows.next()?.ok_or(Error::Missing)?)?,
        )
    }

    pub fn task_entry(&self, owner: &Credential, link: TaskLink) -> Result<TaskEntry> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        match link {
            TaskLink::Run(run) => {
                let mut stmt = db.prepare_cached(&format!("{AGENT_ROW} WHERE o.run=?"))?;
                let mut rows = stmt.query([run])?;
                agent_entry(db, rows.next()?.ok_or(Error::Missing)?)
            }
            TaskLink::Clock(id) => {
                let mut stmt = db.prepare_cached(&format!("{CLOCK_ROW} WHERE id=?"))?;
                let mut rows = stmt.query([id])?;
                clock_entry(rows.next()?.ok_or(Error::Missing)?)
            }
        }
    }

    pub fn calendars(
        &self,
        owner: &Credential,
        after: i64,
        limit: usize,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Vec<PlanCard>> {
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let mut stmt =
            db.prepare_cached("SELECT id FROM ch_plans WHERE id>? ORDER BY id LIMIT ?")?;
        stmt.query_map(params![after, limit as i64], |r| r.get(0))?
            .map(|row| {
                let id = row?;
                let plan = if let Some(t) = timer(db, id)? {
                    Calendar::Clock(t)
                } else {
                    Calendar::Agent(load(db, &self.id, id)?)
                };
                let (paused, timing) = match &plan {
                    Calendar::Clock(t) => (t.paused, &t.timing),
                    Calendar::Agent(t) => (t.paused && !t.workspace_missing, &t.timing),
                };
                let can_resume = paused
                    && match timing.next_after(zones, now) {
                        Ok(next) => next.is_some(),
                        Err(Error::Invalid) => false,
                        Err(e) => return Err(e),
                    };
                Ok(PlanCard { plan, can_resume })
            })
            .collect()
    }

    pub fn task_entries(
        &self,
        owner: &Credential,
        active: bool,
        before: Option<BeforeTask>,
        limit: usize,
    ) -> Result<TaskPage> {
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let mut cursor = before.unwrap_or(BeforeTask {
            agent: i64::MAX,
            clock: i64::MAX,
        });
        let mut agents = std::collections::VecDeque::new();
        let mut clocks = std::collections::VecDeque::new();
        let live = if active {
            let phases = Phase::OCCUPYING.map(|p| (p as i64).to_string());
            format!(" AND r.phase IN ({})", phases.join(","))
        } else {
            String::new()
        };
        let mut query = db.prepare_cached(&format!(
            "{AGENT_ROW} WHERE o.run<? {live} ORDER BY o.run DESC LIMIT ?"
        ))?;
        let mut rows = query.query(params![cursor.agent, limit as i64 + 1])?;
        while let Some(row) = rows.next()? {
            agents.push_back(agent_entry(db, row)?);
        }
        let local = if active {
            "AND (outcome IS NULL OR outcome='Active')"
        } else {
            ""
        };
        let mut query = db.prepare_cached(&format!(
            "{CLOCK_ROW} WHERE id<? {local} ORDER BY id DESC LIMIT ?"
        ))?;
        let mut rows = query.query(params![cursor.clock, limit as i64 + 1])?;
        while let Some(row) = rows.next()? {
            clocks.push_back(clock_entry(row)?);
        }
        // Preserve each journal's id order even across a wall clock correction.
        let mut entries = Vec::new();
        while entries.len() < limit {
            let next = match (agents.front(), clocks.front()) {
                (Some(a), Some(b)) if b.started > a.started => clocks.pop_front(),
                (Some(_), _) => agents.pop_front(),
                _ => clocks.pop_front(),
            };
            let Some(entry) = next else { break };
            if let Some(id) = entry.run {
                cursor.agent = id;
            }
            if let Some(id) = entry.clock {
                cursor.clock = id;
            }
            entries.push(entry);
        }
        let more = (!agents.is_empty() || !clocks.is_empty()).then_some(cursor);
        Ok(TaskPage { entries, more })
    }
}
