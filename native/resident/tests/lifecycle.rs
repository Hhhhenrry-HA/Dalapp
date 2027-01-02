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
// Reopening a pending bubble must not acknowledge a queue entry, cause a
// second charge, or mistake a sibling's receipt for this conversation.
fn pending_bubble(s: &Resident, address: &Value, id: &str) -> Value {
    let packet = json!({
        "message":{"id":id,"role":"USER","content":"pending","attachments":[],"createdAt":123},
        "revision":1,"model":"selected","mode":"ASK","during":null,"later":false
    })
    .to_string();
    let mut saved = ok(
        s,
        json!({"action":"outbox","address":address,
        "change":{"op":"save","id":id,"packet":packet}}),
    );
    for event in ["detached", "dispatch"] {
        saved = ok(
            s,
            json!({"action":"outbox","address":address,
            "change":{"op":"move","id":id,"revision":saved[0]["revision"],"event":event}}),
        );
    }
    json!({"action":"pending_local","address":address})
}
// A late acknowledgement belongs to the original destination and attempt.
// Local reconciliation must never turn a remote unknown into a retry.
#[test]
fn remote_outbox_is_not_settled_by_the_phone_or_an_older_attempt() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let mail =
        |address: &str, change: Value| json!({"action":"outbox","address":address,"change":change});
    let address = "host:A:B";
    let save = |id: &str| json!({"op":"save","id":id,"packet":"same text"});
    let step = |row: &Value, event: &str| {
        mail(
            address,
            json!({"op":"move","id":"a","revision":row[0]["revision"],"event":event}),
        )
    };
    let first = ok(&s, mail(address, save("a")));
    assert_eq!(first, ok(&s, mail(address, save("a"))));
    assert_eq!(call(&s, mail("host:A:C", save("a")))["error"], "conflict");
    let pending = ok(&s, step(&ok(&s, step(&first, "detached")), "dispatch"));
    let second = ok(&s, mail(address, save("b")));
    s.close()?;
    let owner = Credential::restore(key);
    let s = Resident::start(
        Home::open(&dir.path().join("home"), &owner)?,
        owner,
        Ports::default(),
    )?;
    let read = mail(address, json!({"op":"read"}));
    assert_eq!(
        call(&s, json!({"action":"pending_local","address":address}))["error"],
        "missing"
    );
    assert_eq!(ok(&s, read.clone()), json!([pending[0], second[0]]));
    assert_eq!(ok(&s, mail("host:A:C", json!({"op":"read"}))), json!([]));
    for event in ["retry", "discard"] {
        assert_eq!(call(&s, step(&pending, event))["error"], "stale");
    }
    let failed = ok(&s, step(&pending, "failed"));
    let active = ok(&s, step(&ok(&s, step(&failed, "retry")), "dispatch"));
    assert_eq!(call(&s, step(&pending, "accepted"))["error"], "stale");
    let accepted = ok(&s, step(&active, "accepted"));
    assert_eq!(call(&s, step(&accepted, "retry"))["error"], "stale");
    ok(&s, step(&accepted, "published"));
    assert_eq!(ok(&s, read.clone()), second);
    ok(&s, mail(address, json!({"op":"retire"})));
    assert_eq!(ok(&s, read), json!([]));
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    s.close()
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
            Message::User(q) if q == "find the original delivery" => {
                turn.calls.push(ToolCall {
                    id: "history".into(),
                    name: "search_work".into(),
                    arguments: json!({"query":"change dates"}),
                });
            }
            Message::Tool { id, value } if id == "history" => {
                let hit = &value[0];
                turn.calls.push(ToolCall {
                    id: "inspect".into(),
                    name: "agent_status".into(),
                    arguments: json!({"id":hit["id"],"run":hit["run"]}),
                });
            }
            Message::Tool { id, value } if id == "inspect" => {
                assert!(
                    value["recent"][0]["text"]
                        .as_str()
                        .unwrap()
                        .starts_with("changed")
                );
                turn.text = "found original delivery".into();
            }
            Message::User(q) if q == "primary needs help" => {
                // Start four primary conversations before allowing any of
                // them to dispatch their child. None can finish on its own.
                let deadline = Instant::now() + Duration::from_secs(4);
                while self.0.load(Ordering::SeqCst) < 4 {
                    if Instant::now() >= deadline || !progress(Delta::Text(String::new())) {
                        return Err(Error::Stale);
                    }
                    thread::sleep(Duration::from_millis(5));
                }
                turn.calls.push(ToolCall {
                    id: "help".into(),
                    name: "spawn_agent".into(),
                    arguments: json!({"title":"核对","instruction":"独立交付"}),
                });
            }
            Message::Tool { id, value } if id == "help" => {
                turn.calls.push(ToolCall {
                    id: "receive".into(),
                    name: "wait_agent".into(),
                    arguments: json!({"id":value["id"],"run":value["run"]}),
                });
            }
            Message::Tool { id, value } if id == "receive" => {
                assert_eq!(value["recent"][0]["text"], "result");
                turn.text = "received".into();
            }
            Message::User(q) if q == "split private plan" => {
                assert!(r.tools.iter().any(|s| s.name == "spawn_agent"));
                for id in ["first", "second"] {
                    turn.calls.push(ToolCall {
                        id: id.into(),
                        name: "spawn_agent".into(),
                        arguments: json!({"title":"核对","instruction":"hold"}),
                    });
                }
            }
            Message::Tool { id, value } if id == "second" => {
                let worker = value["id"].as_str().unwrap();
                turn.calls.push(ToolCall {
                    id: "gather".into(),
                    name: "wait_agent".into(),
                    arguments: json!({"id":worker,"run":value["run"]}),
                });
            }
            Message::Tool { id, value } if id == "gather" => {
                assert_eq!(value["instruction"], "hold");
                let first = value["recent"][0]["text"].as_str().unwrap();
                assert!(first.starts_with("changed"));
                // The queued turn already owns the head. Pagination must still
                // return exactly the remaining characters from this delivery.
                assert_eq!(value["next"].as_u64(), Some(first.chars().count() as u64));
                turn.calls.push(ToolCall {
                    id: "remainder".into(),
                    name: "agent_status".into(),
                    arguments: json!({"id":value["work"]["id"],"run":value["work"]["run"],"offset":value["next"]}),
                });
            }
            Message::Tool { id, value } if id == "remainder" => {
                let Message::Tool { value: first, .. } = &r.messages[r.messages.len() - 3] else {
                    panic!()
                };
                assert_eq!(first["work"]["run"], value["work"]["run"]);
                assert_eq!(
                    first["recent"][0]["text"].as_str().unwrap().to_owned()
                        + value["recent"][0]["text"].as_str().unwrap(),
                    format!("changed{}出处", "日期".repeat(1800))
                );
                assert!(value["next"].is_null());
                turn.text = "gathered".into();
            }
            Message::User(q) if q == "work followup" => {
                assert!(matches!(r.messages.first(), Some(Message::User(t)) if t=="hold"));
                assert!(
                    r.tools
                        .iter()
                        .all(|s| s.name != "spawn_agent" && s.name != "history_search")
                );
                assert!(
                    r.messages
                        .iter()
                        .any(|m| matches!(m,Message::User(t) if t=="change dates"))
                );
                assert!(
                    !r.messages
                        .iter()
                        .any(|m| matches!(m,Message::User(t) if t=="split private plan"))
                );
                turn.text = "finished followup".into();
            }
            Message::User(q) if q == "continue after stop" => {
                assert!(matches!(r.messages.as_slice(),
                    [Message::User(first), Message::User(change), Message::User(_)]
                    if first == "hold" && change == "keep original dates"));
            }
            Message::User(q) if q == "hold" || q == "keep original dates" => {
                progress(Delta::Reasoning("not a public answer".into()));
                progress(Delta::Text(
                    if q == "hold" { "draft" } else { "part two" }.into(),
                ));
                let start = Instant::now();
                while progress(Delta::Text(String::new())) {
                    if start.elapsed() > Duration::from_secs(6) {
                        return Err(Error::Unconfirmed);
                    }
                    thread::sleep(Duration::from_millis(5));
                }
            }
            Message::User(q) if q == "lost" => return Err(Error::Unconfirmed),
            Message::User(q) if q == "change dates" => {
                assert!(matches!(&r.messages[..], [
                    Message::User(first),
                    Message::Assistant{text,reasoning:None,calls},
                    Message::User(_)
                ] if first=="hold" && text=="draft" && calls.is_empty()));
                turn.text = if r.tools.iter().any(|s| s.name == "spawn_agent") {
                    "changed".into()
                } else {
                    format!("changed{}出处", "日期".repeat(1800))
                };
            }
            Message::User(q) if q == "next question" => {
                assert!(matches!(&r.messages[..], [
                    Message::User(first),
                    Message::Assistant{text,..},
                    Message::User(correction),
                    Message::Assistant{text:answer,..},
                    Message::User(_)
                ] if first=="hold" && text=="draft" && correction=="change dates" && answer=="changed"));
            }
            Message::User(q) if q == "after the edit" => {
                assert!(
                    matches!(&r.messages[r.messages.len()-2],Message::Tool{id,value} if id=="a" && value["revision"]==2)
                );
            }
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
    let page = ok(&s, json!({"action":"peer_dialog","target":t}));
    let old_view = dalapp_kernel::chat::Seen {
        selection: page["selection"].as_i64().unwrap(),
        history: page["history"].as_i64().unwrap(),
        policy: page["policy"].as_i64().unwrap() + 1,
        compaction: None,
    };
    let rejected = s.forward_seen(&grant.credential, msg.to_string().as_bytes(), old_view);
    assert_eq!(
        serde_json::to_value(rejected).unwrap(),
        json!({"error":"stale"})
    );
    assert_eq!(
        call(
            &s,
            json!({"action":"lookup","target":t,"origin":grant.id,"request":"one"})
        )["error"],
        "missing"
    );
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
    let visible = |run: i64| json!({"action":"turn_progress","target":target,"run":run});
    assert_eq!(ok(&s, visible(run))["resume_step"], first["resume_step"]);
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
    let frame = ok(&s, visible(run));
    assert_eq!(frame["receipt"]["id"], *op);
    assert!(frame["resume_step"].is_null());
    let reconcile = json!({"action":"reconcile","target":target,"run":run,"operation":op,"receipt":"checked-outside"});
    ok(&s, reconcile.clone());
    assert_eq!(call(&s, reconcile)["error"], "stale");
    let closed = status(&s, &target, run, "Interrupted");
    assert_eq!(closed["operations"][0]["outcome"], "Reconciled");
    assert!(closed["resume_step"].is_null());
    assert!(ok(&s, visible(run))["receipt"].is_null());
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

