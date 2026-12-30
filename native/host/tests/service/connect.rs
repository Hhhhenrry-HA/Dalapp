//! E4 rerun: saved configuration reaches real requests through ordinary
//! `serve`. Only the provider is synthetic (a loopback HTTP listener); the
//! launcher, connection store, platform HTTP stack, adapters and SQLite are real.
use super::*;
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    sync::{Arc, Mutex},
};

#[derive(Clone, Copy)]
enum Reply {
    Answer,
    Refuse,
}

#[derive(Default)]
struct Seen {
    path: String,
    headers: Vec<(String, String)>,
}

struct Provider {
    port: u16,
    reply: Arc<Mutex<Reply>>,
    seen: Arc<Mutex<Vec<Seen>>>,
}
impl Provider {
    fn start(text: &'static str) -> Self {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let reply = Arc::new(Mutex::new(Reply::Answer));
        let seen = Arc::new(Mutex::new(Vec::new()));
        let (r, s) = (reply.clone(), seen.clone());
        thread::spawn(move || {
            for stream in listener.incoming().flatten() {
                let request = read_request(&stream);
                s.lock().unwrap().push(request);
                let mut stream = stream;
                let wire = match *r.lock().unwrap() {
                    Reply::Answer => {
                        let body = format!(
                            "data: {}\n\ndata: [DONE]\n\n",
                            json!({"id":"answer","choices":[{"index":0,"delta":{"content":text},"finish_reason":"stop"}]})
                        );
                        format!(
                            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        )
                    }
                    Reply::Refuse => {
                        let body = r#"{"error":{"message":"bad key"}}"#;
                        format!(
                            "HTTP/1.1 401 Unauthorized\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",
                            body.len()
                        )
                    }
                };
                let _ = stream.write_all(wire.as_bytes());
            }
        });
        Self { port, reply, seen }
    }
    fn last(&self) -> Seen {
        self.seen
            .lock()
            .unwrap()
            .pop()
            .expect("no request reached the provider")
    }
    fn count(&self) -> usize {
        self.seen.lock().unwrap().len()
    }
}

fn read_request(stream: &TcpStream) -> Seen {
    let mut reader = BufReader::new(stream);
    let mut line = String::new();
    reader.read_line(&mut line).unwrap();
    let path = line.split(' ').nth(1).unwrap_or("").to_owned();
    let mut headers = Vec::new();
    let mut length = 0;
    loop {
        line.clear();
        reader.read_line(&mut line).unwrap();
        let trimmed = line.trim_end();
        if trimmed.is_empty() {
            break;
        }
        let (name, value) = trimmed.split_once(':').unwrap();
        let (name, value) = (name.to_ascii_lowercase(), value.trim().to_owned());
        if name == "content-length" {
            length = value.parse().unwrap();
        }
        headers.push((name, value));
    }
    let mut body = vec![0; length];
    reader.read_exact(&mut body).unwrap();
    Seen { path, headers }
}

impl Seen {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(n, _)| n == name)
            .map(|(_, v)| v.as_str())
    }
}

fn exchange(root: &Path, home: &str, intent: Value) -> Value {
    let request = json!({"protocol":PROTOCOL,"home":home,"intent":intent});
    serde_json::from_slice(&local::request(root, request.to_string().as_bytes()).unwrap()).unwrap()
}

fn wait(mut read: impl FnMut() -> Value, matched: impl Fn(&Value) -> bool) -> Value {
    let deadline = Instant::now() + Duration::from_secs(15);
    loop {
        let value = read();
        if matched(&value) {
            return value;
        }
        assert!(Instant::now() < deadline, "last state: {value}");
        thread::sleep(Duration::from_millis(10));
    }
}

fn run_once(action: &str, root: &Path, value: &Value) -> Value {
    let mut child = command(action, root)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    child
        .stdin
        .take()
        .unwrap()
        .write_all(value.to_string().as_bytes())
        .unwrap();
    let output = child.wait_with_output().unwrap();
    serde_json::from_slice(&output.stdout).unwrap()
}

