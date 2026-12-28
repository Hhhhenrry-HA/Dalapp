//! K4 batch order, the run's plan and K5 automatic model retries, through the
//! real kernel. Tools and the model are fixtures; assertions observe the paired
//! journal, executed effects and run phases.
use dalapp_kernel::{Credential, Error, Home, Phase, Receipt, Result, Submission, Target, chat::*};
use serde_json::{Value, json};
use std::{
    cell::Cell,
    sync::{Mutex, mpsc},
    thread,
    time::{Duration, Instant},
};

fn setup(dir: &std::path::Path) -> Result<(Home, Credential, Target)> {
    let key = Credential::issue()?;
    let h = Home::create(&dir.join("home"), &key)?;
    let t = h.add_assistant(&key, "小林", &[], "original")?;
    h.register_service(
        &key,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "a".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Preset::default()
            }],
        },
    )?;
    h.select_model(&key, &t, 0, "local", "a")?;
    Ok((h, key, t))
}
fn admit(h: &Home, k: &Credential, t: &Target, id: &str) -> Result<i64> {
    match h.submit(
        k,
        &Submission {
            target: t.clone(),
            request: id.into(),
            text: id.into(),
            base: None,
        },
    )? {
        Receipt::Admitted { run } => Ok(run),
        Receipt::Accepted => Err(Error::Denied),
    }
}
struct Model<F>(F);
impl<F: Fn(&Request) -> Result<Turn>> ChatModel for Model<F> {
    fn generate(&self, _: &str, r: &Request, _: &mut dyn FnMut(Delta) -> bool) -> Result<Turn> {
        (self.0)(r)
    }
}
fn turn(text: &str, calls: Vec<ToolCall>) -> Turn {
    Turn {
        text: text.into(),
        receipt: "ok".into(),
        reasoning: None,
        calls,
    }
}
fn call(id: &str, name: &str, arguments: Value) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: name.into(),
        arguments,
    }
}
fn steps(r: &Request) -> usize {
    r.messages
        .iter()
        .filter(|m| matches!(m, Message::Assistant { .. }))
        .count()
}
fn result<'a>(r: &'a Request, id: &str) -> &'a Value {
    r.messages
        .iter()
        .rev()
        .find_map(|m| match m {
            Message::Tool { id: i, value } if i == id => Some(value),
            _ => None,
        })
        .unwrap()
}
fn plan(status: &str, met: bool) -> Value {
    json!({"goal":"write the report","steps":[{"title":"write","status":"in_progress"}],
        "criteria":[{"title":"report matches the source","met":met}],"status":status})
}

/// `read` is a pure read; `write` changes the result; `deliver` hands it over.
/// `block` reads wait for a `signal` read, proving they overlap.
struct Desk<'a> {
    log: Mutex<Vec<String>>,
    started: (mpsc::Sender<()>, Mutex<mpsc::Receiver<()>>),
    gate: Mutex<Option<mpsc::Receiver<()>>>,
    signal: Mutex<Option<mpsc::Sender<()>>>,
    on_write: Option<&'a (dyn Fn() + Sync)>,
}
impl Desk<'_> {
    fn new() -> Self {
        let (tx, rx) = mpsc::channel();
        let (started, ready) = mpsc::channel();
        Self {
            log: Mutex::default(),
            started: (started, Mutex::new(ready)),
            gate: Mutex::new(Some(rx)),
            signal: Mutex::new(Some(tx)),
            on_write: None,
        }
    }
    fn note(&self, event: String) {
        self.log.lock().unwrap().push(event);
    }
    fn log(&self) -> Vec<String> {
        self.log.lock().unwrap().clone()
    }
}
impl Tools for Desk<'_> {
    fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
        Ok(["read", "write", "deliver"]
            .map(|name| ToolSpec {
                name: name.into(),
                description: String::new(),
                parameters: json!({"type":"object"}),
            })
            .into())
    }
    fn execute(
        &self,
        op: &str,
        _: &Target,
        _: i64,
        c: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        let key = c.arguments["key"].as_str().unwrap_or_default().to_owned();
        self.note(format!("start {key}"));
        match c.arguments["mode"].as_str() {
            Some("block") => {
                self.started.0.send(()).unwrap();
                let rx = self.gate.lock().unwrap().take().unwrap();
                rx.recv_timeout(Duration::from_secs(10))
                    .map_err(|_| Error::Content)?;
            }
            Some("signal") => {
                self.started
                    .1
                    .lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(10))
                    .map_err(|_| Error::Content)?;
            }
            Some("slow") => thread::sleep(Duration::from_millis(80)),
            _ => {}
        }
        if c.name == "write"
            && let Some(hook) = &self.on_write
        {
            // The owner stops the run while this call waits for review.
            hook();
            let start = Instant::now();
            while !cancelled() {
                assert!(start.elapsed() < Duration::from_secs(5));
                thread::sleep(Duration::from_millis(5));
            }
            self.note(format!("refused {key}"));
            return Err(Error::Stale);
        }
        self.note(format!("end {key}"));
        // Publish completion before waking the blocked reader, regardless of scheduling.
        if c.arguments["mode"] == "signal" {
            self.signal
                .lock()
                .unwrap()
                .take()
                .unwrap()
                .send(())
                .unwrap();
        }
        Ok(ToolResult {
            receipt: format!("r-{op}"),
            value: json!({"key": key}),
        })
    }
    fn concurrent(&self, c: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        (c.name == "read").then_some(self)
    }
    fn delivers(&self, c: &ToolCall) -> bool {
        c.name == "deliver"
    }
}

