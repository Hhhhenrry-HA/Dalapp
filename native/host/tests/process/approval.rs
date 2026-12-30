use super::*;
use dalapp_host::commands::Commands;
use dalapp_kernel::{
    Credential, Home, Result,
    chat::{Preset, Service},
    resources::{Effect, Kind, ResourceHost, Resources},
};
use dalapp_resident::{PROTOCOL, Ports, Protocol, Resident};
use serde_json::{Value, json};

fn until(mut poll: impl FnMut() -> Value, ready: impl Fn(&Value) -> bool) -> Value {
    let start = Instant::now();
    loop {
        let current = poll();
        if ready(&current) {
            return current;
        }
        assert!(start.elapsed() < Duration::from_secs(10), "{current}");
        thread::sleep(Duration::from_millis(10));
    }
}

#[cfg(target_os = "linux")]
#[test]
fn the_same_name_never_authorizes_a_new_program_or_project_directory() -> Result<()> {
    use dalapp_kernel::resources::{Control, Outcome, Request};
    use std::os::unix::fs::{PermissionsExt, symlink};

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let owner = Credential::issue()?;
    let home = Home::create(&dir.path().join("home"), &owner)?;
    let target = home.create_assistant(&owner, "ops")?;
    let mut commands = Commands::default();
    let resources = Resources::new(&home, &owner, &commands);
    let project = resources.create(Kind::Project, Some(&target), "work", "")?;
    let service = resources.create(Kind::Command, Some(&target), "run", "fixed")?;
    let work = dir.path().join("project");
    let tools = dir.path().join("tools");
    fs::create_dir(&work)?;
    fs::create_dir(&tools)?;
    let program = tools.join("task");
    fs::copy(env::current_exe()?, &program)?;
    fs::set_permissions(&program, fs::Permissions::from_mode(0o700))?;
    let configured = dir.path().join("configured");
    symlink(&program, &configured)?;
    let register = |commands: &mut Commands| {
        let spec = worker(&work, "exit")?;
        let mut cmd = Command::new(&configured);
        cmd.args(spec.get_args())
            .env(MODE, "exit")
            .current_dir(&work);
        commands.register(service.clone(), &project, cmd, CONFIRM)
    };
    fs::set_permissions(&tools, fs::Permissions::from_mode(0o777))?;
    assert!(matches!(
        register(&mut commands),
        Err(dalapp_kernel::Error::Denied)
    ));
    fs::set_permissions(&tools, fs::Permissions::from_mode(0o700))?;
    register(&mut commands)?;

    let invoke = || {
        commands.invoke(
            "approved",
            &service,
            Request::Command {
                project: &project.id,
                input: None,
                arguments: &[],
            },
            &Control::preview(&|| false),
        )
    };
    let old = dir.path().join("old");
    fs::rename(&work, &old)?;
    fs::create_dir(&work)?;
    assert!(matches!(invoke()?, Outcome::NotSent));
    assert!(!work.join("completed").exists());
    assert!(!old.join("completed").exists());
    fs::remove_dir(&work)?;
    fs::rename(old, &work)?;
    fs::rename(&program, tools.join("previous"))?;
    fs::copy(env::current_exe()?, &program)?;
    assert!(matches!(invoke()?, Outcome::NotSent));
    assert!(!work.join("completed").exists());
    Ok(())
}

