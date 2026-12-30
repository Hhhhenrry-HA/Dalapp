//! Timers that require neither an assistant nor a model. A public feed read
//! claims one receipt before leaving the writer; it never holds up chat.
use super::*;
use serde::Deserialize;

pub(super) fn valid_project(project: &str) -> bool {
    let Some((owner, repo)) = project.split_once('/') else {
        return false;
    };
    (1..=39).contains(&owner.len())
        && owner.as_bytes()[0].is_ascii_alphanumeric()
        && owner
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-')
        && (1..=100).contains(&repo.len())
        && !matches!(repo, "." | "..")
        && repo
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'.' | b'-' | b'_'))
}

pub struct ReleaseRead {
    pub id: i64,
    pub project: String,
}

#[derive(Clone, Copy, Debug)]
pub enum ReleaseIssue {
    Missing,
    Limited,
    Network,
    Oversize,
    Malformed,
    Unavailable,
}

impl ReleaseIssue {
    fn code(self) -> &'static str {
        match self {
            Self::Missing => "missing",
            Self::Limited => "limited",
            Self::Network => "network",
            Self::Oversize => "oversize",
            Self::Malformed => "malformed",
            Self::Unavailable => "unavailable",
        }
    }
}

pub(super) fn interrupt(db: &Connection) -> Result<()> {
    db.execute(
        "UPDATE ch_clock_runs SET outcome='Interrupted' WHERE outcome='Active'",
        [],
    )?;
    Ok(())
}

#[derive(Serialize)]
pub struct ClockPlan {
    pub id: i64,
    pub revision: i64,
    pub kind: String,
    pub title: String,
    pub instruction: String,
    pub timing: Timing,
    pub notice: TaskNotice,
    pub due: Option<i64>,
    pub paused: bool,
    pub zone_lost: bool,
    pub baseline: Option<String>,
}

pub(super) fn timer(db: &Connection, id: i64) -> Result<Option<ClockPlan>> {
    let row=db.query_row(
        "SELECT revision,local_kind,title,instruction,timing,notice,due,paused,zone_lost,baseline FROM ch_plans
         WHERE id=? AND local_kind IS NOT NULL",[id],
        |r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get::<_,String>(4)?,TaskNotice::read(r,5)?,r.get(6)?,r.get(7)?,r.get(8)?,r.get(9)?))).optional()?;
    row.map(
        |(revision, kind, title, instruction, timing, notice, due, paused, zone_lost, baseline)| {
            Ok(ClockPlan {
                id,
                revision,
                kind,
                title,
                instruction,
                timing: decode(&timing)?,
                notice,
                due,
                paused,
                zone_lost,
                baseline,
            })
        },
    )
    .transpose()
}

fn claim(
    db: &Connection,
    plan: &ClockPlan,
    request: Option<&str>,
    now: i64,
    zones: &dyn Zones,
) -> Result<i64> {
    if let Some(key) = request {
        if !valid(key, 128) {
            return Err(Error::Invalid);
        }
        if let Some((id, rev)) = db
            .query_row(
                "SELECT id,revision FROM ch_clock_runs WHERE plan=? AND manual=?",
                params![plan.id, key],
                |r| Ok((r.get(0)?, r.get::<_, i64>(1)?)),
            )
            .optional()?
        {
            return if rev == plan.revision {
                Ok(id)
            } else {
                Err(Error::Conflict)
            };
        }
    }
    if db
        .prepare_cached(
            "SELECT 1 FROM ch_clock_runs WHERE plan=? AND (outcome IS NULL OR outcome='Active')",
        )?
        .exists([plan.id])?
    {
        return Err(Error::Busy);
    }
    let due = if request.is_some() {
        None
    } else {
        let due = plan
            .due
            .filter(|d| *d <= now && !plan.paused)
            .ok_or(Error::Stale)?;
        advance(db, plan.id, &plan.timing, zones, now)?;
        Some(due)
    };
    db.execute("INSERT INTO ch_clock_runs(plan,revision,due,manual,title,kind,instruction,notice,started,outcome)
        VALUES(?,?,?,?,?,?,?,?,?,?)",params![plan.id,plan.revision,due,request,plan.title,plan.kind,plan.instruction,plan.notice.label(),now,
        (plan.kind=="Reminder").then_some("Completed")])?;
    Ok(db.last_insert_rowid())
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub enum ClockChange {
    Pause,
    Resume,
    Run { request: String },
    Delete,
}

