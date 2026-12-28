//! Long-chat projection: old agreements and the latest progress survive a short
//! window, the request fits, and the original transcript stays searchable.
use dalapp_kernel::{Credential, Error, Home, Phase, Receipt, Result, Submission, Target, chat::*};
use std::{cell::RefCell, path::Path};

const RESERVE: usize = 128;
const RULE: &str = "RULE_SECOND_171";
const FIRST: &str = "REPLY_FIRST_839";
const LATEST: &str = "REPLY_LATEST_228";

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

fn first_question() -> String {
    format!("FORMAT\n{RULE}\n{}", "x".repeat(260))
}

/// E2's windows were set before requests carried the assistant's standing context.
/// Widen each window by that context's size so the E2 proportions hold:
/// mandatory input fits, the whole history does not.
fn standing(dir: &Path) -> Result<usize> {
    let probe = tempfile::tempdir_in(dir)?;
    let (h, k, t) = setup(probe.path(), 1 << 20)?;
    let req = turn(&h, &k, &t, "s", "s", "s")?;
    Ok(serde_json::to_string(&req.system).unwrap().len())
}

/// E2: first rule + answer, a recent exchange, then a long recall question.
fn e2(dir: &Path, window: usize, ys: usize) -> Result<(Home, Credential, Target, Request, usize)> {
    let window = window + standing(dir)?;
    let (h, k, t) = setup(dir, window)?;
    turn(&h, &k, &t, "q1", &first_question(), FIRST)?;
    turn(&h, &k, &t, "q2", "recent", LATEST)?;
    let req = turn(
        &h,
        &k,
        &t,
        "q3",
        &format!("recall {}", "y".repeat(ys)),
        "REPLY_THIRD_517",
    )?;
    Ok((h, k, t, req, window))
}

fn wire(req: &Request) -> String {
    serde_json::to_string(req).unwrap()
}

fn summaries(req: &Request) -> Vec<&str> {
    req.messages
        .iter()
        .filter_map(|m| match m {
            Message::Summary(s) => Some(s.as_str()),
            _ => None,
        })
        .collect()
}

fn fits(req: &Request, window: usize) {
    assert!(wire(req).len() <= window - RESERVE);
}

fn originals_searchable(h: &Home, k: &Credential, t: &Target) -> Result<()> {
    let found = h.history(k, t, RULE, None, 5)?.records;
    assert_eq!(found.len(), 1);
    assert_eq!(found[0].question, first_question());
    assert_eq!(found[0].answer.as_deref(), Some(FIRST));
    Ok(())
}

#[test]
fn original_budget_and_numbered_lists_keep_agreements_across_reopen() -> Result<()> {
    for (width, window, at) in [
        (410, 1024, 0),
        (580, 1024, 0),
        (0, 65536, 27),
        (0, 65536, 381),
    ] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let (h, k, t) = setup(dir.path(), window)?;
        let orders = |start, end| {
            (start..end)
                .map(|i| format!("合同{i}：本期到账{}元，待财务确认分类。", i * 317))
                .collect::<String>()
        };
        let rule = if at == 0 {
            RULE
        } else {
            "预收款不计入回款。"
        };
        let question = if at == 0 {
            first_question()
        } else {
            format!(
                "{}按到账日分组。{rule}退款另表。{}",
                orders(1, at),
                orders(at, 600)
            )
        };
        turn(&h, &k, &t, "1", &question, FIRST)?;
        turn(&h, &k, &t, "2", "recent", LATEST)?;
        let recall = if at == 0 {
            format!("recall {}", "y".repeat(width))
        } else {
            orders(600, 1200)
        };
        let req = turn(&h, &k, &t, "3", &recall, "ok")?;
        drop(h);
        let h = Home::open(&dir.path().join("home"), &k)?;
        let again = turn(&h, &k, &t, "4", "继续", "ok")?;
        for request in [&req, &again] {
            fits(request, window);
            for fact in [rule, FIRST, LATEST] {
                assert!(wire(request).contains(fact), "missing {fact}, {width}/{at}");
            }
        }
        assert_eq!(
            h.history(&k, &t, rule, None, 5)?.records[0].question,
            question
        );
    }
    Ok(())
}

#[test]
fn wide_window_sends_the_whole_history_verbatim() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (_, _, _, req, window) = e2(dir.path(), 4096, 410)?;
    assert!(summaries(&req).is_empty());
    assert!(req.messages.contains(&Message::User(first_question())));
    for reply in [FIRST, LATEST] {
        assert!(
            req.messages
                .iter()
                .any(|m| matches!(m, Message::Assistant { text, .. } if text == reply))
        );
    }
    fits(&req, window);
    Ok(())
}

#[test]
fn short_window_keeps_the_rule_line_the_old_answer_and_the_latest_answer() -> Result<()> {
    for ys in [410, 580] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let (h, k, t, req, window) = e2(dir.path(), 1024, ys)?;
        let summary = summaries(&req);
        assert_eq!(summary.len(), 1, "y={ys}");
        assert!(summary[0].contains(RULE), "y={ys}: {summary:?}");
        assert!(summary[0].contains(FIRST), "y={ys}: {summary:?}");
        assert!(wire(&req).contains(LATEST), "y={ys}");
        assert!(!req.messages.contains(&Message::User(first_question())));
        fits(&req, window);
        originals_searchable(&h, &k, &t)?;
    }
    Ok(())
}

