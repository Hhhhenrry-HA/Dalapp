//! Editing a calendar never rewrites a prior occurrence. Captured facts live
//! on the receipt; only the next admission reads the current plan.
use super::*;
use serde::Deserialize;

pub const MAX_TITLE: usize = 100;
pub const MAX_INSTRUCTION: usize = 8000;

pub fn plan_title_valid(title: &str) -> bool {
    valid(title, MAX_TITLE * 4) && title.chars().count() <= MAX_TITLE
}

pub fn plan_instruction_valid(instruction: &str, release: bool) -> bool {
    valid(instruction, MAX_INSTRUCTION * 4)
        && instruction.chars().count() <= MAX_INSTRUCTION
        && (!release || valid_project(instruction))
}

#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PlanStamp {
    pub id: i64,
    pub revision: i64,
}

#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub enum Assignment {
    Reminder,
    Release,
    Assistant {
        target: Target,
        policy: i64,
        service: String,
        service_revision: i64,
        workspace: crate::resources::TaskSpace,
        model: String,
        kind: TaskKind,
        mode: ApprovalMode,
    },
}

#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PlanEdit {
    pub previous: Option<PlanStamp>,
    pub title: String,
    pub instruction: String,
    pub timing: Timing,
    pub notice: TaskNotice,
    pub assignment: Assignment,
}

pub(super) struct Actor<'a> {
    assistant: Option<&'a str>,
    clock: Option<&'static str>,
    check: bool,
    automatic: bool,
    policy: Option<i64>,
    mode_rev: Option<i64>,
    service: Option<String>,
    service_rev: Option<i64>,
    model: Option<String>,
    pub(super) workspace: Option<&'a crate::resources::TaskSpace>,
}
impl<'a> Actor<'a> {
    pub(super) fn agent(
        home: &Home,
        db: &Connection,
        target: &'a Target,
        kind: TaskKind,
        mode: ApprovalMode,
        model: Option<(&str, &str)>,
        seen: Option<i64>,
    ) -> Result<Self> {
        home.check_target(db, target)?;
        let (policy, mode_rev, automatic) = task_authority(db, &target.assistant)?;
        let (service, revision, model) = resolve_plan_model(db, &target.assistant, model, kind)?;
        if seen.is_some_and(|s| s != revision) {
            return Err(Error::Stale);
        }
        if mode == ApprovalMode::Automatic && !automatic {
            return Err(Error::Denied);
        }
        Ok(Self {
            assistant: Some(&target.assistant),
            clock: None,
            check: kind == TaskKind::Check,
            automatic: mode == ApprovalMode::Automatic,
            policy: Some(policy),
            mode_rev: Some(mode_rev),
            service: Some(service),
            service_rev: Some(revision),
            model: Some(model),
            workspace: None,
        })
    }
    fn clock(kind: &'static str) -> Self {
        Self {
            assistant: None,
            clock: Some(kind),
            check: false,
            automatic: false,
            policy: None,
            mode_rev: None,
            service: None,
            service_rev: None,
            model: None,
            workspace: None,
        }
    }
}

pub(super) struct PlanValues<'a> {
    pub title: &'a str,
    pub instruction: &'a str,
    pub timing: &'a Timing,
    pub notice: TaskNotice,
    pub actor: Actor<'a>,
}

fn idle(db: &Connection, id: i64) -> Result<()> {
    if db
        .prepare_cached(
            "SELECT 1 FROM ch_clock_runs WHERE plan=? AND (outcome IS NULL OR outcome='Active')",
        )?
        .exists([id])?
    {
        return Err(Error::Busy);
    }
    let mut stmt = db.prepare_cached(
        "SELECT r.phase FROM ch_occurrences o JOIN runs r ON r.id=o.run
        WHERE o.plan=?",
    )?;
    for phase in stmt.query_map([id], |r| r.get::<_, Phase>(0))? {
        if phase?.occupies_slot() {
            return Err(Error::Busy);
        }
    }
    Ok(())
}

