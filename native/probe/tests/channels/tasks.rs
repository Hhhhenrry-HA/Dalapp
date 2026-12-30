use super::*;

const STEP: i64 = 15 * 60_000;
const DAY: i64 = 86_400_000;
const HOUR: i64 = 3_600_000;
/// First slot of `spec`: 1970-01-01T00:00Z.
const T0: i64 = 0;

fn timing(start: &str, zone: &str, repeat: Repeat) -> Timing {
    Timing {
        start: start.into(),
        zone: zone.into(),
        repeat,
    }
}
fn spec(kind: TaskKind) -> Schedule {
    Schedule {
        instruction: "TASK_SEALED".into(),
        kind,
        timing: timing("1970-01-01T00:00", "UTC", Repeat::Interval { ms: STEP }),
        mode: ApprovalMode::Automatic,
        notice: TaskNotice::All,
    }
}
fn with(timing: Timing) -> Schedule {
    Schedule {
        timing,
        ..spec(TaskKind::Work)
    }
}
/// UTC instant of a Shanghai (UTC+8) wall time.
fn shanghai(y: i64, m: u32, d: u32, h: i64) -> i64 {
    days_from_civil(y, m, d) * DAY + (h - 8) * HOUR
}
fn batch(number: i64, actions: Vec<(TaskAction, Effect)>) -> TaskBatch {
    let mut batch = TaskBatch {
        number,
        calls: vec![],
        receipts: vec![],
    };
    for (i, (action, effect)) in actions.into_iter().enumerate() {
        batch.calls.push(TaskCall {
            id: i.to_string(),
            wire: format!("wire:{i}"),
            action,
        });
        batch.receipts.push(TaskReceipt {
            call: i.to_string(),
            effect,
        });
    }
    batch
}

#[test]
fn restoring_a_plan_never_redirects_it_to_the_chat_model() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    let saved = l.schedule(&l.a, &spec(TaskKind::Work))?;
    h.select_model(k, &l.a, 1, SERVICE, "beta")?;
    assert_eq!(h.plan(k, saved.id)?, saved);
    let mut service = h.services(k)?.pop().unwrap();
    service.revision += 1;
    service.models.retain(|m| m.name == "beta");
    h.register_service(k, &service)?;
    let paused = h.plan(k, saved.id)?;
    assert!(paused.paused && paused.due.is_none());
    assert!(h.confirm_plan(k, &paused, &Fixed, T0).is_err());
    assert!(
        h.resume_plan(k, &paused, Some((SERVICE, "beta", 1)), &Fixed, T0)
            .is_err()
    );
    assert_eq!(h.plan(k, saved.id)?, paused);
    let changed = h.resume_plan(
        k,
        &paused,
        Some((SERVICE, "beta", service.revision)),
        &Fixed,
        T0,
    )?;
    let l = l.reopen()?;
    assert_eq!(l.home.plan(&l.owner, saved.id)?, changed);
    let run = l.claim(&changed, T0)?.run;
    assert_eq!(l.answer(run, "delivered")?.model, "beta");
    Ok(())
}

#[test]
fn a_late_claim_keeps_the_plan_calendar_and_a_repeat_wake_reuses_the_run() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    // E7: first slot 00:00Z, every 15 min, first claimed at 00:07.
    let plan = l.schedule(&l.a, &spec(TaskKind::Work))?;
    assert_eq!(plan.due, Some(0));
    let first = l.claim(&plan, 420_000)?;
    assert!(first.fresh);
    let next = h.plan(k, plan.id)?;
    assert_eq!(next.due, Some(900_000));
    assert_eq!(
        l.claim(&plan, 420_000)?,
        Claim {
            run: first.run,
            fresh: false
        }
    );
    assert!(matches!(l.claim(&next, 420_000), Err(Error::Stale)));
    Ok(())
}