// Multiple waiting primary conversations must not stall an admitted child
// or leave the owner paying for repeated status calls.
#[test]
fn waiting_primary_conversations_do_not_starve_their_own_work() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let mut all = vec![];
    for n in 0..4 {
        let t = choose(&s);
        let run = admitted(&s, &send(&t, &format!("parent-{n}"), "primary needs help"));
        all.push((t, run));
    }
    for (t, run) in all {
        status(&s, &t, run, "Answered");
    }
    assert_eq!(calls.load(Ordering::SeqCst), 16);
    s.close()
}

// A work thread can spend real money. A stale click must not launch or stop
// another run, or copy a sibling's input to the main conversation.
#[test]
fn independent_background_work_uses_the_same_runner_without_sharing_conversations() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let b = choose(&s);
    let mut request = send(&a, "main", "split private plan");
    request["compaction"] = json!({"percent":80});
    let main = admitted(&s, &request);
    let list = json!({"action":"work_list","target":a,"limit":32});
    let jobs = until(
        || ok(&s, list.clone())["items"].take(),
        |j| j.as_array().unwrap().len() == 2,
    );
    let second = jobs[0]["run"].as_i64().unwrap();
    let first = jobs[1]["run"].as_i64().unwrap();
    assert_eq!(jobs[0]["title"], jobs[1]["title"]);
    assert_ne!(second, first);
    let mut single = list.clone();
    single["limit"] = json!(1);
    let newest = ok(&s, single.clone());
    assert_eq!(newest["items"][0]["run"], second);
    assert_eq!(newest["more"], second);
    single["before"] = newest["more"].clone();
    let oldest = ok(&s, single);
    assert_eq!(oldest["items"][0]["run"], first);
    assert!(oldest["more"].is_null());
    let visible = |run: i64| {
        until(
            || ok(&s, json!({"action":"run","target":a,"run":run})),
            |r| r["progress"]["text"] == "draft",
        )
    };
    let old = visible(first);
    let other = visible(second);
    let watch = |id: i64| json!({"action":"turn_progress","target":a,"thread":id,"run":second});
    assert_eq!(call(&s, watch(first))["error"], "missing");
    let progress = ok(&s, watch(second));
    assert_eq!(progress["progress"]["text"], "draft");
    assert_eq!(progress["turn"]["input_token"], other["input_token"]);
    let stopped_queue = pending_bubble(&s, &jobs[1]["address"], "must-not-send");
    ok(
        &s,
        json!({"action":"offer_input","target":a,"run":first,"token":old["input_token"],
        "input":{"request":"must-not-send","text":"only after success","later":true}}),
    );
    assert_eq!(ok(&s, stopped_queue.clone())[0]["state"], "checking");
    let page = |t: &Value, id: i64| json!({"action":"work_page","target":t,"id":id,"limit":1});
    assert_eq!(call(&s, page(&b, second))["error"], "missing");
    ok(
        &s,
        json!({"action":"offer_input","target":a,"run":first,"token":old["input_token"],
        "input":{"request":"amend","text":"keep original dates","later":false}}),
    );
    until(
        || ok(&s, json!({"action":"run","target":a,"run":first})),
        |r| r["progress"]["text"] == "part two",
    );
    ok(&s, json!({"action":"stop","target":a,"run":first}));
    status(&s, &a, first, "Stopped");
    assert_eq!(ok(&s, stopped_queue)[0]["state"], "failed");
    let offer = |token: &Value, id: &str, text: &str, later: bool| {
        json!({"action":"offer_input","target":a,"run":second,"token":token,
        "input":{"request":id,"text":text,"later":later}})
    };
    assert_eq!(
        call(
            &s,
            offer(&old["input_token"], "intruder", "wrong window", false)
        )["error"],
        "stale"
    );
    let work_receipt = pending_bubble(&s, &jobs[0]["address"], "after");
    let wrong = pending_bubble(&s, &jobs[1]["address"], "note");
    for (id, text, later) in [
        ("after", "work followup", true),
        ("note", "change dates", false),
    ] {
        ok(&s, offer(&other["input_token"], id, text, later));
    }
    status(&s, &a, second, "Answered");
    status(&s, &a, main, "Answered");
    let latest = ok(&s, page(&a, second));
    let followup = latest["work"]["run"].as_i64().unwrap();
    assert_ne!(followup, second);
    status(&s, &a, followup, "Answered");
    assert_eq!(ok(&s, work_receipt), json!([]));
    assert_eq!(call(&s, wrong)["error"], "conflict");
    let mut previous = page(&a, second);
    previous["before"] = json!(followup);
    assert_eq!(ok(&s, previous)["turns"][0]["lines"][2]["id"], "note");
    assert_eq!(
        call(&s, json!({"action":"lookup","target":a,"request":"note"}))["error"],
        "missing"
    );
    let search =
        |t: &Value| json!({"action":"search_work","target":t,"query":"change dates","limit":10});
    assert_eq!(ok(&s, search(&a))[0]["id"], second);
    assert_eq!(ok(&s, search(&b)), json!([]));
    let lookup =
        |id, request: &str| json!({"action":"lookup_work","target":a,"id":id,"request":request});
    assert_eq!(ok(&s, lookup(second, "note")), second);
    assert_eq!(ok(&s, lookup(second, "after")), followup);
    assert_eq!(call(&s, lookup(first, "note"))["error"], "missing");
    let current = ok(&s, page(&a, second));
    assert_eq!(current["turns"][0]["lines"][0]["id"], "after");
    let mut follow = json!({"action":"continue_work", "target":a, "input":{
        "id":second, "expected":followup, "request":"again", "text":"work followup",
        "selection":current["selection"],"policy":current["policy"],"compaction":{"percent":80}
    }});
    for field in ["expected", "policy", "selection"] {
        let mut stale = follow.clone();
        stale["input"][field] = json!(0);
        assert_eq!(call(&s, stale)["error"], "stale");
    }
    let p = ok(&s, json!({"action":"timeline","target":a,"limit":20}));
    assert_eq!(p["turns"].as_array().unwrap().len(), 1);
    assert_eq!(
        p["turns"][0]["lines"].as_array().unwrap().last().unwrap()["message"]["Assistant"]["text"],
        "gathered"
    );
    ok(
        &s,
        json!({"action":"clear_private","target":a,"revision":p["revision"]}),
    );
    let last = ok(&s, follow.clone()).as_i64().unwrap();
    status(&s, &a, last, "Answered");
    assert_eq!(ok(&s, follow.clone()), last);
    follow["input"]["text"] = json!("different");
    assert_eq!(call(&s, follow)["error"], "conflict");
    s.sample(&dir.path().join("sample"))?;
    s.close()?;
    let owner = Credential::restore(key);
    let mut ports = Ports::default();
    ports.bind("test", 1, Model(calls.clone()), None)?;
    let s = Resident::start(Home::open(&dir.path().join("home"), &owner)?, owner, ports)?;
    assert_eq!(ok(&s, list)["items"].as_array().unwrap().len(), 2);
    assert_eq!(ok(&s, lookup(second, "again")), last);
    let recall = admitted(
        &s,
        &send_live(&s, &a, "recall", "find the original delivery"),
    );
    status(&s, &a, recall, "Answered");
    assert_eq!(
        ok(&s, page(&a, second))["turns"][0]["lines"][1]["message"]["Assistant"]["text"],
        "finished followup"
    );
    let delete =
        |expected: i64| json!({"action":"delete_work","target":a,"id":second,"expected":expected});
    assert_eq!(call(&s, delete(second))["error"], "stale");
    ok(&s, delete(last));
    assert_eq!(call(&s, lookup(second, "again"))["error"], "missing");
    assert_eq!(ok(&s, search(&a)), json!([]));
    let stopped = ok(&s, page(&a, first));
    assert_eq!(stopped["work"]["phase"], "Stopped");
    let resumed = ok(
        &s,
        json!({"action":"continue_work","target":a,"input":{
            "id":first,"expected":first,"request":"resume","text":"continue after stop",
            "selection":stopped["selection"],"policy":stopped["policy"],"compaction":{"percent":80}
        }}),
    )
    .as_i64()
    .unwrap();
    status(&s, &a, resumed, "Answered");
    assert_eq!(calls.load(Ordering::SeqCst), 14);
    s.close()
}