impl Home {
    pub fn change_timer(
        &self,
        owner: &Credential,
        stamp: &PlanStamp,
        change: ClockChange,
        zones: &dyn Zones,
        now: i64,
    ) -> Result<Option<i64>> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        stamp.check(&tx)?;
        let plan = timer(&tx, stamp.id)?.ok_or(Error::Stale)?;
        let mut receipt = None;
        match change {
            ClockChange::Run { request } => {
                receipt = Some(claim(&tx, &plan, Some(&request), now, zones)?)
            }
            ClockChange::Delete => erase_plan(&tx, stamp.id)?,
            ClockChange::Resume if plan.paused => {
                let next = first_due(&plan.timing, zones, now)?;
                tx.execute(
                    "UPDATE ch_plans SET revision=revision+1,paused=0,due=?,zone_lost=0 WHERE id=?",
                    params![next, plan.id],
                )?;
            }
            ClockChange::Pause if !plan.paused => {
                tx.execute(
                    "UPDATE ch_plans SET revision=revision+1,paused=1,due=NULL WHERE id=?",
                    [plan.id],
                )?;
            }
            _ => return Err(Error::Stale),
        }
        tx.commit()?;
        Ok(receipt)
    }

    /// The writer compares and advances each due point atomically, even if an
    /// OS alarm and the resident wake at exactly the same time.
    pub fn tick_timers(
        &self,
        owner: &Credential,
        now: i64,
        zones: &dyn Zones,
    ) -> Result<Option<i64>> {
        let mut state = self.state()?;
        let db = &mut state.db;
        Grant::owner(db, owner)?;
        let next="SELECT id,due FROM ch_plans p WHERE local_kind IS NOT NULL AND paused=0 AND due IS NOT NULL
            AND NOT EXISTS(SELECT 1 FROM ch_clock_runs c WHERE c.plan=p.id AND (c.outcome IS NULL OR c.outcome='Active'))
            ORDER BY due,id LIMIT 1";
        for _ in 0..32 {
            let Some((id, due)) = db
                .prepare_cached(next)?
                .query_row([], |r| Ok((r.get(0)?, r.get::<_, i64>(1)?)))
                .optional()?
            else {
                return Ok(None);
            };
            if due > now {
                return Ok(Some(due));
            }
            let tx = db.transaction()?;
            let plan = timer(&tx, id)?.ok_or(Error::Storage)?;
            claim(&tx, &plan, None, now, zones)?;
            tx.commit()?;
        }
        Ok(Some(now))
    }

    pub fn next_release(&self, owner: &Credential) -> Result<Option<ReleaseRead>> {
        let mut state = self.state()?;
        let db = &mut state.db;
        Grant::owner(db, owner)?;
        let Some(read)=db.prepare_cached(
            "UPDATE ch_clock_runs SET outcome='Active' WHERE id=(
                SELECT id FROM ch_clock_runs WHERE outcome IS NULL AND kind='Release' ORDER BY id LIMIT 1)
             RETURNING id,instruction")?.query_row([],|r|Ok(ReleaseRead{id:r.get(0)?,project:r.get(1)?})).optional()? else{
            return Ok(None);
        };
        if !valid_project(&read.project) {
            return Err(Error::Content);
        }
        Ok(Some(read))
    }

    pub fn record_release(
        &self,
        owner: &Credential,
        id: i64,
        out: std::result::Result<&str, ReleaseIssue>,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let (plan, prior): (i64, Option<String>) = tx
            .query_row(
                "SELECT p.id,p.baseline FROM ch_clock_runs c JOIN ch_plans p ON p.id=c.plan
             WHERE c.id=? AND c.kind='Release' AND c.outcome='Active'",
                [id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        let (status, value) = match out {
            Ok(tag) if valid_event(tag) => {
                let status = match prior.as_deref() {
                    None => "Baseline",
                    Some(prev) if prev == tag => "Repeated",
                    Some(_) => "Matched",
                };
                tx.execute(
                    "UPDATE ch_plans SET baseline=? WHERE id=?",
                    params![tag, plan],
                )?;
                (status, tag.to_owned())
            }
            Ok(_) => ("Failed", ReleaseIssue::Malformed.code().to_owned()),
            Err(issue) => ("Failed", issue.code().to_owned()),
        };
        tx.execute(
            "UPDATE ch_clock_runs SET outcome=?,result=? WHERE id=?",
            params![status, value, id],
        )?;
        tx.commit()?;
        Ok(())
    }
}
