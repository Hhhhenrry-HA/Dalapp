//! Private chat acceptance via the real kernel and isolated homes. Protocol frames,
//! marker values and executed effects are independent of the kernel's projections.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Result, Scope, Submission, Target, chat::*,
};
use dalapp_probe::openai::ChatCompletions;
use serde_json::{Value, json};
use std::{
    cell::{Cell, RefCell},
    io::Cursor,
    path::Path,
};

fn service(revision: i64, window: usize) -> Service {
    Service {
        id: "local".into(),
        revision,
        models: ["a", "b"]
            .into_iter()
            .map(|name| Preset {
                name: name.into(),
                window,
                reserve: 128,
                tools: name == "a",
                reasoning: name == "a",
                ..Preset::default()
            })
            .collect(),
    }
}
fn setup(dir: &Path, history: &[String], window: usize) -> Result<(Home, Credential, Target)> {
    let key = Credential::issue()?;
    let h = Home::create(&dir.join("home"), &key)?;
    let t = h.add_assistant(&key, "chat", history, "original")?;
    h.register_service(&key, &service(1, window))?;
    h.select_model(&key, &t, 0, "local", "a")?;
    Ok((h, key, t))
}
fn resume(h: &Home, k: &Credential, t: &Target, run: i64) -> Result<()> {
    let step = h.status(k, run)?.operation.ok_or(Error::Missing)?;
    h.resume_model(k, t, run, &step)
}
fn input(t: &Target, id: &str) -> Submission {
    Submission {
        target: t.clone(),
        request: id.into(),
        text: id.into(),
        base: None,
    }
}
fn submit(h: &Home, key: &Credential, t: &Target, id: &str) -> Result<i64> {
    match h.submit(key, &input(t, id))? {
        Receipt::Admitted { run } => Ok(run),
        _ => Err(Error::Denied),
    }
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
fn answer(text: &str) -> Turn {
    Turn {
        text: text.into(),
        receipt: "ok".into(),
        reasoning: None,
        calls: vec![],
    }
}
fn finish(h: &Home, run: i64, text: &str) -> Result<()> {
    let model = Model(|_: &Request| Ok(answer(text)));
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model))?,
        Phase::Answered
    );
    Ok(())
}

#[test]
fn revision_change_during_dispatch_retires_the_old_answer_but_keeps_its_receipt() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let run = submit(&h, &k, &t, "x")?;
    h.register_service(&k, &service(1, 8192))?;
    assert!(matches!(
        h.register_service(&k, &service(1, 8193)),
        Err(Error::Stale)
    ));
    // An owner's reselection waits for the running turn (K1).
    assert!(matches!(
        h.select_model(&k, &t, 0, "local", "b"),
        Err(Error::Busy)
    ));
    let n = Cell::new(0);
    let model = Model(|req: &Request| {
        n.set(n.get() + 1);
        assert_eq!(req.model, "a");
        assert!(matches!(
            h.select_model(&k, &t, 1, "local", "b"),
            Err(Error::Busy)
        ));
        h.register_service(&k, &service(2, 8192))?;
        Ok(answer("stale"))
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("other", &model)),
        Err(Error::Denied)
    ));
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &model)),
        Err(Error::Stale)
    ));
    assert_eq!(n.get(), 1);
    assert_eq!(h.status(&k, run)?.phase, Phase::Changed);
    assert_eq!(h.operations(&k, run)?[0].outcome, Outcome::Confirmed);
    h.select_model(&k, &t, 2, "local", "b")?;
    let second = submit(&h, &k, &t, "y")?;
    let plain = Model(|req: &Request| {
        assert_eq!(req.model, "b");
        assert_eq!(req.messages, [Message::User("y".into())]);
        assert!(req.tools.is_empty());
        Ok(answer("new"))
    });
    let fake = Counter::default();
    h.converse(second, &Runtime::new("local", &plain).with_tools(&fake))?;
    assert_eq!(fake.discovered.get(), 0);
    let mut replacement = service(3, 8192);
    replacement.models.pop();
    h.register_service(&k, &replacement)?;
    assert_eq!(h.model_selection(&k, &t)?, (4, None));
    assert!(matches!(submit(&h, &k, &t, "z"), Err(Error::Missing)));
    h.retire_service(&k, "local", 3)?;
    assert!(matches!(
        h.register_service(&k, &replacement),
        Err(Error::Stale)
    ));
    assert_eq!(
        h.history(&k, &t, "new", None, 1)?.records[0].version,
        Some(second)
    );
    Ok(())
}