// A worker must retain the assignment through repeated cuts. A missing or
// misrouted preset can expose private content or spend the owner's money.
#[test]
fn background_and_private_chat_keep_the_same_explicit_summary_service() -> Result<()> {
    use dalapp_kernel::chat::{ModelRecord, ReasoningEffort, Usage};
    const ASK: &str = "交付蓝色样稿的行号和出处";
    const ANSWER: &str = "蓝色样稿见第十九行";
    struct Engine {
        writer: bool,
        calls: Arc<AtomicUsize>,
    }
    impl ChatModel for Engine {
        fn generate(
            &self,
            op: &str,
            r: &Request,
            _: &mut dyn FnMut(Delta) -> bool,
        ) -> Result<Turn> {
            self.calls.fetch_add(1, Ordering::SeqCst);
            let mut out = Turn {
                receipt: op.into(),
                text: String::new(),
                reasoning: None,
                calls: vec![],
            };
            assert_eq!(r.model, "local");
            if self.writer {
                assert!(r.tools.is_empty());
                assert_eq!(r.settings.max_output, Some(256));
                assert!(serde_json::to_vec(r).unwrap().len() <= 4096 - 256);
                assert!(
                    matches!(r.messages.first(), Some(Message::User(goal)) if goal.starts_with(ASK))
                );
                assert!(
                    !r.messages
                        .iter()
                        .any(|m| matches!(m,Message::User(s) if s.contains("主聊秘密")))
                );
                out.text = if r.messages.iter().any(
                    |m| matches!(m,Message::Summary(t)|Message::User(t) if t.contains("第十九行")),
                ) {
                    ANSWER.into()
                } else {
                    "继续核对原始文件。".into()
                };
                return Ok(out);
            }
            assert_eq!(r.settings.reasoning_effort, Some(ReasoningEffort::High));
            assert_eq!(r.settings.max_output, Some(1024));
            assert!(serde_json::to_vec(r).unwrap().len() <= 16384 - 1024);
            let make = |id: &str, name: &str, arguments: Value| ToolCall {
                id: id.into(),
                name: name.into(),
                arguments,
            };
            let first = r
                .messages
                .iter()
                .find_map(|m| {
                    if let Message::User(s) = m {
                        Some(s)
                    } else {
                        None
                    }
                })
                .unwrap();
            if let Some(data) = first.strip_prefix("主聊秘密:") {
                match r.messages.last().unwrap() {
                    Message::User(_) => out.calls.push(make(
                        "split",
                        "spawn_agent",
                        json!({"title":"查原件","instruction":format!("{ASK}:{data}")}),
                    )),
                    Message::Tool { id, value } if id == "split" => {
                        out.calls
                            .push(make("collect", "wait_agent", json!({"id":value["id"]})))
                    }
                    Message::Tool { id, value } if id == "collect" => {
                        assert!(
                            value["recent"]
                                .as_array()
                                .unwrap()
                                .iter()
                                .any(|m| m["text"] == ANSWER)
                        );
                        out.text = "已收到交付".into();
                    }
                    other => panic!("unexpected {other:?}"),
                }
            } else {
                assert!(r.tools.iter().any(|t| t.name == "file_read"));
                assert!(
                    r.tools
                        .iter()
                        .all(|t| t.name != "history_search" && t.name != "spawn_agent")
                );
                let data = first.strip_prefix(&format!("{ASK}:")).unwrap();
                match r.messages.last().unwrap() {
                    Message::User(_) => out.calls.push(make(
                        "read",
                        "file_read",
                        serde_json::from_str(data).unwrap(),
                    )),
                    Message::Summary(t) if t.contains(ANSWER) => out.text = ANSWER.into(),
                    other => panic!("unexpected {other:?}"),
                }
            }
            Ok(out)
        }
        fn generate_reported(
            &self,
            op: &str,
            r: &Request,
            _: &[Option<Value>],
            f: &mut dyn FnMut(Delta) -> bool,
        ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
            let answer = self.generate(op, r, f)?;
            Ok((
                answer,
                None,
                Some(Usage {
                    input: Some(27),
                    output: Some(6),
                    ..Usage::default()
                }),
            ))
        }
    }
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let owner = Credential::issue()?;
    let home = Home::create(&dir.path().join("home"), &owner)?;
    let mut ports = Ports::default();
    let chat = Arc::<AtomicUsize>::default();
    let writer = Arc::<AtomicUsize>::default();
    for (id, summary, count) in [
        ("test", false, chat.clone()),
        ("notes", true, writer.clone()),
    ] {
        let reserve = if summary { 256 } else { 1024 };
        home.register_service(
            &owner,
            &Service {
                id: id.into(),
                revision: 1,
                models: vec![Preset {
                    name: "local".into(),
                    record: Some(ModelRecord {
                        id: id.into(),
                        display_name: "同名".into(),
                    }),
                    window: if summary { 4096 } else { 16384 },
                    reserve,
                    tools: !summary,
                    reasoning: !summary,
                    reasoning_effort: (!summary).then_some(ReasoningEffort::High),
                    max_output: Some(reserve as u32),
                    ..Preset::default()
                }],
            },
        )?;
        ports.bind(
            id,
            1,
            Engine {
                writer: summary,
                calls: count,
            },
            None,
        )?;
    }
    let s = Resident::start(home, owner, ports)?;
    let t = choose(&s);
    let project = ok(&s, json!({"action":"project","target":t,"name":"稿件"}))["id"].clone();
    let choice = ok(
        &s,
        json!({"action":"prepare_import","target":t,"project":project,"name":"稿件.txt","base":null}),
    );
    let body = format!("第十九行：蓝色样稿。{}", "原始记录。".repeat(1800));
    let v = ok(
        &s,
        json!({"action":"new_upload","choice":choice,"bytes":body.as_bytes()}),
    );
    let input = json!({"project":project,"version":v["id"]});
    let mut request = send_live(&s, &t, "main", &format!("主聊秘密:{input}"));
    request["compaction"] = json!({"percent":70,"record":"missing"});
    assert_eq!(call(&s, request.clone())["error"], "missing");
    assert_eq!(chat.load(Ordering::SeqCst), 0);
    request["compaction"]["record"] = json!("notes");
    let run = admitted(&s, &request);
    // Observe the actual dispatch and the worker before checking collection.
    // Polling only the waiting parent hides the failed step and its receipts.
    let work = until(
        || ok(&s, json!({"action":"work_list","target":t,"limit":1}))["items"].take(),
        |list| list[0]["id"].is_i64(),
    );
    let id = work[0]["id"].as_i64().unwrap();
    assert_eq!(work[0]["run"], id);
    let worker = status(&s, &t, id, "Answered");
    let n = writer.load(Ordering::SeqCst);
    assert!(n > 1);
    let main = status(&s, &t, run, "Answered");
    assert!(
        !main["operations"]
            .as_array()
            .unwrap()
            .iter()
            .any(|o| o["summary"] == true)
    );
    let receipts = worker["operations"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|op| op["summary"] == true)
        .collect::<Vec<_>>();
    assert_eq!(receipts.len(), n);
    assert!(
        receipts
            .iter()
            .all(|op| op["summary_usage"]["input"] == 27 && op["outcome"] == "Confirmed")
    );
    let page = ok(
        &s,
        json!({"action":"work_page","target":t,"id":id,"limit":1}),
    );
    let lines = page["turns"][0]["lines"].as_array().unwrap();
    assert_eq!(lines[2]["message"]["Tool"]["value"]["text"], body);
    assert_eq!(
        lines.last().unwrap()["message"]["Assistant"]["text"],
        ANSWER
    );
    assert_eq!(chat.load(Ordering::SeqCst), 5);
    s.close()
}