#[test]
fn missed_slots_coalesce_into_one_run_and_the_next_due_stays_on_the_calendar() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    l.automatic(&l.b)?;
    let (h, k) = (&l.home, &l.owner);
    let plan = l.schedule(&l.a, &spec(TaskKind::Work))?;
    let now = 3 * STEP + 1;
    let claim = l.claim(&plan, now)?;
    assert!(claim.fresh);
    let next = h.plan(k, plan.id)?;
    assert_eq!(next.due, Some(4 * STEP));
    assert!(matches!(l.claim(&next, now), Err(Error::Stale)));
    l.answer(claim.run, "DONE")?;
    // A wake exactly on a slot claims that slot; the next one is strictly later.
    let on_slot = l.claim(&next, 4 * STEP)?;
    assert!(on_slot.fresh && on_slot.run != claim.run);
    assert_eq!(h.plan(k, plan.id)?.due, Some(5 * STEP));
    // Days of missed daily slots are still one run, then the next local 08:00.
    let daily = l.schedule(
        &l.b,
        &with(timing("1970-01-01T08:00", "Asia/Shanghai", Repeat::Daily)),
    )?;
    assert!(l.claim(&daily, shanghai(1970, 1, 9, 12))?.fresh);
    assert_eq!(h.plan(k, daily.id)?.due, Some(shanghai(1970, 1, 10, 8)));
    assert_eq!(h.plan_runs(k, daily.id, None, 10)?.len(), 1);
    Ok(())
}

#[test]
fn repeats_below_fifteen_minutes_and_unknown_zones_are_rejected_at_create_and_reschedule()
-> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    let short = timing("1970-01-01T00:00", "UTC", Repeat::Interval { ms: STEP - 1 });
    let nowhere = timing("1970-01-01T00:00", "Mars/Base", Repeat::Daily);
    let bad_day = timing("1970-02-30T00:00", "UTC", Repeat::Daily);
    for bad in [&short, &nowhere, &bad_day] {
        assert!(matches!(
            l.schedule(&l.a, &with(bad.clone())),
            Err(Error::Invalid)
        ));
    }
    let plan = l.schedule(&l.a, &spec(TaskKind::Work))?;
    for bad in [&short, &nowhere, &bad_day] {
        assert!(matches!(
            h.reschedule_plan(k, &plan, bad, &Fixed, 0),
            Err(Error::Invalid)
        ));
    }
    assert_eq!(h.plan(k, plan.id)?, plan);
    let half_hour = timing("1970-01-01T00:01", "UTC", Repeat::Interval { ms: 2 * STEP });
    let moved = h.reschedule_plan(k, &plan, &half_hour, &Fixed, 0)?;
    assert_eq!(
        (moved.due, &moved.timing, moved.revision),
        (Some(60_000), &half_hour, plan.revision + 1)
    );
    assert!(matches!(l.claim(&plan, 60_000), Err(Error::Stale)));
    l.claim(&moved, 60_000 + STEP)?;
    assert_eq!(h.plan(k, plan.id)?.due, Some(60_000 + 2 * STEP));
    Ok(())
}

/// A host that cannot resolve a plan's zone runs the occurrence already due,
/// stops the calendar and tells the owner once; a new timing repairs it.
#[test]
fn a_zone_lost_on_this_host_stops_the_calendar_and_notifies_the_owner_once() -> Result<()> {
    struct UtcOnly;
    impl Zones for UtcOnly {
        fn offset_ms(&self, zone: &str, _: i64) -> Result<i64> {
            if zone == "UTC" {
                Ok(0)
            } else {
                Err(Error::Invalid)
            }
        }
    }
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    let plan = l.schedule(
        &l.a,
        &with(timing("1970-01-01T08:00", "Asia/Shanghai", Repeat::Daily)),
    )?;
    assert!(!plan.zone_lost);
    let claim = h.claim_due(k, &plan, plan.due.unwrap(), &UtcOnly)?;
    assert!(claim.fresh);
    let lost = h.plan(k, plan.id)?;
    assert!(lost.zone_lost && lost.paused && lost.due.is_none());
    let zone = |n: &Notice| matches!(n.kind, NoticeKind::Zone { plan: p, .. } if p == plan.id);
    let first = h.channel_notices(k, false)?;
    assert_eq!(first.iter().filter(|n| zone(n)).count(), 1);
    assert!(!h.channel_notices(k, false)?.iter().any(zone));
    // Resuming on the same calendar is refused here; a new timing repairs it.
    assert!(matches!(
        h.confirm_plan(k, &lost, &UtcOnly, 0),
        Err(Error::Invalid)
    ));
    let utc = timing("1970-01-02T00:00", "UTC", Repeat::Daily);
    let moved = h.reschedule_plan(k, &lost, &utc, &UtcOnly, 0)?;
    assert!(!moved.zone_lost && moved.paused);
    let resumed = h.confirm_plan(k, &moved, &UtcOnly, 0)?;
    assert_eq!(resumed.due, Some(DAY));
    Ok(())
}