#[test]
fn ending_a_private_wait_preserves_unknown_billing_without_replaying_the_request() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let run = submit(&h, &k, &t, "once")?;
    let sends = Cell::new(0);
    let lost = ChatCompletions::new(|_, _| {
        sends.set(sends.get() + 1);
        Ok(b"data: {\"id\":\"remote\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial\"}}]}\n\n".as_slice())
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &lost)),
        Err(Error::Unconfirmed)
    ));
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let pending = json!(h.pending_receipt(&k, run, None)?);
    assert_eq!(pending["can_end"], true);
    let id = pending["id"].as_str().ok_or(Error::Missing)?;
    assert!(h.end_unconfirmed_model(&k, run, "wrong").is_err());
    let forward = h.bind(&k, &t, Scope::Forward)?;
    assert!(
        h.end_unconfirmed_model(&forward.credential, run, id)
            .is_err()
    );
    assert_eq!(h.status(&k, run)?.phase, Phase::Unconfirmed);
    let operations = h.operations(&k, run)?;
    assert_eq!(operations[0].outcome, Outcome::Unknown);
    assert!(operations[0].receipt.is_none());
    h.end_unconfirmed_model(&k, run, id)?;
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert_eq!(h.status(&k, run)?.phase, Phase::Stopped);
    assert!(h.status(&k, run)?.model_receipt.is_none());
    assert_eq!(h.operations(&k, run)?, operations);
    assert_eq!(h.diagnostics(&k)?.logs[0].outcome, LogOutcome::Unknown);
    assert!(h.pending_receipt(&k, run, None)?.is_none());
    let page = h.timeline(&k, &t, "", None, 1)?;
    assert!(page.replaceable.is_none());
    assert!(
        matches!(&page.turns[0].lines[1].message, Message::Assistant { text, .. } if text == "partial")
    );
    assert!(h.ready(&k, 1)?.is_empty());
    assert!(resume(&h, &k, &t, run).is_err());
    assert!(h.replace_question(&k, &t, run, "again", None).is_err());
    assert_eq!(submit(&h, &k, &t, "once")?, run);
    assert!(h.converse(run, &Runtime::new("local", &lost)).is_err());
    assert_eq!(sends.get(), 1);
    let sample = dir.path().join("sample");
    let seal = h.recovery_sample(&k, &sample)?;
    let copy = dalapp_kernel::portable::restore(&sample, &seal, &dir.path().join("copy"))?;
    assert_eq!(copy.records("runs")?[0]["phase"], Phase::Stopped as i64);
    assert_eq!(copy.records("chat_turns")?[0]["partial"], "partial");
    let saved = &copy.records("chat_operations")?[0];
    assert_eq!(saved["id"], id);
    assert_eq!(saved["outcome"], "unknown");
    assert!(saved["receipt"].is_null());
    let next = submit(&h, &k, &t, "next")?;
    assert!(h.end_unconfirmed_model(&k, run, id).is_err());
    let model = Model(|req: &Request| {
        assert_eq!(req.messages, [Message::User("next".into())]);
        Ok(answer("done"))
    });
    assert_eq!(
        h.converse(next, &Runtime::new("local", &model))?,
        Phase::Answered
    );
    assert_eq!(h.operations(&k, run)?, operations);
    assert!(matches!(
        h.submit(&forward.credential, &input(&t, "forwarded"))?,
        Receipt::Accepted
    ));
    let other = h.ready(&k, 1)?[0].run;
    assert!(matches!(
        h.converse(other, &Runtime::new("local", &lost)),
        Err(Error::Unconfirmed)
    ));
    let forwarded = json!(h.pending_receipt(&k, other, None)?);
    assert_eq!(forwarded["can_end"], false);
    assert!(
        h.end_unconfirmed_model(&k, other, forwarded["id"].as_str().ok_or(Error::Missing)?)
            .is_err()
    );
    assert_eq!(h.status(&k, other)?.phase, Phase::Unconfirmed);
    Ok(())
}

