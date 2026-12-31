//! Long-chat projection: old agreements and the latest progress survive a short
//! window, the request fits, and the original transcript stays searchable.
use dalapp_kernel::{Credential, Error, Home, Phase, Receipt, Result, Submission, Target, chat::*};
use std::{
    cell::{Cell, RefCell},
    path::Path,
};

const RESERVE: usize = 128;
const RULE: &str = "RULE_SECOND_171";
const FIRST: &str = "REPLY_FIRST_839";
const LATEST: &str = "REPLY_LATEST_228";
const WINDOW: usize = 16384;
const INSTALLED: &[(&str, i64)] = &[("local", 1)];

fn setup(dir: &Path, window: usize) -> Result<(Home, Credential, Target)> {
    let key = Credential::issue()?;
    let h = Home::create(&dir.join("home"), &key)?;
    let t = h.add_assistant(&key, "chat", &[], "original")?;
    h.register_service(
        &key,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "a".into(),
                window,
                reserve: RESERVE,
                tools: false,
                reasoning: false,
                ..Preset::default()
            }],
        },
    )?;
    h.select_model(&key, &t, 0, "local", "a")?;
    Ok((h, key, t))
}

struct Model<F>(F);
impl<F: Fn(&Request) -> Result<Turn>> ChatModel for Model<F> {
    fn generate(
        &self,
        _: &str,
        request: &Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        (self.0)(request)
    }
}

/// Ask `text` and answer `reply`; returns the request the model received.
fn turn(
    h: &Home,
    k: &Credential,
    t: &Target,
    id: &str,
    text: &str,
    reply: &str,
) -> Result<Request> {
    let Receipt::Admitted { run } = h.submit(
        k,
        &Submission {
            target: t.clone(),
            request: id.into(),
            text: text.into(),
            base: None,
        },
    )?
    else {
        return Err(Error::Denied);
    };
    let seen = RefCell::new(None);
    let model = Model(|req: &Request| {
        seen.replace(Some(req.clone()));
        Ok(Turn {
            text: reply.into(),
            receipt: "ok".into(),
            reasoning: None,
            calls: vec![],
        })
    });
    let outcome = h.converse(run, &Runtime::new("local", &model));
    assert!(
        h.operations(k, run)?.len() <= 1,
        "a single model operation per turn"
    );
    if matches!(outcome, Err(Error::Budget)) {
        assert!(h.status(k, run)?.over_budget);
        assert!(seen.borrow().is_none());
    }
    outcome.map(|phase| assert_eq!(phase, Phase::Answered))?;
    seen.into_inner().ok_or(Error::Missing)
}

fn observed(h: &Home, k: &Credential, t: &Target) -> Result<Seen> {
    let page = h.timeline(k, t, "", None, 1)?;
    Ok(Seen {
        selection: page.selection,
        policy: page.policy,
        history: page.revision,
        compaction: Some(CompactionChoice {
            percent: 70,
            record: None,
        }),
    })
}

fn manual(
    h: &Home,
    k: &Credential,
    t: &Target,
    key: &str,
    writer: &dyn ChatModel,
) -> Result<Phase> {
    let run = h.compact_private(k, t, key, &observed(h, k, t)?, INSTALLED, false)?;
    h.converse(run, &Runtime::new("local", writer))
}

fn answer(text: &str) -> Turn {
    Turn {
        text: text.into(),
        calls: vec![],
        reasoning: None,
        receipt: "verified".into(),
    }
}

fn wire(req: &Request) -> String {
    serde_json::to_string(req).unwrap()
}

// A gateway can return reasoning even without a preset switch. Losing the
// completed reply here would make the owner pay for the same question twice.
#[test]
fn unsolicited_reasoning_keeps_the_answer_and_its_usage_on_reopen() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    let Receipt::Admitted { run } = h.submit(
        &k,
        &Submission {
            target: t.clone(),
            request: "once".into(),
            text: RULE.into(),
            base: None,
        },
    )?
    else {
        return Err(Error::Denied);
    };
    let sends = Cell::new(0);
    let model = dalapp_probe::openai::ChatCompletions::new(|_, _| {
        sends.set(sends.get() + 1);
        Ok(concat!(
            "data: {\"id\":\"r\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"思考\"}}]}\n\n",
            "data: {\"id\":\"r\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"答复\"},\"finish_reason\":\"stop\"}]}\n\n",
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":30,\"completion_tokens\":4}}\n\n",
            "data: [DONE]\n\n"
        ).as_bytes())
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model))?,
        Phase::Answered
    );
    assert_eq!(sends.get(), 1);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert_eq!(h.operations(&k, run)?.len(), 1);
    assert_eq!(
        h.status(&k, run)?.usage.and_then(|u| u.counts.output),
        Some(4)
    );
    let page = h.timeline(&k, &t, "", None, 1)?;
    assert!(matches!(&page.turns[0].lines[1].message,
        Message::Assistant{text, reasoning:Some(why), ..} if text == "答复" && why == "思考"));
    Ok(())
}