pub(super) fn write_plan(
    db: &Connection,
    previous: Option<&PlanStamp>,
    values: &PlanValues<'_>,
    zones: &dyn Zones,
    now: i64,
) -> Result<i64> {
    let PlanValues {
        title,
        instruction,
        timing,
        notice,
        actor: a,
    } = values;
    if !plan_title_valid(title) || !plan_instruction_valid(instruction, a.clock == Some("Release")) {
        return Err(Error::Invalid);
    }
    if let Some(stamp) = previous {
        stamp.check(db)?;
        idle(db, stamp.id)?;
    }
    let due = first_due(timing, zones, now)?;
    db.query_row(
        "INSERT INTO ch_plans(id,title,revision,assistant,local_kind,instruction,is_check,timing,due,paused,automatic,notice,policy,selection,mode_revision,service,model,workspace)
         VALUES(?,?,1,?,?,?,?,?,?,0,?,?,?,?,?,?,?,?)
         ON CONFLICT(id) DO UPDATE SET
            title=excluded.title,revision=revision+1,assistant=excluded.assistant,local_kind=excluded.local_kind,
            instruction=excluded.instruction,is_check=excluded.is_check,timing=excluded.timing,
            due=excluded.due,paused=0,zone_lost=0,automatic=excluded.automatic,notice=excluded.notice,
            policy=excluded.policy,selection=excluded.selection,mode_revision=excluded.mode_revision,
            service=excluded.service,model=excluded.model,workspace=excluded.workspace,
            baseline=CASE WHEN assistant IS excluded.assistant AND local_kind IS excluded.local_kind
              AND instruction=excluded.instruction AND is_check=excluded.is_check
              AND service IS excluded.service AND model IS excluded.model AND workspace IS excluded.workspace THEN baseline END
         RETURNING id",
        params![previous.map(|stamp|stamp.id),title,a.assistant,a.clock,instruction,a.check,encode(timing)?,due,
            a.automatic,notice.label(),a.policy,a.service_rev,a.mode_rev,a.service,a.model,a.workspace.map(encode).transpose()?],|r|r.get(0)).map_err(Into::into)
}

impl PlanStamp {
    pub(super) fn check(&self, db: &Connection) -> Result<()> {
        if db
            .prepare_cached("SELECT 1 FROM ch_plans WHERE id=? AND revision=?")?
            .exists(params![self.id, self.revision])?
        {
            Ok(())
        } else {
            Err(Error::Stale)
        }
    }
}

pub(super) fn erase_plan(db: &Connection, plan: i64) -> Result<()> {
    idle(db, plan)?;
    let runs = db
        .prepare("SELECT run FROM ch_occurrences WHERE plan=?")?
        .query_map([plan], |r| r.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    forget_runs(db, &runs)?;
    db.execute("DELETE FROM ch_plans WHERE id=?", [plan])?;
    Ok(())
}

impl Home {
    pub fn save_plan(
        &self,
        owner: &Credential,
        edit: &PlanEdit,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let actor = match &edit.assignment {
            Assignment::Reminder => Actor::clock("Reminder"),
            Assignment::Release => Actor::clock("Release"),
            Assignment::Assistant {
                target,
                policy,
                service,
                service_revision,
                workspace,
                model,
                kind,
                mode,
            } => {
                let mut actor = Actor::agent(
                    self,
                    &tx,
                    target,
                    *kind,
                    *mode,
                    Some((service, model)),
                    Some(*service_revision),
                )?;
                if actor.policy != Some(*policy) || !workspace.current(&tx, target)? {
                    return Err(Error::Stale);
                }
                actor.workspace = Some(workspace);
                actor
            }
        };
        let id = write_plan(
            &tx,
            edit.previous.as_ref(),
            &PlanValues {
                title: &edit.title,
                instruction: &edit.instruction,
                timing: &edit.timing,
                notice: edit.notice,
                actor,
            },
            zones,
            now,
        )?;
        tx.commit()?;
        Ok(id)
    }
}