#[test]
fn edit_survives_unknown_generation_and_cannot_bypass_reconciliation() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &["earlier".into()], 8192)?;
    let original = submit(&h, &k, &t, "q")?;
    finish(&h, original, "old")?;
    let run = h.replace_question(&k, &t, original, "edit", Some("new"))?;
    let draft = RefCell::new(vec![]);
    let stream = ChatCompletions::new(|_, _| {
        Ok(b"data: {\"id\":\"remote\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"draft\"}}]}\n\n".as_slice())
    });
    assert!(matches!(
        h.converse(
            run,
            &Runtime::new("local", &stream).observe(&|p| draft.borrow_mut().push(p))
        ),
        Err(Error::Unconfirmed)
    ));
    assert!(
        draft
            .borrow()
            .contains(&Progress::Draft(Delta::Text("draft".into())))
    );
    assert_eq!(h.stop(&k, run)?, Phase::Unconfirmed);
    assert!(matches!(
        h.forget_question(&k, &t, original),
        Err(Error::Busy)
    ));
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let ops = h.operations(&k, run)?;
    assert_eq!(ops.len(), 1);
    assert_eq!(ops[0].outcome, Outcome::Unknown);
    assert!(matches!(resume(&h, &k, &t, run), Err(Error::Busy)));
    assert!(matches!(
        h.replace_question(&k, &t, original, "another", None),
        Err(Error::Busy)
    ));
    assert!(matches!(
        h.reconcile_operation(&k, run, "wrong", "r"),
        Err(Error::Stale)
    ));
    let active = &h.history(&k, &t, "", None, 2)?.records[0];
    assert_eq!(active.question, "new");
    assert_eq!(active.version, Some(run));
    assert_eq!(active.answer, None);
    assert!(h.history(&k, &t, "old", None, 2)?.records.is_empty());
    assert!(h.history(&k, &t, "draft", None, 2)?.records.is_empty());
    let visible = &h.timeline(&k, &t, "", None, 2)?.turns[0].lines;
    assert_eq!(visible.len(), 2);
    assert_eq!(visible[0].id, "q");
    assert_eq!(visible[0].message, Message::User("new".into()));
    assert!(matches!(&visible[1].message, Message::Assistant { text, .. } if text == "draft"));
    assert_eq!(h.lookup_private(&k, &t, None, "q")?, run);
    assert!(matches!(submit(&h, &k, &t, "q"), Err(Error::Conflict)));
    h.reconcile_operation(&k, run, &ops[0].id, "remote-confirmation")?;
    assert_eq!(h.status(&k, run)?.phase, Phase::Interrupted);
    assert_eq!(h.operations(&k, run)?[0].outcome, Outcome::Reconciled);
    assert!(matches!(resume(&h, &k, &t, run), Err(Error::Stale)));
    let edited = h.replace_question(&k, &t, run, "next", Some("edited"))?;
    assert_eq!(h.lookup_private(&k, &t, None, "q")?, edited);
    assert_eq!(h.timeline(&k, &t, "", None, 2)?.turns[0].lines.len(), 1);
    let inspect = Model(|req: &Request| {
        assert_eq!(
            req.messages,
            [
                Message::User("earlier".into()),
                Message::User("edited".into())
            ]
        );
        Ok(answer("done"))
    });
    h.converse(edited, &Runtime::new("local", &inspect))?;
    assert_eq!(
        h.replace_question(&k, &t, run, "next", Some("edited"))?,
        edited
    );
    assert!(matches!(
        h.replace_question(&k, &t, run, "next", None),
        Err(Error::Conflict)
    ));
    assert!(matches!(
        h.replace_question(&k, &t, original, "stale", None),
        Err(Error::Stale)
    ));
    let page = h.history(&k, &t, "", None, 10)?;
    assert_eq!(page.records.len(), 2);
    assert_eq!(page.records[0].version, Some(edited));
    assert_eq!(page.records[0].answer.as_deref(), Some("done"));
    assert_eq!(h.history(&k, &t, "edited", None, 10)?.records.len(), 1);
    h.forget_question(&k, &t, original)?;
    for id in [original, run, edited] {
        assert!(matches!(h.status(&k, id), Err(Error::Missing)));
        assert!(h.operations(&k, id)?.is_empty());
    }
    assert!(matches!(submit(&h, &k, &t, "q"), Err(Error::Conflict)));
    assert_eq!(h.history(&k, &t, "", None, 10)?.records.len(), 1);
    Ok(())
}

