use super::*;

fn source(l: &Lab) -> Result<i64> {
    let source = l.direct(&l.a, "original")?;
    l.answer(source, "SENDER_PRIVATE")?;
    Ok(source)
}

#[test]
fn deleting_a_worker_keeps_the_issuers_receipt_and_the_other_friends() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let group = h.create_group(k, "project", &[l.a.clone(), l.b.clone()], false)?;
    let source = source(&l)?;
    let handoff = h.delegate(k, source, &l.b, "prepare", "PUBLIC_REQUEST", false)?;
    let remove = || h.delete_contact(k, &l.b, "小林", h.composer(k, &l.b)?.history_epoch);
    assert!(matches!(remove(), Err(Error::Busy)));
    let worker = l.approve(source, true)?.unwrap();
    assert!(matches!(remove(), Err(Error::Busy)));
    l.answer(worker, "FINAL_RECEIPT")?;
    let before = h.composer(k, &l.b)?.history_epoch;
    let personal = l.direct(&l.b, "PERSONAL")?;
    l.answer(personal, "PRIVATE_NOTE")?;
    assert!(matches!(
        h.delete_contact(k, &l.b, "小林", before),
        Err(Error::Stale)
    ));
    remove()?;
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert!(h.composer(k, &l.b).is_err());
    assert!(h.history(k, &l.b, "PRIVATE_NOTE", None, 8).is_err());
    assert!(
        !h.inbox(k)?
            .iter()
            .any(|entry| entry.address == l.b.assistant)
    );
    assert_eq!(
        h.handoff(k, &l.a, handoff.id)?.answer.as_deref(),
        Some("FINAL_RECEIPT")
    );
    assert_eq!(h.history(k, &l.a, "original", None, 8)?.records.len(), 1);
    h.composer(k, &l.c)?;
    assert!(matches!(
        h.post_to_group(k, &group, "old", "read", &[]),
        Err(Error::Stale)
    ));
    let group = h.group(k, group.id)?;
    h.post_to_group(k, &group, "later", "read", std::slice::from_ref(&l.a))?;
    assert!(
        h.post_to_group(k, &group, "gone", "read", std::slice::from_ref(&l.b))
            .is_err()
    );
    Ok(())
}