/// Claims and completes each due slot in turn; returns the due points seen.
fn walk(l: &Lab, mut plan: Plan, slots: usize) -> Result<Vec<i64>> {
    let mut seen = vec![];
    for _ in 0..slots {
        let due = plan.due.unwrap();
        seen.push(due);
        let run = l.claim(&plan, due)?.run;
        l.answer(run, "DONE")?;
        plan = l.home.plan(&l.owner, plan.id)?;
    }
    seen.push(plan.due.unwrap());
    Ok(seen)
}

#[test]
fn weekly_and_monthly_plans_follow_the_local_calendar() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    l.automatic(&l.b)?;
    // 1970-01-05 was a Monday. Monday and Friday at 09:00 Shanghai.
    let weekly = l.schedule(
        &l.a,
        &with(timing(
            "1970-01-05T09:00",
            "Asia/Shanghai",
            Repeat::Weekly { days: vec![1, 5] },
        )),
    )?;
    assert_eq!(
        walk(&l, weekly, 3)?,
        [(1970, 1, 5), (1970, 1, 9), (1970, 1, 12), (1970, 1, 16)]
            .map(|(y, m, d)| shanghai(y, m, d, 9))
    );
    // Month end follows the anchor: 01-31, 02-28, 03-31, never 03-28.
    let monthly = l.schedule(
        &l.b,
        &with(timing("1970-01-31T08:00", "Asia/Shanghai", Repeat::Monthly)),
    )?;
    assert_eq!(
        walk(&l, monthly, 3)?,
        [(1970, 1, 31), (1970, 2, 28), (1970, 3, 31), (1970, 4, 30)]
            .map(|(y, m, d)| shanghai(y, m, d, 8))
    );
    Ok(())
}

#[test]
fn plan_pages_and_newest_first_runs_are_scoped_to_the_plan() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    l.automatic(&l.b)?;
    let (h, k) = (&l.home, &l.owner);
    let mine = l.schedule(&l.a, &spec(TaskKind::Work))?;
    let other = l.schedule(&l.b, &spec(TaskKind::Work))?;
    let mut runs = vec![];
    let mut plan = mine.clone();
    for _ in 0..3 {
        let run = l.claim(&plan, plan.due.unwrap())?.run;
        l.answer(run, "DONE")?;
        runs.push(run);
        plan = h.plan(k, mine.id)?;
    }
    l.claim(&other, 0)?;
    let ids = |v: Vec<TaskLog>| v.into_iter().map(|t| t.run).collect::<Vec<_>>();
    assert_eq!(ids(h.plan_runs(k, mine.id, None, 2)?), [runs[2], runs[1]]);
    assert_eq!(ids(h.plan_runs(k, mine.id, Some(runs[1]), 2)?), [runs[0]]);
    let page = |after, limit| -> Result<Vec<i64>> {
        Ok(h.plans(k, after, limit)?
            .into_iter()
            .map(|p| p.id)
            .collect())
    };
    assert_eq!(page(0, 1)?, [mine.id]);
    assert_eq!(page(mine.id, 10)?, [other.id]);
    Ok(())
}

#[test]
fn the_general_stop_ends_a_scheduled_run_without_touching_the_calendar() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    let plan = l.schedule(&l.a, &spec(TaskKind::Work))?;
    let run = l.claim(&plan, 0)?.run;
    // The resident's Stop intent checks ownership with this, then stops.
    h.check_run_target(k, run, &l.a)?;
    assert!(h.check_run_target(k, run, &l.b).is_err());
    h.stop(k, run)?;
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Stopped);
    let after = h.plan(k, plan.id)?;
    assert_eq!((after.due, after.paused), (Some(STEP), false));
    assert!(l.claim(&after, STEP)?.fresh);
    Ok(())
}
fn ok() -> Effect {
    Effect::Confirmed("HOST_RECEIPT".into())
}
fn report(n: i64, r: Report) -> TaskBatch {
    batch(n, vec![(TaskAction::Report(r), ok())])
}
fn confirmed(n: i64, goal: &str) -> TaskBatch {
    batch(
        n,
        vec![(
            TaskAction::Review {
                goal: goal.into(),
                criteria: vec!["ORIGINAL_CRITERION".into()],
                state: Review::Verified,
            },
            ok(),
        )],
    )
}