#[derive(Default)]
struct Counter {
    discovered: Cell<usize>,
    effects: RefCell<Vec<String>>,
}
impl Tools for Counter {
    fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
        self.discovered.set(self.discovered.get() + 1);
        Ok(vec![ToolSpec {
            name: "one".into(),
            description: String::new(),
            parameters: json!({"type":"object"}),
        }])
    }
    fn execute(
        &self,
        _: &str,
        _: &Target,
        _: i64,
        c: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        assert!(!cancelled());
        self.effects.borrow_mut().push(c.id.clone());
        if c.id == "failed-second" {
            return Err(Error::Retryable);
        }
        Ok(ToolResult {
            receipt: format!("tool-{}", c.id),
            value: json!({"v":c.id}),
        })
    }
}
fn call(id: &str) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: "one".into(),
        arguments: json!({}),
    }
}
fn reply(id: &str, delta: Value, reason: &str) -> Cursor<Vec<u8>> {
    let frame = json!({"id":id,"choices":[{"index":0,"delta":delta,"finish_reason":reason}]});
    Cursor::new(format!("data: {frame}\n\ndata: [DONE]\n\n").into_bytes())
}
fn wire_call(id: &str, args: &str) -> Value {
    json!({"index":0,"id":id,"type":"function","function":{"name":"one","arguments":args}})
}

#[test]
fn full_protocol_format_retry_keeps_paired_tools_and_does_not_repeat_effects() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let run = submit(&h, &k, &t, "question")?;
    let counter = Counter::default();
    let events = RefCell::new(vec![]);
    let sent = Cell::new(0);
    let model = ChatCompletions::new(|_, body| {
        let index = sent.get();
        sent.set(index + 1);
        let req: Value = serde_json::from_slice(body).unwrap();
        let messages = req["messages"].as_array().unwrap();
        assert_eq!(messages[0]["role"], "system");
        if index > 0 {
            assert_eq!(messages.len(), 4);
            assert_eq!(messages[2]["reasoning_content"], "explicit");
            assert_eq!(messages[3]["tool_call_id"], "x");
        }
        Ok(match index {
            0 => reply(
                "m0",
                json!({"reasoning_content":"explicit","tool_calls":[wire_call("x","{}")] }),
                "tool_calls",
            ),
            1 => reply(
                "m1",
                json!({"content":"discard","tool_calls":[wire_call("y","{")] }),
                "tool_calls",
            ),
            2 => reply("m2", json!({"content":"answer"}), "stop"),
            _ => panic!("unexpected dispatch"),
        })
    });
    h.converse(
        run,
        &Runtime::new("local", &model)
            .with_tools(&counter)
            .observe(&|p| events.borrow_mut().push(p)),
    )?;
    assert_eq!(*counter.effects.borrow(), ["x"]);
    assert_eq!(sent.get(), 3);
    assert!(events.borrow().contains(&Progress::Reset));
    assert_eq!(
        h.operations(&k, run)?
            .iter()
            .map(|op| op.outcome.clone())
            .collect::<Vec<_>>(),
        [
            Outcome::Confirmed,
            Outcome::Confirmed,
            Outcome::Failed,
            Outcome::Confirmed
        ]
    );
    let trace = h.answer_trace(&k, &t, run)?;
    assert!(
        matches!(&trace[..],[Message::Assistant{reasoning:Some(r),..}, Message::Tool{id,..}, Message::Assistant{text,..}] if r=="explicit" && id=="x" && text=="answer")
    );
    let next = submit(&h, &k, &t, "q2")?;
    let verify = Model(|req: &Request| {
        assert!(matches!(&req.messages[..],[
                Message::User(_),
                Message::Assistant{reasoning:None,calls:batch,..},
                Message::Tool{id,..},
                Message::Assistant{text,reasoning:None,calls},
                Message::User(_)
            ] if batch.len()==1 && batch[0].id=="x" && id=="x" && text=="answer" && calls.is_empty()));
        Ok(answer("ok"))
    });
    h.converse(next, &Runtime::new("local", &verify))?;
    Ok(())
}