#[test]
fn receipt_before_dispatch_uses_the_workers_own_model_and_only_the_issuer_can_collect() -> Result<()>
{
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let source = source(&l)?;
    let first = h.delegate(k, source, &l.b, "one", "DELEGATED", true)?;
    assert_eq!(first.status, HandoffStatus::Pending);
    assert!(first.worker.is_none());
    assert!(matches!(
        h.delegate(k, source, &l.b, "one", "different", true),
        Err(Error::Conflict)
    ));
    let busy = l.direct(&l.b, "busy")?;
    assert!(matches!(l.approve(source, true), Err(Error::Busy)));
    h.stop(k, busy)?;
    let worker = l.approve(source, true)?.unwrap();
    assert_eq!(
        h.delegate(k, source, &l.b, "one", "DELEGATED", true)?
            .worker,
        Some(worker)
    );
    assert!(matches!(
        h.delegate(k, worker, &l.c, "nested", "not allowed", true),
        Err(Error::Denied)
    ));
    assert!(matches!(h.handoff(k, &l.c, first.id), Err(Error::Denied)));
    assert!(matches!(h.claim_followup(k, source), Err(Error::Busy)));
    let input = l.answer(worker, "RETURNED")?;
    assert_eq!(input.model, "beta");
    assert!(!sees(&input, "PRIVATE") && !sees(&input, "original") && sees(&input, "DELEGATED"));
    assert_eq!(
        h.handoff(k, &l.a, first.id)?.answer.as_deref(),
        Some("RETURNED")
    );
    assert!(
        h.history(k, &l.b, "DELEGATED", None, 10)?
            .records
            .is_empty()
    );
    let notices = h.channel_notices(k, false)?;
    assert_eq!(
        notices
            .iter()
            .filter(|n| matches!(n.kind,NoticeKind::Return{receipt,..} if receipt==first.id))
            .count(),
        1
    );
    assert!(h.channel_notices(k, false)?.is_empty());
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert_eq!(
        h.delegate(k, source, &l.b, "one", "DELEGATED", true)?
            .worker,
        Some(worker)
    );
    assert_eq!(h.operations(k, worker)?.len(), 1);
    // Both addresses must lead to the original work after reopen. The owner
    // may continue there, but that must never rewrite the issuer's receipt.
    let shared = h.work_page(k, &l.a, worker, None, 8)?;
    assert_eq!(shared.work.assistant, l.b.assistant);
    assert!(h.turn_progress(k, &l.a, worker, Some(worker)).is_err());
    assert_eq!(
        h.turn_progress(k, &l.b, worker, Some(worker))?.phase,
        Phase::Answered
    );
    let extra = WorkSubmission {
        id: worker,
        expected: worker,
        selection: shared.selection,
        policy: shared.policy,
        request: "more".into(),
        text: "owner followup".into(),
        compaction: dalapp_kernel::chat::CompactionChoice {
            percent: -1,
            record: None,
        },
    };
    let later = h.continue_work(k, &l.b, &extra, &[(SERVICE, 1)])?;
    assert_eq!(h.continue_work(k, &l.b, &extra, &[(SERVICE, 1)])?, later);
    let continued = l.answer(later, "supplement")?;
    assert!(
        sees(&continued, "DELEGATED")
            && sees(&continued, "RETURNED")
            && !sees(&continued, "PRIVATE")
    );
    for who in [&l.a, &l.b] {
        let page = h.work_page(k, who, worker, None, 8)?;
        assert_eq!(page.work.run, later);
        assert_eq!(page.turns.len(), 2);
    }
    assert_eq!(
        h.handoff(k, &l.a, first.id)?.answer.as_deref(),
        Some("RETURNED")
    );
    assert!(h.claim_followup(k, source).is_err());
    // The owner's later turn has its own notification in the original
    // thread. It must never issue another return to the delegating assistant.
    let notices = h.channel_notices(k, false)?;
    assert_eq!(notices.len(), 1);
    assert_eq!(notices[0].run, later);
    assert_eq!(notices[0].kind, NoticeKind::Work { thread: worker });
    assert!(notices[0].system);
    assert!(h.channel_notices(k, false)?.is_empty());
    h.delete_handoffs(k, source)?;
    assert!(h.handoff(k, &l.a, first.id).is_err());
    assert!(h.work_page(k, &l.b, worker, None, 8).is_err());
    assert!(h.search_work(k, &l.b, "supplement", None, 8)?.is_empty());
    assert!(h.history(k, &l.a, "original", None, 10)?.records.len() == 1);
    Ok(())
}

#[test]
fn followup_waits_for_the_whole_group_and_idle_issuer_then_claims_once() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let source = source(&l)?;
    let b = h.delegate(k, source, &l.b, "same:1", "same", true)?;
    let c = h.delegate(k, source, &l.c, "same:2", "same", true)?;
    assert_ne!(b.worker, c.worker);
    l.answer(b.worker.unwrap(), "B_RESULT")?;
    assert!(matches!(h.claim_followup(k, source), Err(Error::Busy)));
    h.stop(k, c.worker.unwrap())?;
    let busy = l.direct(&l.a, "later private")?;
    assert!(matches!(h.claim_followup(k, source), Err(Error::Busy)));
    h.stop(k, busy)?;
    let run = h.claim_followup(k, source)?;
    assert!(h.claim_followup(k, source).is_err());
    assert_eq!(h.cancel_followups(k, &l.a)?, 0);
    let request = l.answer(run, "FOLLOW_RESULT")?;
    assert!(sees(&request, "B_RESULT") && sees(&request, "question:original"));
    assert!(!sees(&request, "PRIVATE_") && !sees(&request, "later private"));
    assert_eq!(
        h.followup(k, &l.a, source)?.answer.as_deref(),
        Some("FOLLOW_RESULT")
    );
    assert!(h.followup(k, &l.b, source).is_err());
    assert!(h.delegate(k, source, &l.c, "extra", "new", true).is_err());
    h.delete_handoffs(k, source)?;
    assert!(h.followup(k, &l.a, source).is_err());
    Ok(())
}