// Selecting a single line must not upload the rest of the thread. A lost
// receipt and an already paid translation must both survive a restart.
#[test]
fn translation_is_one_line_only_and_never_replays_a_paid_or_uncertain_step() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    turn(&h, &k, &t, "source", RULE, FIRST)?;
    let selected = h.model_selection(&k, &t)?.1.ok_or(Error::Missing)?;
    let page = h.timeline(&k, &t, "", None, 1)?;
    let line = |key: &str| Translate {
        seq: page.turns[0].seq,
        version: page.turns[0].version,
        selection: selected.revision,
        line: key.into(),
    };
    let calls = Cell::new(0);
    let translator = Model(|req: &Request| {
        calls.set(calls.get() + 1);
        assert!(req.tools.is_empty());
        if calls.get() == 1 {
            assert_eq!(req.messages, vec![Message::User(FIRST.into())]);
            Ok(answer("only-local-translation"))
        } else {
            assert_eq!(req.messages, vec![Message::User(RULE.into())]);
            Err(Error::Unconfirmed)
        }
    });
    for key in ["answer", "question"] {
        h.translate_message(&k, &t, &line(key), &selected, 1, &translator, &|| false)?;
    }
    h.clear_diagnostics(&k)?;
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    for key in ["question", "answer"] {
        h.translate_message(&k, &t, &line(key), &selected, 1, &translator, &|| false)?;
    }
    assert_eq!(calls.get(), 2);
    let open = serde_json::to_value(h.timeline(&k, &t, "", None, 1)?).unwrap();
    let lines = &open["turns"][0]["lines"];
    assert_eq!(lines[0]["translation"]["outcome"], "unknown");
    assert_eq!(lines[1]["translation"]["text"], "only-local-translation");
    let req = turn(&h, &k, &t, "next", LATEST, "next-answer")?;
    assert!(!wire(&req).contains("only-local-translation"));
    Ok(())
}

// A full request must fit the chosen input budget; an oversized owner-only
// request must never be charged, and cannot erase an earlier agreement.
#[test]
fn wide_window_sends_originals_and_an_oversized_request_never_dispatches() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    turn(&h, &k, &t, "q1", RULE, FIRST)?;
    let req = turn(&h, &k, &t, "q2", "recent", LATEST)?;
    assert!(req.messages.contains(&Message::User(RULE.into())));
    assert!(
        req.messages
            .iter()
            .any(|m| matches!(m, Message::Assistant{text,..} if text==FIRST))
    );
    assert!(
        !req.messages
            .iter()
            .any(|m| matches!(m, Message::Summary(_)))
    );
    assert!(matches!(
        turn(&h, &k, &t, "overflow", &"x".repeat(WINDOW), "never"),
        Err(Error::Budget)
    ));
    assert_eq!(
        h.history(&k, &t, RULE, None, 1)?.records[0]
            .answer
            .as_deref(),
        Some(FIRST)
    );
    Ok(())
}

// A single old reply can already exceed the entire next input. Split it
// across requests without replaying chunks or losing the original on disk.
#[test]
fn oversized_private_tail_can_be_shortened_and_reopened() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    let original = format!("first-fragment{}last-fragment", "甲".repeat(7200));
    turn(&h, &k, &t, "old", "keep-owner", &original)?;
    let fragments = RefCell::new(Vec::new());
    let writer = Model(|req: &Request| {
        let wire = wire(req);
        assert!(!wire.contains("keep-owner"));
        fragments.borrow_mut().push(wire);
        Ok(answer("saved digest"))
    });
    let run = h.compact_private(&k, &t, "fold", &observed(&h, &k, &t)?, INSTALLED, true)?;
    assert_eq!(
        h.converse(run, &Runtime::new("local", &writer))?,
        Phase::Compacted
    );
    let all = fragments.into_inner();
    assert!(all.len() > 1);
    assert_eq!(
        all.iter().filter(|s| s.contains("first-fragment")).count(),
        1
    );
    assert_eq!(
        all.iter().filter(|s| s.contains("last-fragment")).count(),
        1
    );
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert_eq!(
        h.history(&k, &t, "keep-owner", None, 1)?.records[0]
            .answer
            .as_deref(),
        Some(original.as_str())
    );
    let next = turn(&h, &k, &t, "new", "continue", "ok")?;
    assert!(wire(&next).contains("saved digest"));
    assert!(!wire(&next).contains("last-fragment"));
    assert!(next.messages.contains(&Message::User("keep-owner".into())));
    Ok(())
}