#[test]
fn input_belongs_to_one_live_reply_and_a_queue_item_waits_for_its_commit() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let b = choose(&s);
    let run = admitted(&s, &send(&a, "original", "hold"));
    let current = until(
        || ok(&s, json!({"action":"run","target":a,"run":run})),
        |v| v["progress"]["text"] == "draft",
    );
    let token = &current["input_token"];
    let offer = |target: &Value, id: &str, text: &str, later: bool| {
        json!({
            "action":"offer_input","target":target,"run":run,"token":token,
            "input":{"request":id,"text":text,"later":later}
        })
    };
    assert_eq!(
        call(&s, offer(&b, "wrong", "intrude", false))["error"],
        "stale"
    );
    let queued_bubble = pending_bubble(&s, &a["assistant"], "second");
    let queued = offer(&a, "second", "next question", true);
    ok(&s, queued.clone());
    ok(&s, queued);
    assert_eq!(
        call(&s, offer(&a, "second", "changed payload", true))["error"],
        "conflict"
    );
    let lookup = |id: &str| json!({"action":"lookup","target":a,"request":id});
    assert_eq!(call(&s, lookup("second"))["error"], "missing");
    assert_eq!(ok(&s, queued_bubble.clone())[0]["state"], "checking");
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    pending_bubble(&s, &a["assistant"], "adjust");
    ok(&s, offer(&a, "adjust", "change dates", false));
    status(&s, &a, run, "Answered");
    assert_eq!(ok(&s, lookup("adjust")), run);
    let next = ok(&s, lookup("second")).as_i64().unwrap();
    assert_ne!(run, next);
    status(&s, &a, next, "Answered");
    // A committed addition and its queued successor both retire at once.
    assert_eq!(ok(&s, queued_bubble.clone()), json!([]));
    assert_eq!(ok(&s, queued_bubble), json!([]));
    assert_eq!(
        ok(
            &s,
            json!({"action":"outbox","address":a["assistant"],"change":{"op":"read"}})
        ),
        json!([])
    );
    assert_eq!(calls.load(Ordering::SeqCst), 3);
    let first = ok(&s, json!({"action":"timeline","target":a,"limit":1}));
    let second = ok(
        &s,
        json!({"action":"timeline","target":a,"limit":1,"after":first["next"]}),
    );
    assert_eq!(first["turns"][0]["lines"][0]["id"], "second");
    assert!(first["read_mark"].is_number() && second["read_mark"].is_null());
    let rows = &second["turns"][0]["lines"];
    assert_eq!(rows[0]["id"], "original");
    assert_eq!(rows[1]["message"]["Assistant"]["text"], "draft");
    assert_eq!(rows[2]["id"], "adjust");
    assert_eq!(rows[3]["message"]["Assistant"]["text"], "changed");
    assert_eq!(
        call(&s, offer(&a, "late", "old page", false))["error"],
        "stale"
    );
    assert_eq!(
        call(&s, send_live(&s, &a, "adjust", "change dates"))["error"],
        "conflict"
    );
    s.close()?;
    let owner = Credential::restore(key);
    let h = Home::open(&dir.path().join("home"), &owner)?;
    let target = serde_json::from_value(a).unwrap();
    let page = h.history(&owner, &target, "dates", None, 10)?;
    assert_eq!(page.records.len(), 1);
    let record = &page.records[0];
    let reopened = h.timeline(&owner, &target, "dates", None, 10)?;
    assert_eq!(
        serde_json::to_value(&reopened.turns[0].lines).unwrap(),
        *rows
    );
    assert_eq!(record.additions.len(), 1);
    assert_eq!(record.additions[0].fragment.as_deref(), Some("draft"));
    assert_eq!(record.additions[0].text, "change dates");
    assert_eq!(record.answer.as_deref(), Some("changed"));
    assert_eq!(h.answer_trace(&owner, &target, run)?.len(), 3);
    h.forget_question(&owner, &target, run)?;
    assert!(
        h.history(&owner, &target, "dates", None, 10)?
            .records
            .is_empty()
    );
    assert!(matches!(
        h.lookup_private(&owner, &target, None, "adjust"),
        Err(Error::Missing)
    ));
    assert!(matches!(
        h.submit(
            &owner,
            &dalapp_kernel::Submission {
                target,
                request: "adjust".into(),
                text: "change dates".into(),
                base: None
            }
        ),
        Err(Error::Conflict)
    ));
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
    let review = status(&s, &t, run, "Requesting");
    let watch = json!({"action":"turn_progress","target":t,"run":run});
    let shown = ok(&s, watch.clone());
    assert_eq!(shown["review"], approval["operation"]);
    assert_eq!(shown["turn"]["input_token"], review["input_token"]);
    ok(
        &s,
        json!({"action":"offer_input","target":t,"run":run,"token":review["input_token"],
        "input":{"request":"during-review","text":"after the edit","later":false}}),
    );
    assert_eq!(ok(&s, json!({"action":"approvals"}))["tools"][0], approval);
    assert_eq!(
        ok(&s, json!({"action":"recall","target":t,"query":""}))[0]["body"],
        "old"
    );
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
    assert_eq!(
        ok(
            &s,
            json!({"action":"lookup","target":t,"request":"during-review"})
        ),
        run
    );
    let page = ok(&s, json!({"action":"history","target":t,"limit":1}));
    assert_eq!(page["records"][0]["additions"][0]["after_batch"], 1);
    let timeline = ok(&s, json!({"action":"timeline","target":t,"limit":1}));
    let entries = &timeline["turns"][0]["lines"];
    assert_eq!(entries[2]["message"]["Tool"]["value"]["revision"], 2);
    assert_eq!(entries[3]["id"], "during-review");
    let saved = ok(&s, watch);
    assert_eq!(saved["turn"]["phase"], "Answered");
    assert!(saved["turn"]["batch"].is_number() && saved["turn"]["input"].is_number());
    assert!(
        saved["turn"]["input_token"].is_null()
            && saved["review"].is_null()
            && saved["progress"].is_null()
    );
    // Editing the initial prompt must not erase the owner's later input
    // or carry old tool calls into a new, paid attempt.
    let next = ok(
        &s,
        json!({"action":"prepare_replacement","target":t,"expected":run,
            "request":"replace-initial","edit":"revised request",
            "seen":{"selection":timeline["selection"],"policy":timeline["policy"],"history":timeline["revision"]}}),
    );
    let edited = ok(&s, json!({"action":"timeline","target":t,"limit":1}));
    let lines = edited["turns"][0]["lines"].as_array().unwrap();
    assert_eq!(lines.len(), 2);
    assert_eq!(lines[0]["message"]["User"], "revised request");
    assert_eq!(lines[1]["id"], "during-review");
    assert_eq!(lines[1]["message"]["User"], "after the edit");
    assert_eq!(edited["turns"][0]["version"], next["run"]);
    assert_eq!(
        ok(&s, json!({"action":"recall","target":t,"query":""}))[0]["revision"],
        2
    );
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
    assert_eq!(preview["reviewable"], true);
    let mut generic = inspect.clone();
    generic["action"] = json!("review");
    generic["approve"] = json!(true);
    assert_eq!(call(&s, generic)["error"], "denied");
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

    // Refusal must remain possible when rendering the original would hide
    // part of the pending change. A hand-built approval cannot bypass it.
    let unsafe_base = upload("unsafe.txt", Value::Null, "before\u{202e}after".as_bytes());
    let (run, request) = propose("unsafe", "unsafe.txt", unsafe_base["id"].clone());
    let blocked = ok(&s, request.clone());
    assert_eq!(blocked["reviewable"], false);
    assert!(blocked["approval"].is_null());
    let mut allow = request.clone();
    allow["action"] = json!("approve_write");
    assert_eq!(call(&s, allow)["error"], "denied");
    ok(
        &s,
        json!({"action":"review","target":t,"run":run,"operation":request["operation"],"approve":false}),
    );
    status(&s, &t, run, "Changed");
    assert_eq!(
        ok(
            &s,
            json!({"action":"file_head","project":project,"name":"unsafe.txt"})
        ),
        unsafe_base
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
    assert_eq!(calls.load(Ordering::SeqCst), 5);
    s.close()
}