#[test]
fn occurrence_is_atomic_even_when_busy_or_racing_and_manual_does_not_resume_a_pause() -> Result<()>
{
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let spec = spec(TaskKind::Work);
    assert!(matches!(l.schedule(&l.a, &spec), Err(Error::Denied)));
    l.automatic(&l.a)?;
    let plan = l.schedule(&l.a, &spec)?;
    assert!(l.claim(&plan, T0 - 1).is_err());
    let private = l.direct(&l.a, "first")?;
    assert!(matches!(l.claim(&plan, T0 + 50), Err(Error::Busy)));
    assert_eq!(h.plan(k, plan.id)?, plan);
    h.stop(k, private)?;
    let (a, b) = thread::scope(|s| {
        let a = s.spawn(|| l.claim(&plan, T0 + 50));
        let b = l.claim(&plan, T0 + 50);
        (a.join().unwrap(), b)
    });
    let (a, b) = (a?, b?);
    assert_ne!(a.fresh, b.fresh);
    assert_eq!(a.run, b.run);
    assert_eq!(h.plan(k, plan.id)?.due, Some(T0 + STEP));
    let paused = h.pause_plan(k, &h.plan(k, plan.id)?)?;
    let request = l.answer(a.run, "DONE")?;
    assert!(sees(&request, "TASK_SEALED") && !sees(&request, "PRIVATE_A"));
    assert_eq!(h.task_log(k, a.run)?.outcome, TaskOutcome::Completed);
    assert!(l.claim(&paused, T0 + 100).is_err());
    let manual = h.run_plan_now(k, &paused, "once")?;
    assert_eq!(
        h.run_plan_now(k, &paused, "once")?,
        Claim {
            run: manual.run,
            fresh: false
        }
    );
    l.answer(manual.run, "MANUAL")?;
    assert!(h.plan(k, plan.id)?.paused);
    assert!(!h.channel_notices(k, true)?.is_empty());
    assert!(h.channel_notices(k, false)?.is_empty());
    assert!(
        h.history(k, &l.a, "TASK_SEALED", None, 10)?
            .records
            .is_empty()
    );
    h.delete_plan(k, &paused)?;
    assert!(matches!(h.task_log(k, a.run), Err(Error::Missing)));
    Ok(())
}

#[test]
fn writing_after_a_failed_report_requires_an_explicit_repair_result() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let (h, k) = (&l.home, &l.owner);
    let p = l.schedule(&l.a, &spec(TaskKind::Work))?;
    for repaired in [false, true] {
        let current = h.plan(k, p.id)?;
        let run = l.claim(&current, current.due.unwrap())?.run;
        h.record_task_batch(k, run, &report(1, Report::Failed))?;
        h.record_task_batch(k, run, &batch(2, vec![(TaskAction::Write, ok())]))?;
        assert!(h.suspend_task(k, run).is_err());
        if repaired {
            h.record_task_batch(k, run, &report(3, Report::Completed))?;
        }
        l.answer(run, "finished")?;
        assert_eq!(
            h.task_log(k, run)?.outcome,
            if repaired {
                TaskOutcome::Completed
            } else {
                TaskOutcome::Failed
            }
        );
    }
    Ok(())
}