fn read(id: &str, mode: &str) -> ToolCall {
    call(id, "read", json!({"key":id,"mode":mode}))
}

#[test]
fn independent_reads_overlap_and_pair_in_call_order() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let desk = Desk::new();
    let run = admit(&h, &k, &t, "go")?;
    let model = Model(|r: &Request| {
        Ok(match steps(r) {
            // `a` cannot finish until `b` has: sequential execution would time out.
            0 => turn("", vec![read("a", "block"), read("b", "signal")]),
            _ => {
                assert_eq!(result(r, "a"), &json!({"key":"a"}));
                assert_eq!(result(r, "b"), &json!({"key":"b"}));
                turn("done", vec![])
            }
        })
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&desk))?,
        Phase::Answered
    );
    let log = desk.log();
    let at = |e: &str| log.iter().position(|x| x == e).unwrap();
    assert!(at("start a") < at("end b"));
    assert!(at("end b") < at("end a"));
    let trace = h.answer_trace(&k, &t, run)?;
    let paired: Vec<_> = trace
        .iter()
        .filter_map(|m| match m {
            Message::Tool { id, value } => Some((id.as_str(), value["key"].clone())),
            _ => None,
        })
        .collect();
    assert_eq!(paired, [("a", json!("a")), ("b", json!("b"))]);
    let ops: Vec<_> = h
        .operations(&k, run)?
        .into_iter()
        .filter_map(|o| o.call)
        .collect();
    assert_eq!(ops, ["a", "b"]);
    Ok(())
}

#[test]
fn a_write_between_reads_waits_for_the_reads_before_it_and_holds_the_ones_after() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let desk = Desk::new();
    let run = admit(&h, &k, &t, "go")?;
    let model = Model(|r: &Request| {
        Ok(match steps(r) {
            0 => turn(
                "",
                vec![
                    read("r1", "slow"),
                    read("r2", "slow"),
                    call("w", "write", json!({"key":"w"})),
                    read("r3", "slow"),
                ],
            ),
            _ => turn("done", vec![]),
        })
    });
    h.converse(run, &Runtime::new("local", &model).with_tools(&desk))?;
    let log = desk.log();
    let at = |e: &str| log.iter().position(|x| x == e).unwrap();
    assert!(at("end r1") < at("start w") && at("end r2") < at("start w"));
    assert!(at("end w") < at("start r3"));
    Ok(())
}

#[test]
fn a_checked_plan_holds_delivery_and_a_later_change_must_be_checked_again() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let desk = Desk::new();
    let run = admit(&h, &k, &t, "go")?;
    let step = Cell::new(0);
    let held = Cell::new(0);
    let write = |id: &str| call(id, "write", json!({"key":id}));
    let model = Model(|r: &Request| {
        let n = step.get();
        step.set(n + 1);
        if r.system.contains(&format!("({}/", held.get() + 1)) {
            held.set(held.get() + 1);
        }
        Ok(match n {
            0 => turn(
                "",
                vec![
                    call("p1", "update_task_plan", plan("active", false)),
                    call("d1", "deliver", json!({"key":"d1"})),
                ],
            ),
            1 => {
                assert_eq!(result(r, "d1"), &json!({"error":"delivery_held"}));
                turn("", vec![write("w1")])
            }
            // A final answer while the check is open is withheld.
            2 => turn("premature", vec![]),
            3 => turn(
                "",
                vec![
                    write("w2"),
                    call("p2", "update_task_plan", plan("completed", true)),
                ],
            ),
            4 => {
                assert_eq!(result(r, "p2"), &json!({"error":"unchecked_changes"}));
                turn(
                    "",
                    vec![call("p3", "update_task_plan", plan("completed", true))],
                )
            }
            // Verified; a further change needs the plan reopened first.
            5 => turn("", vec![write("w3")]),
            6 => {
                assert_eq!(result(r, "w3"), &json!({"error":"plan_reopen_required"}));
                turn(
                    "",
                    vec![
                        call("p4", "update_task_plan", plan("active", false)),
                        write("w4"),
                        call("d2", "deliver", json!({"key":"d2"})),
                    ],
                )
            }
            7 => {
                assert_eq!(result(r, "d2"), &json!({"error":"delivery_held"}));
                turn(
                    "",
                    vec![call("p5", "update_task_plan", plan("completed", true))],
                )
            }
            8 => turn("", vec![call("d3", "deliver", json!({"key":"d3"}))]),
            _ => turn("final", vec![]),
        })
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&desk))?,
        Phase::Answered
    );
    assert_eq!(held.get(), 1);
    let ran: Vec<_> = desk
        .log()
        .into_iter()
        .filter_map(|e| e.strip_prefix("end ").map(str::to_owned))
        .collect();
    assert_eq!(ran, ["w1", "w2", "w4", "d3"]);
    let history = h.history(&k, &t, "", None, 1)?;
    assert_eq!(history.records[0].answer.as_deref(), Some("final"));
    Ok(())
}

