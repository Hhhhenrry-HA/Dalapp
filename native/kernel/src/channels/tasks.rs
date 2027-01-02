//! A wakeup is not authority. Only the exact due point of this confirmed
//! revision, or an explicit manual intent, can reserve the assistant's slot.
use super::*;
mod batches;
mod board;
mod calendar;
mod signals;
pub use signals::*;
mod page;
pub use page::*;
mod clock;
pub use batches::*;
pub use board::*;
pub use calendar::{
    LAST_DUE, MIN_INTERVAL_MS, Repeat, RepeatChoice, Timing, Zones, civil_from_days, days_from_civil,
    month_len, weekday,
};
pub use clock::*;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, serde::Deserialize)]
pub enum TaskKind {
    Work,
    Check,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, serde::Deserialize)]
pub enum TaskNotice {
    All,
    Errors,
    None,
}
impl TaskNotice {
    fn read(row: &rusqlite::Row<'_>, index: usize) -> rusqlite::Result<Self> {
        match row.get_ref(index)?.as_str()? {
            "all" => Ok(Self::All),
            "errors" => Ok(Self::Errors),
            "none" => Ok(Self::None),
            _ => Err(rusqlite::Error::InvalidQuery),
        }
    }
    fn label(self) -> &'static str {
        match self {
            Self::All => "all",
            Self::Errors => "errors",
            Self::None => "none",
        }
    }
}

#[derive(Clone, Debug, Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Schedule {
    pub instruction: String,
    pub kind: TaskKind,
    pub timing: Timing,
    pub mode: ApprovalMode,
    pub notice: TaskNotice,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Plan {
    pub id: i64,
    pub revision: i64,
    pub target: Target,
    pub title: String,
    pub notice: TaskNotice,
    pub instruction: String,
    pub kind: TaskKind,
    pub due: Option<i64>,
    pub timing: Timing,
    pub paused: bool,
    pub mode: ApprovalMode,
    pub service: String,
    pub model: String,
    pub workspace: Option<crate::resources::TaskSpace>,
    pub workspace_missing: bool,
    pub baseline: Option<String>,
    pub needs_confirmation: bool,
    /// This host could no longer resolve `timing.zone`; the plan stopped after its
    /// last claimed occurrence. A new timing (or a host that knows the zone) fixes it.
    pub zone_lost: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct Claim {
    pub run: i64,
    pub fresh: bool,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, serde::Deserialize)]
pub enum TaskOutcome {
    Active,
    /// A public release timer has established its first comparison point.
    Baseline,
    Approval,
    Suspended,
    Completed,
    Matched,
    Clear,
    Repeated,
    Failed,
    Denied,
    Stopped,
    Interrupted,
    Unknown,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct TaskLog {
    pub plan: i64,
    pub run: i64,
    pub outcome: TaskOutcome,
    pub batches: Vec<TaskBatch>,
    pub answer: Option<String>,
    pub cursor: Option<crate::channels::Cursor>,
}

/// Where a plan stands. A plan needing review is reported first even while
/// paused, since the owner must confirm it before it can run again.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub enum PlanState {
    Review,
    Paused,
    Due { at: i64 },
    Ended,
}

/// The one schedule change the owner can make from a plan row.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PlanToggle {
    Pause,
    Resume,
}

/// A plan as the task list shows it.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct PlanRow {
    pub id: i64,
    pub revision: i64,
    pub title: String,
    pub instruction: String,
    pub service: String,
    pub model: String,
    pub workspace: Option<crate::resources::TaskSpace>,
    pub state: PlanState,
    pub toggle: Option<PlanToggle>,
}

impl Plan {
    pub fn row(&self) -> PlanRow {
        let state = match (self.needs_confirmation, self.paused, self.due) {
            (true, _, _) => PlanState::Review,
            (_, true, _) => PlanState::Paused,
            (_, _, Some(at)) => PlanState::Due { at },
            _ => PlanState::Ended,
        };
        let toggle = if self.paused {
            Some(PlanToggle::Resume)
        } else {
            self.due.map(|_| PlanToggle::Pause)
        };
        PlanRow {
            id: self.id,
            revision: self.revision,
            title: self.title.clone(),
            instruction: self.instruction.clone(),
            service: self.service.clone(),
            model: self.model.clone(),
            workspace: self.workspace.clone(),
            state,
            toggle,
        }
    }
}