#[test]
fn only_a_later_confirmed_report_can_repair_a_failure_or_change_the_event_baseline() -> Result<()> {
    use TaskOutcome::*;
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let plan = l.schedule(&l.a, &spec(TaskKind::Check))?;
    let matched = || Report::Matched("event-A".into());
    let failure = || (TaskAction::Read, Effect::Failed("unavailable".into()));
    for (batches, outcome, baseline, notify) in [
        (vec![report(1, matched())], Matched, Some("event-A"), true),
        (vec![report(1, matched())], Repeated, Some("event-A"), false),
        (vec![], Failed, Some("event-A"), true),
        (
            vec![batch(
                1,
                vec![failure(), (TaskAction::Report(Report::Clear), ok())],
            )],
            Failed,
            Some("event-A"),
            true,
        ),
        (
            vec![report(1, Report::Failed)],
            Failed,
            Some("event-A"),
            true,
        ),
        (
            vec![batch(1, vec![failure()]), report(2, Report::Clear)],
            Clear,
            None,
            false,
        ),
        (vec![report(1, matched())], Matched, Some("event-A"), true),
    ] {
        let current = h.plan(k, plan.id)?;
        let claim = l.claim(&current, current.due.unwrap())?;
        for b in batches {
            h.record_task_batch(k, claim.run, &b)?;
        }
        l.answer(claim.run, "TEXT_CANNOT_CHANGE_OUTCOME")?;
        assert_eq!(h.task_log(k, claim.run)?.outcome, outcome);
        assert_eq!(h.plan(k, plan.id)?.baseline.as_deref(), baseline);
        let notices = h.channel_notices(k, false)?;
        assert_eq!(notices.len(), usize::from(notify));
        if notify {
            assert!(matches!(&notices[0].kind,NoticeKind::Task{outcome:seen,..} if *seen==outcome));
        }
        assert!(h.channel_notices(k, false)?.is_empty());
    }
    Ok(())
}

#[test]
fn only_one_window_can_resume_a_complete_bound_batch_and_verification_is_not_write_permission()
-> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let p = l.schedule(&l.a, &spec(TaskKind::Work))?;
    let run = l.claim(&p, T0)?.run;
    assert!(l.home.suspend_task(&l.owner, run).is_err());
    let mut invalid = batch(1, vec![(TaskAction::Read, ok()), (TaskAction::Read, ok())]);
    invalid.calls[1].wire = invalid.calls[0].wire.clone();
    assert!(l.home.record_task_batch(&l.owner, run, &invalid).is_err());
    invalid.calls[1].wire = "other".into();
    invalid.receipts.pop();
    assert!(l.home.record_task_batch(&l.owner, run, &invalid).is_err());
    let b = confirmed(1, "ORIGINAL_TARGET");
    l.home.record_task_batch(&l.owner, run, &b)?;
    l.home.record_task_batch(&l.owner, run, &b)?;
    assert!(matches!(
        l.home
            .record_task_batch(&l.owner, run, &confirmed(1, "changed")),
        Err(Error::Conflict)
    ));
    let cursor = l.home.suspend_task(&l.owner, run)?;
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert_eq!(h.task_log(k, run)?.cursor, Some(cursor.clone()));
    assert!(matches!(l.direct(&l.a, "blocked"), Err(Error::Busy)));
    let mut wrong = cursor.clone();
    wrong.digest.push('0');
    assert!(h.resume_task(k, &wrong).is_err());
    assert_eq!(h.resume_task(k, &cursor)?, run);
    assert!(h.resume_task(k, &cursor).is_err());
    assert!(h.suspend_task(k, run).is_err());
    assert!(
        h.record_task_batch(k, run, &confirmed(2, "CHANGED_TARGET"))
            .is_err()
    );
    assert!(
        h.record_task_batch(k, run, &batch(2, vec![(TaskAction::Write, ok())]))
            .is_err()
    );
    h.record_task_batch(k, run, &report(2, Report::Completed))?;
    let request = l.answer(run, "SAFE")?;
    assert!(sees(&request, "ORIGINAL_TARGET") && sees(&request, "ORIGINAL_CRITERION"));
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Completed);
    assert_eq!(h.channel_notices(k, false)?.len(), 1);
    Ok(())
}