// Archive old records once. Rechecking the complete request may require
// another pass, but paying to send that first raw prefix twice loses money.
#[test]
fn automatic_compaction_carries_notes_forward_without_resending_the_older_records() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    let rule = format!("{} {RULE} {}", "x".repeat(4200), "z".repeat(4200));
    turn(&h, &k, &t, "q1", &rule, FIRST)?;
    let first = h.history(&k, &t, RULE, None, 1)?.records[0].seq;
    turn(
        &h,
        &k,
        &t,
        "q2",
        "recent",
        &format!("{LATEST}{}", "y".repeat(2700)),
    )?;
    let owner = format!("current-owner-{}", "w".repeat(1400));
    let input = Submission {
        target: t.clone(),
        request: "q3".into(),
        text: owner.clone(),
        base: None,
    };
    let Receipt::Admitted { run } =
        h.submit_conversation(&k, &input, INSTALLED, observed(&h, &k, &t)?)?
    else {
        return Err(Error::Denied);
    };
    let calls = Cell::new(0);
    let model = Model(|req: &Request| {
        let raw = wire(req);
        assert!(raw.len() <= WINDOW - RESERVE);
        let n = calls.get();
        calls.set(n + 1);
        match n {
            0 => {
                assert!(
                    raw.contains(&format!("#{first} "))
                        && raw.contains(RULE)
                        && raw.contains(FIRST)
                );
                assert!(!raw.contains(LATEST) && !raw.contains(&owner));
                Ok(answer("record-one"))
            }
            1 => {
                assert!(!raw.contains(RULE) && !raw.contains(FIRST) && !raw.contains(&owner));
                assert!(raw.contains(LATEST) && raw.contains("record-one"));
                Ok(answer("record-one and record-two"))
            }
            2 => {
                assert!(raw.contains("record-one and record-two"));
                assert_eq!(req.messages.last(), Some(&Message::User(owner.clone())));
                Ok(answer("done"))
            }
            _ => panic!("duplicate provider request"),
        }
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model))?,
        Phase::Answered
    );
    assert_eq!(calls.get(), 3);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let next = turn(&h, &k, &t, "q4", "next", "done")?;
    assert!(wire(&next).contains("record-one and record-two"));
    assert_eq!(h.history(&k, &t, RULE, None, 1)?.records[0].question, rule);
    Ok(())
}

// Editing the last question must invalidate its answer, not the prior
// checkpoint. The pin and latest owner text must never reach the writer.
#[test]
fn manual_tail_checkpoint_rewinds_after_edit_and_topics_fence_pins() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    turn(&h, &k, &t, "p", "old-pin", "pinned-answer")?;
    let pinned = h.history(&k, &t, "old-pin", None, 1)?;
    h.pin_history(&k, &t, pinned.records[0].seq, pinned.revision, true)?;
    turn(&h, &k, &t, "a", "before-tail", &"a".repeat(4000))?;
    turn(
        &h,
        &k,
        &t,
        "b",
        "latest-owner",
        &format!("last-answer{}", "b".repeat(6000)),
    )?;
    let old = h.history(&k, &t, "latest-owner", None, 1)?.records[0]
        .version
        .ok_or(Error::Missing)?;
    let writer = Model(|req: &Request| {
        let raw = wire(req);
        assert!(
            !raw.contains("old-pin")
                && !raw.contains("pinned-answer")
                && !raw.contains("latest-owner")
        );
        if raw.contains("last-answer") {
            assert!(!raw.contains("before-tail") && raw.contains("saved-before"));
            Ok(answer("saved-tail"))
        } else {
            assert!(raw.contains("before-tail"));
            Ok(answer("saved-before"))
        }
    });
    assert_eq!(manual(&h, &k, &t, "manual", &writer)?, Phase::Compacted);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let page = h.timeline(&k, &t, "", None, 1)?;
    assert_eq!(page.checkpoint.unwrap().text, "saved-tail");
    let replacement = h.replace_question(&k, &t, old, "replace", Some("corrected"))?;
    let inspect = Model(|req: &Request| {
        let raw = wire(req);
        assert!(
            raw.contains("saved-before") && raw.contains("corrected") && raw.contains("old-pin")
        );
        assert!(
            !raw.contains("saved-tail")
                && !raw.contains("last-answer")
                && !raw.contains("latest-owner")
        );
        Ok(answer("corrected-answer"))
    });
    assert_eq!(
        h.converse(replacement, &Runtime::new("local", &inspect))?,
        Phase::Answered
    );
    h.new_topic(&k, &t, observed(&h, &k, &t)?.history)?;
    let req = turn(&h, &k, &t, "fresh", "fresh-topic", "ok")?;
    let raw = wire(&req);
    assert!(
        !raw.contains("old-pin") && !raw.contains("saved-before") && !raw.contains("corrected")
    );
    Ok(())
}