/// One tool batch of a run, counted by what is known of each call's effect.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub struct BatchTally {
    pub number: i64,
    pub confirmed: usize,
    pub failed: usize,
    pub unknown: usize,
}

/// One occurrence of a plan as its history shows it.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct RunRow {
    pub run: i64,
    pub outcome: TaskOutcome,
    pub batches: Vec<BatchTally>,
    pub answer: Option<String>,
}

impl TaskLog {
    pub fn row(&self) -> RunRow {
        let batches = self
            .batches
            .iter()
            .map(|batch| {
                let count =
                    |f: fn(&Effect) -> bool| batch.receipts.iter().filter(|r| f(&r.effect)).count();
                let confirmed = count(|e| matches!(e, Effect::Confirmed(_)));
                let failed = count(|e| matches!(e, Effect::Failed(_)));
                BatchTally {
                    number: batch.number,
                    confirmed,
                    failed,
                    unknown: batch.calls.len().saturating_sub(confirmed + failed),
                }
            })
            .collect();
        RunRow {
            run: self.run,
            outcome: self.outcome,
            batches,
            answer: self.answer.clone().filter(|a| !a.is_empty()),
        }
    }
}

fn load(db: &Connection, home: &str, id: i64) -> Result<Plan> {
    db.query_row(
        "SELECT p.assistant,p.revision,p.instruction,p.is_check,p.timing,p.due,p.paused,p.automatic,p.baseline,
        (a.policy<>p.policy OR coalesce(m.revision,0)<>p.mode_revision OR NOT EXISTS(
            SELECT 1 FROM chat_services v, json_each(v.presets) j
            WHERE v.id=p.service AND v.revision=p.selection AND v.presets IS NOT NULL
              AND json_extract(j.value,'$.name')=p.model
              AND (p.is_check=0 OR json_extract(j.value,'$.tools')=1)
        )),p.zone_lost,p.service,p.model,p.title,p.notice,p.workspace
        FROM ch_plans p JOIN assistants a ON a.id=p.assistant
        LEFT JOIN ch_modes m ON m.assistant=a.id WHERE p.id=?",
        [id],
        |r| {
            let needs_confirmation: bool = r.get(9)?;
            Ok((
                Plan {
                    id,
                    revision: r.get(1)?,
                    target: Target {
                        home: home.into(),
                        assistant: r.get(0)?,
                    },
                    title:r.get(13)?,
                    notice: TaskNotice::read(r,14)?,
                    instruction: r.get(2)?,
                    kind: if r.get(3)? {
                        TaskKind::Check
                    } else {
                        TaskKind::Work
                    },
                    timing: Timing {
                        start: String::new(),
                        zone: String::new(),
                        repeat: Repeat::Once,
                    },
                    due: if needs_confirmation {
                        None
                    } else {
                        r.get(5)?
                    },
                    paused: needs_confirmation || r.get(6)?,
                    mode: if r.get(7)? {
                        ApprovalMode::Automatic
                    } else {
                        ApprovalMode::Ask
                    },
                    service: r.get(11)?,
                    model: r.get(12)?,
                    workspace: None,
                    workspace_missing: false,
                    baseline: r.get(8)?,
                    needs_confirmation,
                    zone_lost: r.get(10)?,
                },
                r.get::<_, String>(4)?,
                r.get::<_, Option<String>>(15)?,
            ))
        },
    )
    .optional()?
    .ok_or(Error::Missing)
    .and_then(|(mut plan, timing, workspace)| {
        // Only this build writes the column; a bad value is corruption, not input.
        plan.timing = decode(&timing).map_err(|_| Error::Storage)?;
        if let Some(raw) = workspace {
            let space: crate::resources::TaskSpace = decode(&raw)?;
            if !space.current(db, &plan.target)? {
                plan.workspace_missing = true;
                plan.needs_confirmation = true;
                plan.paused = true;
                plan.due = None;
            }
            plan.workspace = Some(space);
        }
        Ok(plan)
    })
}
fn check_plan(db: &Connection, home: &str, plan: &Plan) -> Result<()> {
    if load(db, home, plan.id)? != *plan {
        return Err(Error::Stale);
    }
    Ok(())
}
pub(super) fn valid_event(key: &str) -> bool {
    !key.trim().is_empty()
        && key.trim() == key
        && key.chars().count() <= 160
        && !key.chars().any(char::is_control)
}