#[test]
fn an_open_plan_survives_an_interruption_and_still_holds_delivery() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let desk = Desk::new();
    let run = admit(&h, &k, &t, "go")?;
    let first = Model(|r: &Request| match steps(r) {
        0 => Ok(turn(
            "",
            vec![call("p", "update_task_plan", plan("active", false))],
        )),
        _ => Err(Error::Retryable),
    });
    let runtime = Runtime::new("local", &first)
        .with_tools(&desk)
        .retry_delays(&[]);
    assert!(matches!(h.converse(run, &runtime), Err(Error::Retryable)));
    let step = h.status(&k, run)?.operation.unwrap();
    h.resume_model(&k, &t, run, &step)?;
    let model = Model(|r: &Request| {
        Ok(match steps(r) {
            1 => turn("", vec![call("d", "deliver", json!({"key":"d"}))]),
            2 => {
                assert_eq!(result(r, "d"), &json!({"error":"delivery_held"}));
                let mut blocked = plan("blocked", false);
                blocked["reason"] = json!("the source is unavailable");
                turn("", vec![call("q", "update_task_plan", blocked)])
            }
            // Handed back: only a written reply remains, and it is not held.
            _ => turn("cannot finish", vec![]),
        })
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&desk))?,
        Phase::Answered
    );
    assert!(desk.log().iter().all(|e| !e.ends_with(" d")));
    Ok(())
}

#[test]
fn a_stop_during_review_ends_the_run_with_no_later_work() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let run = admit(&h, &k, &t, "go")?;
    let stop = || {
        h.stop(&k, run).unwrap();
    };
    let desk = Desk {
        on_write: Some(&stop),
        ..Desk::new()
    };
    let model = Model(|r: &Request| {
        Ok(match steps(r) {
            0 => turn(
                "",
                vec![
                    read("r1", "slow"),
                    call("w", "write", json!({"key":"w"})),
                    read("r2", "fast"),
                ],
            ),
            _ => panic!("no step after a stop"),
        })
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&desk))?,
        Phase::Stopped
    );
    let after = desk.log();
    thread::sleep(Duration::from_millis(150));
    assert_eq!(desk.log(), after);
    assert!(after.iter().all(|e| !e.contains("r2") && e != "end w"));
    Ok(())
}

#[test]
fn a_confirmed_no_effect_step_retries_alone_and_an_unknown_one_never_does() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let desk = Desk::new();
    let run = admit(&h, &k, &t, "go")?;
    let sent = Cell::new(0);
    let model = Model(|r: &Request| {
        sent.set(sent.get() + 1);
        match (steps(r), sent.get()) {
            (0, _) => Ok(turn("", vec![call("w", "write", json!({"key":"w"}))])),
            (_, 2 | 3) => Err(Error::Retryable),
            _ => {
                assert_eq!(
                    r.messages
                        .iter()
                        .filter(|m| matches!(m, Message::User(_)))
                        .count(),
                    1
                );
                Ok(turn("done", vec![]))
            }
        }
    });
    let zero = [Duration::ZERO; 3];
    let runtime = Runtime::new("local", &model)
        .with_tools(&desk)
        .retry_delays(&zero);
    assert_eq!(h.converse(run, &runtime)?, Phase::Answered);
    assert_eq!(sent.get(), 4);
    assert_eq!(desk.log(), ["start w", "end w"]);
    let history = h.history(&k, &t, "", None, 1)?;
    assert_eq!(history.records.len(), 1);
    assert_eq!(history.records[0].answer.as_deref(), Some("done"));

    let run = admit(&h, &k, &t, "lost")?;
    let sent = Cell::new(0);
    let lost = Model(|_: &Request| {
        sent.set(sent.get() + 1);
        Err(Error::Unconfirmed)
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("local", &lost).retry_delays(&zero)),
        Err(Error::Unconfirmed)
    ));
    assert_eq!(sent.get(), 1);
    assert_eq!(h.status(&k, run)?.phase, Phase::Unconfirmed);
    Ok(())
}

#[test]
fn a_stop_during_the_retry_wait_ends_the_run_without_another_request() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let run = admit(&h, &k, &t, "go")?;
    let sent = Cell::new(0);
    let model = Model(|_: &Request| {
        sent.set(sent.get() + 1);
        Err(Error::Retryable)
    });
    let long = [Duration::from_secs(20)];
    let start = Instant::now();
    let phase = thread::scope(|s| {
        s.spawn(|| {
            thread::sleep(Duration::from_millis(200));
            h.stop(&k, run).unwrap();
        });
        h.converse(run, &Runtime::new("local", &model).retry_delays(&long))
    })?;
    assert_eq!(phase, Phase::Stopped);
    assert_eq!(sent.get(), 1);
    assert!(start.elapsed() < Duration::from_secs(5));
    Ok(())
}