#[test]
fn mode_and_service_revisions_invalidate_old_approval_and_suspended_work_without_widening_permission()
-> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let mut input = spec(TaskKind::Work);
    input.mode = ApprovalMode::Ask;
    let p = l.schedule(&l.a, &input)?;
    let run = l.claim(&p, T0)?.run;
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Approval);
    let ticket = h.channel_approvals(k)?.pop().unwrap().ticket;
    assert!(h.suspend_task(k, run).is_err());
    l.automatic(&l.a)?;
    h.set_channel_mode(k, &l.a, h.composer(k, &l.a)?.policy, ApprovalMode::Ask)?;
    assert!(h.decide_channel(k, &ticket, true).is_err());
    h.stop(k, run)?;
    let stale = h.plan(k, p.id)?;
    assert!(stale.paused && stale.needs_confirmation);
    let current = h.confirm_plan(k, &stale, &Fixed, T0 + 50)?;
    assert_eq!(current.mode, ApprovalMode::Ask);
    let denied = l.claim(&current, current.due.unwrap())?.run;
    l.approve(denied, false)?;
    assert_eq!(h.task_log(k, denied)?.outcome, TaskOutcome::Denied);
    assert!(h.operations(k, denied)?.is_empty());
    let next = h.plan(k, p.id)?;
    let accepted = l.claim(&next, next.due.unwrap())?.run;
    l.approve(accepted, true)?;
    h.record_task_batch(k, accepted, &batch(1, vec![(TaskAction::Read, ok())]))?;
    let cursor = h.suspend_task(k, accepted)?;
    // A suspended batch still holds the lane: the owner's switch waits (K1),
    // while a service revision change still invalidates the batch.
    assert!(matches!(
        h.select_model(k, &l.a, 1, SERVICE, "beta"),
        Err(dalapp_kernel::Error::Busy)
    ));
    let mut service = h.services(k)?.pop().unwrap();
    service.revision = 2;
    h.register_service(k, &service)?;
    assert!(h.resume_task(k, &cursor).is_err());
    let l = l.reopen()?;
    assert_eq!(
        l.home.task_log(&l.owner, accepted)?.outcome,
        TaskOutcome::Interrupted
    );
    assert!(l.home.plan(&l.owner, p.id)?.needs_confirmation);
    Ok(())
}

#[test]
fn verified_task_cannot_write_products_and_regrant_cannot_reactivate_a_suspended_batch()
-> Result<()> {
    use dalapp_kernel::{
        chat::Tools,
        resources::{Access, Audience, Item, Kind, ResourceHost, Resources},
    };
    struct Offline;
    impl ResourceHost for Offline {
        fn available(&self, item: &Item) -> bool {
            item.kind == Kind::Image
        }
    }
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let resources = Resources::new(h, k, &Offline);
    let project = resources.create(Kind::Project, Some(&l.a), "outputs", "")?;
    resources.create(Kind::Image, Some(&l.a), "local", "offline")?;
    let plan = l.schedule(&l.a, &spec(TaskKind::Work))?;
    let run = l.claim(&plan, T0)?.run;
    resources.route(&l.a, run, Audience::Scheduled(plan.id))?;
    let can_draw = || -> Result<bool> {
        Ok(resources
            .catalog(&l.a, run)?
            .iter()
            .any(|s| s.name == "generate_image"))
    };
    assert!(can_draw()?);
    let cut = confirmed(1, "target");
    h.record_task_batch(k, run, &cut)?;
    assert!(!can_draw()?);
    let cursor = h.suspend_task(k, run)?;
    resources.grant(&l.a, &project.id, Access::None)?;
    resources.grant(&l.a, &project.id, Access::Write)?;
    h.record_task_batch(k, run, &cut)?;
    assert!(matches!(h.resume_task(k, &cursor), Err(Error::Stale)));
    let l = l.reopen()?;
    assert_eq!(
        l.home.task_log(&l.owner, run)?.outcome,
        TaskOutcome::Interrupted
    );
    Ok(())
}

#[test]
fn unknown_effect_is_not_a_miss_or_a_safe_cursor_even_after_restart() -> Result<()> {
    let l = Lab::new()?;
    l.automatic(&l.a)?;
    let p = l.schedule(&l.a, &spec(TaskKind::Check))?;
    let run = l.claim(&p, T0)?.run;
    let unknown = batch(
        1,
        vec![
            (TaskAction::Read, Effect::Unknown),
            (TaskAction::Write, Effect::Unknown),
        ],
    );
    l.home.record_task_batch(&l.owner, run, &unknown)?;
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Unknown);
    assert!(h.suspend_task(k, run).is_err());
    assert!(
        h.record_task_batch(k, run, &report(2, Report::Clear))
            .is_err()
    );
    assert!(matches!(l.direct(&l.a, "must wait"), Err(Error::Busy)));
    let operations = h.operations(k, run)?;
    assert_eq!(operations.len(), 2);
    for op in operations {
        h.reconcile_operation(k, run, &op.id, "checked outside")?;
    }
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Interrupted);
    assert_eq!(l.claim(&p, T0 + 20)?, Claim { run, fresh: false });
    Ok(())
}

