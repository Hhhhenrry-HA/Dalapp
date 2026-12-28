//! Exercise the platform boundary, not an alternative implementation of a run.
use dalapp_kernel::{
    Credential, Error, Home, Result,
    chat::{ChatModel, Delta, Message, Preset, Request, Service, ToolCall, Turn},
    portable,
};
use dalapp_resident::{PROTOCOL, Ports, Resident};
use serde_json::{Value, json};
use std::{
    path::Path,
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

fn call(s: &Resident, intent: Value) -> Value {
    exchange(
        s,
        json!({"home":s.identity(),"protocol":PROTOCOL,"intent":intent}),
    )
}
fn exchange(s: &Resident, payload: Value) -> Value {
    serde_json::from_slice(&s.exchange(payload.to_string().as_bytes())).unwrap()
}
#[track_caller]
fn ok(s: &Resident, intent: Value) -> Value {
    let answer = call(s, intent);
    let Some(value) = answer.get("ok") else {
        panic!("{answer}");
    };
    value.clone()
}
fn until(mut read: impl FnMut() -> Value, done: impl Fn(&Value) -> bool) -> Value {
    let start = Instant::now();
    loop {
        let value = read();
        if done(&value) {
            return value;
        }
        assert!(
            start.elapsed() < Duration::from_secs(5),
            "unexpected last state: {value}"
        );
        thread::sleep(Duration::from_millis(5));
    }
}
fn status(s: &Resident, t: &Value, run: i64, phase: &str) -> Value {
    until(
        || ok(s, json!({"action":"run","target":t,"run":run})),
        |v| v["phase"] == phase,
    )
}
/// Build a send intent using the assistant's live preconditions (policy + history).
fn send_live(s: &Resident, t: &Value, request: &str, text: &str) -> Value {
    let m = ok(s, json!({"action":"models","target":t}));
    json!({
        "action":"send",
        "target":t,
        "request":request,
        "text":text,
        "selection":m["revision"],
        "policy":m["policy"],
        "history":m["history_epoch"]
    })
}
fn send(t: &Value, request: &str, text: &str) -> Value {
    json!({"action":"send","target":t,"request":request,"text":text,"selection":1,"policy":1,"history":0})
}
fn admitted(s: &Resident, msg: &Value) -> i64 {
    ok(s, msg.clone())["Admitted"]["run"].as_i64().unwrap()
}
fn choose(s: &Resident) -> Value {
    let target = ok(s, json!({"action":"create","name":"小林"}));
    ok(
        s,
        json!({"action":"choose","target":target,"service":"test","model":"local","expected":0}),
    );
    target
}
fn start(dir: &Path, calls: &Arc<AtomicUsize>) -> Result<(Resident, [u8; 32])> {
    let owner = Credential::issue()?;
    let key = *owner.key_bytes();
    let home = Home::create(&dir.join("home"), &owner)?;
    home.register_service(
        &owner,
        &Service {
            id: "test".into(),
            revision: 1,
            models: vec![Preset {
                name: "local".into(),
                window: 65536,
                reserve: 256,
                reasoning: true,
                tools: true,
                ..Preset::default()
            }],
        },
    )?;
    let mut ports = Ports::default().with_retry_delays(vec![Duration::ZERO; 3]);
    ports.bind("test", 1, Model(calls.clone()), None)?;
    Ok((Resident::start(home, owner, ports)?, key))
}
struct Model(Arc<AtomicUsize>);
impl ChatModel for Model {
    fn generate(
        &self,
        op: &str,
        r: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        self.0.fetch_add(1, Ordering::SeqCst);
        let mut turn = Turn {
            text: "result".into(),
            receipt: op.into(),
            reasoning: None,
            calls: vec![],
        };
        match r.messages.last().unwrap() {
            Message::User(q) if q == "hold" => {
                progress(Delta::Reasoning("not a public answer".into()));
                progress(Delta::Text("draft".into()));
                let start = Instant::now();
                while progress(Delta::Text(String::new())) {
                    if start.elapsed() > Duration::from_secs(6) {
                        return Err(Error::Unconfirmed);
                    }
                    thread::sleep(Duration::from_millis(5));
                }
            }
            Message::User(q) if q == "lost" => return Err(Error::Unconfirmed),
            Message::User(q) if q == "retry" => return Err(Error::Retryable),
            Message::User(q) if q.starts_with("write:") => {
                turn.text.clear();
                turn.calls.push(ToolCall {
                    id: "write".into(),
                    name: "file_write".into(),
                    arguments: serde_json::from_str(&q[6..]).unwrap(),
                });
            }
            Message::User(q) if q.starts_with("save:") => {
                turn.text.clear();
                turn.calls.push(ToolCall {
                    id: "a".into(),
                    name: "memory_save".into(),
                    arguments: json!({"id":&q[5..],"revision":1,"name":"format","body":"new"}),
                });
            }
            Message::Tool { id, value } if id == "write" => {
                let version = &value["version"];
                assert_eq!(version["kind"], "text");
                if matches!(version["path"].as_str(), Some("report.txt" | "empty.txt")) {
                    assert!(r.tools.iter().any(|s| s.name == "release_reply"));
                    turn.text.clear();
                    turn.calls.push(ToolCall {
                        id: "bundle".into(),
                        name: "release_reply".into(),
                        arguments: json!({"parts":[{"text":"前"},{"file":version},{"text":"后"}]}),
                    });
                }
            }
            Message::Tool { id, value } if id == "bundle" => {
                assert_eq!(value["parts"], 3);
            }
            Message::Tool { id, value } => {
                assert_eq!(id, "a");
                assert_eq!(value["revision"], 2);
            }
            _ => (),
        }
        Ok(turn)
    }
}

#[test]
fn forwarded_work_is_reconciled_and_collected_only_in_its_original_chat() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let t = choose(&s);
    let other = choose(&s);
    let project = ok(&s, json!({"action":"project","target":t,"name":"Notes"}))["id"].clone();
    let grant = s.issue_forwarder(&serde_json::from_value(t.clone()).unwrap())?;
    let path = "report.txt";
    let text = "第一次写入";
    let input = json!({"destination":{"project":project,"path":path},"text":text});
    let question = format!("write:{input}");
    let msg = json!({"protocol":PROTOCOL,"target":t,"request":"one","text":question});
    let submit = |key, body: &Value| -> Value {
        serde_json::from_slice(&s.forward(key, body.to_string().as_bytes())).unwrap()
    };
    let owner = Credential::restore(key);
    assert_eq!(submit(&owner, &msg), json!({"error":"denied"}));
    let mut wrong = msg.clone();
    wrong["target"] = other.clone();
    assert_eq!(submit(&grant.credential, &wrong), json!({"error":"denied"}));
    wrong["target"]["role"] = json!("owner");
    assert_eq!(
        submit(&grant.credential, &wrong),
        json!({"error":"invalid"})
    );
    assert_eq!(submit(&grant.credential, &msg), json!({"ok":null}));
    assert_eq!(submit(&grant.credential, &msg), json!({"ok":null}));
    let lookup = json!({"action":"lookup","target":t,"origin":grant.id,"request":"one"});
    let run = ok(&s, lookup.clone()).as_i64().unwrap();
    assert_eq!(
        call(&s, json!({"action":"lookup","target":t,"request":"one"}))["error"],
        "missing"
    );
    let op = until(
        || ok(&s, json!({"action":"run","target":t,"run":run}))["review"].clone(),
        Value::is_string,
    );
    let inspect = ok(
        &s,
        json!({"action":"inspect_review","target":t,"run":run,"operation":op}),
    );
    assert_eq!(inspect["forwarded_question"], question);
    assert!(inspect["reply"].is_null());
    assert_eq!(
        call(
            &s,
            json!({"action":"approve_private_reply","target":t,"run":run,"operation":op})
        )["error"],
        "stale"
    );
    assert_eq!(
        ok(&s, json!({"action":"forwarders","target":t})),
        json!([grant.id])
    );
    let revoke = |target| json!({"action":"revoke_forwarder","target":target,"origin":grant.id});
    assert_eq!(call(&s, revoke(&other))["error"], "denied");
    ok(&s, revoke(&t));
    assert_eq!(submit(&grant.credential, &msg), json!({"error":"denied"}));
    ok(
        &s,
        json!({"action":"approve_write","target":t,"run":run,"operation":op}),
    );
    let release = until(
        || ok(&s, json!({"action":"run","target":t,"run":run}))["review"].clone(),
        |id| id.is_string() && id != &op,
    );
    let preview = ok(
        &s,
        json!({"action":"inspect_review","target":t,"run":run,"operation":release}),
    );
    assert!(preview["file"].is_null());
    assert_eq!(preview["forwarded_question"], question);
    let released = json!({"action":"released","target":t,"run":run,"audience":"private"});
    assert_eq!(call(&s, released.clone())["error"], "denied");
    ok(
        &s,
        json!({"action":"approve_private_reply","target":t,"run":run,"operation":release}),
    );
    status(&s, &t, run, "Answered");
    let reply = ok(&s, released);
    assert_eq!(preview["reply"], reply["parts"]);
    let list = json!({"action":"written_files","target":t,"run":run});
    let version = ok(&s, list.clone())[0].clone();
    assert_eq!(version["revision"], 1);
    let choice = ok(
        &s,
        json!({"action":"prepare_import","target":t,"project":project,"name":path,"base":version["id"]}),
    );
    ok(
        &s,
        json!({"action":"new_upload","choice":choice,"bytes":b"later"}),
    );
    s.close()?;
    let s = Resident::start(
        Home::open(&dir.path().join("home"), &owner)?,
        owner,
        Ports::default(),
    )?;
    assert_eq!(ok(&s, lookup), run);
    assert_eq!(ok(&s, list), json!([version]));
    let chunk = json!({"action":"written_chunk","target":t,"run":run,"version":version,"offset":0});
    assert_eq!(ok(&s, chunk.clone()), json!(text.as_bytes()));
    let download = json!({"action":"download","target":t,"reply":reply,"position":1,"offset":0});
    assert_eq!(ok(&s, download.clone()), json!(text.as_bytes()));
    ok(&s, json!({"action":"withdraw","target":t,"run":run}));
    assert_eq!(call(&s, download)["error"], "denied");
    assert_eq!(ok(&s, chunk.clone()), json!(text.as_bytes()));
    let mut invalid = chunk.clone();
    invalid["target"] = other;
    assert_eq!(call(&s, invalid)["error"], "stale");
    // Withdrawal revokes access through the receipt. Only forgetting the
    // original question releases its retained reference to the project.
    let remove = json!({"action":"remove_resource","id":project,"revision":1});
    assert_eq!(call(&s, remove.clone())["error"], "busy");
    assert_eq!(ok(&s, chunk.clone()), json!(text.as_bytes()));
    ok(&s, json!({"action":"forget","target":t,"root":run}));
    assert_eq!(call(&s, chunk)["error"], "stale");
    let head = json!({"action":"file_head","project":project,"name":path});
    assert_eq!(ok(&s, head.clone())["revision"], 2);
    ok(&s, remove);
    assert!(ok(&s, head).is_null());
    assert_eq!(calls.load(Ordering::SeqCst), 3);
    s.close()
}