fn setting(home: &str, service: &str, revision: i64, port: u16, key: &str) -> Value {
    json!({"home":home,"service":service,"revision":revision,
        "models":[{"name":"m","window":65536,"reserve":256,"tools":false,"reasoning":false}],
        "protocol":"chat_completions","address":format!("http://127.0.0.1:{port}/v1"),
        "credential":key,"proxy":null})
}

fn stop(root: &Path, mut server: Running) {
    host::shutdown(root).unwrap();
    let deadline = Instant::now() + Duration::from_secs(5);
    while server.0.try_wait().unwrap().is_none() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }
}

#[cfg(target_os = "linux")]
#[test]
fn failed_staging_preserves_the_registration_and_a_linked_key_only_disables_its_service()
-> Result<()> {
    use std::{fs, os::unix::fs::MetadataExt};
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = &dir.path().join("slots");
    let home = host::create(root)?;
    let configure = |id, revision, key: &str| {
        run_once(
            "configure-service",
            root,
            &setting(&home, id, revision, 1, key),
        )
    };
    assert_eq!(configure("first", 1, "original")["ok"]["revision"], 1);
    let folder = root.join("connections");
    let file = fs::read_dir(&folder)?.next().unwrap()?.path();
    assert_eq!(fs::metadata(&file)?.mode() & 0o777, 0o600);
    let original = fs::read(&file)?;
    assert_eq!(
        configure("first", 2, &"x".repeat(65_536))["error"],
        "budget"
    );
    assert_eq!(fs::read(&file)?, original);
    assert_eq!(configure("first", 1, "original")["ok"]["revision"], 1);
    assert_eq!(configure("second", 1, "other")["ok"]["revision"], 1);
    fs::hard_link(&file, dir.path().join("alias"))?;
    let server = Running::launch(root, &home)?;
    let target = exchange(root, &home, json!({"action":"create","name":"office"}))["ok"].clone();
    let state = exchange(root, &home, json!({"action":"models","target":target}));
    assert_eq!(state["ok"]["faults"][0]["fault"], "unreadable");
    assert_eq!(state["ok"]["available"].as_array().unwrap().len(), 1);
    assert_eq!(state["ok"]["available"][0]["id"], "second");
    stop(root, server);
    Ok(())
}

/// A one-shot job must reach the configured provider with no owner connected.
/// Reopening the service must retain its receipt without buying a second call.
#[cfg(target_os = "linux")]
#[test]
fn linux_clock_works_without_a_client_and_does_not_replay_after_restart() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = &dir.path().join("standalone");
    let home = host::create(root)?;
    let provider = Provider::start("receipt-standalone");
    let cfg = setting(&home, "clock", 1, provider.port, "sample");
    assert_eq!(
        run_once("configure-service", root, &cfg)["ok"]["revision"],
        1
    );
    let mut server = Running::launch(root, &home)?;
    let ready = one("wait-ready", root);
    assert_eq!(ready["pid"], server.0.id());
    assert_eq!(ready["home"], home);
    let owner = |intent| {
        let result = exchange(root, &home, intent);
        result
            .get("ok")
            .unwrap_or_else(|| panic!("{result}"))
            .clone()
    };
    let target = owner(json!({"action":"create","name":"值班"}));
    owner(json!({"action":"choose","target":target,"expected":0,"service":"clock","model":"m"}));
    let state = owner(json!({"action":"models","target":target}));
    owner(
        json!({"action":"set_channel_mode","target":target,"policy":state["policy"],"mode":"Automatic"}),
    );
    let due = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs() as i64
        + 3;
    let (y, m, d) = dalapp_kernel::channels::civil_from_days(due / 86_400);
    let start = format!(
        "{y:04}-{m:02}-{d:02}T{:02}:{:02}:{:02}",
        due / 3600 % 24,
        due / 60 % 60,
        due % 60
    );
    let plan = owner(json!({"action":"schedule","target":target,
        "spec":{"instruction":"check the report","kind":"Work","mode":"Automatic","notice":"All",
            "timing":{"start":start,"zone":"Etc/UTC","repeat":"once"}}}));

    // No identify, wake, poll, foreground service or open owner connection.
    wait(
        || json!(provider.count()),
        |n| n.as_u64().is_some_and(|v| v > 0),
    );
    let runs = || owner(json!({"action":"plan_runs","id":plan["id"],"limit":5}));
    let completed = wait(runs, |r| r[0]["outcome"] == "Completed");
    assert_eq!(completed[0]["answer"], "receipt-standalone");
    assert_eq!(completed.as_array().unwrap().len(), 1);
    // SAFETY: the live child handle owns this test process until wait.
    assert_eq!(
        unsafe { libc::kill(server.0.id() as i32, libc::SIGTERM) },
        0
    );
    let deadline = Instant::now() + Duration::from_secs(10);
    while server.0.try_wait()?.is_none() {
        assert!(Instant::now() < deadline);
        thread::sleep(Duration::from_millis(10));
    }
    assert!(server.0.wait()?.success());
    let server = Running::launch(root, &home)?;
    assert_eq!(runs(), completed);
    assert!(owner(json!({"action":"plan","id":plan["id"]}))["due"].is_null());
    assert_eq!(provider.count(), 1);
    stop(root, server);
    Ok(())
}

