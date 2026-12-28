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
fn unconfirmed_candidate_cannot_replace_an_answer_or_escape_by_edit_stop_or_restart() -> Result<()>
{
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
    assert_eq!(
        h.history(&k, &t, "", None, 2)?.records[0].answer.as_deref(),
        Some("old")
    );
    assert!(h.history(&k, &t, "draft", None, 2)?.records.is_empty());
    h.reconcile_operation(&k, run, &ops[0].id, "remote-confirmation")?;
    assert_eq!(h.status(&k, run)?.phase, Phase::Interrupted);
    assert_eq!(h.operations(&k, run)?[0].outcome, Outcome::Reconciled);
    assert!(matches!(resume(&h, &k, &t, run), Err(Error::Stale)));
    let edited = h.replace_question(&k, &t, original, "next", Some("edited"))?;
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
        h.replace_question(&k, &t, original, "next", Some("edited"))?,
        edited
    );
    assert!(matches!(
        h.replace_question(&k, &t, original, "next", None),
        Err(Error::Conflict)
    ));
    assert_eq!(h.answer_versions(&k, &t, original)?.len(), 2);
    h.choose_answer(&k, &t, edited, original)?;
    let page = h.history(&k, &t, "", None, 10)?;
    assert_eq!(page.records.len(), 2);
    assert_eq!(page.records[0].version, Some(original));
    assert!(h.history(&k, &t, "edited", None, 10)?.records.is_empty());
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
        assert!(
            matches!(&req.messages[..],[Message::User(_),Message::Assistant{text,reasoning:None,calls},Message::User(_)] if text=="answer" && calls.is_empty())
        );
        Ok(answer("ok"))
    });
    h.converse(next, &Runtime::new("local", &verify))?;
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
fn stale_cursor_and_stale_compaction_cannot_apply_to_newer_history_or_other_assistants()
-> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let initial: Vec<_> = (0..10005).map(|i| format!("row-{i:05}")).collect();
    let (h, k, t) = setup(dir.path(), &initial, 1024)?;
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
    let obsolete = h.compression_preview(&k, &t, 10)?;
    let first = h.history(&k, &t, "row-00000", None, 1)?.records[0].seq;
    h.pin_history(&k, &t, first, page.revision, true)?;
    assert!(matches!(
        h.history(&k, &t, "ROW-", Some(cursor), 1),
        Err(Error::Stale)
    ));
    assert!(matches!(
        h.apply_compression(&k, &obsolete, "v"),
        Err(Error::Stale)
    ));
    let preview = h.compression_preview(&k, &t, 60)?;
    assert_eq!(preview.prefix().len(), initial.len() - 61);
    h.apply_compression(&k, &preview, "stored")?;
    let id = submit(&h, &k, &t, "current")?;
    let inspect = Model(|req: &Request| {
        assert!(matches!(&req.messages[0],Message::Summary(s) if s.contains("stored")));
        for i in [0, initial.len() - 1] {
            assert!(req.messages.contains(&Message::User(initial[i].clone())));
        }
        assert_eq!(req.messages.last(), Some(&Message::User("current".into())));
        assert!(serde_json::to_vec(req).unwrap().len() <= 896);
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
    request.text = "雪".repeat(400);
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