#[test]
fn private_reply_requires_every_part_even_for_an_empty_file() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let t = choose(&s);
    let project = ok(&s, json!({"action":"project","target":t,"name":"Notes"}))["id"].clone();
    let input = json!({"destination":{"project":project,"path":"empty.txt"},"text":""});
    let run = admitted(&s, &send(&t, "empty", &format!("write:{input}")));
    let inspect = || {
        until(
            || ok(&s, json!({"action":"run","target":t,"run":run}))["review"].clone(),
            Value::is_string,
        )
    };
    let write = inspect();
    ok(
        &s,
        json!({"action":"approve_write","target":t,"run":run,"operation":write}),
    );
    let release = inspect();
    let view = ok(
        &s,
        json!({"action":"inspect_review","target":t,"run":run,"operation":release}),
    );
    assert_eq!(view["reply"][1]["file"]["size"], 0);
    ok(
        &s,
        json!({"action":"approve_private_reply","target":t,"run":run,"operation":release}),
    );
    status(&s, &t, run, "Answered");
    let reply = ok(
        &s,
        json!({"action":"released","target":t,"run":run,"audience":"private"}),
    );
    let download = |position, offset| json!({"action":"download","target":t,"reply":reply,"position":position,"offset":offset});
    assert_eq!(ok(&s, download(1, 0)), json!([]));
    assert_eq!(call(&s, download(0, 0))["error"], "invalid");
    assert_eq!(call(&s, download(1, 1))["error"], "stale");
    ok(&s, json!({"action":"withdraw","target":t,"run":run}));
    assert_eq!(call(&s, download(1, 0))["error"], "denied");
    s.close()
}