#[test]
fn saved_configuration_reaches_requests_after_ordinary_reopen_and_revocation_stops_it() -> Result<()>
{
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = &dir.path().join("e4");
    let home = one("init", root)["home"].as_str().unwrap().to_owned();
    let call = |intent| exchange(root, &home, intent);
    let alpha = Provider::start("from alpha");
    let beta = Provider::start("from beta");

    // Registered without a connection: visible as "configure it", not offered.
    let bare = json!({"home":home,"service":"bare","revision":1,
        "models":[{"name":"m","window":65536,"reserve":256,"tools":false,"reasoning":false}]});
    assert_eq!(
        run_once("register-models", root, &bare)["ok"]["revision"],
        1
    );
    for (service, provider, key) in [("alpha", &alpha, "sk-alpha"), ("beta", &beta, "sk-beta")] {
        let reply = run_once(
            "configure-service",
            root,
            &setting(&home, service, 1, provider.port, key),
        );
        assert_eq!(reply["ok"]["revision"], 1, "{reply}");
    }
    // Same revision, different connection: refused, nothing replaced.
    let changed = setting(&home, "alpha", 1, alpha.port, "sk-other");
    assert_eq!(
        run_once("configure-service", root, &changed)["error"],
        "stale"
    );
    let saved = std::fs::read_dir(root.join("connections"))?.count();
    assert_eq!(saved, 2);

    // Ordinary start, no special binding step.
    let server = Running::launch(root, &home)?;
    let a = call(json!({"action":"create","name":"甲"}))["ok"].clone();
    let b = call(json!({"action":"create","name":"乙"}))["ok"].clone();
    let models = call(json!({"action":"models","target":a}))["ok"].clone();
    let mut offered: Vec<_> = models["available"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| s["id"].as_str().unwrap().to_owned())
        .collect();
    offered.sort();
    assert_eq!(offered, ["alpha", "beta"]);
    assert_eq!(
        models["faults"],
        json!([{"service":"bare","revision":1,"state":"unconfigured","fault":"unconfigured"}])
    );
    for (target, service) in [(&a, "alpha"), (&b, "beta")] {
        let chosen =
            json!({"action":"choose","target":target,"expected":0,"service":service,"model":"m"});
        assert!(call(chosen).get("ok").is_some());
    }
    let send = |target: &Value, request: &str| {
        // The chat's current preconditions, as a client screen would show them.
        let m = call(json!({"action":"models","target":target}))["ok"].clone();
        let message = json!({
            "action":"send",
            "selection":m["revision"],
            "policy":m["policy"],
            "history":m["history_epoch"],
            "target":target,
            "request":request,
            "text":"hi"
        });
        call(message)
    };
    let settle = |target: &Value, run: i64| {
        let read = || call(json!({"action":"run","target":target,"run":run}))["ok"].clone();
        wait(read, |v| {
            !matches!(v["phase"].as_str(), Some("Accepted" | "Requesting"))
        })
    };
    let run = send(&a, "a1")["ok"]["Admitted"]["run"].as_i64().unwrap();
    assert_eq!(settle(&a, run)["phase"], "Answered");
    let request = alpha.last();
    assert_eq!(request.path, "/v1/chat/completions");
    assert_eq!(request.header("authorization"), Some("Bearer sk-alpha"));
    let run = send(&b, "b1")["ok"]["Admitted"]["run"].as_i64().unwrap();
    assert_eq!(settle(&b, run)["phase"], "Answered");
    assert_eq!(beta.last().header("authorization"), Some("Bearer sk-beta"));

    // The provider refuses alpha's key: alpha is "fix it", beta is unaffected.
    *alpha.reply.lock().unwrap() = Reply::Refuse;
    let run = send(&a, "a2")["ok"]["Admitted"]["run"].as_i64().unwrap();
    assert_eq!(settle(&a, run)["phase"], "Failed");
    assert_eq!(alpha.count(), 1, "a refused key is not retried");
    alpha.last();
    let models = call(json!({"action":"models","target":a}))["ok"].clone();
    assert_eq!(models["available"].as_array().unwrap().len(), 1);
    assert_eq!(models["available"][0]["id"], "beta");
    assert!(
        models["faults"].as_array().unwrap().contains(
            &json!({"service":"alpha","revision":1,"state":"invalid","fault":"rejected"})
        )
    );
    assert_eq!(send(&a, "a3")["error"], "missing");
    assert_eq!(alpha.count(), 0);
    let run = send(&b, "b2")["ok"]["Admitted"]["run"].as_i64().unwrap();
    assert_eq!(settle(&b, run)["phase"], "Answered");
    beta.last();
    stop(root, server);

    // The owner fixes alpha (new revision) and revokes beta, home stopped.
    *alpha.reply.lock().unwrap() = Reply::Answer;
    let fixed = setting(&home, "alpha", 2, alpha.port, "sk-alpha-2");
    assert_eq!(
        run_once("configure-service", root, &fixed)["ok"]["revision"],
        2
    );
    let removal = json!({"home":home,"service":"beta","revision":1});
    assert!(run_once("remove-service", root, &removal)["ok"].is_null());
    assert_eq!(std::fs::read_dir(root.join("connections"))?.count(), 1);

    // Ordinary reopen continues with the new revision; beta can no longer send.
    let server = Running::launch(root, &home)?;
    let models = call(json!({"action":"models","target":a}))["ok"].clone();
    assert_eq!(models["available"].as_array().unwrap().len(), 1);
    assert_eq!(models["available"][0]["revision"], 2);
    // The chat keeps its choice across the owner's edit; no re-binding step.
    assert_eq!(models["selected"]["service"], "alpha");
    assert_eq!(send(&b, "b3")["error"], "missing");
    assert_eq!(beta.count(), 0);
    let reply = send(&a, "a4");
    let run = reply["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap_or_else(|| panic!("{reply}"));
    assert_eq!(settle(&a, run)["phase"], "Answered");
    assert_eq!(
        alpha.last().header("authorization"),
        Some("Bearer sk-alpha-2")
    );
    stop(root, server);

    // The credential never sits in the home database or the store in clear (Windows).
    let mut database = Vec::new();
    for entry in std::fs::read_dir(root.join("home"))? {
        let path = entry?.path();
        if path.is_file() {
            database.extend(std::fs::read(path)?);
        }
    }
    assert!(!database.windows(10).any(|w| w == b"sk-alpha-2"));
    #[cfg(windows)]
    for entry in std::fs::read_dir(root.join("connections"))? {
        let bytes = std::fs::read(entry?.path())?;
        assert!(!bytes.windows(10).any(|w| w == b"sk-alpha-2"));
    }
    Ok(())
}