#[test]
fn only_the_registered_project_and_empty_arguments_can_run_after_approval() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let work = dir.path().join("work");
    fs::create_dir(&work)?;
    let overflow_work = dir.path().join("overflow");
    let live_work = dir.path().join("live");
    fs::create_dir(&overflow_work)?;
    fs::create_dir(&live_work)?;
    let marker = work.join("completed");
    let owner = Credential::issue()?;
    let reopen = Credential::restore(*owner.key_bytes());
    let home = Home::create(&dir.path().join("home"), &owner)?;
    let target = home.create_assistant(&owner, "A")?;
    home.register_service(
        &owner,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "test".into(),
                tools: true,
                reasoning: false,
                window: 262144,
                reserve: 256,
                ..Preset::default()
            }],
        },
    )?;
    home.select_model(&owner, &target, 0, "local", "test")?;
    let mut commands = Commands::default();
    let resources = Resources::new(&home, &owner, &commands);
    let make = |name| resources.create(Kind::Project, Some(&target), name, "");
    let project = make("original")?;
    let other = make("another")?;
    let service = resources.create(Kind::Command, Some(&target), "run", "registered")?;
    let overflow = resources.create(Kind::Command, Some(&target), "overflow", "registered")?;
    let live = resources.create(Kind::Command, Some(&target), "live", "registered")?;
    drop(resources);
    for (item, cwd, mode) in [
        (&service, &work, "output"),
        (&overflow, &overflow_work, "overflow"),
        (&live, &live_work, "live"),
    ] {
        commands.register(
            item.clone(),
            &project,
            worker(cwd, mode)?,
            Duration::from_secs(8),
        )?;
    }
    let mut edited = service.clone();
    edited.revision += 1;
    assert!(!commands.available(&edited));
    let mut ports = Ports::default().with_resources(commands);
    ports.stream("local",1,Protocol::ChatCompletions,None,move|upload|{
        let request:Value=serde_json::from_slice(upload.body).unwrap();
        let last=request["messages"].as_array().unwrap().last().unwrap();
        let (delta,finish)=if last["role"]=="tool" {
            let result:Value=serde_json::from_str(last["content"].as_str().unwrap()).unwrap();
            let question = request["messages"].as_array().unwrap().iter()
                .rfind(|m| m["role"] == "user").unwrap();
            match question["content"].as_str().unwrap() {
                "other" | "args" =>
                    assert_eq!(result,json!({"ok":false,"error":"tool_not_sent","sent":false})),
                "overflow" =>
                    assert_eq!(result,json!({"ok":false,"error":"tool_failed","sent":true,"retryable":false})),
                "approved" => {
                    assert_eq!(result["code"],0);
                    let stdout=result["stdout"].as_str().unwrap();
                    let stderr=result["stderr"].as_str().unwrap();
                    assert!(stdout.contains(&"O".repeat(NORMAL_BYTES)));
                    assert!(!stdout.contains("EEEE"));
                    assert_eq!(stderr,"E".repeat(NORMAL_BYTES));
                }
                other => panic!("unexpected response for {other}"),
            }
            (json!({"content":"ok"}),"stop")
        } else {
            let case=last["content"].as_str().unwrap();
            let id=if case=="other" {&other.id} else {&project.id};
            let args=if case=="args" {vec!["supplied"]} else {vec![]};
            let command = match case {
                "overflow" => &overflow.id,
                "live" => &live.id,
                _ => &service.id,
            };
            let arguments=json!({"service":command,"project":id,"arguments":args});
            (json!({"tool_calls":[{"id":"run-once","index":0,"type":"function","function":{"name":"command","arguments":arguments.to_string()}}]}),"tool_calls")
        };
        let event=json!({"id":upload.operation,"choices":[{"index":0,"delta":delta,"finish_reason":finish}]});
        Ok(io::Cursor::new(format!("data: {event}\n\ndata: [DONE]\n\n")))
    })?;
    let resident = Resident::start(home, owner, ports)?;
    let exchange = |intent: Value| -> Value {
        let request = json!({"home":resident.identity(),"protocol":PROTOCOL,"intent":intent});
        serde_json::from_slice(&resident.exchange(request.to_string().as_bytes())).unwrap()
    };
    let call = |intent: Value| {
        let reply = exchange(intent);
        reply.get("ok").unwrap_or_else(|| panic!("{reply}")).clone()
    };
    let mut failed = Vec::new();
    for case in ["other", "args", "deny", "overflow", "live", "approved"] {
        let m = call(json!({"action":"models","target":target}));
        let send = json!({
            "action":"send",
            "selection":m["revision"],
            "policy":m["policy"],
            "history":m["history_epoch"],
            "target":target,
            "request":case,
            "text":case
        });
        let run = call(send.clone())["Admitted"]["run"].as_i64().unwrap();
        let pending = until(
            || call(json!({"action":"approvals"}))["tools"][0].clone(),
            Value::is_object,
        );
        assert!(!marker.exists());
        let tail = json!({"action":"command_tail","target":target,"run":run,"operation":pending["operation"]});
        if case == "live" {
            assert!(exchange(tail.clone()).get("ok").is_none());
        }
        call(
            json!({"action":"review","target":target,"operation":pending["operation"],"run":run,"approve":case!="deny"}),
        );
        let observed = if case == "live" {
            until(
                || exchange(tail.clone())["ok"].clone(),
                |value| {
                    let Ok(bytes) = serde_json::from_value::<Vec<u8>>(value["bytes"].clone())
                    else {
                        return false;
                    };
                    let text = String::from_utf8_lossy(&bytes);
                    assert_eq!(value["total"], bytes.len());
                    text.contains("stdout-ready") && text.contains("stderr-ready")
                },
            );
            let watch = Observed::open(&live_work.join(PID))?;
            call(json!({"action":"stop","target":target,"run":run}));
            Some(watch)
        } else {
            None
        };
        let status = until(
            || call(json!({"action":"run","target":target,"run":run})),
            |v| {
                matches!(
                    v["phase"].as_str(),
                    Some("Answered" | "Failed" | "Changed" | "Stopped")
                )
            },
        );
        assert_eq!(call(send)["Admitted"]["run"], run);
        match case {
            "approved" => {
                assert_eq!(status["phase"], "Answered", "{status}");
                assert_eq!(status["operations"][1]["outcome"], "Confirmed");
                assert!(marker.exists());
            }
            "other" | "args" | "overflow" => {
                // The assistant got the failure and finished the conversation.
                // Check the failed action itself after reopening the database.
                assert_eq!(status["phase"], "Answered", "{status}");
                assert_eq!(status["operations"].as_array().unwrap().len(), 3);
                assert_eq!(status["operations"][1]["id"], pending["operation"]);
                failed.push((
                    pending["operation"].as_str().unwrap().to_owned(),
                    case == "overflow",
                ));
                assert_eq!(
                    overflow_work.join("completed").is_file(),
                    case == "overflow"
                );
                assert!(!marker.exists());
            }
            "live" => {
                assert_eq!(status["phase"], "Stopped");
                assert!(!observed.unwrap().running()?);
                assert!(!live_work.join("completed").exists());
                assert!(exchange(tail).get("ok").is_none());
            }
            _ => {
                assert_eq!(status["operations"][1]["outcome"], "Failed");
                assert!(!marker.exists());
            }
        }
    }
    resident.close()?;
    let home = Home::open(&dir.path().join("home"), &reopen)?;
    let commands = Commands::default();
    let resources = Resources::new(&home, &reopen, &commands);
    for (op, sent) in failed {
        let action = resources.action(&op)?;
        assert_eq!(action.state, Effect::Failed);
        assert_eq!(action.receipt.as_deref(), sent.then_some(op.as_str()));
    }
    Ok(())
}