#[test]
fn cancel_wakeup_is_not_withdrawal_and_reauthorization_never_restores_an_old_followup() -> Result<()>
{
    for cancel in [true, false] {
        let l = Lab::new()?;
        let (h, k) = (&l.home, &l.owner);
        l.automatic(&l.a)?;
        let source = source(&l)?;
        let card = h.delegate(k, source, &l.b, "work", "task", true)?;
        if cancel {
            assert_eq!(h.cancel_followups(k, &l.a)?, 1);
        } else {
            h.allow_writes(k, &l.a, false)?;
            h.allow_writes(k, &l.a, true)?;
        }
        let run = card.worker.unwrap();
        assert_eq!(h.status(k, run)?.phase, Phase::Accepted);
        l.answer(run, "STILL_DELIVERED")?;
        assert!(h.claim_followup(k, source).is_err());
        assert_eq!(
            h.handoff(k, &l.a, card.id)?.answer.as_deref(),
            Some("STILL_DELIVERED")
        );
        if cancel {
            let fresh = h.delegate(k, source, &l.c, "new", "another", true)?;
            l.answer(fresh.worker.unwrap(), "FRESH_RESULT")?;
            let next = l.answer(h.claim_followup(k, source)?, "checked")?;
            assert!(sees(&next, "FRESH_RESULT") && !sees(&next, "STILL_DELIVERED"));
        }
    }
    Ok(())
}

#[test]
fn rejection_restart_and_withdrawal_never_launch_or_redispatch_a_delegate() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let source = source(&l)?;
    let first = h.delegate(k, source, &l.b, "reject", "work", true)?;
    l.approve(source, false)?;
    assert_eq!(h.handoff(k, &l.a, first.id)?.status, HandoffStatus::Denied);
    assert!(h.handoff(k, &l.a, first.id)?.worker.is_none());
    let second = h.delegate(k, source, &l.b, "withdraw", "work", true)?;
    let run = l.approve(source, true)?.unwrap();
    h.revoke_handoff(k, &l.a, second.id)?;
    assert_eq!(h.status(k, run)?.phase, Phase::Stopped);
    assert!(matches!(
        h.revoke_handoff(k, &l.a, second.id),
        Err(Error::Stale)
    ));
    let open = h.delegate(k, source, &l.b, "open", "work", true)?;
    let run = l.approve(source, true)?.unwrap();
    let pending = h.delegate(k, source, &l.c, "pending", "work", true)?;
    let ticket = h.channel_approvals(k)?.pop().unwrap().ticket;
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    assert!(h.decide_channel(k, &ticket, true).is_err());
    assert_eq!(
        h.handoff(k, &l.a, pending.id)?.status,
        HandoffStatus::Expired
    );
    assert_eq!(
        h.handoff(k, &l.a, open.id)?.status,
        HandoffStatus::Worker(Phase::Interrupted)
    );
    assert_eq!(
        h.delegate(k, source, &l.b, "open", "work", true)?.worker,
        Some(run)
    );
    assert!(h.operations(k, run)?.is_empty());
    Ok(())
}

#[test]
fn withdrawing_one_handoff_keeps_the_followup_for_the_others() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let source = source(&l)?;
    let kept = h.delegate(k, source, &l.b, "kept", "KEPT_TASK", true)?;
    let gone = h.delegate(k, source, &l.c, "gone", "GONE_TASK", true)?;
    assert!(matches!(
        h.revoke_handoff(k, &l.b, gone.id),
        Err(Error::Denied)
    ));
    h.revoke_handoff(k, &l.a, gone.id)?;
    assert_eq!(h.status(k, gone.worker.unwrap())?.phase, Phase::Stopped);
    assert_eq!(h.status(k, kept.worker.unwrap())?.phase, Phase::Accepted);
    assert_eq!(h.waiting_sources(k, 0)?, [source]);
    l.answer(kept.worker.unwrap(), "KEPT_RESULT")?;
    let cards = h.handoffs(k, &l.a, source)?;
    assert_eq!(
        cards.iter().map(|c| c.status).collect::<Vec<_>>(),
        [
            HandoffStatus::Worker(Phase::Answered),
            HandoffStatus::Revoked
        ]
    );
    let next = l.answer(h.claim_followup(k, source)?, "done")?;
    assert!(sees(&next, "KEPT_RESULT"));
    // Withdrawing the last followed handoff also ends the wait.
    let other = l.direct(&l.a, "second")?;
    l.answer(other, "x")?;
    let only = h.delegate(k, other, &l.b, "only", "task", true)?;
    h.revoke_handoff(k, &l.a, only.id)?;
    assert!(h.waiting_sources(k, 0)?.is_empty());
    Ok(())
}
