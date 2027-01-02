//! Scoped work borrows the assistant's real execution slot. The only path into a
//! model is the shared runner; these journals choose its history and audience.
mod approvals;
pub(crate) use groups::leave_all;
mod background;
mod background_tools;
mod remote_jobs;
pub use background::{WorkCompression, WorkHead, WorkListing, WorkPage, WorkSubmission};
pub(crate) use background::{input_key as work_input_key, queue_work, work_thread};
pub(crate) use background_tools::work_summary;
pub use background_tools::{RemoteJobs, WorkHost};
pub use remote_jobs::{AssignmentStatus, CommissionView, RecordedJobResult, RemoteJobResult};
mod delegation;
mod groups;
mod journal;
pub use journal::{JournalCursor, JournalHit, JournalLocation, JournalPage, JournalScope};
mod notices;
mod phone;
use notices::mark_seen;
pub(crate) use notices::{MemoryCounts, check_reply, memory_counts};
pub use phone::{
    PendingPhoneReply, PhoneCard, PhoneControls, PhoneRun, PhoneSignals, PhoneWidget, QuickAnswer,
    ReplyDraftReceipt, WidgetAction,
};
mod tasks;
mod tools;
pub use tools::ChannelTools;

pub use approvals::*;
pub use delegation::*;
pub use groups::*;
pub(crate) use groups::{
    checkpoint_marker as group_marker, save_checkpoint as save_group_checkpoint,
};
pub use tasks::*;

use crate::{Credential, Error, Grant, Home, Phase, Result, Target, work};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Serialize, de::DeserializeOwned};

type History = Vec<(bool, String)>;

pub(crate) const PORTABLE_TABLES: &[&str] = &[
    "ch_modes",
    "ch_runs",
    "ch_work",
    "ch_groups",
    "ch_members",
    "ch_posts",
    "ch_group_work",
    "ch_group_checkpoints",
    "ch_plans",
    "ch_occurrences",
    "ch_clock_runs",
    "ch_batches",
    "ch_handoffs",
    "ch_followups",
];

pub(crate) fn is_task_check(db: &Connection, run: i64) -> Result<Option<bool>> {
    tasks::is_check(db, run)
}

pub(crate) fn live(db: &Connection) -> Result<()> {
    if !db
        .prepare("SELECT 1 FROM sqlite_temp_master WHERE name='ch_session'")?
        .exists([])?
    {
        db.execute_batch(include_str!("live.sql"))?;
    }
    Ok(())
}

// On reopening, never reinterpret pending publications, mentions or proposals
// as jobs. A saved, complete batch is the only cross-process continuation.
fn expire(db: &Connection) -> Result<()> {
    db.execute_batch(
        "UPDATE ch_posts SET closed=1 WHERE closed=0;
        UPDATE ch_group_work SET decision='expired' WHERE decision IS NULL;
        UPDATE ch_handoffs SET decision='expired' WHERE decision IS NULL;",
    )?;
    Ok(())
}

pub(crate) fn recover(db: &Connection) -> Result<()> {
    expire(db)?;
    live(db)?;
    tasks::recover(db)
}

/// Called only on the portable copy. It must remain a readable journal and
/// must not contain an approval, automatic execution mode or usable cursor.
pub(crate) fn disarm(db: &Connection) -> Result<()> {
    let mut scoped = db.prepare("SELECT run FROM ch_runs")?;
    for run in scoped.query_map([], |r| r.get::<_, i64>(0))? {
        route(db, run?)?;
    }
    tasks::verify_journals(db)?;
    db.execute(
        "UPDATE ch_clock_runs SET outcome='Interrupted' WHERE outcome IS NULL OR outcome='Active'",
        [],
    )?;
    expire(db)?;
    db.execute_batch(
        "UPDATE ch_modes SET automatic=0;
        UPDATE ch_plans SET paused=1,due=NULL,automatic=0;
        UPDATE ch_occurrences SET cursor=NULL,seen=1;
        UPDATE ch_clock_runs SET seen=1;",
    )?;
    Ok(())
}

fn encode<T: Serialize + ?Sized>(value: &T) -> Result<String> {
    serde_json::to_string(value).map_err(|_| Error::Invalid)
}
fn decode<T: DeserializeOwned>(text: &str) -> Result<T> {
    serde_json::from_str(text).map_err(|_| Error::Content)
}
fn valid(text: &str, bytes: usize) -> bool {
    !text.trim().is_empty() && text.len() <= bytes && !text.contains('\0')
}