// A system share must survive reopening as an addition to the original draft.
// Losing an attachment or sending the draft without confirmation leaks data.
#[test]
fn share_and_cancel_only_release_unclaimed_device_copies() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let target = choose(&s);
    let address = &target["assistant"];
    ok(
        &s,
        json!({"action":"draft","address":address,"edit":{"text":"prior","files":[]}}),
    );
    let root = dir.path().join("home");
    for name in [" ", "a\nb", "a\u{202e}b", "a\u{2028}b", "a\u{e0001}b"] {
        assert_eq!(
            call(&s, json!({"action":"prepare_attachment","name":name}))["error"],
            "invalid"
        );
    }
    let prepare = || ok(&s, json!({"action":"prepare_attachment","name":"note.txt"}));
    let first = prepare();
    let second = prepare();
    let id = first["id"].as_str().unwrap();
    let other = second["id"].as_str().unwrap();
    assert_ne!(id, other);
    assert_eq!(first["mime"], "application/octet-stream");
    let path = |id: &str| root.join(format!("incoming-{id}"));
    let inspect =
        |input: &Value| json!({"action":"inspect_attachment","input":input,"shared":true});
    std::fs::write(path(other), "-----BEGIN OPENSSH PRIVATE KEY-----")?;
    assert_eq!(call(&s, inspect(&second))["error"], "denied");
    std::fs::write(path(id), "shared")?;
    let mut forged = first.clone();
    forged["name"] = json!("note\u{2066}.txt");
    assert_eq!(call(&s, inspect(&forged))["error"], "invalid");
    let attachment = ok(&s, inspect(&first));
    let edited = ok(
        &s,
        json!({"action":"accept_share","address":address,"text":"added","files":[attachment]}),
    );
    ok(&s, json!({"action":"discard_share","files":[id,other]}));
    assert!(path(id).exists() && !path(other).exists());
    // A copy interrupted before inspection, a reservation without bytes and
    // an unrelated file whose name happens to look like a staging id.
    let interrupted = prepare();
    let abandoned = interrupted["id"].as_str().unwrap();
    std::fs::write(path(abandoned), "partial")?;
    let empty = prepare();
    let queued = prepare();
    let pending = queued["id"].as_str().unwrap();
    std::fs::write(path(pending), "pending")?;
    let packet = json!({"message":{"attachments":[ok(&s, inspect(&queued))]}}).to_string();
    ok(
        &s,
        json!({"action":"outbox","address":"queued-only",
        "change":{"op":"save","id":"unsent","packet":packet}}),
    );
    let unknown = "11111111-1111-4111-8111-111111111111";
    std::fs::write(path(unknown), "unrelated")?;
    ok(&s, json!({"action":"discard_share","files":[unknown]}));
    s.close()?;
    let s = Resident::start(
        Home::open(&root, &Credential::restore(key))?,
        Credential::restore(key),
        Ports::default(),
    )?;
    let draft = ok(&s, json!({"action":"draft","address":address}));
    assert_eq!(draft, edited);
    assert_eq!(std::fs::read(path(id))?, b"shared");
    assert_eq!(std::fs::read(path(pending))?, b"pending");
    ok(
        &s,
        json!({"action":"outbox","address":"queued-only","change":{"op":"retire"}}),
    );
    assert!(!path(pending).exists());
    assert!(!path(abandoned).exists());
    assert_eq!(std::fs::read(path(unknown))?, b"unrelated");
    assert_eq!(call(&s, inspect(&empty))["error"], "missing");
    assert_eq!(draft["text"], "prior\nadded");
    assert_eq!(draft["files"][0], attachment);
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    s.close()
}