/// Resolve the zone now so a bad plan is refused at the door, not at its first wake.
fn first_due(timing: &Timing, zones: &dyn Zones, now: i64) -> Result<i64> {
    timing.check()?;
    timing.upcoming(zones, now)
}

fn advance(db: &Connection, id: i64, timing: &Timing, zones: &dyn Zones, now: i64) -> Result<()> {
    // A zone this host can no longer resolve stops the calendar after this
    // occurrence and tells the owner, instead of blocking other plans.
    let next = match timing.next_after(zones, now) {
        Ok(next) => Ok(next),
        Err(Error::Invalid) => Err(()),
        Err(error) => return Err(error),
    };
    let lost = next.is_err();
    let next = next.ok().flatten();
    db.execute(
        "UPDATE ch_plans SET due=?,paused=?,zone_lost=? WHERE id=?",
        params![next, next.is_none(), lost, id],
    )?;
    Ok(())
}

fn resolve_plan_model(
    db: &Connection,
    who: &str,
    explicit: Option<(&str, &str)>,
    kind: TaskKind,
) -> Result<(String, i64, String)> {
    let (service, model): (String, String) = match explicit {
        Some((s, m)) => (s.to_owned(), m.to_owned()),
        None => db
            .query_row(
                "SELECT service,model FROM chat_selection WHERE assistant=? AND service IS NOT NULL",
                [who],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Denied)?,
    };
    let (service_rev, tools): (i64, bool) = db
        .query_row(
            "SELECT v.revision,json_extract(m.value,'$.tools')=1
             FROM chat_services v, json_each(v.presets) m
             WHERE v.id=?1 AND v.presets IS NOT NULL AND json_extract(m.value,'$.name')=?2",
            params![service, model],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or(Error::Denied)?;
    if kind == TaskKind::Check && !tools {
        return Err(Error::Denied);
    }
    Ok((service, service_rev, model))
}

impl Home {
    /// `now` is the host clock; a start already in the past waits for its next slot.
    pub fn schedule(
        &self,
        owner: &Credential,
        target: &Target,
        spec: &Schedule,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Plan> {
        self.schedule_model(owner, target, spec, None, zones, now)
    }

    /// Schedule a plan bound to an explicit `(service, model)` rather than the
    /// assistant's current private-chat selection.
    pub fn schedule_model(
        &self,
        owner: &Credential,
        target: &Target,
        spec: &Schedule,
        model: Option<(&str, &str)>,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Plan> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let title = spec.instruction.chars().take(MAX_TITLE).collect::<String>();
        let mut actor = Actor::agent(self, &tx, target, spec.kind, spec.mode, model, None)?;
        let workspace = crate::resources::TaskSpace::for_schedule(&tx, target)?;
        actor.workspace = workspace.as_ref();
        let id = write_plan(
            &tx,
            None,
            &PlanValues {
                title: &title,
                instruction: &spec.instruction,
                timing: &spec.timing,
                notice: spec.notice,
                actor,
            },
            zones,
            now,
        )?;
        let plan = load(&tx, &self.id, id)?;
        tx.commit()?;
        Ok(plan)
    }

    /// Hints for the platform clock. The caller cannot turn an old alarm into a
    /// claim: `claim_due` compares the complete plan in the admission transaction.
    /// Skip invalidated and occupied assistants before applying the batch limit.
    pub fn wake_plans(
        &self,
        owner: &Credential,
        installed: &[(&str, i64)],
        limit: usize,
    ) -> Result<Vec<Plan>> {
        if !(1..=128).contains(&limit) {
            return Err(Error::Invalid);
        }
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let mut q = db.prepare(
            "SELECT p.id,s.id,s.revision FROM ch_plans p
             JOIN chat_services s ON s.id=p.service AND s.revision=p.selection AND s.presets IS NOT NULL
             WHERE p.paused=0 AND p.due IS NOT NULL ORDER BY p.due,p.id",
        )?;
        let mut ready = Vec::new();
        let mut selected = std::collections::HashSet::new();
        let mut rows = q.query([])?;
        while let Some(row) = rows.next()? {
            let service: String = row.get(1)?;
            if !installed.contains(&(service.as_str(), row.get(2)?)) {
                continue;
            }
            let plan = load(db, &self.id, row.get(0)?)?;
            if plan.needs_confirmation || !selected.insert(plan.target.assistant.clone()) {
                continue;
            }
            match work::idle(db, &plan.target.assistant) {
                Ok(()) => ready.push(plan),
                Err(Error::Busy) => continue,
                Err(error) => return Err(error),
            }
            if ready.len() == limit {
                break;
            }
        }
        Ok(ready)
    }

    pub fn plan(&self, owner: &Credential, id: i64) -> Result<Plan> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        load(&state.db, &self.id, id)
    }

    /// Plans in id order, for the task page.
    pub fn plans(&self, owner: &Credential, after: i64, limit: usize) -> Result<Vec<Plan>> {
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let ids = db
            .prepare(
                "SELECT id FROM ch_plans WHERE assistant IS NOT NULL AND id>? ORDER BY id LIMIT ?",
            )?
            .query_map(params![after, limit as i64], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        ids.into_iter().map(|id| load(db, &self.id, id)).collect()
    }

    /// One plan's occurrences, newest first. `before` is the last run seen.
    pub fn plan_runs(
        &self,
        owner: &Credential,
        plan: i64,
        before: Option<i64>,
        limit: usize,
    ) -> Result<Vec<TaskLog>> {
        if !(1..=100).contains(&limit) {
            return Err(Error::Invalid);
        }
        let runs = {
            let state = self.state()?;
            let db = &state.db;
            Grant::owner(db, owner)?;
            load(db, &self.id, plan)?;
            db.prepare(
                "SELECT run FROM ch_occurrences WHERE plan=? AND run<? ORDER BY run DESC LIMIT ?",
            )?
            .query_map(
                params![plan, before.unwrap_or(i64::MAX), limit as i64],
                |r| r.get(0),
            )?
            .collect::<rusqlite::Result<Vec<i64>>>()?
        };
        runs.into_iter()
            .map(|run| self.task_log(owner, run))
            .collect()
    }

    /// Pausing changes future admissions only. It does not stop a claimed occurrence.
    pub fn pause_plan(&self, owner: &Credential, plan: &Plan) -> Result<Plan> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        check_plan(&tx, &self.id, plan)?;
        if plan.paused {
            return Err(Error::Stale);
        }
        tx.execute(
            "UPDATE ch_plans SET paused=1,due=NULL,revision=revision+1 WHERE id=?",
            [plan.id],
        )?;
        let plan = load(&tx, &self.id, plan.id)?;
        tx.commit()?;
        Ok(plan)
    }

    /// Reconfirmation can narrow a mode, never turn a prior Ask into Automatic.
    /// It resumes on the saved calendar at the first slot not before `now`.
    pub fn confirm_plan(
        &self,
        owner: &Credential,
        plan: &Plan,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Plan> {
        self.resume_plan(owner, plan, None, zones, now)
    }

    /// An ordinary resume never borrows the current conversation's selection.
    /// Changing the destination is a separate owner decision, pinned to the
    /// service revision shown by the task editor.
    pub fn resume_plan(
        &self,
        owner: &Credential,
        plan: &Plan,
        replacement: Option<(&str, &str, i64)>,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Plan> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        check_plan(&tx, &self.id, plan)?;
        if !plan.paused || plan.workspace_missing {
            return Err(Error::Stale);
        }
        let next_due = first_due(&plan.timing, zones, now)?;
        let who = &plan.target.assistant;
        let (policy, mode_rev, automatic) = task_authority(&tx, who)?;
        let selected = replacement
            .map_or((plan.service.as_str(), plan.model.as_str()), |(s, m, _)| {
                (s, m)
            });
        let (service, service_rev, model_name) =
            resolve_plan_model(&tx, who, Some(selected), plan.kind)?;
        if replacement.is_some_and(|(_, _, revision)| revision != service_rev) {
            return Err(Error::Stale);
        }
        let same_model = service == plan.service && model_name == plan.model;
        tx.execute(
            "UPDATE ch_plans SET paused=0,zone_lost=0,due=?,revision=revision+1,policy=?,selection=?,mode_revision=?,
            service=?,model=?,automatic=automatic AND ?,baseline=CASE WHEN ? THEN baseline END WHERE id=?",
            params![
                next_due,
                policy,
                service_rev,
                mode_rev,
                service,
                model_name,
                automatic,
                same_model,
                plan.id,
            ],
        )?;
        let plan = load(&tx, &self.id, plan.id)?;
        tx.commit()?;
        Ok(plan)
    }

    /// Moves an active plan to a new calendar. The revision bump retires the old
    /// due point, so a wake for it cannot claim. A paused plan resumes through
    /// `confirm_plan`, which rechecks authority; a plan whose zone was lost may
    /// get a new timing while paused, then be confirmed.
    pub fn reschedule_plan(
        &self,
        owner: &Credential,
        plan: &Plan,
        timing: &Timing,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Plan> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        check_plan(&tx, &self.id, plan)?;
        if plan.paused && !plan.zone_lost {
            return Err(Error::Stale);
        }
        let due = first_due(timing, zones, now)?;
        tx.execute(
            "UPDATE ch_plans SET due=CASE WHEN paused THEN NULL ELSE ? END,timing=?,zone_lost=0,
            revision=revision+1 WHERE id=?",
            params![due, encode(timing)?, plan.id],
        )?;
        let plan = load(&tx, &self.id, plan.id)?;
        tx.commit()?;
        Ok(plan)
    }

    pub fn claim_due(
        &self,
        owner: &Credential,
        plan: &Plan,
        now: i64,
        zones: &dyn Zones,
    ) -> Result<Claim> {
        self.claim_plan(owner, plan, now, None, Some(zones))
    }
    pub fn run_plan_now(&self, owner: &Credential, plan: &Plan, request: &str) -> Result<Claim> {
        if !valid(request, 128) {
            return Err(Error::Invalid);
        }
        self.claim_plan(owner, plan, 0, Some(request), None)
    }
    fn claim_plan(
        &self,
        owner: &Credential,
        plan: &Plan,
        now: i64,
        manual: Option<&str>,
        zones: Option<&dyn Zones>,
    ) -> Result<Claim> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, &plan.target)?;
        let previous=tx.query_row("SELECT o.run,o.revision FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan
            WHERE p.assistant=?1 AND o.plan=?2 AND ((?3 IS NULL AND o.revision=?4 AND o.due=?5) OR o.manual=?3)",
            params![plan.target.assistant,plan.id,manual,plan.revision,plan.due],|r|Ok((r.get(0)?,r.get::<_,i64>(1)?))).optional()?;
        if let Some((run, rev)) = previous {
            if rev != plan.revision {
                return Err(Error::Conflict);
            }
            return Ok(Claim { run, fresh: false });
        }
        check_plan(&tx, &self.id, plan)?;
        if plan.needs_confirmation {
            return Err(Error::Stale);
        }
        let due = if manual.is_some() {
            None
        } else {
            let due = plan.due.filter(|_| !plan.paused).ok_or(Error::Stale)?;
            if now < due {
                return Err(Error::Stale);
            }
            advance(&tx, plan.id, &plan.timing, zones.ok_or(Error::Stale)?, now)?;
            Some(due)
        };
        let request = match manual {
            Some(id) => format!("manual:{}:{}", plan.id, crate::digest(id.as_bytes())),
            None => format!(
                "due:{}:{}:{}",
                plan.id,
                plan.revision,
                due.ok_or(Error::Stale)?
            ),
        };
        let service_rev: i64 = tx.query_row(
            "SELECT selection FROM ch_plans WHERE id=?",
            [plan.id],
            |r| r.get(0),
        )?;
        let run = admit_task(
            &tx,
            &plan.target.assistant,
            &request,
            &plan.instruction,
            service_rev,
            &plan.service,
            &plan.model,
        )?;
        tx.execute(
            "INSERT INTO ch_occurrences(run,plan,revision,due,manual,baseline,title,is_check,notice,workspace) VALUES(?,?,?,?,?,?,?,?,?,?)",
            params![run, plan.id, plan.revision, due, manual, plan.baseline, plan.title, plan.kind==TaskKind::Check,plan.notice.label(),plan.workspace.as_ref().map(encode).transpose()?],
        )?;
        crate::chat::bind_resources(&tx, &plan.target.assistant, run)?;
        if plan.mode == ApprovalMode::Ask {
            work::transition(&tx, run, Phase::Accepted, Phase::AwaitingApproval)?;
            approvals::issue(&tx, run, approvals::EXECUTE, run)?;
        }
        tx.commit()?;
        Ok(Claim { run, fresh: true })
    }

    pub fn task_log(&self, owner: &Credential, run: i64) -> Result<TaskLog> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        let (plan, answer, cursor): (i64, Option<String>, Option<String>) = db
            .query_row(
                "SELECT o.plan,c.answer,o.cursor
            FROM ch_occurrences o JOIN ch_runs c ON c.run=o.run WHERE o.run=?",
                [run],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?
            .ok_or(Error::Missing)?;
        let outcome = outcome(db, run)?;
        let batches = batches::load(db, run)?.batches;
        let cursor = cursor
            .filter(|_| outcome == TaskOutcome::Suspended)
            .map(|digest| Cursor { run, digest });
        Ok(TaskLog {
            plan,
            run,
            outcome,
            batches,
            answer,
            cursor,
        })
    }

    pub fn delete_plan(&self, owner: &Credential, plan: &Plan) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        check_plan(&tx, &self.id, plan)?;
        erase_plan(&tx, plan.id)?;
        tx.commit()?;
        Ok(())
    }
}

