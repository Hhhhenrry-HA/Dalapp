//! Bounded reads for the owner's task center. Never load a model transcript
//! merely to list the activity that owns it.
use super::*;
use serde::Deserialize;

/// The editor includes clock-only plans, never valid as an assistant's TaskKind.
#[derive(Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum CalendarKind {
    Reminder,
    Work,
    Check,
    Release,
}

impl CalendarKind {
    fn clock(name: &str) -> Result<Self> {
        match crate::stored_variant(name)? {
            kind @ (Self::Reminder | Self::Release) => Ok(kind),
            _ => Err(Error::Storage),
        }
    }
}

impl From<TaskKind> for CalendarKind {
    fn from(kind: TaskKind) -> Self {
        match kind {
            TaskKind::Work => Self::Work,
            TaskKind::Check => Self::Check,
        }
    }
}

/// The schedule state, separate from an assistant's admission permissions.
#[derive(Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub enum CalendarState {
    ZoneLost,
    Paused,
    Waiting,
    Due { at: i64 },
    Ended,
}

impl CalendarState {
    fn at(zone_lost: bool, paused: bool, due: Option<i64>, now: i64) -> Self {
        match (zone_lost, paused, due) {
            (true, _, _) => Self::ZoneLost,
            (_, true, _) => Self::Paused,
            (_, _, Some(at)) if at <= now => Self::Waiting,
            (_, _, Some(at)) => Self::Due { at },
            _ => Self::Ended,
        }
    }
}

/// One plan in the owner's task center, whether a phone clock or an assistant runs it.
#[derive(Serialize)]
pub struct PlanCard {
    pub id: i64,
    pub revision: i64,
    pub kind: CalendarKind,
    pub title: String,
    pub instruction: String,
    pub cadence: RepeatChoice,
    pub minutes: Option<i64>,
    pub timing: Timing,
    pub notice: TaskNotice,
    pub due: Option<i64>,
    pub can_resume: bool,
    pub state: CalendarState,
    pub toggle: Option<PlanToggle>,
    pub can_run: bool,
    /// Present only when an assistant carries out the plan.
    pub assistant: Option<AssistantPlan>,
}

#[derive(Serialize)]
pub struct AssistantPlan {
    pub target: Target,
    pub service: String,
    pub model: String,
    pub mode: ApprovalMode,
    pub workspace: Option<crate::resources::TaskSpace>,
    pub workspace_missing: bool,
    /// The assistant's settings changed since the owner confirmed this plan.
    pub needs_confirmation: bool,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BeforeTask {
    agent: i64,
    clock: i64,
}

#[derive(Serialize)]
pub struct TaskEntry {
    pub plan: i64,
    pub run: Option<i64>,
    pub clock: Option<i64>,
    pub assistant: Option<String>,
    pub workspace: Option<crate::resources::TaskSpace>,
    pub title: String,
    pub kind: CalendarKind,
    pub instruction: String,
    pub started: i64,
    pub status: TaskOutcome,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub release_issue: Option<ReleaseIssue>,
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
        kind: if row.get(3)? { CalendarKind::Check } else { CalendarKind::Work },
        instruction: row.get(4)?,
        started: row.get(5)?,
        assistant: Some(row.get(6)?),
        workspace: workspace(row, 9)?,
        status: outcome,
        release_issue: None,
        answer: row.get(8)?,
        active: phase.occupies_slot(),
    })
}

fn clock_entry(row: &rusqlite::Row<'_>) -> Result<TaskEntry> {
    let kind = CalendarKind::clock(&row.get::<_, String>(3)?)?;
    let status = crate::stored_variant(&row.get::<_, String>(6)?)?;
    let result: Option<String> = row.get(7)?;
    // The database reuses result for the error code, but it is not an answer.
    let (release_issue, answer) = if kind == CalendarKind::Release && status == TaskOutcome::Failed {
        (
            Some(crate::stored_variant(result.as_deref().ok_or(Error::Storage)?)?),
            None,
        )
    } else {
        (None, result)
    };
    Ok(TaskEntry {
        clock: Some(row.get(0)?),
        run: None,
        plan: row.get(1)?,
        title: row.get(2)?,
        kind,
        instruction: row.get(4)?,
        started: row.get(5)?,
        assistant: None,
        workspace: None,
        active: status == TaskOutcome::Active,
        status,
        release_issue,
        answer,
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

    /// Resolve the route for the exact plan revision the owner acted on.
    /// The selected write still rechecks the stamp inside its transaction.
    pub fn calendar_plan(&self, owner: &Credential, stamp: &PlanStamp) -> Result<Option<Plan>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let clock: bool = db
            .query_row(
                "SELECT local_kind IS NOT NULL FROM ch_plans WHERE id=? AND revision=?",
                params![stamp.id, stamp.revision],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        if clock {
            Ok(None)
        } else {
            load(db, &self.id, stamp.id).map(Some)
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
                let resumable = |paused: bool, timing: &Timing| -> Result<bool> {
                    Ok(paused
                        && match first_due(timing, zones, now) {
                            Ok(_) => true,
                            Err(Error::Invalid) => false,
                            Err(e) => return Err(e),
                        })
                };
                let toggle = |due: Option<i64>, can_resume: bool| {
                    if due.is_some() {
                        Some(PlanToggle::Pause)
                    } else {
                        can_resume.then_some(PlanToggle::Resume)
                    }
                };
                Ok(if let Some(t) = timer(db, id)? {
                    let can_resume = resumable(t.paused, &t.timing)?;
                    PlanCard {
                        can_resume,
                        state: CalendarState::at(t.zone_lost, t.paused, t.due, now),
                        toggle: toggle(t.due, can_resume),
                        can_run: true,
                        id: t.id,
                        revision: t.revision,
                        kind: CalendarKind::clock(&t.kind)?,
                        title: t.title,
                        instruction: t.instruction,
                        cadence: RepeatChoice::from(&t.timing.repeat),
                        minutes: t.timing.repeat.minutes(),
                        timing: t.timing,
                        notice: t.notice,
                        due: t.due,
                        assistant: None,
                    }
                } else {
                    let t = load(db, &self.id, id)?;
                    let can_resume = resumable(t.paused && !t.workspace_missing, &t.timing)?;
                    let can_run = !t.needs_confirmation && !t.workspace_missing;
                    PlanCard {
                        can_resume,
                        state: CalendarState::at(t.zone_lost, t.paused, t.due, now),
                        toggle: toggle(t.due, can_resume && can_run),
                        can_run,
                        id: t.id,
                        revision: t.revision,
                        kind: t.kind.into(),
                        title: t.title,
                        instruction: t.instruction,
                        cadence: RepeatChoice::from(&t.timing.repeat),
                        minutes: t.timing.repeat.minutes(),
                        timing: t.timing,
                        notice: t.notice,
                        due: t.due,
                        assistant: Some(AssistantPlan {
                            target: t.target,
                            service: t.service,
                            model: t.model,
                            mode: t.mode,
                            workspace: t.workspace,
                            workspace_missing: t.workspace_missing,
                            needs_confirmation: t.needs_confirmation,
                        }),
                    }
                })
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