#[test]
fn wrong_home_missing_service_retry_and_export_of_unseeded_contact() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let id = s.identity().to_string();
    assert_eq!(
        exchange(
            &s,
            json!({"protocol":PROTOCOL,"home":"wrong","intent":{"action":"create","name":"no"}})
        )["error"],
        "denied"
    );
    assert_eq!(
        call(&s, json!({"action":"identify","token":"x"}))["error"],
        "invalid"
    );
    assert_eq!(
        exchange(
            &s,
            json!({"protocol":PROTOCOL+1,"intent":{"action":"identify"}})
        )["error"],
        "unsupported"
    );
    let t = choose(&s);
    let other = ok(&s, json!({"action":"create","name":"小林"}));
    assert_ne!(t, other);
    assert_eq!(call(&s, send(&other, "1", "hello"))["error"], "missing");
    let msg = send(&t, "1", "hello");
    let run = admitted(&s, &msg);
    assert_eq!(admitted(&s, &msg), run);
    assert_eq!(call(&s, send(&t, "1", "other"))["error"], "conflict");
    assert_eq!(
        call(&s, json!({"action":"stop","target":other,"run":run}))["error"],
        "denied"
    );
    status(&s, &t, run, "Answered");
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    let sample = dir.path().join("sample");
    let seal = s.sample(&sample)?;
    s.readable(&dir.path().join("readable"))?;
    let rebuilt = portable::restore(&sample, &seal, &dir.path().join("restored"))?;
    let restored = rebuilt
        .targets()?
        .into_iter()
        .find(|v| v.assistant == t["assistant"])
        .unwrap();
    assert_eq!(
        rebuilt.history(&restored)?[0].answer.as_deref(),
        Some("result")
    );
    s.close()?;
    let owner = Credential::restore(key);
    let s = Resident::start(
        Home::open(&dir.path().join("home"), &owner)?,
        owner,
        Ports::default(),
    )?;
    assert_eq!(s.identity(), id);
    assert_eq!(admitted(&s, &msg), run);
    assert_eq!(call(&s, send(&t, "2", "hello"))["error"], "missing");
    assert_eq!(
        ok(&s, json!({"action":"contacts","limit":10}))
            .as_array()
            .unwrap()
            .len(),
        2
    );
    assert_eq!(
        ok(&s, json!({"action":"history","target":t,"limit":1}))["records"][0]["answer"],
        "result"
    );
    s.close()
}