pub(super) fn preview(db: &Connection, run: i64) -> Result<Action> {
    let (assistant, _) = check_run(db, run)?;
    crate::chat::check_resources(db, &assistant, run)?;
    if work::phase(db, run)? != Phase::AwaitingApproval {
        return Err(Error::Stale);
    }
    db.query_row("SELECT o.plan,m.content,o.is_check,o.workspace FROM ch_occurrences o JOIN messages m ON m.run=o.run AND m.reply=0 WHERE o.run=?",[run],
        |r| Ok(Action::Execute {plan:r.get(0)?,instruction:r.get(1)?,check:r.get(2)?,workspace:page::workspace(r,3)?})).optional()?.ok_or(Error::Stale)
}

pub(super) fn outcome(db: &Connection, run: i64) -> Result<TaskOutcome> {
    use TaskOutcome::*;
    Ok(match work::phase(db, run)? {
        Phase::Accepted | Phase::Requesting | Phase::Stopping | Phase::Writing => Active,
        Phase::AwaitingApproval => Approval,
        Phase::Suspended => Suspended,
        Phase::Unconfirmed => Unknown,
        Phase::Rejected => Denied,
        Phase::Stopped => Stopped,
        Phase::Interrupted | Phase::Changed => Interrupted,
        Phase::Failed => Failed,
        Phase::Answered => match db
            .query_row(
                "SELECT outcome FROM ch_occurrences WHERE run=?",
                [run],
                |r| r.get::<_, String>(0),
            )?
            .as_str()
        {
            "matched" => Matched,
            "completed" => Completed,
            "clear" => Clear,
            "repeat" => Repeated,
            "failed" => Failed,
            "unknown" => Unknown,
            _ => return Err(Error::Storage),
        },
        _ => return Err(Error::Storage),
    })
}