#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize, serde::Deserialize)]
pub enum ApprovalMode {
    Ask,
    Automatic,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Authority {
    policy: i64,
    selection: i64,
    mode: i64,
    automatic: bool,
}

fn authority(db: &Connection, assistant: &str) -> Result<Authority> {
    db.query_row(
        "SELECT a.policy,s.revision,coalesce(m.revision,0),coalesce(m.automatic,0)
        FROM assistants a JOIN chat_selection s ON s.assistant=a.id
        JOIN chat_services v ON v.id=s.service LEFT JOIN ch_modes m ON m.assistant=a.id
        WHERE a.id=? AND v.presets IS NOT NULL",
        [assistant],
        |r| {
            Ok(Authority {
                policy: r.get(0)?,
                selection: r.get(1)?,
                mode: r.get(2)?,
                automatic: r.get(3)?,
            })
        },
    )
    .optional()?
    .ok_or(Error::Denied)
}

impl Home {
    pub fn set_channel_mode(
        &self,
        owner: &Credential,
        target: &Target,
        policy: i64,
        mode: ApprovalMode,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        let automatic = mode == ApprovalMode::Automatic;
        if crate::chat::conditions(&tx, &target.assistant)?.0 != policy {
            return Err(Error::Stale);
        }
        if approval_mode(&tx, &target.assistant)? != mode {
            tx.execute("INSERT INTO ch_modes(assistant,revision,automatic) VALUES (?,1,?)
                ON CONFLICT(assistant) DO UPDATE SET revision=revision+1,automatic=excluded.automatic",
                params![target.assistant,automatic])?;
            tx.execute(
                "UPDATE ch_plans SET paused=1,revision=revision+1,due=NULL,
                automatic=automatic AND ? WHERE assistant=?",
                params![automatic, target.assistant],
            )?;
        }
        tx.commit()?;
        Ok(())
    }
}

fn task_authority(db: &Connection, assistant: &str) -> Result<(i64, i64, bool)> {
    db.query_row(
        "SELECT a.policy,coalesce(m.revision,0),coalesce(m.automatic,0)
        FROM active_contacts a LEFT JOIN ch_modes m ON m.assistant=a.id
        WHERE a.id=?",
        [assistant],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()?
    .ok_or(Error::Denied)
}

pub(crate) fn approval_mode(db: &Connection, assistant: &str) -> Result<ApprovalMode> {
    Ok(if task_authority(db, assistant)?.2 {
        ApprovalMode::Automatic
    } else {
        ApprovalMode::Ask
    })
}

fn admit(db: &Connection, assistant: &str, request: &str, question: &str) -> Result<i64> {
    live(db)?;
    let stamp = authority(db, assistant)?;
    let run = work::admit_scoped(db, assistant, request, question)?;
    register(db, run, stamp)
}

fn register(db: &Connection, run: i64, stamp: Authority) -> Result<i64> {
    db.execute(
        "INSERT INTO ch_runs(run,selection,mode_revision) VALUES(?,?,?)",
        params![run, stamp.selection, stamp.mode],
    )?;
    Ok(run)
}

fn admit_task(
    db: &Connection,
    assistant: &str,
    request: &str,
    question: &str,
    service_revision: i64,
    service: &str,
    model: &str,
) -> Result<i64> {
    live(db)?;
    let (_, mode, _) = task_authority(db, assistant)?;
    let run = work::admit_scoped_model(
        db,
        assistant,
        request,
        question,
        service_revision,
        service,
        model,
    )?;
    db.execute(
        "INSERT INTO ch_runs(run,selection,mode_revision) VALUES(?,?,?)",
        params![run, service_revision, mode],
    )?;
    Ok(run)
}

pub(crate) fn is_task_run(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM ch_occurrences WHERE run=?")?
        .exists([run])?)
}

fn check_run(db: &Connection, run: i64) -> Result<(String, Authority)> {
    let (assistant, policy, selection, mode): (String, i64, i64, i64) = db
        .query_row(
            "SELECT r.assistant,r.policy,c.selection,c.mode_revision FROM runs r
        JOIN ch_runs c ON c.run=r.id WHERE r.id=? AND r.scope=1",
            [run],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?
        .ok_or(Error::Denied)?;
    if is_task_run(db, run)? {
        let (cur_policy, cur_mode, automatic) = task_authority(db, &assistant)?;
        if (cur_policy, cur_mode) != (policy, mode) {
            return Err(Error::Stale);
        }
        let valid_model = db
            .prepare(
                "SELECT 1 FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan
                 JOIN chat_services v ON v.id=p.service AND v.revision=p.selection AND v.presets IS NOT NULL,
                 json_each(v.presets) j
                 WHERE o.run=?1 AND p.selection=?2 AND json_extract(j.value,'$.name')=p.model
                 AND (p.is_check=0 OR json_extract(j.value,'$.tools')=1)",
            )?
            .exists(params![run, selection])?;
        if !valid_model {
            return Err(Error::Stale);
        }
        return Ok((
            assistant,
            Authority {
                policy: cur_policy,
                selection,
                mode: cur_mode,
                automatic,
            },
        ));
    }
    let stamp = authority(db, &assistant)?;
    if (stamp.policy, stamp.selection, stamp.mode) != (policy, selection, mode) {
        return Err(Error::Stale);
    }
    Ok((assistant, stamp))
}

#[derive(PartialEq, Eq)]
enum Route {
    Work,
    Group,
    Task,
    Delegate,
    Follow,
}
fn route(db: &Connection, run: i64) -> Result<Route> {
    let flags = db.query_row(
        "SELECT
        EXISTS(SELECT 1 FROM ch_group_work WHERE run=?1),
        EXISTS(SELECT 1 FROM ch_occurrences WHERE run=?1),
        EXISTS(SELECT 1 FROM ch_handoffs WHERE worker=?1),
        EXISTS(SELECT 1 FROM ch_followups WHERE run=?1),
        EXISTS(SELECT 1 FROM ch_work WHERE run=?1)",
        [run],
        |r| {
            Ok([
                r.get::<_, bool>(0)?,
                r.get(1)?,
                r.get(2)?,
                r.get(3)?,
                r.get(4)?,
            ])
        },
    )?;
    match flags {
        [true, false, false, false, false] => Ok(Route::Group),
        [false, true, false, false, false] => Ok(Route::Task),
        [false, false, true, false, false] => Ok(Route::Delegate),
        [false, false, false, true, false] => Ok(Route::Follow),
        [false, false, false, false, true] => Ok(Route::Work),
        _ => Err(Error::Denied),
    }
}

/// Check only revocable facts between stream frames. The immutable transcript and
/// batch chain are projected once by `context`, then checked again on completion.
pub(crate) fn validate_live(db: &Connection, run: i64) -> Result<()> {
    let (who, _) = check_run(db, run)?;
    let allowed = match route(db, run)? {
        Route::Work => db
            .prepare_cached("SELECT 1 FROM ch_work_turns WHERE run=?")?
            .exists([run])?,
        Route::Group => return groups::validate(db, run, &who),
        Route::Task => db
            .prepare(
                "SELECT 1 FROM ch_occurrences o JOIN ch_plans p ON p.id=o.plan
            WHERE o.run=? AND p.assistant=? AND o.cursor IS NULL AND o.outcome IS NULL",
            )?
            .exists(params![run, who])?,
        Route::Delegate => db
            .prepare(
                "SELECT 1 FROM ch_handoffs WHERE worker=? AND target=? AND decision='accepted'",
            )?
            .exists(params![run, who])?,
        Route::Follow => return delegation::validate_follow(db, run, &who),
    };
    if !allowed {
        return Err(Error::Stale);
    }
    Ok(())
}

/// Additional scoped constraint, not a grant. A verified task may only conclude.
pub(crate) fn may_write(db: &Connection, run: i64) -> Result<bool> {
    if db
        .prepare("SELECT 1 FROM ch_occurrences WHERE run=?")?
        .exists([run])?
    {
        return tasks::may_write(db, run);
    }
    Ok(true)
}

/// Which shared conversation a scoped run belongs to, for its standing context.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum Setting {
    Work,
    Group,
    Task,
    Delegated,
}

pub(crate) fn setting(db: &Connection, run: i64) -> Result<Setting> {
    Ok(match route(db, run)? {
        Route::Group => Setting::Group,
        Route::Work
            if db
                .prepare_cached("SELECT 1 FROM ch_work_turns WHERE run=? AND handoff IS NOT NULL")?
                .exists([run])? =>
        {
            Setting::Delegated
        }
        Route::Work => Setting::Work,
        Route::Task => Setting::Task,
        Route::Delegate | Route::Follow => Setting::Delegated,
    })
}

#[derive(Default)]
pub(crate) struct Projection {
    pub messages: Vec<crate::chat::Message>,
    pub addressed: Option<i64>,
    pub through: i64,
    pub fold: usize,
}

fn message(answer: bool, text: String) -> crate::chat::Message {
    use crate::chat::Message;
    if answer {
        Message::Assistant {
            text,
            reasoning: None,
            calls: vec![],
        }
    } else {
        Message::User(text)
    }
}

pub(crate) fn context(db: &Connection, run: i64) -> Result<Projection> {
    let (assistant, _) = check_run(db, run)?;
    let entries = match route(db, run)? {
        Route::Group => return groups::history(db, run),
        // The regular chat projector owns both history and compression.
        Route::Work => Ok(Vec::new()),
        Route::Task => tasks::history(db, run),
        Route::Delegate => delegation::history(db, run, &assistant),
        Route::Follow => delegation::follow_history(db, run, &assistant),
    }?;
    Ok(Projection {
        messages: entries
            .into_iter()
            .filter(|(answer, text)| !*answer || !text.trim().is_empty())
            .map(|(answer, text)| message(answer, text))
            .collect(),
        ..Projection::default()
    })
}

/// Called inside the shared answer transaction, after its final context check.
/// A successful model response is not necessarily a publication or a task hit.
pub(crate) fn complete(db: &Connection, run: i64, text: &str) -> Result<()> {
    let (_, stamp) = check_run(db, run)?;
    if db.execute(
        "UPDATE ch_runs SET answer=? WHERE run=? AND answer IS NULL",
        params![text, run],
    )? != 1
    {
        return Err(Error::Stale);
    }
    match route(db, run)? {
        Route::Group => groups::complete(db, run, stamp.automatic),
        Route::Task => tasks::complete(db, run),
        Route::Delegate | Route::Follow | Route::Work => Ok(()),
    }
}

pub(crate) fn has_handoff(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare("SELECT 1 FROM ch_handoffs WHERE source=?")?
        .exists([run])?)
}

