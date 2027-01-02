//! The inference bytes are test-only. The launcher, IPC, request encoding,
//! parser, approvals, SQLite commit and crash/reopen checks are real.
use super::*;
use dalapp_host::local::model::{self, Binding};
use dalapp_resident::Protocol;
use std::{
    io::{self, Write},
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
};

struct Stopping<'a>(&'a AtomicBool);
impl Drop for Stopping<'_> {
    fn drop(&mut self) {
        self.0.store(true, Ordering::Release);
    }
}
fn input(action: &str, root: &Path, value: &impl serde::Serialize) -> io::Result<Child> {
    let mut child = command(action, root)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()?;
    child
        .stdin
        .take()
        .unwrap()
        .write_all(&serde_json::to_vec(value)?)?;
    Ok(child)
}
fn wait(mut read: impl FnMut() -> Value, matched: impl Fn(&Value) -> bool) -> Value {
    let deadline = Instant::now() + Duration::from_secs(6);
    loop {
        let value = read();
        if matched(&value) {
            return value;
        }
        assert!(Instant::now() < deadline, "last state: {value}");
        thread::sleep(Duration::from_millis(10));
    }
}
fn exchange(root: &Path, home: &str, intent: Value) -> Value {
    let request = json!({"protocol":PROTOCOL,"home":home,"intent":intent});
    serde_json::from_slice(&local::request(root, request.to_string().as_bytes()).unwrap()).unwrap()
}
fn ok(root: &Path, home: &str, intent: Value) -> Value {
    let reply = exchange(root, home, intent);
    reply.get("ok").unwrap_or_else(|| panic!("{reply}")).clone()
}
fn await_engine(
    binding: &Binding,
    root: &Path,
    listener: &thread::ScopedJoinHandle<'_, io::Result<()>>,
) -> Result<()> {
    let deadline = Instant::now() + Duration::from_secs(5);
    while let Err(e) = binding.check(root) {
        if listener.is_finished() || Instant::now() >= deadline {
            return Err(e);
        }
        thread::sleep(Duration::from_millis(10));
    }
    Ok(())
}
fn frame(id: &str, delta: Value, finish: Option<&str>) -> String {
    let item = json!({"id":id,"choices":[{"index":0,"delta":delta,"finish_reason":finish}]});
    format!("data: {item}\n\n")
}