#[test]
fn reconnect_can_only_continue_the_failed_dispatch_the_owner_saw() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let target = choose(&s);
    let run = admitted(&s, &send(&target, "retry-once", "retry"));
    // Three automatic retries of the confirmed no-effect step come first.
    let first = status(&s, &target, run, "Failed");
    assert_eq!(calls.load(Ordering::SeqCst), 4);
    assert!(first["resume_step"].is_string());
    assert_eq!(first["resume_step"], first["operations"][3]["id"]);
    let resume = json!({"action":"resume","run":run,"target":target,"step":first["resume_step"]});
    s.close()?;
    let owner = Credential::restore(key);
    let mut ports = Ports::default().with_retry_delays(vec![Duration::ZERO; 3]);
    ports.bind("test", 1, Model(calls.clone()), None)?;
    let s = Resident::start(Home::open(&dir.path().join("home"), &owner)?, owner, ports)?;
    assert_eq!(
        status(&s, &target, run, "Failed")["resume_step"],
        first["resume_step"]
    );
    ok(&s, resume.clone());
    let second = status(&s, &target, run, "Failed");
    assert!(second["resume_step"].is_string());
    assert_ne!(second["resume_step"], first["resume_step"]);
    assert_eq!(call(&s, resume)["error"], "stale");
    assert_eq!(calls.load(Ordering::SeqCst), 8);
    let run = admitted(&s, &send_live(&s, &target, "no-repeat", "lost"));
    let pending = status(&s, &target, run, "Unconfirmed");
    assert!(pending["resume_step"].is_null());
    let op = &pending["operations"][0]["id"];
    let reconcile = json!({"action":"reconcile","target":target,"run":run,"operation":op,"receipt":"checked-outside"});
    ok(&s, reconcile.clone());
    assert_eq!(call(&s, reconcile)["error"], "stale");
    let closed = status(&s, &target, run, "Interrupted");
    assert_eq!(closed["operations"][0]["outcome"], "Reconciled");
    assert!(closed["resume_step"].is_null());
    // A step with an unknown outcome is never sent again automatically.
    assert_eq!(calls.load(Ordering::SeqCst), 9);
    s.close()
}