fn inline_reply(card: &Value, text: &str, unlocked: bool) -> Value {
    let surface =
        |unlocked: bool| json!({"unlocked":unlocked,"permitted":true,"posted":true,"timely":true});
    let reply = card["reply"].as_str().expect("replyable card");
    json!({"action":"phone_reply","run":card["notice"]["run"],"reply":reply,"text":text,"received":surface(true),"current":surface(unlocked)})
}

// Duplicate delivery may never buy a second completion or consume the editor's unsent text.
#[test]
fn phone_reply_rechecks_settings_and_keeps_the_editor_draft() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let target = choose(&s);
    let address = &target["assistant"];
    ok(
        &s,
        json!({"action":"draft","address":address,"edit":{"text":"unsent","files":[]}}),
    );
    let controls = |enabled: bool| {
        let seen = ok(&s, json!({"action":"phone_controls"}));
        let next = json!({"alerts":true,"inline_reply":enabled,"assistant":true,"share":[]});
        ok(&s, json!({"action":"phone_controls","edit":[seen,next]}));
    };
    controls(true);
    let run = ok(
        &s,
        json!({"action":"quick_question","system":true,"target":target,"request":"panel","text":"hello"}),
    );
    status(&s, &target, run.as_i64().unwrap(), "Answered");
    let signals = ok(&s, json!({"action":"phone_signals","foreground":false}));
    let notice = &signals["cards"][0]["notice"];
    assert_eq!(notice["run"], run);
    ok(
        &s,
        json!({"action":"acknowledge_notices","foreground":false,"handled":[notice]}),
    );
    let reply = inline_reply(&signals["cards"][0], "ok", true);
    let mut wrong_run = reply.clone();
    wrong_run["run"] = json!(run.as_i64().unwrap() + 1);
    assert_eq!(ok(&s, wrong_run), "Expired");
    let next = admitted(&s, &reply);
    status(&s, &target, next, "Answered");
    assert_eq!(admitted(&s, &reply), next);
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    assert_eq!(
        ok(&s, json!({"action":"draft","address":address}))["text"],
        "unsent"
    );
    let signal = ok(&s, json!({"action":"phone_signals","foreground":false}));
    let previous = &signal["cards"][0]["notice"];
    ok(
        &s,
        json!({"action":"acknowledge_notices","foreground":false,"handled":[previous]}),
    );
    let newer = admitted(&s, &send_live(&s, &target, "newer", "different request"));
    status(&s, &target, newer, "Answered");
    let failed = ok(&s, inline_reply(&signal["cards"][0], "recover", true));
    assert_eq!(failed, "Retained");
    let pending = ok(&s, json!({"action":"reply_draft","address":address}));
    assert_eq!(pending["run"], next);
    assert_eq!(
        ok(&s, json!({"action":"draft","address":address}))["text"],
        "unsent"
    );
    let accept = json!({"action":"reply_draft","address":address,"run":next,"accept":true});
    assert_eq!(ok(&s, accept.clone())["text"], "unsent\nrecover");
    assert_eq!(call(&s, accept)["error"], "stale");
    assert_eq!(calls.load(Ordering::SeqCst), 3);
    s.close()
}