#[test]
fn stop_and_shutdown_release_a_silent_stream_without_claiming_remote_cancellation() -> Result<()> {
    use std::sync::mpsc;
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = &dir.path().join("silent");
    let home = host::create(root)?;
    let binding = Binding {
        home: home.clone(),
        service: "isolated".into(),
        revision: 2,
        protocol: Protocol::ChatCompletions,
    };
    let (h, owner) = host::open(root)?;
    h.register_service(
        &owner,
        &dalapp_kernel::chat::Service {
            id: binding.service.clone(),
            revision: binding.revision,
            models: vec![dalapp_kernel::chat::Preset {
                name: "local".into(),
                window: 65536,
                reserve: 256,
                tools: false,
                reasoning: false,
                ..dalapp_kernel::chat::Preset::default()
            }],
        },
    )?;
    let mut targets = Vec::new();
    for label in ["stop", "killed", "shutdown"] {
        let target = h.create_assistant(&owner, label)?;
        h.select_model(&owner, &target, 0, &binding.service, "local")?;
        targets.push(target);
    }
    drop(h);
    let stop = AtomicBool::new(false);
    let (dispatched, started) = mpsc::channel();
    let (release, held) = mpsc::channel();
    let held = Mutex::new(held);
    thread::scope(|scope| -> Result<()> {
        let listener = scope.spawn(|| {
            model::serve(root, &stop, &binding, &|upload, out| {
                dispatched.send(upload.operation.to_owned()).unwrap();
                held.lock()
                    .unwrap()
                    .recv_timeout(Duration::from_secs(10))
                    .unwrap();
                assert!(out.write_all(b"data: late\n\n").is_err());
                Ok(())
            })
        });
        let stopping = Stopping(&stop);
        await_engine(&binding, root, &listener)?;
        let mut process =
            Running::wait_for(input("serve-local-model", root, &binding)?, root, &home)?;
        let call = |intent| ok(root, &home, intent);
        let mut sent = Vec::new();
        for (index, t) in targets.iter().enumerate() {
            let m = call(json!({"action":"models","target":t}));
            let message = json!({"action":"send","selection":m["revision"],"policy":m["policy"],"history":m["history_epoch"],"target":t,"text":"wait","request":format!("quiet-{index}")});
            let run = call(message.clone())["Admitted"]["run"].as_i64().unwrap();
            let id = started.recv_timeout(Duration::from_secs(5)).unwrap();
            sent.push((run, id));
            if index == 0 {
                assert_eq!(
                    call(json!({"action":"stop","target":t,"run":run})),
                    "Stopping"
                );
                let read = || call(json!({"action":"run","target":t,"run":run}));
                let result = wait(read, |v| v["phase"] == "Unconfirmed");
                assert_eq!(result["operations"][0]["outcome"], "Unknown");
            } else if index == 1 {
                // Kill after body delivery and before even one byte of reply.
                process.0.kill()?;
                process.0.wait()?;
                release.send(()).unwrap();
                process =
                    Running::wait_for(input("serve-local-model", root, &binding)?, root, &home)?;
                assert_eq!(call(message)["Admitted"]["run"], run);
                let status = call(json!({"action":"run","target":t,"run":run}));
                assert_eq!(status["phase"], "Unconfirmed");
                assert_eq!(status["operations"][0]["outcome"], "Unknown");
                continue;
            } else {
                host::shutdown(root)?;
                let deadline = Instant::now() + Duration::from_secs(5);
                while process.0.try_wait()?.is_none() {
                    assert!(
                        Instant::now() < deadline,
                        "shutdown blocked on first model byte"
                    );
                    thread::sleep(Duration::from_millis(10));
                }
                assert!(process.0.wait()?.success());
            }
            release.send(()).unwrap();
        }
        drop(stopping);
        listener.join().unwrap()?;
        assert!(started.try_recv().is_err());
        let (h, owner) = host::open(root)?;
        for (run, id) in sent {
            assert_eq!(
                h.status(&owner, run)?.phase,
                dalapp_kernel::Phase::Unconfirmed
            );
            let ops = h.operations(&owner, run)?;
            assert_eq!(ops.len(), 1);
            assert_eq!(ops[0].id, id);
            assert!(ops[0].receipt.is_none());
        }
        Ok(())
    })
}