// A failed second call must not cost the owner the first result or revive the old answer.
#[test]
fn interrupted_reroll_keeps_only_received_tool_results_after_reopen() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let first = submit(&h, &k, &t, "weather")?;
    finish(&h, first, "Beijing")?;
    let run = h.replace_question(&k, &t, first, "retry", None)?;
    let tools = Counter::default();
    let model = Model(|_: &Request| {
        Ok(Turn {
            calls: vec![call("Shanghai"), call("failed-second")],
            ..answer("checking")
        })
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&tools)),
        Err(Error::Invalid)
    ));
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let turn = &h.timeline(&k, &t, "", None, 1)?.turns[0];
    assert_eq!(turn.phase, Some(Phase::Failed));
    assert_eq!(turn.lines.len(), 3);
    assert_eq!(turn.lines[0].message, Message::User("weather".into()));
    assert!(
        matches!(&turn.lines[1].message, Message::Assistant { calls, .. } if calls == &[call("Shanghai")])
    );
    assert!(
        matches!(&turn.lines[2].message, Message::Tool { id, value } if id == "Shanghai" && value == &json!({"v":"Shanghai"}))
    );
    assert!(h.history(&k, &t, "Beijing", None, 1)?.records.is_empty());
    assert!(h.resume_step(&k, &t, run)?.is_none());
    Ok(())
}

#[test]
fn manual_continue_recovers_the_exact_paired_step_and_rejects_duplicate_call_ids() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let run = submit(&h, &k, &t, "step")?;
    let counter = Counter::default();
    let seen = RefCell::new(None);
    let model = Model(|req: &Request| {
        if req.messages.len() == 1 {
            return Ok(Turn {
                calls: vec![call("a"), call("b")],
                ..answer("")
            });
        }
        seen.replace(Some(req.clone()));
        Err(Error::Retryable)
    });
    let rt = Runtime::new("local", &model)
        .with_tools(&counter)
        .retry_delays(&[]);
    assert!(matches!(h.converse(run, &rt), Err(Error::Retryable)));
    assert_eq!(h.status(&k, run)?.phase, Phase::Failed);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    resume(&h, &k, &t, run)?;
    let model = Model(|req: &Request| {
        assert_eq!(seen.borrow().as_ref(), Some(req));
        Ok(Turn {
            calls: vec![call("c"), call("b")],
            ..answer("")
        })
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&counter)),
        Err(Error::Conflict)
    ));
    assert_eq!(*counter.effects.borrow(), ["a", "b"]);
    assert!(matches!(resume(&h, &k, &t, run), Err(Error::Stale)));
    Ok(())
}

#[test]
fn revoked_memory_never_reaches_the_next_dispatch_or_a_restored_model_step() -> Result<()> {
    use dalapp_kernel::resources::{Access, Kind, ResourceHost, Resources};
    struct Local;
    impl ResourceHost for Local {}
    for after_failure in [false, true] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let (h, k, t) = setup(dir.path(), &[], 8192)?;
        let r = Resources::new(&h, &k, &Local);
        let memory = r.create(Kind::Memory, Some(&t), "A", "MEMORY_A")?;
        let run = submit(&h, &k, &t, "test")?;
        let revoke = || -> Result<()> {
            r.grant(&t, &memory.id, Access::None)?;
            r.grant(&t, &memory.id, Access::Write)?;
            Ok(())
        };
        let sent = Cell::new(0);
        let model = Model(|request: &Request| {
            sent.set(sent.get() + 1);
            if sent.get() == 1 {
                return Ok(Turn {
                    calls: vec![ToolCall {
                        id: "q".into(),
                        name: "memory_search".into(),
                        arguments: json!({"query":"A"}),
                    }],
                    ..answer("")
                });
            }
            assert!(after_failure);
            assert!(
                matches!(request.messages.last(),Some(Message::Tool{value,..}) if value["items"][0]["body"]=="MEMORY_A")
            );
            Err(Error::Retryable)
        });
        let observer = |event: Progress| {
            if !after_failure && matches!(event, Progress::ToolConfirmed { .. }) {
                revoke().unwrap();
            }
        };
        let result = h.converse(
            run,
            &Runtime::new("local", &model)
                .with_tools(&r)
                .observe(&observer)
                .retry_delays(&[]),
        );
        if after_failure {
            assert!(matches!(result, Err(Error::Retryable)));
            assert_eq!(sent.get(), 2);
            revoke()?;
        } else {
            assert!(matches!(result, Err(Error::Stale)));
            assert_eq!(sent.get(), 1);
        }
        assert_eq!(
            h.operations(&k, run)?
                .iter()
                .filter(|op| op.call.is_some())
                .count(),
            1
        );
        drop(r);
        drop(h);
        let h = Home::open(&dir.path().join("home"), &k)?;
        assert!(matches!(resume(&h, &k, &t, run), Err(Error::Stale)));
        assert!(h.history(&k, &t, "", None, 1)?.records[0].answer.is_none());
    }
    Ok(())
}