// A revoked or locked phone must not dispatch a paid request. Only its owner
// can recover the original input once, even after discarding or reopening.
#[test]
fn retained_phone_reply_cannot_later_send_or_overwrite_another_chat() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, key) = start(dir.path(), &calls)?;
    let target = choose(&s);
    let other = ok(&s, json!({"action":"create","name":"小白"}));
    let address = &target["assistant"];
    let controls = |enabled: bool| {
        let seen = ok(&s, json!({"action":"phone_controls"}));
        let next = json!({"alerts":true,"inline_reply":enabled,"assistant":false,"share":[]});
        ok(&s, json!({"action":"phone_controls","edit":[seen,next]}));
    };
    let card = |request: &str| {
        let run = admitted(&s, &send_live(&s, &target, request, "hello"));
        status(&s, &target, run, "Answered");
        let signals = ok(&s, json!({"action":"phone_signals","foreground":false}));
        let notice = &signals["cards"][0]["notice"];
        assert_eq!(notice["run"], run);
        ok(
            &s,
            json!({"action":"acknowledge_notices","foreground":false,"handled":[notice]}),
        );
        signals["cards"][0].clone()
    };
    let keep = |card: &Value| inline_reply(card, "draft", false);
    let read = json!({"action":"reply_draft","address":address});
    controls(true);
    let first = card("first");
    let send = inline_reply(&first, "draft", true);
    let mut wrong = first.clone();
    let mut notice = first["notice"].clone();
    notice["kind"]["Answer"]["target"] = other;
    wrong["reply"] = json!(notice.to_string());
    assert_eq!(ok(&s, keep(&wrong)), "Expired");
    controls(false);
    assert_eq!(ok(&s, send.clone()), "Retained");
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    controls(true);
    assert_eq!(ok(&s, send.clone()), "Expired");
    let discard = json!({"action":"reply_draft","address":address,"run":first["notice"]["run"],"accept":false});
    ok(&s, discard);
    assert_eq!(ok(&s, send), "Expired");
    assert_eq!(ok(&s, keep(&first)), "Expired");
    assert!(ok(&s, read.clone()).is_null());
    let second = card("second");
    assert_eq!(ok(&s, keep(&second)), "Retained");
    assert_eq!(ok(&s, read.clone())["run"], second["notice"]["run"]);
    s.close()?;
    let owner = Credential::restore(key);
    let reopened = Resident::start(
        Home::open(&dir.path().join("home"), &owner)?,
        owner,
        Ports::default(),
    )?;
    assert!(ok(&reopened, read).is_null());
    assert_eq!(ok(&reopened, keep(&second)), "Expired");
    assert_eq!(calls.load(Ordering::SeqCst), 2);
    reopened.close()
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

/// The owner client and the VPS share this gate; misclassifying a write as a
/// reconnectable read could repeat a billed turn or create a second schedule.
#[track_caller]
fn paired(s: &Resident, input: Value, read: bool) -> Value {
    let intent: dalapp_resident::Intent = serde_json::from_value(input.clone()).unwrap();
    assert_eq!(intent.phone_read(), Some(read));
    ok(s, input)
}

#[test]
fn paired_search_opens_only_the_original_assistants_turn() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let (a, b) = (choose(&s), choose(&s));
    for (target, key, body) in [
        (&a, "first", "visible-needle"),
        (&b, "other", "private-needle"),
        (&a, "second", "more-needle"),
    ] {
        let run = admitted(&s, &send_live(&s, target, key, body));
        status(&s, target, run, "Answered");
    }
    let mut search = json!({"action":"find_messages","scope":{"kind":"private","target":a},
        "query":"needle","limit":1});
    let first = paired(&s, search.clone(), true);
    assert_eq!(first["hits"][0]["text"], "more-needle");
    search["after"] = first["next"].clone();
    let next = paired(&s, search, true);
    assert!(next["next"].is_null());
    let hit = &next["hits"][0];
    let mut focus = json!({"action":"peer_dialog","target":a,"focus":[hit["seq"],hit["revision"]]});
    let page = paired(&s, focus.clone(), true);
    assert_eq!(page["records"][0]["question"], "visible-needle");
    focus["target"] = b;
    assert_eq!(call(&s, focus)["error"], "stale");
    let global: dalapp_resident::Intent = serde_json::from_value(
        json!({"action":"find_messages","scope":{"kind":"all"},"query":"needle","limit":1}),
    )
    .unwrap();
    assert_eq!(global.phone_read(), None);
    s.close()
}

#[test]
fn paired_group_retries_keep_one_roster_and_one_billed_mention() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let mirror = paired(
        &s,
        json!({"action":"paired_group","request":"b".repeat(64),
            "title":"Remote only","announcement":"","members":[]}),
        false,
    );
    assert_eq!(mirror["members"], json!([]));
    paired(
        &s,
        json!({"action":"send_group","room":mirror["id"],"revision":mirror["revision"],
            "input":{"request":"local","mentions":[],"body":"hello","files":[]}}),
        false,
    );
    paired(
        &s,
        json!({"action":"post","room":mirror["id"],"revision":mirror["revision"],
            "request":"bridge:answer","body":"reply","mentions":[]}),
        false,
    );
    let posts = paired(
        &s,
        json!({"action":"posts","room":mirror["id"],"limit":8}),
        true,
    );
    assert_eq!(posts[2]["mirrored"], true);
    let outbound = paired(
        &s,
        json!({"action":"public_feed","room":mirror["id"],"revision":mirror["revision"],"after":0}),
        true,
    );
    assert_eq!(outbound.as_array().unwrap().len(), 1);
    assert_eq!(outbound[0]["body"], "hello");
    assert_eq!(calls.load(Ordering::SeqCst), 0);
    let (a, b) = (choose(&s), choose(&s));
    let create = json!({"action":"paired_group","request":"a".repeat(64),
        "title":"Shared","announcement":"","members":[a]});
    let group = paired(&s, create.clone(), false);
    assert_eq!(paired(&s, create.clone(), false), group);
    let room = &group["id"];
    let input = json!({"action":"send_group","room":room,"revision":group["revision"],
        "input":{"request":"bridge:post","mentions":[a],"body":"hello","files":[]}});
    let accepted = paired(&s, input.clone(), false);
    let receipt = paired(
        &s,
        json!({"action":"post_receipt","room":room,"request":"bridge:post"}),
        true,
    );
    assert_eq!(receipt, accepted);
    assert_eq!(paired(&s, input.clone(), false), accepted);
    let work = ok(
        &s,
        json!({"action":"group_work","room":room,"revision":group["revision"],"member":a}),
    );
    assert_eq!(work.as_array().unwrap().len(), 1);
    status(&s, &a, work[0]["run"].as_i64().unwrap(), "Answered");
    assert_eq!(calls.load(Ordering::SeqCst), 1);
    paired(
        &s,
        json!({"action":"update_group","room":room,"revision":group["revision"],
        "members":[b],"title":"Shared","moderated":false}),
        false,
    );
    assert_eq!(call(&s, create)["error"], "stale");
    assert_eq!(call(&s, input)["error"], "stale");
    s.close()
}