#[test]
fn cancellation_is_not_success_or_a_replay_and_shutdown_releases_the_writer() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let b = choose(&s);
    let first = admitted(&s, &send(&a, "1", "hold"));
    let draft = until(
        || ok(&s, json!({"action":"run","target":a,"run":first})),
        |v| v["progress"]["text"] == "draft",
    );
    assert_eq!(
        draft["progress"],
        json!({"text":"draft","confirmed_tools":0})
    );
    let check = |target: &Value, run: i64, step: &Value| {
        call(
            &s,
            json!({"action":"check_private_step","target":target,"run":run,"step":step}),
        )
    };
    let step = &draft["operations"][0]["id"];
    assert_eq!(check(&a, first, step), json!({"ok":null}));
    assert_eq!(check(&b, first, step), json!({"error":"stale"}));
    assert_eq!(check(&a, first, &json!("other")), json!({"error":"stale"}));
    assert_eq!(
        call(&s, send_live(&s, &a, "other", "hello"))["error"],
        "busy"
    );
    let second = admitted(&s, &send(&b, "2", "lost"));
    let v = status(&s, &b, second, "Unconfirmed");
    assert_eq!(v["operations"][0]["outcome"], "Unknown");
    ok(&s, json!({"action":"stop","target":a,"run":first}));
    assert!(status(&s, &a, first, "Stopped")["progress"].is_null());
    assert_eq!(check(&a, first, step), json!({"error":"stale"}));
    let third = admitted(&s, &send_live(&s, &a, "3", "hold"));
    let latest = until(
        || ok(&s, json!({"action":"run","target":a,"run":third})),
        |v| v["progress"]["text"] == "draft",
    );
    let current = &latest["operations"][0]["id"];
    assert_eq!(check(&a, third, step), json!({"error":"stale"}));
    assert_eq!(check(&a, third, current), json!({"ok":null}));
    ok(&s, json!({"action":"withdraw","target":a,"run":third}));
    assert_eq!(check(&a, third, current), json!({"error":"stale"}));
    s.request_shutdown()?;
    assert_eq!(
        call(&s, json!({"action":"create","name":"no"}))["error"],
        "unavailable"
    );
    s.close()?;
    let owner = Credential::restore(key);
    let h = Home::open(&dir.path().join("home"), &owner)?;
    assert_eq!(
        h.status(&owner, third)?.phase,
        dalapp_kernel::Phase::Stopped
    );
    assert_eq!(
        h.status(&owner, second)?.phase,
        dalapp_kernel::Phase::Unconfirmed
    );
    assert_eq!(calls.load(Ordering::SeqCst), 3);
    Ok(())
}

#[test]
fn only_one_racing_approval_can_commit_a_real_resource_edit() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let t = choose(&s);
    let id = ok(
        &s,
        json!({"action":"remember","target":t,"name":"format","body":"old"}),
    )["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let msg = send(&t, "save", &format!("save:{id}"));
    let run = admitted(&s, &msg);
    let approval = until(
        || ok(&s, json!({"action":"approvals"}))["tools"][0].clone(),
        Value::is_object,
    );
    assert_eq!(approval["resources"][0]["id"], id);
    let notification = ok(&s, json!({"action":"notices","foreground":false}))[0].clone();
    assert_eq!(
        notification["kind"]["Tool"]["operation"],
        approval["operation"]
    );
    assert_eq!(
        call(
            &s,
            json!({"action":"reply_to_notice","notice":notification,"text":"ok"})
        )["error"],
        "denied"
    );
    let decision = json!({"action":"review","run":run,"target":t,"operation":approval["operation"],"approve":true});
    let pair = thread::scope(|scope| {
        let other = scope.spawn(|| call(&s, decision.clone()));
        [call(&s, decision.clone()), other.join().unwrap()]
    });
    assert_eq!(pair.iter().filter(|v| v.get("ok").is_some()).count(), 1);
    assert_eq!(pair.iter().filter(|v| v["error"] == "stale").count(), 1);
    status(&s, &t, run, "Answered");
    assert_eq!(admitted(&s, &msg), run);
    let mem = ok(&s, json!({"action":"recall","target":t,"query":""}));
    assert_eq!(mem[0]["body"], "new");
    assert_eq!(mem[0]["revision"], 2);
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    s.close()
}