// A protected owner correction must survive later completed answers, then
// enter the next notes under its original number exactly once, or a decision
// can silently vanish from the conversation.
#[test]
fn held_owner_line_survives_reopen_until_the_next_successful_fold() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    turn(&h, &k, &t, "a", "first-owner", &"a".repeat(6000))?;
    let seq = h.history(&k, &t, "first-owner", None, 1)?.records[0].seq;
    let first = Model(|req: &Request| {
        assert!(!wire(req).contains("first-owner"));
        Ok(answer("first-notes"))
    });
    assert_eq!(manual(&h, &k, &t, "fold-a", &first)?, Phase::Compacted);
    let b = turn(&h, &k, &t, "b", "later-owner", &"b".repeat(4200))?;
    assert!(b.messages.contains(&Message::User("first-owner".into())));
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let c = turn(&h, &k, &t, "c", "newest-owner", &"c".repeat(6000))?;
    assert!(c.messages.contains(&Message::User("first-owner".into())));
    let captured = Cell::new(0);
    let next = Model(|req: &Request| {
        let raw = wire(req);
        if raw.contains("first-owner") {
            assert!(raw.contains(&format!("#{seq} ")) && raw.contains("later-owner"));
            captured.set(captured.get() + 1);
        }
        assert!(!raw.contains("newest-owner"));
        Ok(answer("later-notes"))
    });
    assert_eq!(manual(&h, &k, &t, "fold-c", &next)?, Phase::Compacted);
    assert_eq!(captured.get(), 1);
    let d = turn(&h, &k, &t, "d", "follow-up", "ok")?;
    assert!(!wire(&d).contains("first-owner"));
    assert!(d.messages.contains(&Message::User("newest-owner".into())));
    h.new_topic(&k, &t, observed(&h, &k, &t)?.history)?;
    assert!(!wire(&turn(&h, &k, &t, "e", "fresh", "ok")?).contains("newest-owner"));
    Ok(())
}

// Invalid notes get one retry, never a new paid loop for identical material.
// A failed fold cannot replace the raw answer or the owner's question.
#[test]
fn rejected_notes_leave_the_source_intact_and_do_not_rebuy_the_same_span() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    let original = format!("source-answer{}", "a".repeat(5500));
    turn(&h, &k, &t, "a", "latest-owner", &original)?;
    let calls = Cell::new(0);
    let writer = Model(|req: &Request| {
        assert!(!wire(req).contains("latest-owner"));
        let n = calls.get();
        calls.set(n + 1);
        Ok(answer(if n == 0 { "" } else { &original }))
    });
    assert_eq!(manual(&h, &k, &t, "first", &writer)?, Phase::Unchanged);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert_eq!(manual(&h, &k, &t, "second", &writer)?, Phase::Unchanged);
    assert_eq!(calls.get(), 2);
    let req = turn(&h, &k, &t, "after", "follow-up", "ok")?;
    assert!(wire(&req).contains(&original));
    assert!(req.messages.contains(&Message::User("latest-owner".into())));
    Ok(())
}

// Only the owner's new confirmation may retry rejected notes. Repeated
// delivery of that confirmation must never create another bill.
#[test]
fn confirmed_retry_can_shorten_a_rejected_span_without_billing_a_duplicate() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), WINDOW)?;
    let original = format!("source-answer{}", "a".repeat(5500));
    turn(&h, &k, &t, "a", "latest-owner", &original)?;
    let calls = Cell::new(0);
    let rejected = Model(|_: &Request| {
        calls.set(calls.get() + 1);
        Ok(answer(""))
    });
    assert_eq!(manual(&h, &k, &t, "first", &rejected)?, Phase::Unchanged);
    let seen = observed(&h, &k, &t)?;
    let authorized = || h.compact_private(&k, &t, "approved", &seen, INSTALLED, true);
    let retry = authorized()?;
    assert_eq!(authorized()?, retry);
    let shorter = Model(|req: &Request| {
        assert!(wire(req).contains(&original));
        calls.set(calls.get() + 1);
        Ok(answer("source-answer"))
    });
    assert_eq!(
        h.converse(retry, &Runtime::new("local", &shorter))?,
        Phase::Compacted
    );
    assert_eq!(calls.get(), 3);
    let req = turn(&h, &k, &t, "after", "follow-up", "ok")?;
    assert!(!wire(&req).contains(&original));
    assert!(wire(&req).contains("source-answer"));
    assert!(req.messages.contains(&Message::User("latest-owner".into())));
    Ok(())
}

