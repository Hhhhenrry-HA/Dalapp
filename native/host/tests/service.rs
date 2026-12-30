#![cfg(any(windows, target_os = "linux"))]
use dalapp_host::{self as host, local};
use dalapp_kernel::{Error, Result, portable};
use dalapp_resident::PROTOCOL;
use serde_json::{Value, json};
use std::{
    path::Path,
    process::{Child, Command, Stdio},
    thread,
    time::{Duration, Instant},
};

fn command(action: &str, root: &Path) -> Command {
    let mut cmd = Command::new(env!("CARGO_BIN_EXE_dalapp-host"));
    cmd.arg(action).arg(root).stdin(Stdio::null());
    cmd
}
fn one(action: &str, root: &Path) -> Value {
    let output = command(action, root).output().unwrap();
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stdout)
    );
    let result: Value = serde_json::from_slice(&output.stdout).unwrap();
    result.get("ok").unwrap().clone()
}
fn run_once(action: &str, root: &Path, value: &Value) -> Value {
    use std::io::Write;
    let mut child = command(action, root)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();
    child
        .stdin
        .take()
        .unwrap()
        .write_all(value.to_string().as_bytes())
        .unwrap();
    let output = child.wait_with_output().unwrap();
    let result: Value = serde_json::from_slice(&output.stdout).unwrap();
    if let Some(secret) = value["password"].as_str() {
        for bytes in [&output.stdout, &output.stderr] {
            assert!(!String::from_utf8_lossy(bytes).contains(secret));
        }
        assert_eq!(output.status.success(), result.get("ok").is_some());
    }
    result
}
#[path = "service/backup.rs"]
mod backup;
#[path = "service/connect.rs"]
mod connect;
#[path = "service/model.rs"]
mod model;

struct Running(Child);
impl Running {
    fn launch(root: &Path, expected: &str) -> Result<Self> {
        Self::wait_for(
            command("serve", root).stdout(Stdio::null()).spawn()?,
            root,
            expected,
        )
    }
    fn wait_for(child: Child, root: &Path, expected: &str) -> Result<Self> {
        let mut server = Self(child);
        let now = Instant::now();
        loop {
            match host::identify(root) {
                Ok(id) => {
                    assert_eq!(id, expected);
                    return Ok(server);
                }
                Err(e)
                    if now.elapsed() > Duration::from_secs(6) || server.0.try_wait()?.is_some() =>
                {
                    return Err(e);
                }
                _ => thread::sleep(Duration::from_millis(15)),
            }
        }
    }
}
impl Drop for Running {
    fn drop(&mut self) {
        if matches!(self.0.try_wait(), Ok(None)) {
            let _ = self.0.kill();
            let _ = self.0.wait();
        }
    }
}
#[test]
fn isolated_process_survives_clients_rejects_another_writer_and_reopens_after_kill() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = dir.path().join("私有家");
    assert!(host::open(&root).is_err());
    assert!(!root.exists());
    let initial = one("init", &root);
    let id = initial["home"].as_str().unwrap();
    let mut server = Running::launch(&root, id)?;
    assert_eq!(one("identify", &root), initial);
    assert!(matches!(host::open(&root), Err(Error::Locked)));
    let exchange = |intent: Value| -> Result<Value> {
        let payload = json!({"protocol":PROTOCOL,"home":id,"intent":intent});
        let result = local::request(&root, payload.to_string().as_bytes())?;
        Ok(serde_json::from_slice(&result).unwrap())
    };
    let target = exchange(json!({"action":"create","name":"小林"}))?["ok"].clone();
    assert_eq!(target["home"], id);
    assert_eq!(
        exchange(
            json!({"action":"send","selection":0,"policy":1,"history":0,"target":target,"request":"1","text":"hello"})
        )?["error"],
        "missing"
    );
    server.0.kill()?;
    server.0.wait()?;
    let mut server = Running::launch(&root, id)?;
    let contacts = exchange(json!({"action":"contacts","limit":2}))?;
    assert_eq!(contacts["ok"][0]["target"], target);
    assert!(contacts["ok"][0]["last_private"].is_null());
    assert!(one("shutdown", &root).is_null());
    let deadline = Instant::now() + Duration::from_secs(5);
    while server.0.try_wait()?.is_none() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }
    assert!(server.0.wait()?.success());
    assert!(
        root.join(one("export", &root)["directory"].as_str().unwrap())
            .join("history.txt")
            .is_file()
    );
    let sample = one("sample", &root);
    let copy = portable::restore(
        &root.join(sample["directory"].as_str().unwrap()),
        &serde_json::from_value(sample["seal"].clone()).unwrap(),
        &dir.path().join("restored"),
    )?;
    assert_eq!(copy.targets()?[0].assistant, target["assistant"]);
    Ok(())
}

#[test]
fn ordinary_startup_assembles_persisted_resources_and_prunes_removed_bindings() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = dir.path().join("res-home");
    let id = host::create(&root)?;
    let (home, key) = host::open(&root)?;
    let target = home.create_assistant(&key, "ops")?;
    drop((home, key));

    let item = host::configure_resource(
        &root,
        host::resources::ResourceSetting {
            home: id.clone(),
            id: None,
            revision: None,
            kind: dalapp_kernel::resources::Kind::Retrieval,
            name: "Handbook".into(),
            owner: Some(target.clone()),
            grant: vec![target.clone()],
            spec: host::resources::ResourceSpec::Tool(dalapp_resident::ToolConfig::Retrieval {
                documents: vec![dalapp_resident::RetrievalDoc {
                    source: "ops.md".into(),
                    text: "Restart cleanly after backup.".into(),
                }],
            }),
        },
    )?;
    assert_eq!(item.revision, 1);
    assert!(root.join("resources").is_dir());

    // Ordinary reopen loads the persisted retrieval corpus and makes it available.
    let (home, key) = host::open(&root)?;
    let saved = host::resources::load_saved_tool(&root, &item)?;
    assert!(matches!(saved, dalapp_resident::SavedTool::Found(_)));
    let _ports = host::resources::assemble(
        &root,
        &home,
        &key,
        dalapp_resident::Ports::default(),
        &host::http::platform(),
    )?;
    drop((home, key));

    // Ordinary `serve` opens cleanly with the assembled resources and responds to `resources` intent.
    let mut server = Running::launch(&root, &id)?;
    let list_req = json!({
        "protocol": PROTOCOL,
        "home": id,
        "intent": {"action": "resources", "target": target, "kind": "retrieval", "query": ""}
    });
    let reply: Value =
        serde_json::from_slice(&local::request(&root, list_req.to_string().as_bytes())?).unwrap();
    assert_eq!(reply["ok"].as_array().unwrap().len(), 1);
    assert_eq!(reply["ok"][0]["id"], item.id);
    assert!(one("shutdown", &root).is_null());
    let deadline = Instant::now() + Duration::from_secs(5);
    while server.0.try_wait()?.is_none() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }

    // Removing the resource removes both the home item and its encrypted host binding file.
    host::remove_resource(&root, &id, &item.id, item.revision)?;
    assert!(matches!(
        host::resources::load_saved_tool(&root, &item)?,
        dalapp_resident::SavedTool::Absent
    ));
    assert!(one("rebuild-indexes", &root).is_null());
    Ok(())
}