#[test]
fn paired_task_creation_uses_the_remote_workspace_and_delete_checks_the_revision() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let calls = Arc::default();
    let (s, _) = start(dir.path(), &calls)?;
    let a = choose(&s);
    let project = paired(
        &s,
        json!({"action":"project","target":a,"name":"Work"}),
        false,
    );
    let options = paired(&s, json!({"action":"task_options"}), true);
    let person = options["people"]
        .as_array()
        .unwrap()
        .iter()
        .find(|person| person["target"] == a)
        .unwrap();
    // A new assistant already has one private workspace. With two available,
    // the editor must send the explicit choice instead of guessing a default.
    assert!(person["personal"].is_null());
    let space = person["workspaces"]
        .as_array()
        .unwrap()
        .iter()
        .find(|space| space["id"] == project["id"])
        .unwrap();
    let create = json!({"action":"save_plan","edit":{"title":"Brief","instruction":"Prepare a brief",
        "notice":"All","timing":{"start":"2099-01-01T10:00","zone":"UTC","repeat":"once"},
        "assignment":{"Assistant":{"target":a,"policy":person["policy"],"workspace":space,
        "service":"test","service_revision":1,"model":"local","mode":"Ask","kind":"Work"}}}});
    let id = paired(&s, create, false);
    let list = json!({"action":"plans","limit":10});
    let plans = paired(&s, list.clone(), true);
    assert_eq!(plans[0]["id"], id);
    assert_eq!(&plans[0]["workspace"], space);
    let mut delete = json!({"action":"delete_plan","id":id,"revision":plans[0]["revision"]});
    let paused = paired(
        &s,
        json!({"action":"pause","id":id,"revision":delete["revision"]}),
        false,
    );
    assert_eq!(call(&s, delete.clone())["error"], "stale");
    delete["revision"] = paused["revision"].clone();
    paired(&s, delete, false);
    assert_eq!(paired(&s, list, true), json!([]));
    assert_eq!(calls.load(Ordering::SeqCst), 0);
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
fn manual_compression_and_new_topic_keep_the_addressed_originals_until_owner_deletion() -> Result<()>
{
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
                "text":format!("Question number {i}: {}", "recorded material ".repeat(400)),
                "selection":sel,
                "policy":models["policy"],
                "history":models["history_epoch"],
            }),
        );
        let done = status(&s, &target, run, "Answered");
        assert_eq!(done["phase"], "Answered");
    }
    let manual = |request: &str| {
        let m = ok(&s, json!({"action":"models","target":target}));
        json!({"action":"compact_private","target":target,"request":request,"seen":{
            "history":m["history_epoch"],"policy":m["policy"],"selection":sel,"compaction":{"percent":0}
        }})
    };
    // An edit after the dialog opened cannot charge the owner.
    let stale = manual("stale");
    let page = ok(&s, json!({"action":"history","target":target,"limit":10}));
    let first_seq = page["records"][0]["seq"].as_i64().unwrap();
    let rev = page["revision"].as_i64().unwrap();
    ok(
        &s,
        json!({"action":"pin","target":target,"seq":first_seq,"pinned":true,"revision":rev}),
    );
    assert_eq!(call(&s, stale)["error"], "stale");
    assert_eq!(calls.load(Ordering::SeqCst), 3);
    let page2 = ok(&s, json!({"action":"history","target":target,"limit":10}));
    ok(
        &s,
        json!({"action":"pin","target":target,"seq":first_seq,"pinned":false,"revision":page2["revision"]}),
    );
    // Repeated taps identify one billable run; background memory writes
    // have independent receipts and do not add questions to the timeline.
    let extra = admitted(&s, &send_live(&s, &target, "last", "do not summarize"));
    status(&s, &target, extra, "Answered");
    let request = manual("manual");
    let id = ok(&s, request.clone()).as_i64().unwrap();
    let result = status(&s, &target, id, "Compacted");
    assert_eq!(result["operations"][0]["summary"], true);
    assert_eq!(ok(&s, request), id);
    assert_eq!(
        ok(&s, json!({"action":"run","target":target,"run":id}))["operations"],
        result["operations"]
    );
    let page = ok(&s, json!({"action":"timeline","target":target,"limit":10}));
    assert_eq!(page["turns"].as_array().unwrap().len(), 4);
    assert!(page["checkpoint"]["through"].is_i64());
    let tail = page["turns"][0]["seq"].as_i64().unwrap();
    ok(
        &s,
        json!({"action":"new_topic","target":target,"revision":page["revision"]}),
    );
    let page = ok(&s, json!({"action":"timeline","target":target,"limit":10}));
    assert_eq!(page["topics"], json!([tail]));
    assert!(page["checkpoint"].is_null());
    assert_eq!(page["turns"].as_array().unwrap().len(), 4);
    let address = json!({"action":"journal_location","seq":first_seq});
    assert_eq!(ok(&s, address.clone())["owner"], target["assistant"]);
    let matches = ok(
        &s,
        json!({"action":"history","target":target,"search":"recorded material","limit":10}),
    );
    assert_eq!(matches["records"].as_array().unwrap().len(), 3);
    until(
        || ok(&s, json!({"action":"maintenance_wake"})),
        |value| value == false,
    );
    s.sample(&dir.path().join("manual-sample"))?;
    ok(
        &s,
        json!({"action":"clear_private","target":target,"revision":page["revision"]}),
    );
    assert_eq!(call(&s, address)["error"], "missing");
    assert_eq!(
        call(
            &s,
            json!({"action":"lookup","target":target,"request":"manual"})
        )["error"],
        "missing"
    );
    s.close()
}