// Losing a reminder or replaying a release check after restart is invisible to
// the owner. An old notification must never acknowledge the next occurrence.
#[test]
fn clock_receipts_survive_restart_but_a_read_in_flight_is_not_repeated() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let mut edit = PlanEdit {
        previous: None,
        title: "服药".into(),
        instruction: "早餐后".into(),
        timing: spec(TaskKind::Work).timing,
        notice: TaskNotice::All,
        assignment: Assignment::Reminder,
    };
    let id = h.save_plan(k, &edit, &Fixed, T0)?;
    assert_eq!(h.tick_timers(k, T0, &Fixed)?, Some(STEP));
    assert_eq!(h.tick_timers(k, T0, &Fixed)?, Some(STEP));
    let first = h.task_signals(k, false)?;
    assert_eq!(first.alerts.len(), 1);
    assert!(matches!(first.alerts[0].kind, AlertType::Reminder));
    assert!(h.ready(k, 10)?.is_empty());

    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    let hit = h.task_entry(k, first.alerts[0].link)?;
    assert!(hit.assistant.is_none() && hit.run.is_none());
    assert_eq!(hit.instruction, "早餐后");
    assert_eq!(h.tick_timers(k, STEP, &Fixed)?, Some(STEP * 2));
    h.shown_task_alerts(k, false, &first.alerts)?;
    let next = h.task_signals(k, true)?;
    assert_eq!(next.alerts.len(), 1);
    assert!(next.alerts[0].link != first.alerts[0].link);
    h.shown_task_alerts(k, true, &next.alerts)?;
    assert!(h.task_signals(k, false)?.alerts.is_empty());

    edit.previous = Some(PlanStamp { id, revision: 1 });
    edit.assignment = Assignment::Release;
    edit.instruction = "owner/..".into();
    assert!(matches!(
        h.save_plan(k, &edit, &Fixed, STEP),
        Err(Error::Invalid)
    ));
    edit.instruction = "owner/demo".into();
    assert_eq!(h.save_plan(k, &edit, &Fixed, STEP + 1)?, id);
    assert!(matches!(
        h.save_plan(k, &edit, &Fixed, STEP + 1),
        Err(Error::Stale)
    ));
    let stamp = PlanStamp { id, revision: 2 };
    let read = |request: &str| {
        h.change_timer(
            k,
            &stamp,
            ClockChange::Run {
                request: request.into(),
            },
            &Fixed,
            STEP + 1,
        )
    };
    let baseline = read("first")?.unwrap();
    assert_eq!(read("first")?, Some(baseline));
    assert_eq!(h.next_release(k)?.unwrap().id, baseline);
    assert!(h.next_release(k)?.is_none());
    h.record_release(k, baseline, Ok("v1"))?;
    assert!(h.task_signals(k, false)?.alerts.is_empty());
    let same = read("same")?.unwrap();
    assert_eq!(h.next_release(k)?.unwrap().id, same);
    h.record_release(k, same, Ok("v1"))?;
    assert!(h.task_signals(k, false)?.alerts.is_empty());
    let updated = read("changed")?.unwrap();
    assert_eq!(h.next_release(k)?.unwrap().id, updated);
    h.record_release(k, updated, Ok("v2"))?;
    let changes = h.task_signals(k, false)?;
    assert!(matches!(changes.alerts[0].kind, AlertType::Change));
    h.shown_task_alerts(k, false, &changes.alerts)?;
    let interrupted = read("working")?.unwrap();
    assert_eq!(h.next_release(k)?.unwrap().id, interrupted);
    assert!(matches!(
        h.change_timer(k, &stamp, ClockChange::Delete, &Fixed, STEP + 2),
        Err(Error::Busy)
    ));
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert!(h.next_release(k)?.is_none());
    assert!(matches!(
        h.task_signals(k, false)?.alerts[0].kind,
        AlertType::Failure
    ));
    assert!(h.task_entries(k, true, None, 3)?.entries.is_empty());
    assert_eq!(
        h.task_entries(k, false, None, 1)?.entries[0].clock,
        Some(interrupted)
    );
    h.change_timer(k, &stamp, ClockChange::Delete, &Fixed, STEP + 2)?;
    assert!(matches!(
        h.task_entry(k, first.alerts[0].link),
        Err(Error::Missing)
    ));
    assert!(h.task_signals(k, false)?.alerts.is_empty());
    Ok(())
}