#[test]
fn review_is_scoped_to_the_waiting_write_and_never_shows_a_partial_or_replaced_base() -> Result<()>
{
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let t = choose(&s);
    let other = choose(&s);
    let project = ok(&s, json!({"action":"project","target":t,"name":"Notes"}))["id"].clone();
    let upload = |path: &str, base: Value, bytes: &[u8]| {
        let choice = ok(
            &s,
            json!({"action":"prepare_import","target":t,"project":project,"name":path,"base":base}),
        );
        ok(
            &s,
            json!({"action":"new_upload","choice":choice,"bytes":bytes}),
        )
    };
    let propose = |key: &str, path: &str, base: Value| {
        let input =
            json!({"destination":{"project":project,"path":path,"base":base},"text":"新版"});
        let run = admitted(&s, &send_live(&s, &t, key, &format!("write:{input}")));
        let op = until(
            || ok(&s, json!({"action":"run","target":t,"run":run}))["review"].clone(),
            Value::is_string,
        );
        (
            run,
            json!({"action":"inspect_review","target":t,"run":run,"operation":op}),
        )
    };
    let latest = |target: &Value| ok(&s, json!({"action":"latest_private","target":target}));
    let contacts = || ok(&s, json!({"action":"contacts","limit":10}));
    assert!(latest(&t).is_null());
    let first = upload("draft.txt", Value::Null, "原文".as_bytes());
    let (run, inspect) = propose("edit", "draft.txt", first["id"].clone());
    assert_eq!(latest(&t), run);
    assert!(latest(&other).is_null());
    let directory = contacts();
    let rows = directory.as_array().unwrap();
    assert_eq!(rows.len(), 2);
    for row in rows {
        assert_eq!(row["review_needed"], row["target"] == t);
        assert!(row.get("operation").is_none() && row.get("file").is_none());
    }
    let preview = ok(&s, inspect.clone());
    assert_eq!(
        preview["file"],
        json!({"project":"Notes","path":"draft.txt","shared":false,
        "before":{"revision":1,"text":"原文"},"after":"新版"})
    );
    let mut wrong = inspect.clone();
    wrong["target"] = other;
    assert_eq!(call(&s, wrong)["error"], "denied");
    let replacement = upload("draft.txt", first["id"].clone(), b"changed");
    assert_eq!(call(&s, inspect.clone())["error"], "stale");
    status(&s, &t, run, "Changed");
    assert!(
        contacts()
            .as_array()
            .unwrap()
            .iter()
            .all(|row| row["review_needed"] == false)
    );
    let late =
        json!({"action":"approve_write","target":t,"run":run,"operation":inspect["operation"]});
    assert_eq!(call(&s, late)["error"], "stale");
    assert_eq!(
        ok(
            &s,
            json!({"action":"file_head","project":project,"name":"draft.txt"})
        ),
        replacement
    );

    for (label, bytes) in [
        ("opaque", vec![0xff]),
        ("large", vec![b'a'; 65537]),
        ("ambiguous", vec![]),
    ] {
        let base = if bytes.is_empty() {
            Value::Null
        } else {
            upload(label, Value::Null, &bytes)["id"].clone()
        };
        let (run, request) = propose(label, label, base.clone());
        if label == "ambiguous" {
            // A second panel can add a project after inspection, without touching
            // either the original project's revision or the file's base.
            assert_eq!(ok(&s, request.clone())["file"]["after"], "新版");
            ok(
                &s,
                json!({"action":"project","target":t,"name":"　notes　"}),
            );
        }
        assert!(ok(&s, request.clone())["file"].is_null());
        let mut approve = request.clone();
        approve["action"] = "approve_write".into();
        assert_eq!(call(&s, approve)["error"], "stale");
        ok(
            &s,
            json!({"action":"review","target":t,"run":run,"operation":request["operation"],"approve":false}),
        );
        status(&s, &t, run, "Changed");
        assert_eq!(
            ok(
                &s,
                json!({"action":"file_head","project":project,"name":label})
            )["id"],
            base
        );
    }
    assert_eq!(calls.load(Ordering::SeqCst), 4);
    s.close()
}

#[test]
fn only_the_posted_private_card_can_reply_once_to_its_unchanged_conversation() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let b = ok(&s, json!({"action":"create","name":"小白"}));
    ok(
        &s,
        json!({"action":"choose","target":b,"service":"test","model":"local","expected":0}),
    );
    let post = |t: &Value, request: &str| {
        let r = admitted(&s, &send_live(&s, t, request, "private content"));
        status(&s, t, r, "Answered");
        r
    };
    let pending = |foreground: bool| ok(&s, json!({"action":"notices","foreground":foreground}));
    let ack = |card: &Value| {
        ok(
            &s,
            json!({"action":"acknowledge_notices","foreground":!card["system"].as_bool().unwrap(),"handled":[card]}),
        )
    };
    let reply =
        |card: &Value, text: &str| json!({"action":"reply_to_notice","notice":card,"text":text});
    let first = post(&a, "a");
    let card = pending(false)[0].clone();
    assert_eq!(card["kind"]["Answer"]["target"], a);
    assert_eq!(card["run"], first);
    assert!(!card.to_string().contains("private content"));
    assert_eq!(pending(false)[0], card);
    assert_eq!(call(&s, reply(&card, "more"))["error"], "stale");
    post(&b, "b");
    assert_eq!(ack(&card), 1);
    assert_eq!(ack(&card), 0);
    let mut forged = card.clone();
    forged["kind"]["Answer"]["target"] = b.clone();
    assert_eq!(call(&s, reply(&forged, "more"))["error"], "stale");
    let other = pending(true)[0].clone();
    assert_eq!(other["kind"]["Answer"]["target"], b);
    assert_eq!(ack(&other), 1);
    assert!(pending(false).as_array().unwrap().is_empty());
    assert_eq!(call(&s, reply(&other, "more"))["error"], "denied");
    let message = reply(&card, "more");
    let second = admitted(&s, &message);
    status(&s, &a, second, "Answered");
    assert_eq!(admitted(&s, &message), second);
    assert_eq!(call(&s, reply(&card, "different"))["error"], "conflict");
    let superseded = pending(false)[0].clone();
    assert_eq!(ack(&superseded), 1);
    post(&a, "newer");
    assert_eq!(call(&s, reply(&superseded, "later"))["error"], "stale");
    let before_close = pending(false)[0].clone();
    assert_eq!(ack(&before_close), 1);
    ok(&s, json!({"action":"create","name":"小白"}));
    post(&b, "other-new");
    let ambiguous = pending(false)[0].clone();
    assert_eq!(ambiguous["kind"]["Answer"]["can_reply"], false);
    assert_eq!(ack(&ambiguous), 1);
    assert_eq!(call(&s, reply(&ambiguous, "same name"))["error"], "denied");
    s.close()?;
    let owner = Credential::restore(key);
    let mut ports = Ports::default();
    ports.bind("test", 1, Model(calls.clone()), None)?;
    let reopened = Resident::start(Home::open(&dir.path().join("home"), &owner)?, owner, ports)?;
    assert_eq!(
        ok(&reopened, json!({"action":"notices","foreground":false})),
        json!([])
    );
    assert_eq!(
        call(&reopened, reply(&before_close, "old session"))["error"],
        "stale"
    );
    assert_eq!(calls.load(Ordering::SeqCst), 5);
    reopened.close()
}