// Waiting past an idle fold must not force a new answer that could buy
// the same external action twice. Only the failed model step may resume.
#[test]
fn idle_fold_keeps_the_failed_step_and_its_tool_receipt_after_reopen() -> Result<()> {
    use dalapp_kernel::{
        channels::ChannelTools,
        resources::{ResourceHost, Resources},
    };
    struct Local;
    impl ResourceHost for Local {}

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let history = ["a".repeat(4096), "b".repeat(4096), "c".repeat(4096)];
    let (h, k, t) = setup(dir.path(), &history, 32768)?;
    let run = submit(&h, &k, &t, "unfinished")?;
    let counter = Counter::default();
    let model = Model(|req: &Request| match req.messages.last() {
        Some(Message::User(text)) if text == "unfinished" => Ok(Turn {
            calls: vec![call("once")],
            ..answer("")
        }),
        Some(Message::Tool { id, .. }) if id == "once" => Err(Error::Retryable),
        _ => panic!("unexpected step"),
    });
    assert!(matches!(
        h.converse(
            run,
            &Runtime::new("local", &model)
                .with_tools(&counter)
                .retry_delays(&[])
        ),
        Err(Error::Retryable)
    ));
    let step = h.resume_step(&k, &t, run)?.ok_or(Error::Missing)?;
    {
        let installed = &[("local", 1)];
        let due = h
            .next_idle(&k, installed, |_| false)?
            .ok_or(Error::Missing)?;
        let meter = ContextMeter {
            resources: Resources::new(&h, &k, &Local),
            channels: ChannelTools::new(&h, &k),
            place: None,
        };
        let ready = h
            .claim_idle(&k, &due, due.due, installed, &meter)?
            .ok_or(Error::Missing)?;
        let summary = Model(|req: &Request| {
            assert!(!json!(req.messages).to_string().contains("unfinished"));
            Ok(answer("archived"))
        });
        assert_eq!(
            h.converse(
                ready.run,
                &Runtime::new("local", &summary).with_context_meter(&meter)
            )?,
            Phase::Compacted
        );
    }
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    let page = h.timeline(&k, &t, "", None, 8)?;
    assert!(page.checkpoint.is_some());
    assert_eq!(page.latest, Some(run));
    assert_eq!(h.resume_step(&k, &t, run)?.as_ref(), Some(&step));
    h.resume_model(&k, &t, run, &step)?;
    let reply = Model(|req: &Request| {
        assert!(
            matches!(req.messages.last(), Some(Message::Tool { id, value })
            if id == "once" && value == &json!({"v":"once"}))
        );
        Ok(answer("done"))
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &reply).with_tools(&counter))?,
        Phase::Answered
    );
    assert_eq!(counter.effects.borrow().as_slice(), ["once"]);
    assert!(matches!(
        h.resume_model(&k, &t, run, &step),
        Err(Error::Stale)
    ));
    Ok(())
}

#[test]
fn history_change_invalidates_continuation_even_if_the_same_question_is_still_last() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &["earlier".into()], 8192)?;
    let run = submit(&h, &k, &t, "pending")?;
    let model = Model(|_: &Request| Err(Error::Retryable));
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &model).retry_delays(&[])),
        Err(Error::Retryable)
    ));
    let history = h.history(&k, &t, "", None, 2)?;
    h.pin_history(&k, &t, history.records[1].seq, history.revision, true)?;
    assert!(matches!(resume(&h, &k, &t, run), Err(Error::Stale)));
    Ok(())
}