pub(super) fn may_write(db: &Connection, run: i64) -> Result<bool> {
    Ok(batches::load(db, run)?.may_write())
}

pub(super) fn history(db: &Connection, run: i64) -> Result<History> {
    let journal = batches::load(db, run)?;
    if journal.unknown || journal.cursor.is_some() {
        return Err(Error::Stale);
    }
    let mut entries = vec![(
        false,
        serde_json::json!({"scheduled":journal.plan,"occurrence":run,
        "check":journal.is_check,"previousEvent":journal.baseline})
        .to_string(),
    )];
    // Native runner batches are replayed from `chat_batches` as structured
    // Assistant/Tool messages; only host-ingested batches need JSON replay here.
    if !db
        .prepare("SELECT 1 FROM chat_batches WHERE run=?")?
        .exists([run])?
    {
        for batch in journal.batches {
            entries.push((false, encode(&batch)?));
        }
    }
    Ok(entries)
}

pub(crate) fn is_check(db: &Connection, run: i64) -> Result<Option<bool>> {
    Ok(db
        .query_row(
            "SELECT p.is_check FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan WHERE o.run=?",
            [run],
            |r| r.get(0),
        )
        .optional()?)
}

pub(super) fn complete(db: &Connection, run: i64) -> Result<()> {
    let mut journal = batches::load(db, run)?;
    if journal.unknown || journal.cursor.is_some() {
        return Err(Error::Unconfirmed);
    }
    for report in super::tools::model_reports(db, run, journal.is_check)? {
        journal.observe(report);
    }
    let outcome = match (&journal.report, journal.is_check) {
        _ if journal.blocks_success() => "failed",
        (Some(Report::Matched(key)), true) => {
            db.execute(
                "UPDATE ch_plans SET baseline=? WHERE id=?",
                params![key, journal.plan],
            )?;
            if journal.baseline.as_ref() == Some(key) {
                "repeat"
            } else {
                "matched"
            }
        }
        (Some(Report::Clear), true) => {
            db.execute(
                "UPDATE ch_plans SET baseline=NULL WHERE id=?",
                [journal.plan],
            )?;
            "clear"
        }
        (Some(Report::Completed) | None, false) => "completed",
        _ => "failed",
    };
    db.execute(
        "UPDATE ch_occurrences SET outcome=? WHERE run=?",
        params![outcome, run],
    )?;
    Ok(())
}