#[test]
fn old_model_card_and_mixed_stale_batch_never_authorize_a_reply() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let b = ok(&s, json!({"action":"create","name":"小白"}));
    ok(
        &s,
        json!({"action":"choose","target":b,"service":"test","model":"local","expected":0}),
    );
    let first = admitted(&s, &send(&a, "first", "hello"));
    status(&s, &a, first, "Answered");
    let reserved = format!("inline:{first}");
    assert_eq!(call(&s, send(&a, &reserved, "hi"))["error"], "invalid");
    assert_eq!(
        call(
            &s,
            json!({"action":"replace","target":a,"request":reserved,"expected":first})
        )["error"],
        "invalid"
    );
    let second = admitted(&s, &send(&b, "second", "hello"));
    status(&s, &b, second, "Answered");
    let pending = || ok(&s, json!({"action":"notices","foreground":false}));
    let ack = |handled: Value| {
        ok(
            &s,
            json!({"action":"acknowledge_notices","foreground":false,"handled":handled}),
        )
    };
    let before = pending();
    assert_eq!(before.as_array().unwrap().len(), 2);
    let reselect = |target: &Value| {
        ok(
            &s,
            json!({"action":"choose","target":target,"service":"test","model":"local","expected":1}),
        )
    };
    assert_eq!(reselect(&a), 2);
    assert_eq!(ack(before.clone()), 0);
    assert_eq!(pending(), json!([before[1]]));
    assert_eq!(ack(pending()), 1);
    assert_eq!(reselect(&b), 2);
    assert_eq!(
        call(
            &s,
            json!({"action":"reply_to_notice","notice":before[1],"text":"reply"})
        )["error"],
        "stale"
    );
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    s.close()
}

#[test]
fn repeated_clock_wakes_claim_once_and_the_task_stays_out_of_chat() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let t = choose(&s);
    // A one-shot due within the next two seconds of the resident's clock.
    let soon = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
        + 2;
    let (y, m, d) = dalapp_kernel::channels::civil_from_days(soon.div_euclid(86_400));
    let second = soon.rem_euclid(86_400);
    let start = format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}",
        second / 3600,
        second / 60 % 60,
        second % 60
    );
    let plan = ok(
        &s,
        json!({"action":"schedule","target":t,"spec":{"instruction":"once","kind":"Work","mode":"Ask","notice":"All",
            "timing":{"start":start,"zone":"UTC","repeat":"once"}}}),
    );
    thread::sleep(Duration::from_millis(2100));
    for _ in 0..100 {
        s.wake()?;
    }
    let approvals = until(
        || ok(&s, json!({"action":"approvals"}))["channels"].clone(),
        |v| v[0].is_object(),
    );
    assert_eq!(approvals.as_array().unwrap().len(), 1);
    let after = ok(&s, json!({"action":"plan","id":plan["id"]}));
    assert_eq!(after["paused"], true);
    assert!(after["due"].is_null());
    assert_eq!(approvals[0]["action"]["Execute"]["plan"], plan["id"]);
    let ticket = &approvals[0]["ticket"];
    let run = ticket["run"].as_i64().unwrap();
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    let decide = json!({"action":"decide","target":t,"ticket":ticket,"approve":true});
    ok(&s, decide.clone());
    assert!(call(&s, decide).get("error").is_some());
    status(&s, &t, run, "Answered");
    assert_eq!(
        ok(&s, json!({"action":"task","run":run}))["outcome"],
        "Completed"
    );
    assert_eq!(
        ok(&s, json!({"action":"history","target":t,"limit":10}))["records"],
        json!([])
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    s.close()
}