#[test]
fn foreground_start_can_only_consume_the_exact_saved_replacement_once() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &[], 8192)?;
    let old = submit(&h, &k, &t, "weather")?;
    finish(&h, old, "Beijing")?;
    let page = h.timeline(&k, &t, "", None, 1)?;
    let mut seen = Seen {
        compaction: None,
        policy: page.policy,
        selection: page.selection,
        history: page.revision,
    };
    let staged = h.prepare_replacement(&k, &t, old, "replace", Some("Shanghai"), &seen)?;
    assert!(h.ready(&k, 10)?.is_empty());
    assert_eq!(h.stop(&k, staged)?, Phase::Stopped);
    assert!(matches!(
        h.start_prepared(&k, &t, staged),
        Err(Error::Stale)
    ));
    assert!(matches!(
        h.prepare_replacement(&k, &t, staged, "again", None, &seen),
        Err(Error::Stale)
    ));
    seen.history = h.timeline(&k, &t, "", None, 1)?.revision;
    let next = h.prepare_replacement(&k, &t, staged, "again", None, &seen)?;
    assert!(matches!(
        h.start_prepared(&k, &t, staged),
        Err(Error::Stale)
    ));
    h.start_prepared(&k, &t, next)?;
    assert!(matches!(h.start_prepared(&k, &t, next), Err(Error::Stale)));
    finish(&h, next, "Cloudy")?;
    let reply = h.history(&k, &t, "", None, 10)?;
    assert_eq!(reply.records.len(), 1);
    assert_eq!(reply.records[0].question, "Shanghai");
    assert_eq!(reply.records[0].answer.as_deref(), Some("Cloudy"));
    Ok(())
}

#[test]
fn literal_search_follows_the_original_question_through_replacement_and_removal() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path(), &["天气".into()], 8192)?;
    let other = h.add_assistant(&k, "chat", &["北京".into()], "original")?;
    let root = submit(&h, &k, &t, "北京是晴天吗？")?;
    finish(&h, root, "原回答: W_X(1)")?;
    let seq = h.history(&k, &t, "w_x(", None, 1)?.records[0].seq;
    for q in ["京", "北京", "X(1)", ": ", "_", "天吗？"] {
        assert_eq!(h.history(&k, &t, q, None, 10)?.records[0].seq, seq);
    }
    assert!(h.history(&k, &t, "?", None, 10)?.records.is_empty());
    let new = h.replace_question(&k, &t, root, "edit", Some("上海"))?;
    finish(&h, new, "下雨。")?;
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    for _ in 0..2 {
        assert!(h.history(&k, &t, "北京", None, 10)?.records.is_empty());
        assert!(h.timeline(&k, &t, "W_X", None, 10)?.turns.is_empty());
        assert_eq!(h.timeline(&k, &t, "雨", None, 1)?.turns[0].seq, seq);
        assert_eq!(h.history(&k, &other, "北京", None, 10)?.records.len(), 1);
        h.rebuild_indexes(&k)?;
    }
    h.forget_question(&k, &t, root)?;
    assert!(h.timeline(&k, &t, "雨", None, 1)?.turns.is_empty());
    h.rebuild_indexes(&k)?;
    assert!(h.history(&k, &t, "上海", None, 1)?.records.is_empty());
    let next = submit(&h, &k, &t, "follow-on")?;
    finish(&h, next, "新的记录")?;
    let current = h.timeline(&k, &t, "", None, 4)?;
    assert!(current.turns[0].seq > seq);
    assert!(matches!(
        h.clear_private(&k, &t, current.revision - 1),
        Err(Error::Stale)
    ));
    assert_eq!(h.timeline(&k, &t, "记录", None, 4)?.turns.len(), 1);
    h.clear_private(&k, &t, current.revision)?;
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert!(h.history(&k, &t, "", None, 10)?.records.is_empty());
    assert!(h.history(&k, &t, "记录", None, 10)?.records.is_empty());
    assert!(matches!(
        h.locate_turn(&k, &t, current.turns[0].seq, current.revision, 3),
        Err(Error::Stale)
    ));
    assert_eq!(h.history(&k, &other, "北京", None, 10)?.records.len(), 1);
    assert!(matches!(
        submit(&h, &k, &t, "follow-on"),
        Err(Error::Conflict)
    ));
    Ok(())
}