pub(super) fn verify_journals(db: &Connection) -> Result<()> {
    let mut q = db.prepare("SELECT run,handed_through FROM ch_occurrences")?;
    let mut rows = q.query([])?;
    while let Some(row) = rows.next()? {
        let run = row.get(0)?;
        let through: i64 = row.get(1)?;
        let journal = batches::load(db, run)?;
        journal.verify_cut(through)?;
    }
    Ok(())
}

pub(super) fn recover(db: &Connection) -> Result<()> {
    clock::interrupt(db)?;
    db.execute(
        "UPDATE ch_occurrences SET cursor=NULL WHERE cursor IS NOT NULL
         AND EXISTS(SELECT 1 FROM runs WHERE id=ch_occurrences.run AND phase<>?)",
        [Phase::Suspended],
    )?;
    let suspended = db
        .prepare("SELECT o.run FROM ch_occurrences o JOIN runs r ON r.id=o.run WHERE r.phase=?")?
        .query_map([Phase::Suspended], |r| r.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    for run in suspended {
        match batches::verify(db, run) {
            Ok(()) => (),
            Err(
                Error::Stale | Error::Denied | Error::Content | Error::Invalid | Error::Missing,
            ) => {
                work::transition(db, run, Phase::Suspended, Phase::Interrupted)?;
                db.execute("UPDATE ch_occurrences SET cursor=NULL WHERE run=?", [run])?;
            }
            Err(error) => return Err(error),
        }
    }
    Ok(())
}