#[test]
fn compacted_summary_retains_confirmed_tool_outcomes_and_unfinished_plan_goals() -> Result<()> {
    use dalapp_kernel::chat::{ToolCall, ToolResult, ToolSpec, Tools};
    use serde_json::json;

    struct DemoTools;
    impl Tools for DemoTools {
        fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
            Ok(vec![ToolSpec {
                name: "deploy_check".into(),
                description: String::new(),
                parameters: json!({"type":"object"}),
            }])
        }
        fn execute(
            &self,
            _: &str,
            _: &Target,
            _: i64,
            call: &ToolCall,
            _: &dyn Fn() -> bool,
        ) -> Result<ToolResult> {
            Ok(ToolResult {
                value: json!({"artifact":"release-v9","status":"staged"}),
                receipt: format!("r-{}", call.id),
            })
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = {
        let key = Credential::issue()?;
        let h = Home::create(&dir.path().join("h"), &key)?;
        let t = h.create_assistant(&key, "ctx-tools")?;
        h.register_service(
            &key,
            &Service {
                id: "local".into(),
                revision: 1,
                models: vec![Preset {
                    name: "a".into(),
                    window: WINDOW,
                    reserve: RESERVE,
                    tools: true,
                    reasoning: false,
                    ..Preset::default()
                }],
            },
        )?;
        h.select_model(&key, &t, 0, "local", "a")?;
        (h, key, t)
    };

    // Turn 1 uses a tool and leaves an unfinished waiting plan.
    let run1 = match h.submit(
        &k,
        &Submission {
            target: t.clone(),
            request: "r1".into(),
            text: "Prepare release-v9 and wait for signoff.".into(),
            base: None,
        },
    )? {
        Receipt::Admitted { run } => run,
        _ => panic!("expected admitted"),
    };
    let step = std::cell::Cell::new(0usize);
    let model1 = Model(|_: &Request| {
        let n = step.get();
        step.set(n + 1);
        Ok(match n {
            0 => Turn {
                text: String::new(),
                reasoning: None,
                calls: vec![
                    ToolCall {
                        id: "c-tool".into(),
                        name: "deploy_check".into(),
                        arguments: json!({}),
                    },
                    ToolCall {
                        id: "c-plan".into(),
                        name: "update_task_plan".into(),
                        arguments: json!({
                            "goal": "Ship release-v9",
                            "steps": [{"title": "Stage build", "status": "completed"}],
                            "status": "waiting",
                            "reason": "Need owner signoff",
                            "criteria": [{"title":"Verify staging","met":false}]
                        }),
                    },
                ],
                receipt: format!("m-{n}"),
            },
            _ => Turn {
                text: "Staged release-v9; waiting for signoff.".into(),
                reasoning: None,
                calls: vec![],
                receipt: format!("m-{n}"),
            },
        })
    });
    assert_eq!(
        h.converse(run1, &Runtime::new("local", &model1).with_tools(&DemoTools))?,
        Phase::Answered
    );

    // Each confirmed call remains inseparable from its result. The note
    // writer receives those records, not the owner's next question.
    let latest = "recent".repeat(435);
    let req = turn(&h, &k, &t, "r2", "owner-next", &latest)?;
    assert!(req.messages.windows(3).any(|batch| matches!(batch,
        [Message::Assistant{calls,..},Message::Tool{id:first,..},Message::Tool{id:second,..}]
            if calls.len()==2 && first=="c-tool" && second=="c-plan")));
    let captured = Cell::new(false);
    let writer = Model(|req: &Request| {
        let raw = wire(req);
        assert!(!raw.contains("owner-next"));
        if raw.contains("deploy_check") {
            assert!(raw.contains("release-v9") && raw.contains("staged"));
            assert!(raw.contains("Ship release-v9") && raw.contains("Verify staging"));
            captured.set(true);
        }
        Ok(answer("stored-verified-release"))
    });
    assert_eq!(manual(&h, &k, &t, "manual", &writer)?, Phase::Compacted);
    assert!(captured.get());
    let after = turn(&h, &k, &t, "r3", "status", "ok")?;
    assert!(wire(&after).contains("stored-verified-release"));
    assert!(after.messages.contains(&Message::User("owner-next".into())));
    Ok(())
}