#[test]
fn a_second_compaction_folds_the_first_summary_forward() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t, _, window) = e2(dir.path(), 1024, 410)?;
    let req = turn(
        &h,
        &k,
        &t,
        "q4",
        &format!("again {}", "z".repeat(560)),
        "REPLY_FOURTH_604",
    )?;
    let summary = summaries(&req);
    assert_eq!(summary.len(), 1);
    let text = wire(&req);
    for fact in [RULE, FIRST, LATEST] {
        assert_eq!(text.matches(fact).count(), 1, "{fact}: {summary:?}");
    }
    assert!(summary[0].contains(RULE) && summary[0].contains(FIRST));
    assert!(text.contains("REPLY_THIRD_517"));
    fits(&req, window);
    originals_searchable(&h, &k, &t)?;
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
                    window: 4200,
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

    // Turn 2 fills the window, forcing turn 1 into the preview & automatic summary.
    let _ = turn(&h, &k, &t, "r2", &"fill ".repeat(480), "ok2")?;
    let plan = h.compression_preview(&k, &t, 1)?;
    assert!(
        plan.draft().contains("deploy_check"),
        "draft={}",
        plan.draft()
    );
    assert!(
        plan.draft().contains("release-v9"),
        "draft={}",
        plan.draft()
    );
    assert!(
        plan.draft().contains("Ship release-v9"),
        "draft={}",
        plan.draft()
    );
    assert!(
        plan.draft().contains("Verify staging"),
        "draft={}",
        plan.draft()
    );

    // Turn 3 triggers automatic compaction and sees tool + goal facts in the summary.
    let req3 = turn(&h, &k, &t, "r3", &"more ".repeat(480), "ok3")?;
    let sum = summaries(&req3);
    assert_eq!(sum.len(), 1);
    assert!(sum[0].contains("deploy_check"), "summary={sum:?}");
    assert!(sum[0].contains("Ship release-v9"), "summary={sum:?}");
    Ok(())
}

#[test]
fn fixed_1024_budget_preserves_rule_in_any_position_and_handles_repeated_compaction() -> Result<()>
{
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    // Exact fixed 1024-byte window (reserve 128 -> 896 budget) without inflating by standing context.
    for (idx, first_q) in [
        format!("FORMAT {RULE} {}", "b".repeat(160)),
        format!("{} {RULE} {}", "b".repeat(80), "c".repeat(80)),
        format!("{} {RULE}", "b".repeat(160)),
    ]
    .into_iter()
    .enumerate()
    {
        let sub = dir.path().join(format!("pos-{idx}"));
        std::fs::create_dir(&sub)?;
        let (h, k, t) = setup(&sub, 1024)?;
        turn(&h, &k, &t, "q1", &first_q, FIRST)?;
        turn(&h, &k, &t, "q2", "recent", LATEST)?;
        let incoming = format!("{} end", "y".repeat(410));
        let req3 = turn(&h, &k, &t, "q3", &incoming, "ok3")?;
        let text = req3
            .messages
            .iter()
            .map(|m| serde_json::to_string(m).unwrap())
            .collect::<Vec<_>>()
            .join("\n");
        assert!(text.contains(RULE), "pos {idx} lost rule: {text}");
        assert!(text.contains(FIRST), "pos {idx} lost first answer: {text}");
        assert!(
            text.contains(LATEST),
            "pos {idx} lost latest answer: {text}"
        );
        assert!(
            serde_json::to_vec(&req3).unwrap().len() <= 1024 - RESERVE,
            "exceeded fixed 1024 budget"
        );
        // Repeated compaction on a fourth turn keeps the summary valid and original history searchable.
        let req4 = turn(
            &h,
            &k,
            &t,
            "q4",
            &format!("{} next", "z".repeat(410)),
            "ok4",
        )?;
        assert!(!summaries(&req4).is_empty());
        assert_eq!(h.history(&k, &t, RULE, None, 10)?.records.len(), 1);
        assert_eq!(h.history(&k, &t, FIRST, None, 10)?.records.len(), 1);
    }

    // Even if "ok" fits, do not send just the answer when the only
    // instruction cannot be represented by a complete statement.
    let sole = dir.path().join("sole");
    std::fs::create_dir(&sole)?;
    let (h, k, t) = setup(&sole, 1024)?;
    let rule = "invoice exclusions ".repeat(19);
    turn(&h, &k, &t, "first", &rule, "ok")?;
    let too_tight = turn(&h, &k, &t, "next", &"q".repeat(570), "never");
    assert!(matches!(too_tight, Err(Error::Budget)));
    assert!(
        h.history(&k, &t, "exclusions", None, 10)?.records[0]
            .question
            .contains(&rule)
    );

    // Overflowing single message fails cleanly with Error::Budget without clobbering existing summary or transcript.
    let over = dir.path().join("overflow");
    std::fs::create_dir(&over)?;
    let (h, k, t) = setup(&over, 1024)?;
    turn(
        &h,
        &k,
        &t,
        "q1",
        &format!("FORMAT {RULE} {}", "b".repeat(160)),
        FIRST,
    )?;
    turn(&h, &k, &t, "q2", "recent", LATEST)?;
    let _ = turn(&h, &k, &t, "q3", &format!("{} end", "y".repeat(410)), "ok3")?;
    let too_big = "w".repeat(950);
    let err = turn(&h, &k, &t, "q4", &too_big, "never");
    assert!(
        matches!(err, Err(Error::Budget)),
        "expected Budget, got {err:?}"
    );
    assert_eq!(h.history(&k, &t, RULE, None, 10)?.records.len(), 1);
    assert_eq!(h.history(&k, &t, FIRST, None, 10)?.records.len(), 1);
    Ok(())
}