/// The recipient is a historical fact even if a member has since left or the
/// handoff was withdrawn. Identifying it never grants access to a product.
pub(crate) fn recorded_audience(db: &Connection, run: i64) -> Result<crate::resources::Audience> {
    use crate::resources::Audience;
    Ok(match route(db, run)? {
        Route::Group => db.query_row(
            "SELECT p.room FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post WHERE w.run=?",
            [run], |r| Ok(Audience::Group(r.get(0)?)),
        )?,
        Route::Task => db.query_row("SELECT plan FROM ch_occurrences WHERE run=?", [run],
            |r| Ok(Audience::Scheduled(r.get(0)?)))?,
        Route::Delegate => db.query_row("SELECT id FROM ch_handoffs WHERE worker=?", [run],
            |r| Ok(Audience::Delegated(r.get(0)?)))?,
        Route::Follow => Audience::Private,
        Route::Work => Audience::Work(background::thread(db,run)?),
    })
}

/// Preparing a product and releasing it to a recipient require different evidence.
pub(crate) fn resource_route(
    db: &Connection,
    run: i64,
    release: bool,
) -> Result<crate::resources::Audience> {
    use crate::resources::Audience;
    let phase = work::phase(db, run)?;
    if !release {
        if !matches!(phase, Phase::Accepted | Phase::Requesting) {
            return Err(Error::Denied);
        }
        validate_live(db, run)?;
        return recorded_audience(db, run);
    }
    let audience = recorded_audience(db, run)?;
    if phase != Phase::Answered
        && !(matches!(audience, Audience::Group(_)) && groups::recoverable_phase(phase))
    {
        return Err(Error::Denied);
    }
    let published = match audience {
        Audience::Group(_) => db
            .prepare(
                "SELECT 1 FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post
            JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
            WHERE w.run=? AND w.decision='published' AND w.publication IS NOT NULL",
            )?
            .exists([run])?,
        Audience::Scheduled(_) => db
            .prepare(
                "SELECT 1 FROM ch_occurrences WHERE run=? AND outcome IN ('completed','matched')",
            )?
            .exists([run])?,
        Audience::Delegated(_) => db
            .prepare("SELECT 1 FROM ch_handoffs WHERE worker=? AND decision='accepted'")?
            .exists([run])?,
        Audience::Private | Audience::Work(_) => true,
    };
    published.then_some(audience).ok_or(Error::Denied)
}

fn forget_runs(db: &Connection, runs: &[i64]) -> Result<()> {
    live(db)?;
    for &run in runs {
        if work::phase(db, run)?.occupies_slot() {
            return Err(Error::Busy);
        }
        db.execute("DELETE FROM ch_approvals WHERE run=?", [run])?;
        db.execute("DELETE FROM ch_runs WHERE run=?", [run])?;
        work::delete_scoped(db, run)?;
    }
    Ok(())
}