#[test]
fn stale_cursor_and_stale_compaction_cannot_apply_to_newer_history_or_other_assistants()
-> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let initial: Vec<_> = (0..10005).map(|i| format!("row-{i:05}")).collect();
    let window = 32768;
    let (h, k, t) = setup(dir.path(), &initial, window)?;
    let other = h.add_assistant(&k, "chat", &["separate".into()], "original")?;
    let forward = h.bind(&k, &t, Scope::Forward)?;
    assert!(matches!(
        h.history(&forward.credential, &t, "", None, 1),
        Err(Error::Denied)
    ));
    let page = h.history(&k, &t, "ROW-", None, 63)?;
    let cursor = page.next.as_ref().unwrap();
    assert!(matches!(
        h.history(&k, &other, "ROW-", Some(cursor), 63),
        Err(Error::Stale)
    ));
    assert!(matches!(
        h.history(&k, &t, "", Some(cursor), 63),
        Err(Error::Stale)
    ));
    let mut next = None;
    let mut count = 0;
    loop {
        let page = h.history(&k, &t, "", next.as_ref(), 75)?;
        for record in page.records {
            count += 1;
            assert_eq!(record.question, initial[initial.len() - count]);
        }
        next = page.next;
        if next.is_none() {
            break;
        }
    }
    assert_eq!(count, initial.len());
    let observed = || -> Result<Seen> {
        let page = h.timeline(&k, &t, "", None, 1)?;
        Ok(Seen {
            selection: page.selection,
            policy: page.policy,
            history: page.revision,
            compaction: Some(h.compression_preference(&k)?),
        })
    };
    let obsolete = observed()?;
    let first = h.history(&k, &t, "row-00000", None, 1)?.records[0].seq;
    let around = h.locate_turn(&k, &t, first + 500, page.revision, 9)?;
    assert_eq!(
        around.turns[4].lines[0].message,
        Message::User(initial[500].clone())
    );
    assert!(matches!(
        h.locate_turn(&k, &other, first + 500, 0, 9),
        Err(Error::Missing | Error::Stale)
    ));
    let older = h.timeline(&k, &t, "", around.next.as_ref(), 9)?;
    assert_eq!(older.turns[0].seq + 1, around.turns.last().unwrap().seq);
    h.pin_history(&k, &t, first, page.revision, true)?;
    assert!(matches!(
        h.locate_turn(&k, &t, first, page.revision, 9),
        Err(Error::Stale)
    ));
    assert!(matches!(
        h.history(&k, &t, "ROW-", Some(cursor), 1),
        Err(Error::Stale)
    ));
    assert!(matches!(
        h.compact_private(&k, &t, "obsolete", &obsolete, &[("local", 1)], false),
        Err(Error::Stale)
    ));
    let compact = h.compact_private(&k, &t, "manual", &observed()?, &[("local", 1)], false)?;
    let writer = Model(|req: &Request| {
        let raw = serde_json::to_string(req).unwrap();
        assert!(!raw.contains(&initial[0]) && !raw.contains(initial.last().unwrap()));
        assert!(!raw.contains("separate"));
        Ok(answer("stored"))
    });
    assert_eq!(
        h.converse(compact, &Runtime::new("local", &writer))?,
        Phase::Compacted
    );
    let id = submit(&h, &k, &t, "current")?;
    let inspect = Model(|req: &Request| {
        assert!(matches!(&req.messages[0],Message::Summary(s) if s.contains("stored")));
        for i in [0, initial.len() - 1] {
            assert!(req.messages.contains(&Message::User(initial[i].clone())));
        }
        assert_eq!(req.messages.last(), Some(&Message::User("current".into())));
        assert!(serde_json::to_vec(req).unwrap().len() <= window - 128);
        Ok(answer("ok"))
    });
    h.converse(id, &Runtime::new("local", &inspect))?;
    assert_eq!(
        h.history(&k, &t, "00000", None, 1)?.records[0].question,
        initial[0]
    );
    let huge = submit(&h, &k, &t, &"z".repeat(120))?;
    h.stop(&k, huge)?;
    let mut request = input(&t, "too-large");
    request.text = "雪".repeat(window / 3 + 1);
    let Receipt::Admitted { run } = h.submit(&k, &request)? else {
        panic!()
    };
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &inspect)),
        Err(Error::Budget)
    ));
    assert!(h.operations(&k, run)?.is_empty());
    Ok(())
}