#[test]
fn a_bound_child_consumes_real_sse_commits_only_after_review_and_never_replays_a_cut_stream()
-> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    #[cfg(target_os = "linux")]
    {
        let blocked = dir.path().join("blocked-forward");
        host::create(&blocked)?;
        std::fs::write(blocked.join("forward.sock"), b"unrelated")?;
        let mut failed = Running(command("serve", &blocked).stdout(Stdio::null()).spawn()?);
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Some(status) = failed.0.try_wait()? {
                assert!(!status.success());
                break;
            }
            assert!(
                Instant::now() < deadline,
                "blocked forward address left host running"
            );
            thread::sleep(Duration::from_millis(10));
        }
        assert!(host::open(&blocked).is_ok());
        assert!(!blocked.join("api.sock").exists());
    }
    let root = &dir.path().join("home");
    let home = host::create(root)?;
    let binding = Binding {
        home: home.clone(),
        service: "isolated".into(),
        revision: 2,
        protocol: Protocol::ChatCompletions,
    };
    let config = json!({"home":home,"service":binding.service,"revision":2,"models":[{"name":"local","window":65536,"reserve":256,"tools":true,"reasoning":false}]});
    let registered = input("register-models", root, &config)?.wait_with_output()?;
    assert!(registered.status.success());
    assert_eq!(
        serde_json::from_slice::<Value>(&registered.stdout).unwrap()["ok"]["revision"],
        2
    );
    let (h, owner) = host::open(root)?;
    let forward_target = h.create_assistant(&owner, "本机传话")?;
    h.select_model(&owner, &forward_target, 0, &binding.service, "local")?;
    let grant = h.bind(&owner, &forward_target, dalapp_kernel::Scope::Forward)?;
    drop(h);
    let forwarded_text = "本机传话合成样本";
    let stop = AtomicBool::new(false);
    let operations = Mutex::new(Vec::<String>::new());
    let arguments = Mutex::new(Value::Null);
    let engine = |upload: dalapp_resident::Upload<'_>, output: &mut dyn Write| -> io::Result<()> {
        let request: Value = serde_json::from_slice(upload.body)?;
        assert!(upload.model.is_none());
        assert_eq!(request["model"], "local");
        assert_eq!(request["stream"], true);
        let last = request["messages"].as_array().unwrap().last().unwrap();
        if last["content"] == forwarded_text {
            return output.write_all(
                (frame("forwarded", json!({"content":"收到合成样本"}), Some("stop"))
                    + "data: [DONE]\n\n")
                    .as_bytes(),
            );
        }
        let mut ids = operations.lock().unwrap();
        assert!(!ids.iter().any(|v| v == upload.operation));
        ids.push(upload.operation.to_owned());
        let wire = match ids.len() {
            1 => {
                assert!(
                    request["tools"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .any(|v| v["function"]["name"] == "render_office")
                );
                assert_eq!(last["content"], "制作周报");
                let call = json!({"index":0,"id":"office-1","type":"function","function":{"name":"render_office","arguments":arguments.lock().unwrap().to_string()}});
                frame("turn-1", json!({"tool_calls":[call]}), Some("tool_calls"))
                    + "data: [DONE]\n\n"
            }
            2 => {
                assert_eq!(last["role"], "tool");
                assert_eq!(last["tool_call_id"], "office-1");
                let receipt: Value = serde_json::from_str(last["content"].as_str().unwrap())?;
                assert_eq!(receipt["version"]["kind"], "docx");
                let publish = json!({"parts":[{"text":"周报"},{"file":receipt["version"]}]});
                let call = json!({"index":0,"id":"release-1","type":"function","function":{"name":"release_reply","arguments":publish.to_string()}});
                frame("turn-2", json!({"tool_calls":[call]}), Some("tool_calls"))
                    + "data: [DONE]\n\n"
            }
            3 => {
                assert_eq!(last["tool_call_id"], "release-1");
                frame("turn-3", json!({"content":"已完成"}), Some("stop")) + "data: [DONE]\n\n"
            }
            4 => frame("turn-4", json!({"content":"半截草稿"}), None),
            5 => {
                let call = json!({"index":0,"id":"write-1","type":"function","function":{"name":"file_write","arguments":arguments.lock().unwrap().to_string()}});
                frame("turn-5", json!({"tool_calls":[call]}), Some("tool_calls"))
                    + "data: [DONE]\n\n"
            }
            _ => panic!("unexpected replay"),
        };
        // Split a UTF-8 sequence or token across independent transport frames.
        let split = wire
            .char_indices()
            .find(|(_, c)| !c.is_ascii())
            .map_or(7, |(i, _)| i + 1);
        output.write_all(&wire.as_bytes()[..split])?;
        output.write_all(&wire.as_bytes()[split..])
    };
    thread::scope(|scope| -> Result<()> {
        let listener = scope.spawn(|| model::serve(root, &stop, &binding, &engine));
        let stopping = Stopping(&stop);
        await_engine(&binding, root, &listener)?;
        let other = Binding {
            protocol: Protocol::Responses,
            ..binding.clone()
        };
        assert!(matches!(other.check(root), Err(Error::Stale)));
        assert!(
            !input("serve-local-model", root, &other)?
                .wait_with_output()?
                .status
                .success()
        );
        assert!(operations.lock().unwrap().is_empty());
        let mut host_process =
            Running::wait_for(input("serve-local-model", root, &binding)?, root, &home)?;
        let call = |intent| ok(root, &home, intent);
        let forwarded = serde_json::to_vec(&json!({"protocol":PROTOCOL,"target":forward_target,"request":"sample","text":forwarded_text})).unwrap();
        let mut relay = command("forward-stdio", root)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()?;
        {
            let mut stdin = relay.stdin.take().unwrap();
            stdin.write_all(grant.credential.key_bytes())?;
            stdin.write_all(&forwarded)?;
        }
        let reply = relay.wait_with_output()?;
        assert!(reply.status.success());
        assert_eq!(reply.stdout, b"{\"ok\":null}\n");
        let lookup =
            json!({"action":"lookup","target":forward_target,"origin":grant.id,"request":"sample"});
        let relayed_run = call(lookup.clone()).as_i64().unwrap();
        assert_eq!(
            local::forward(root, &grant.credential, &forwarded)?,
            b"{\"ok\":null}"
        );
        let owner_envelope =
            json!({"protocol":PROTOCOL,"home":home,"intent":{"action":"shutdown"}});
        let reply = local::forward(
            root,
            &grant.credential,
            owner_envelope.to_string().as_bytes(),
        )?;
        assert!(
            serde_json::from_slice::<Value>(&reply)
                .unwrap()
                .get("error")
                .is_some()
        );
        let forwarded_status =
            || call(json!({"action":"run","target":forward_target,"run":relayed_run}));
        wait(forwarded_status, |v| v["phase"] == "Answered");
        assert!(
            call(json!({"action":"revoke_forwarder","target":forward_target,"origin":grant.id}))
                .is_null()
        );
        let reply = local::forward(root, &grant.credential, &forwarded)?;
        assert_eq!(
            serde_json::from_slice::<Value>(&reply).unwrap(),
            json!({"error":"denied"})
        );
        assert_eq!(call(lookup), relayed_run);

        let target = call(json!({"action":"create","name":"小林"}));
        let project = call(json!({"action":"project","target":target,"name":"周报"}));
        let office = call(json!({"action":"enable_office","target":target,"name":"办公"}));
        let found = call(json!({"action":"projects","target":target,"query":"报"}));
        assert_eq!(found[0], project);
        let file = json!({"action":"file_head","project":project["id"],"name":"report.docx"});
        *arguments.lock().unwrap() = json!({"service":office["id"],"format":"docx","spec":{"paragraphs":["本周交付"]},"destination":{"project":project["id"],"path":"report.docx"}});
        call(
            json!({"action":"choose","service":"isolated","model":"local","target":target,"expected":0}),
        );
        let m = call(json!({"action":"models","target":target}));
        let send = json!({"action":"send","selection":m["revision"],"policy":m["policy"],"history":m["history_epoch"],"target":target,"request":"first","text":"制作周报"});
        let run = call(send.clone())["Admitted"]["run"].as_i64().unwrap();
        let preview = wait(
            || call(json!({"action":"approvals"}))["tools"][0].clone(),
            Value::is_object,
        );
        assert_eq!(preview["call"]["arguments"], *arguments.lock().unwrap());
        assert_eq!(preview["run"], run);
        assert!(call(file.clone()).is_null());
        // The narrow phone action cannot approve an Office render, even with
        // the correct operation id. A full owner review can still decide it.
        let text_only = json!({"action":"approve_write","run":run,"operation":preview["operation"],"target":target});
        assert_eq!(exchange(root, &home, text_only)["error"], "stale");
        assert!(call(file.clone()).is_null());
        call(
            json!({"action":"review","run":run,"operation":preview["operation"],"target":target,"approve":true}),
        );
        let publish = wait(
            || call(json!({"action":"approvals"}))["tools"][0].clone(),
            Value::is_object,
        );
        let version = call(file.clone());
        assert_eq!(publish["recipient"], "private");
        assert_eq!(publish["call"]["arguments"]["parts"][1]["file"], version);
        let narrow = json!({"action":"approve_private_reply","target":target,"run":run,"operation":publish["operation"]});
        assert_eq!(exchange(root, &home, narrow)["error"], "stale");
        let published = json!({"action":"released","target":target,"run":run,"audience":"private"});
        assert!(
            exchange(root, &home, published.clone())
                .get("error")
                .is_some()
        );
        let generic = json!({"action":"review","run":run,"operation":publish["operation"],"target":target,"approve":true});
        assert_eq!(exchange(root, &home, generic)["error"], "denied");
        let review = call(
            json!({"action":"inspect_review","run":run,"operation":publish["operation"],"target":target}),
        );
        let media = &review["private_media"];
        assert_eq!(media["parts"][1]["sha256"], version["digest"]);
        assert_eq!(media["parts"][1]["file"]["id"], version["id"]);
        call(
            json!({"action":"approve_private_media","run":run,"operation":publish["operation"],
            "target":target,"parts_sha256":media["parts_sha256"]}),
        );
        let status = |run: i64| call(json!({"action":"run","run":run,"target":target}));
        let result = wait(|| status(run), |v| v["phase"] == "Answered");
        assert_eq!(result["operations"][0]["receipt"], "turn-1");
        assert_eq!(result["operations"][2]["receipt"], "turn-2");
        assert_eq!(result["operations"][4]["receipt"], "turn-3");
        assert_eq!(call(send)["Admitted"]["run"], run);
        assert_eq!(version["revision"], 1);
        let reply = call(published);
        assert_eq!(reply["parts"][1]["file"], version);
        let download =
            json!({"action":"download","target":target,"reply":reply,"position":1,"offset":0});
        let bytes: Vec<u8> = serde_json::from_value(call(download.clone())).unwrap();
        assert_eq!(version["size"], bytes.len());
        use sha2::{Digest, Sha256};
        let digest: String = Sha256::digest(&bytes)
            .iter()
            .map(|b| format!("{b:02x}"))
            .collect();
        assert_eq!(version["digest"], digest);
        let m2 = call(json!({"action":"models","target":target}));
        let lost = json!({"action":"send","selection":m2["revision"],"policy":m2["policy"],"history":m2["history_epoch"],"target":target,"request":"second","text":"继续"});
        let second = call(lost.clone())["Admitted"]["run"].as_i64().unwrap();
        let unknown = wait(|| status(second), |v| v["phase"] == "Unconfirmed");
        assert_eq!(
            unknown["operations"][0]["id"],
            operations.lock().unwrap()[3]
        );
        assert_eq!(unknown["operations"][0]["outcome"], "Unknown");
        // A second private conversation is waiting for owner review, not a
        // dispatched external effect. Kill this exact host with both states live.
        let writer = call(json!({"action":"create","name":"小林"}));
        let folder = call(json!({"action":"project","target":writer,"name":"笔记"}));
        *arguments.lock().unwrap() =
            json!({"destination":{"project":folder["id"],"path":"note.txt"},"text":"pending"});
        call(
            json!({"action":"choose","target":writer,"service":"isolated","model":"local","expected":0}),
        );
        let mw = call(json!({"action":"models","target":writer}));
        let waiting = json!({"action":"send","selection":mw["revision"],"policy":mw["policy"],"history":mw["history_epoch"],"target":writer,"request":"write-once","text":"记一下"});
        let pending = call(waiting.clone())["Admitted"]["run"].as_i64().unwrap();
        let check_pending = || call(json!({"action":"run","target":writer,"run":pending}));
        let op = wait(|| check_pending()["review"].clone(), Value::is_string);
        let inspect =
            json!({"action":"inspect_review","target":writer,"run":pending,"operation":op});
        assert_eq!(call(inspect.clone())["file"]["after"], "pending");
        let note = json!({"action":"file_head","project":folder["id"],"name":"note.txt"});
        assert!(call(note.clone()).is_null());
        host_process.0.kill()?;
        host_process.0.wait()?;
        let mut next = Running::wait_for(input("serve-local-model", root, &binding)?, root, &home)?;
        assert_eq!(call(waiting)["Admitted"]["run"], pending);
        let interrupted = check_pending();
        assert_eq!(interrupted["phase"], "Interrupted");
        assert!(interrupted["review"].is_null());
        assert_eq!(interrupted["operations"][1]["id"], op);
        assert_eq!(interrupted["operations"][1]["outcome"], "Failed");
        assert_eq!(exchange(root, &home, inspect)["error"], "stale");
        let late = json!({"action":"approve_write","target":writer,"run":pending,"operation":op});
        assert_eq!(exchange(root, &home, late)["error"], "stale");
        assert!(call(note).is_null());
        assert_eq!(call(lost)["Admitted"]["run"], second);
        let after_crash = status(second);
        assert_eq!(after_crash["phase"], "Unconfirmed");
        assert!(after_crash["resume_step"].is_null());
        assert_eq!(
            after_crash["operations"][0]["id"],
            unknown["operations"][0]["id"]
        );
        call(json!({"action":"reconcile","target":target,"run":second,
            "operation":after_crash["operations"][0]["id"],"receipt":"confirmed-by-test-engine"}));
        assert_eq!(status(second)["phase"], "Interrupted");
        assert_eq!(call(file), version);
        assert_eq!(call(download.clone()), json!(bytes));
        call(json!({"action":"withdraw","target":target,"run":run}));
        assert_eq!(exchange(root, &home, download)["error"], "denied");
        assert_eq!(operations.lock().unwrap().len(), 5);
        host::shutdown(root)?;
        assert!(next.0.wait()?.success());
        assert!(local::forward(root, &grant.credential, &forwarded).is_err());
        drop(stopping);
        listener.join().unwrap()?;
        Ok(())
    })
}