#[test]
fn the_owner_manages_a_group_roster_and_member_work_through_the_resident() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let (a, b, c) = (choose(&s), choose(&s), choose(&s));
    let g = ok(
        &s,
        json!({"action":"create_group","title":"room","members":[a,b],"moderated":false}),
    );
    let room = &g["id"];
    let post = ok(
        &s,
        json!({"action":"post","room":room,"revision":g["revision"],"request":"q","body":"ask","mentions":[a]}),
    );
    let run = ok(
        &s,
        json!({"action":"mention","room":room,"revision":g["revision"],"post":post,"target":a}),
    )
    .as_i64()
    .unwrap();
    status(&s, &a, run, "Answered");
    let work = ok(
        &s,
        json!({"action":"group_work","room":room,"revision":g["revision"],"member":a}),
    );
    assert_eq!(work[0]["run"], run);
    assert!(work[0]["publication"].is_i64());
    // Invite an existing assistant and remove another at the shown revision only.
    let stale = json!({"action":"update_group","room":room,"revision":g["revision"],"title":"room",
        "members":[a,c],"moderated":false});
    let g2 = ok(&s, stale.clone());
    assert_eq!(call(&s, stale)["error"], "stale");
    let mut expected = vec![
        a["assistant"].as_str().unwrap(),
        c["assistant"].as_str().unwrap(),
    ];
    expected.sort();
    assert_eq!(g2["members"], json!(expected));
    assert_eq!(
        call(
            &s,
            json!({"action":"group_work","room":room,"revision":g2["revision"],"member":b})
        )["error"],
        "denied"
    );
    let listed = ok(&s, json!({"action":"groups","limit":10}));
    assert_eq!(listed.as_array().unwrap().len(), 1);
    ok(
        &s,
        json!({"action":"stop_group","room":room,"revision":g2["revision"]}),
    );
    ok(
        &s,
        json!({"action":"delete_group","room":room,"revision":g2["revision"]}),
    );
    assert_eq!(
        call(&s, json!({"action":"group","room":room}))["error"],
        "missing"
    );
    assert_eq!(
        ok(&s, json!({"action":"cancel_followups","target":a})),
        json!(0)
    );
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    s.close()
}

#[test]
fn manual_compression_previews_applies_and_rejects_stale_history_changes() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::new(AtomicUsize::new(0));
    let (s, _) = start(dir.path(), &calls)?;
    let target = ok(&s, json!({"action":"create","name":"compress"}));
    let models = ok(&s, json!({"action":"models","target":target}));
    assert!(models["policy"].as_i64().is_some());
    assert!(models["history_epoch"].as_i64().is_some());
    let sel = ok(
        &s,
        json!({"action":"choose","target":target,"expected":0,"service":"test","model":"local"}),
    )
    .as_i64()
    .unwrap();
    for i in 1..=3 {
        let models = ok(&s, json!({"action":"models","target":target}));
        let run = admitted(
            &s,
            &json!({
                "action":"send",
                "target":target,
                "request":format!("q{i}"),
                "text":format!("Question number {i} with enough content to compress cleanly."),
                "selection":sel,
                "policy":models["policy"],
                "history":models["history_epoch"],
            }),
        );
        let done = status(&s, &target, run, "Answered");
        assert_eq!(done["phase"], "Answered");
    }
    let preview = ok(
        &s,
        json!({"action":"preview_compression","target":target,"keep":1}),
    );
    assert!(preview["draft"].as_str().is_some_and(|d| !d.is_empty()));

    // A concurrent history change invalidates the preview token (Stale).
    let page = ok(&s, json!({"action":"history","target":target,"limit":10}));
    let first_seq = page["records"][0]["seq"].as_i64().unwrap();
    let rev = page["revision"].as_i64().unwrap();
    ok(
        &s,
        json!({"action":"pin","target":target,"seq":first_seq,"pinned":true,"revision":rev}),
    );
    let stale = call(
        &s,
        json!({"action":"apply_compression","plan":preview,"summary":"short summary"}),
    );
    assert_eq!(stale["error"], "stale");

    // Re-preview after unpinning and apply cleanly.
    let page2 = ok(&s, json!({"action":"history","target":target,"limit":10}));
    ok(
        &s,
        json!({"action":"pin","target":target,"seq":first_seq,"pinned":false,"revision":page2["revision"]}),
    );
    let fresh = ok(
        &s,
        json!({"action":"preview_compression","target":target,"keep":1}),
    );
    ok(
        &s,
        json!({"action":"apply_compression","plan":fresh,"summary":"concise summary"}),
    );
    s.close()
}
