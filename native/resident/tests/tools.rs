//! End-to-end resident & kernel tests for K6-B (`inspect_summary` for large/binary
//! reviews), K7 (`ToolHost` WebSearch/WebFetch/MCP/Retrieval/MediaGen + revocation),
//! and K8 (execution-loop task batch recording, safe yield, single-use resume, and
//! live reasoning visibility).
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Submission,
    channels::{
        ApprovalMode, ChannelTools, Repeat, Schedule, TaskKind, TaskNotice, TaskOutcome, Timing,
    },
    chat::{ChatModel, Delta, Preset, Runtime, Service, ToolCall, Turn},
    resources::{
        Audience, Control, Decision, Item, Kind, McpTool, Outcome, Request, ResourceHost,
        Resources, Review,
    },
};
use dalapp_resident::{
    Dispatch, FixedZones, Http, HttpBody, HttpRequest, PROTOCOL, Ports, Resident, RetrievalDoc,
    ToolBinding, ToolConfig, ToolHost,
};
use serde_json::{Value, json};
use std::{
    io::Cursor,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

struct FakeHttp(Mutex<Vec<(String, u16, Vec<u8>)>>);
impl FakeHttp {
    fn new(responses: Vec<(&str, u16, &[u8])>) -> Arc<Self> {
        Arc::new(Self(Mutex::new(
            responses
                .into_iter()
                .map(|(u, s, b)| (u.into(), s, b.to_vec()))
                .collect(),
        )))
    }
}
impl Http for FakeHttp {
    fn post(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        let mut list = self.0.lock().unwrap();
        assert!(!list.is_empty(), "unexpected POST to {}", req.url);
        let (expected_url, status, mut body) = list.remove(0);
        assert_eq!(req.url, expected_url);
        // Echo JSON-RPC request `id` if the stub used `"__ECHO_ID__"`.
        if let Ok(req_json) = serde_json::from_slice::<Value>(req.body)
            && let Some(req_id) = req_json.get("id")
            && let Ok(mut resp_json) = serde_json::from_slice::<Value>(&body)
            && resp_json.get("id").and_then(Value::as_str) == Some("__ECHO_ID__")
        {
            resp_json["id"] = req_id.clone();
            body = serde_json::to_vec(&resp_json).unwrap();
        }
        Ok((status, Box::new(Cursor::new(body))))
    }
    fn get(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        let mut list = self.0.lock().unwrap();
        assert!(!list.is_empty(), "unexpected GET to {}", req.url);
        let (expected_url, status, body) = list.remove(0);
        assert_eq!(req.url, expected_url);
        Ok((status, Box::new(Cursor::new(body))))
    }
    fn supports(&self, url: &str) -> bool {
        url.starts_with("https://")
    }
}

struct AutoApprove<'a>(&'a ToolHost, &'a Credential);
impl ResourceHost for AutoApprove<'_> {
    fn inspect(&self, kind: &str, bytes: &[u8]) -> dalapp_kernel::Result<Value> {
        self.0.inspect(kind, bytes)
    }
    fn available(&self, s: &Item) -> bool {
        self.0.available(s)
    }
    fn review(&self, _: &Review, _: &dyn Fn() -> bool) -> dalapp_kernel::Result<Decision<'_>> {
        Ok(Decision::Approve(self.1))
    }
    fn discover(&self, s: &Item, c: &dyn Fn() -> bool) -> dalapp_kernel::Result<Vec<McpTool>> {
        self.0.discover(s, c)
    }
    fn invoke(
        &self,
        op: &str,
        s: &Item,
        req: Request<'_>,
        ctrl: &Control<'_>,
    ) -> dalapp_kernel::Result<Outcome> {
        self.0.invoke(op, s, req, ctrl)
    }
}

struct Inert;
impl ResourceHost for Inert {}

struct Script {
    turns: Mutex<Vec<Turn>>,
    yield_after_first: Option<Arc<AtomicBool>>,
    emitted: Mutex<usize>,
}
impl Script {
    fn new(turns: Vec<Turn>) -> Self {
        Self {
            turns: Mutex::new(turns),
            yield_after_first: None,
            emitted: Mutex::new(0),
        }
    }
    fn yielding_after_first(turns: Vec<Turn>, flag: Arc<AtomicBool>) -> Self {
        Self {
            turns: Mutex::new(turns),
            yield_after_first: Some(flag),
            emitted: Mutex::new(0),
        }
    }
}
impl ChatModel for Script {
    fn generate(
        &self,
        _: &str,
        req: &dalapp_kernel::chat::Request,
        emit: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<Turn> {
        let mut count = self.emitted.lock().unwrap();
        *count += 1;
        if let Some(flag) = &self.yield_after_first
            && *count == 1
        {
            flag.store(true, Ordering::Release);
        }
        let mut list = self.turns.lock().unwrap();
        let mut reply = list.remove(0);
        if let Some(r) = &reply.reasoning {
            let _ = emit(Delta::Reasoning(r.clone()));
        }
        if !reply.text.is_empty() {
            let _ = emit(Delta::Text(reply.text.clone()));
        }
        for call in &mut reply.calls {
            if let Some(suffix) = call.name.strip_prefix("FIND_MCP:") {
                let found = req
                    .tools
                    .iter()
                    .find(|t| t.description.contains(suffix))
                    .expect("mcp tool discovered");
                call.name = found.name.clone();
            }
        }
        Ok(reply)
    }
}

fn call(resident: &Resident, intent: Value) -> Value {
    let raw = json!({
        "protocol": PROTOCOL,
        "home": resident.identity(),
        "intent": intent,
    });
    serde_json::from_slice(&resident.exchange(raw.to_string().as_bytes())).unwrap()
}

fn wait_phase(resident: &Resident, target: &Value, run: i64, wanted: &[&str]) -> Value {
    let deadline = Instant::now() + Duration::from_secs(6);
    loop {
        let reply = call(
            resident,
            json!({"action": "run", "target": target, "run": run}),
        );
        let phase = reply["ok"]["phase"].as_str().unwrap_or("");
        if wanted.contains(&phase) {
            return reply["ok"].clone();
        }
        assert!(
            Instant::now() < deadline,
            "timed out waiting for {wanted:?}, got {reply}"
        );
        thread::sleep(Duration::from_millis(10));
    }
}

#[test]
fn stop_reaches_a_waiting_web_tool_without_replaying_the_request() -> dalapp_kernel::Result<()> {
    struct Waiting(std::sync::mpsc::Sender<()>);
    impl Http for Waiting {
        fn supports(&self, _: &str) -> bool {
            true
        }
        fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            panic!("unexpected post")
        }
        fn get(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            self.0.send(()).unwrap();
            let deadline = Instant::now() + Duration::from_secs(6);
            while !req.cancel.load(Ordering::Acquire) {
                assert!(Instant::now() < deadline, "tool cancellation never arrived");
                thread::sleep(Duration::from_millis(5));
            }
            Err(Dispatch::Unknown)
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "assistant")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;
    let (rev, _) = home.model_selection(&key, &target)?;
    home.select_model(&key, &target, rev, "svc", "m")?;

    let item =
        Resources::new(&home, &key, &Inert).create(Kind::Web, Some(&target), "Docs", "fetch")?;
    let (started, calls) = std::sync::mpsc::channel();
    let mut host = ToolHost::new(Arc::new(Waiting(started)));
    host.bind(
        &item,
        ToolBinding {
            id: item.id.clone(),
            revision: item.revision,
            kind: Kind::Web,
            config: ToolConfig::WebFetch { proxy: None },
        },
    )?;
    let mut ports = Ports::default().with_resources(host);
    ports.bind(
        "svc",
        1,
        Script::new(vec![Turn {
            receipt: "m1".into(),
            text: String::new(),
            reasoning: None,
            calls: vec![ToolCall {
                id: "w".into(),
                name: "web_search".into(),
                arguments: json!({"service":item.id,"query":"https://docs.example/report"}),
            }],
        }]),
        None,
    )?;
    let resident = Resident::start(home, key, ports)?;
    let tv = json!(target);
    let m = call(&resident, json!({"action":"models","target":tv}))["ok"].clone();
    let sent = call(
        &resident,
        json!({"action":"send","target":tv,"request":"wait",
        "text":"look up this week's report","selection":m["revision"],"policy":m["policy"],"history":m["history_epoch"]}),
    );
    let run = sent["ok"]["Admitted"]["run"].as_i64().unwrap();
    let deadline = Instant::now() + Duration::from_secs(4);
    let op = loop {
        let status = call(&resident, json!({"action":"run","target":tv,"run":run}));
        if let Some(operation) = status["ok"]["review"].as_str() {
            break operation.to_owned();
        }
        assert!(Instant::now() < deadline, "{status}");
        thread::sleep(Duration::from_millis(10));
    };
    let approval = call(
        &resident,
        json!({"action":"review","target":tv,"run":run,"operation":op,"approve":true}),
    );
    assert!(approval.get("ok").is_some(), "{approval}");
    calls.recv_timeout(Duration::from_secs(3)).unwrap();
    let stopped = call(&resident, json!({"action":"stop","target":tv,"run":run}));
    assert!(stopped.get("ok").is_some(), "{stopped}");
    wait_phase(&resident, &tv, run, &["Unconfirmed"]);
    resident.close()?;
    assert!(calls.try_recv().is_err());
    Ok(())
}

#[test]
fn tool_host_executes_web_fetch_retrieval_mcp_and_mediagen_and_rejects_stale_revisions()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "assistant")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;
    let (rev, _) = home.model_selection(&key, &target)?;
    home.select_model(&key, &target, rev, "svc", "m")?;

    // Valid minimal 1x1 PNG (67 bytes) base64-encoded for MediaGen image test.
    const TINY_PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    let img_reply = format!(r#"{{"data":[{{"b64_json":"{TINY_PNG_B64}"}}]}}"#);

    let http = FakeHttp::new(vec![
        (
            "https://mcp.example/rpc",
            200,
            br#"{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"demo","version":"1.0"}}}"#,
        ),
        ("https://mcp.example/rpc", 202, b""),
        (
            "https://mcp.example/rpc",
            200,
            br#"{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"weather","description":"Forecast","inputSchema":{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}}]}}"#,
        ),
        // Execution: MCP call + WebFetch + MediaGen image!
        (
            "https://mcp.example/rpc",
            200,
            br#"{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"demo","version":"1.0"}}}"#,
        ),
        ("https://mcp.example/rpc", 202, b""),
        (
            "https://mcp.example/rpc",
            200,
            br#"{"jsonrpc":"2.0","id":"__ECHO_ID__","result":{"content":[{"type":"text","text":"Sunny 22C"}],"isError":false}}"#,
        ),
        (
            "https://docs.example/page",
            200,
            b"<html><body><p>Release notes v4</p></body></html>",
        ),
        (
            "https://img.example/v1/images/generations",
            200,
            img_reply.as_bytes(),
        ),
    ]);

    let raw_res = Resources::new(&home, &key, &Inert);
    let project = raw_res.create(Kind::Project, Some(&target), "Assets", "")?;
    let mcp_item = raw_res.create(Kind::Mcp, Some(&target), "Demo MCP", "mcp")?;
    let web_item = raw_res.create(Kind::Web, Some(&target), "Web Fetch", "fetch")?;
    let ret_item = raw_res.create(Kind::Retrieval, Some(&target), "Handbook", "kb")?;
    let img_item = raw_res.create(Kind::Image, Some(&target), "Art Gen", "img")?;

    let mut host = ToolHost::new(http);
    host.bind(
        &mcp_item,
        ToolBinding {
            id: mcp_item.id.clone(),
            revision: mcp_item.revision,
            kind: Kind::Mcp,
            config: ToolConfig::Mcp {
                headers: Default::default(),
                endpoint: "https://mcp.example/rpc".into(),
                credential: Some("tok".into()),
                proxy: None,
            },
        },
    )?;
    host.bind(
        &web_item,
        ToolBinding {
            id: web_item.id.clone(),
            revision: web_item.revision,
            kind: Kind::Web,
            config: ToolConfig::WebFetch { proxy: None },
        },
    )?;
    host.bind(
        &ret_item,
        ToolBinding {
            id: ret_item.id.clone(),
            revision: ret_item.revision,
            kind: Kind::Retrieval,
            config: ToolConfig::Retrieval {
                documents: vec![RetrievalDoc {
                    source: "guide.md".into(),
                    text: "Always keep backups encrypted.".into(),
                }],
            },
        },
    )?;
    host.bind(
        &img_item,
        ToolBinding {
            id: img_item.id.clone(),
            revision: img_item.revision,
            kind: Kind::Image,
            config: ToolConfig::MediaGen {
                endpoint: "https://img.example/v1/images/generations".into(),
                credential: "img-key".into(),
                proxy: None,
                model: "gpt-image-1".into(),
            },
        },
    )?;

    assert!(host.available(&mcp_item));
    assert!(host.available(&web_item));
    assert!(host.available(&ret_item));
    assert!(host.available(&img_item));
    let mut stale = mcp_item.clone();
    stale.revision += 1;
    assert!(!host.available(&stale));

    let approve = AutoApprove(&host, &key);
    let resources = Resources::new(&home, &key, &approve);
    let Receipt::Admitted { run } = home.submit(
        &key,
        &Submission {
            target: target.clone(),
            request: "r-tools".into(),
            text: "check weather, docs, guide, and render cover".into(),
            base: None,
        },
    )?
    else {
        panic!("expected admission");
    };
    resources.route(&target, run, Audience::Private)?;
    // A valid image-service grant must not override the friend's own refusal.
    // Restoring only the image choice must not restore speech, nor may a stale
    // editor turn either service back on.
    let choices = |image: &str| {
        serde_json::from_value::<dalapp_kernel::chat::MediaRules>(
            json!({"image":image,"speech":"deny"}),
        )
        .unwrap()
    };
    let drawing = || {
        dalapp_kernel::chat::Tools::fixed(&resources, &target, run)
            .map(|list| list.iter().any(|tool| tool.name == "generate_image"))
    };
    assert!(drawing()?);
    let revision = home.set_media_rules(&key, &target, 0, choices("deny"))?;
    assert!(!drawing()?);
    assert!(matches!(
        home.set_media_rules(&key, &target, 0, choices("allow")),
        Err(Error::Stale)
    ));
    home.set_media_rules(&key, &target, revision, choices("ask"))?;
    assert_eq!(home.media_rules(&key, &target)?.1, choices("ask"));
    assert!(drawing()?);
    let model = Script::new(vec![
        Turn {
            receipt: "m1".into(),
            text: String::new(),
            reasoning: None,
            calls: vec![
                ToolCall {
                    id: "c1".into(),
                    name: "FIND_MCP:weather".into(),
                    arguments: json!({"city": "Tokyo"}),
                },
                ToolCall {
                    id: "c2".into(),
                    name: "web_search".into(),
                    arguments: json!({"service": web_item.id, "query": "https://docs.example/page"}),
                },
                ToolCall {
                    id: "c3".into(),
                    name: "retrieve".into(),
                    arguments: json!({"service": ret_item.id, "query": "encrypted"}),
                },
                ToolCall {
                    id: "c4".into(),
                    name: "generate_image".into(),
                    arguments: json!({
                        "destination": {
                            "project": project.id,
                            "path": "cover.png",
                            "base": null
                        },
                        "service": img_item.id,
                        "spec": {"prompt": "minimal pixel"},
                        "preview": false
                    }),
                },
            ],
        },
        Turn {
            receipt: "m2".into(),
            text: "Done: Tokyo Sunny 22C, Release notes v4, encrypted guide, cover.png saved."
                .into(),
            reasoning: None,
            calls: Vec::new(),
        },
    ]);
    assert_eq!(
        home.converse(run, &Runtime::new("svc", &model).with_tools(&resources))?,
        Phase::Answered
    );
    let head = resources
        .head(&project.id, "cover.png")?
        .expect("cover.png committed");
    assert_eq!(head.kind, "image");
    assert_eq!(head.size, 68);
    Ok(())
}

#[test]
fn inspect_review_provides_verified_summary_for_large_writes_and_media_resource_intents()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;

    let large_text = "x".repeat(80 * 1024); // > 64 KiB inline preview limit
    let project_id = Arc::new(Mutex::new(String::new()));
    let pid_for_model = Arc::clone(&project_id);
    let model = Arc::new(Script::new(vec![
        Turn {
            receipt: "m-big-1".into(),
            text: String::new(),
            reasoning: None,
            calls: vec![ToolCall {
                id: "w-big".into(),
                name: "file_write".into(),
                arguments: json!({
                    "destination": {
                        "project": "PLACEHOLDER",
                        "path": "big.txt",
                        "base": null
                    },
                    "text": large_text,
                }),
            }],
        },
        Turn {
            receipt: "m-big-2".into(),
            text: "Saved big.txt".into(),
            reasoning: None,
            calls: Vec::new(),
        },
    ]));
    struct PatchProject(Arc<Script>, Arc<Mutex<String>>);
    impl ChatModel for PatchProject {
        fn generate(
            &self,
            op: &str,
            req: &dalapp_kernel::chat::Request,
            emit: &mut dyn FnMut(Delta) -> bool,
        ) -> dalapp_kernel::Result<Turn> {
            let mut t = self.0.generate(op, req, emit)?;
            let pid = self.1.lock().unwrap().clone();
            for c in &mut t.calls {
                if let Some(dest) = c.arguments.get_mut("destination")
                    && dest.get("project").and_then(Value::as_str) == Some("PLACEHOLDER")
                {
                    dest["project"] = json!(pid);
                }
            }
            Ok(t)
        }
    }
    let patched = PatchProject(model, pid_for_model);
    let mut ports = Ports::default();
    ports.bind("svc", 1, patched, None)?;
    let resident = Resident::start(home, key, ports)?;

    let target = call(&resident, json!({"action": "create", "name": "alice"}))["ok"].clone();
    let models = call(&resident, json!({"action": "models", "target": target}))["ok"].clone();
    let sel_rev = models["revision"].as_i64().unwrap();
    assert!(call(
        &resident,
        json!({"action":"choose","target":target,"expected":sel_rev,"service":"svc","model":"m"})
    )["ok"]
        .is_number());
    let proj = call(
        &resident,
        json!({"action":"project","target":target,"name":"Repo"}),
    )["ok"]
        .clone();
    *project_id.lock().unwrap() = proj["id"].as_str().unwrap().to_owned();

    // Test EnableMedia + Resources + RevokeResource intents
    let media = call(
        &resident,
        json!({"action":"enable_media","target":target,"name":"Local Media"}),
    )["ok"]
        .clone();
    let media_id = media["id"].as_str().unwrap().to_owned();
    let listed = call(
        &resident,
        json!({"action":"resources","target":target,"kind":"vision","query":""}),
    )["ok"]
        .clone();
    assert_eq!(listed.as_array().unwrap().len(), 1);
    assert!(
        call(
            &resident,
            json!({"action":"revoke_resource","target":target,"id":media_id})
        )["ok"]
            .is_number()
    );
    let listed_after = call(
        &resident,
        json!({"action":"resources","target":target,"kind":"vision","query":""}),
    )["ok"]
        .clone();
    assert!(listed_after.as_array().unwrap().is_empty());

    let models2 = call(&resident, json!({"action": "models", "target": target}))["ok"].clone();
    let send = call(
        &resident,
        json!({
            "action":"send",
            "target":target,
            "request":"big-req",
            "text":"write big",
            "selection":models2["revision"],
            "policy":models2["policy"],
            "history":models2["history_epoch"]
        }),
    );
    let run = send["ok"]["Admitted"]["run"].as_i64().unwrap();

    // Wait for review operation to appear in approvals.
    let deadline = Instant::now() + Duration::from_secs(5);
    let op = loop {
        let info = call(&resident, json!({"action":"run","target":target,"run":run}))["ok"].clone();
        if let Some(op) = info["review"].as_str() {
            break op.to_owned();
        }
        assert!(Instant::now() < deadline, "never entered review: {info}");
        thread::sleep(Duration::from_millis(10));
    };

    let inspected = call(
        &resident,
        json!({"action":"inspect_review","target":target,"run":run,"operation":op}),
    )["ok"]
        .clone();
    // Inline diff preview is omitted (>64 KiB), while dedicated large_write + summary are present!
    assert!(inspected["file"].is_null());
    assert_eq!(inspected["summary"]["tool"], "file_write");
    assert_eq!(inspected["summary"]["detail"]["path"], "big.txt");
    assert_eq!(inspected["summary"]["detail"]["proposed_bytes"], 80 * 1024);
    assert_eq!(inspected["summary"]["detail"]["inline_preview"], false);
    assert_eq!(
        inspected["summary"]["detail"]["omitted_reason"],
        "too_large"
    );
    let large = inspected["large_write"].clone();
    assert_eq!(large["path"], "big.txt");
    assert_eq!(large["after_bytes"], 80 * 1024);
    assert_eq!(large["reason"], "too_large");
    let after_sha = large["after_sha256"].as_str().unwrap().to_owned();

    // Read all 80 KiB via verified chunks before approving.
    let mut verified = Vec::new();
    let mut offset = 0usize;
    loop {
        let chunk_val = call(
            &resident,
            json!({
                "action":"read_review_write",
                "target":target,
                "run":run,
                "operation":op,
                "side":"after",
                "offset":offset,
                "limit":32768
            }),
        )["ok"]
            .clone();
        let bytes: Vec<u8> = serde_json::from_value(chunk_val).unwrap();
        if bytes.is_empty() {
            break;
        }
        offset += bytes.len();
        verified.extend_from_slice(&bytes);
    }
    assert_eq!(verified.len(), 80 * 1024);
    assert!(verified.iter().all(|&b| b == b'x'));

    // Dedicated approve_large_write rejects mismatched hash and accepts exact inspected hash!
    assert_eq!(
        call(
            &resident,
            json!({
                "action":"approve_large_write",
                "target":target,
                "run":run,
                "operation":op,
                "after_sha256":"0000000000000000000000000000000000000000000000000000000000000000"
            })
        )["error"],
        "stale"
    );
    assert!(
        call(
            &resident,
            json!({
                "action":"approve_large_write",
                "target":target,
                "run":run,
                "operation":op,
                "after_sha256":after_sha
            })
        )["ok"]
            .is_null()
    );
    let done = wait_phase(&resident, &target, run, &["Answered"]);
    assert_eq!(done["phase"], "Answered");
    resident.request_shutdown()?;
    Ok(())
}

#[test]
fn scheduled_task_records_batches_yields_cleanly_and_resumes_once_through_runner()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "ops")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;
    let (rev, _) = home.model_selection(&key, &target)?;
    home.select_model(&key, &target, rev, "svc", "m")?;
    home.set_channel_mode(
        &key,
        &target,
        home.composer(&key, &target)?.policy,
        ApprovalMode::Automatic,
    )?;

    const TINY_PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    let img_reply = format!(r#"{{"data":[{{"b64_json":"{TINY_PNG_B64}"}}]}}"#);
    let http = FakeHttp::new(vec![(
        "https://img.example/v1/images/generations",
        200,
        img_reply.as_bytes(),
    )]);
    let raw_res = Resources::new(&home, &key, &Inert);
    let project = raw_res.project_permissions(&target)?.remove(0).item;
    let img_item = raw_res.create(Kind::Image, Some(&target), "Chart Gen", "chart")?;
    let mut host = ToolHost::new(http);
    host.bind(
        &img_item,
        ToolBinding {
            id: img_item.id.clone(),
            revision: img_item.revision,
            kind: Kind::Image,
            config: ToolConfig::MediaGen {
                endpoint: "https://img.example/v1/images/generations".into(),
                credential: "k".into(),
                proxy: None,
                model: "gpt-image-1".into(),
            },
        },
    )?;
    let approve = AutoApprove(&host, &key);
    let resources = Resources::new(&home, &key, &approve);

    let zones = FixedZones;
    let plan = home.schedule(
        &key,
        &target,
        &Schedule {
            instruction: "Run daily audit".into(),
            kind: TaskKind::Work,
            timing: Timing {
                start: "2026-06-01T09:00".into(),
                zone: "UTC".into(),
                repeat: Repeat::Daily,
            },
            mode: ApprovalMode::Automatic,
            notice: TaskNotice::All,
        },
        &zones,
        0,
    )?;
    let claim = home.run_plan_now(&key, &plan, "manual-yield-1")?;
    assert!(claim.fresh);
    resources.route(&target, claim.run, Audience::Scheduled(plan.id))?;

    let yield_flag = Arc::new(AtomicBool::new(false));
    let model = Script::yielding_after_first(
        vec![
            Turn {
                receipt: "t1".into(),
                text: String::new(),
                reasoning: None,
                calls: vec![ToolCall {
                    id: "c-gen".into(),
                    name: "generate_image".into(),
                    arguments: json!({
                        "destination": {
                            "project": project.id,
                            "path": "chart.png",
                            "base": null
                        },
                        "service": img_item.id,
                        "spec": {"prompt": "daily chart"},
                        "preview": false
                    }),
                }],
            },
            Turn {
                receipt: "t2".into(),
                text: String::new(),
                reasoning: None,
                calls: vec![ToolCall {
                    id: "c-rep".into(),
                    name: "report_task_result".into(),
                    arguments: json!({"outcome": "completed"}),
                }],
            },
            Turn {
                receipt: "t3".into(),
                text: "Audit finished after resume.".into(),
                reasoning: None,
                calls: Vec::new(),
            },
        ],
        Arc::clone(&yield_flag),
    );
    let channels = ChannelTools::new(&home, &key);
    let yield_check = || yield_flag.load(Ordering::Acquire);
    let runtime = Runtime::new("svc", &model)
        .with_tools(&resources)
        .with_tools(&channels)
        .yield_when(&yield_check);

    // First run executes batch 1 cleanly and yields at the batch boundary!
    assert_eq!(home.converse(claim.run, &runtime)?, Phase::Suspended);
    let log = home.task_log(&key, claim.run)?;
    assert_eq!(log.outcome, TaskOutcome::Suspended);
    assert_eq!(log.batches.len(), 1);
    let cursor = log
        .cursor
        .expect("suspended task must expose continuation cursor");

    // Resume once with cursor; second reuse of same cursor must fail Stale!
    assert_eq!(home.resume_task(&key, &cursor)?, claim.run);
    assert!(matches!(home.resume_task(&key, &cursor), Err(Error::Stale)));

    // Continue without yielding and complete cleanly.
    yield_flag.store(false, Ordering::Release);
    assert_eq!(home.converse(claim.run, &runtime)?, Phase::Answered);
    let final_log = home.task_log(&key, claim.run)?;
    assert_eq!(final_log.outcome, TaskOutcome::Completed);
    assert_eq!(final_log.batches.len(), 2);
    assert!(final_log.cursor.is_none());
    Ok(())
}

#[test]
fn private_media_reply_supports_chunked_inspection_and_hash_pinned_approval()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "media-agent")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;
    let (rev, _) = home.model_selection(&key, &target)?;
    home.select_model(&key, &target, rev, "svc", "m")?;

    const TINY_PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    let png_bytes: Vec<u8> = vec![
        0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x04, 0x00, 0x00, 0x00, 0xB5,
        0x1C, 0x0C, 0x02, 0x00, 0x00, 0x00, 0x0B, 0x49, 0x44, 0x41, 0x54, 0x78, 0xDA, 0x63, 0x64,
        0xF8, 0x0F, 0x00, 0x01, 0x05, 0x01, 0x01, 0x27, 0x18, 0xE3, 0x66, 0x00, 0x00, 0x00, 0x00,
        0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82,
    ];
    let img_reply = format!(r#"{{"data":[{{"b64_json":"{TINY_PNG_B64}"}}]}}"#);
    let http = FakeHttp::new(vec![(
        "https://img.example/v1/images/generations",
        200,
        img_reply.as_bytes(),
    )]);
    let raw_res = Resources::new(&home, &key, &Inert);
    let project = raw_res.create(Kind::Project, Some(&target), "Assets", "")?;
    let img_item = raw_res.create(Kind::Image, Some(&target), "ChartGen", "chart")?;
    let mut host = ToolHost::new(http);
    host.bind(
        &img_item,
        ToolBinding {
            id: img_item.id.clone(),
            revision: img_item.revision,
            kind: Kind::Image,
            config: ToolConfig::MediaGen {
                endpoint: "https://img.example/v1/images/generations".into(),
                credential: "sk-img".into(),
                proxy: None,
                model: "img-1".into(),
            },
        },
    )?;

    // Step 0: generate_image produces a real sealed PNG file in this run;
    // Step 1: release_reply proposes sending text + that PNG to the private chat!
    struct MediaReplyModel {
        project_id: String,
        img_id: String,
        step: std::sync::atomic::AtomicUsize,
    }
    impl ChatModel for MediaReplyModel {
        fn generate(
            &self,
            _: &str,
            req: &dalapp_kernel::chat::Request,
            _: &mut dyn FnMut(Delta) -> bool,
        ) -> dalapp_kernel::Result<Turn> {
            match self.step.fetch_add(1, Ordering::SeqCst) {
                0 => Ok(Turn {
                    text: String::new(),
                    reasoning: None,
                    calls: vec![ToolCall {
                        id: "c-gen".into(),
                        name: "generate_image".into(),
                        arguments: json!({
                            "service": self.img_id,
                            "destination": {"project": self.project_id, "path": "plot.png", "base": null},
                            "spec": {"prompt": "tiny plot"},
                            "preview": false
                        }),
                    }],
                    receipt: "r-0".into(),
                }),
                1 => {
                    let version = req
                        .messages
                        .iter()
                        .rev()
                        .find_map(|m| match m {
                            dalapp_kernel::chat::Message::Tool { value, .. } => {
                                value.get("version").cloned()
                            }
                            _ => None,
                        })
                        .expect("generated version");
                    Ok(Turn {
                        text: String::new(),
                        reasoning: None,
                        calls: vec![ToolCall {
                            id: "c-rel".into(),
                            name: "release_reply".into(),
                            arguments: json!({
                                "parts": [
                                    {"text": "Here is your chart"},
                                    {"file": version}
                                ]
                            }),
                        }],
                        receipt: "r-1".into(),
                    })
                }
                _ => Ok(Turn {
                    text: "Delivered chart.".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "r-2".into(),
                }),
            }
        }
    }
    let mut ports = Ports::default().with_resources(host);
    ports.bind(
        "svc",
        1,
        MediaReplyModel {
            project_id: project.id.clone(),
            img_id: img_item.id.clone(),
            step: std::sync::atomic::AtomicUsize::new(0),
        },
        None,
    )?;
    let resident = Resident::start(home, key, ports)?;

    let tv = serde_json::to_value(&target).unwrap();
    let m = call(&resident, json!({"action":"models","target":tv}))["ok"].clone();
    let run = call(
        &resident,
        json!({
            "action":"send","target":tv,"request":"send-png","text":"send plot",
            "selection":m["revision"],"policy":m["policy"],"history":m["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();

    // First approve generate_image so the sealed PNG exists for this run.
    let deadline = Instant::now() + Duration::from_secs(5);
    let gen_op = loop {
        let info = call(&resident, json!({"action":"run","target":tv,"run":run}))["ok"].clone();
        if let Some(op) = info["review"].as_str() {
            break op.to_owned();
        }
        assert!(
            Instant::now() < deadline,
            "never entered generate_image review: {info}"
        );
        thread::sleep(Duration::from_millis(10));
    };
    assert!(
        call(
            &resident,
            json!({"action":"review","target":tv,"run":run,"operation":gen_op,"approve":true})
        )["ok"]
            .is_null()
    );

    // Next wait for the release_reply review operation.
    let deadline = Instant::now() + Duration::from_secs(5);
    let op = loop {
        let info = call(&resident, json!({"action":"run","target":tv,"run":run}))["ok"].clone();
        if let Some(op) = info["review"].as_str()
            && op != gen_op
        {
            break op.to_owned();
        }
        assert!(
            Instant::now() < deadline,
            "never entered media review: {info}"
        );
        thread::sleep(Duration::from_millis(10));
    };

    let inspected = call(
        &resident,
        json!({"action":"inspect_review","target":tv,"run":run,"operation":op}),
    )["ok"]
        .clone();
    // 64 KiB text-only `reply` is null; dedicated `private_media` is populated.
    assert!(inspected["reply"].is_null());
    let media = inspected["private_media"].clone();
    assert_eq!(media["parts"].as_array().unwrap().len(), 2);
    assert_eq!(media["parts"][1]["kind"], "image");
    assert_eq!(media["parts"][1]["file"]["path"], "plot.png");
    let parts_sha = media["parts_sha256"].as_str().unwrap().to_owned();

    // Verify original PNG bytes directly via chunk reader before approving.
    let raw_chunk: Vec<u8> = serde_json::from_value(
        call(
            &resident,
            json!({
                "action":"read_review_reply",
                "target":tv,
                "run":run,
                "operation":op,
                "position":1,
                "offset":0,
                "limit":1024
            }),
        )["ok"]
            .clone(),
    )
    .unwrap();
    assert_eq!(raw_chunk, png_bytes);

    // Wrong commitment is rejected as stale; exact commitment approves through dedicated intent!
    assert_eq!(
        call(
            &resident,
            json!({
                "action":"approve_private_media",
                "target":tv,
                "run":run,
                "operation":op,
                "parts_sha256":"bad-hash"
            })
        )["error"],
        "stale"
    );
    assert!(
        call(
            &resident,
            json!({
                "action":"approve_private_media",
                "target":tv,
                "run":run,
                "operation":op,
                "parts_sha256":parts_sha
            })
        )["ok"]
            .is_null()
    );
    let done = wait_phase(&resident, &tv, run, &["Answered"]);
    assert_eq!(done["phase"], "Answered");
    resident.request_shutdown()?;
    Ok(())
}

#[test]
fn ordinary_ports_connect_sends_images_only_for_vision_presets_with_grant()
-> dalapp_kernel::Result<()> {
    use std::sync::atomic::AtomicUsize;
    struct SpyHttp {
        captured: Mutex<Vec<Value>>,
        call_no: AtomicUsize,
        vision_id: String,
        project_id: String,
        version_id: String,
    }
    impl Http for SpyHttp {
        fn supports(&self, url: &str) -> bool {
            url.starts_with("https://")
        }
        fn post(
            &self,
            request: &HttpRequest<'_>,
        ) -> std::result::Result<(u16, HttpBody), Dispatch> {
            let parsed: Value = serde_json::from_slice(request.body).unwrap();
            self.captured.lock().unwrap().push(parsed);
            let n = self.call_no.fetch_add(1, Ordering::SeqCst);
            let body = if n % 2 == 0 {
                let args = json!({
                    "service": self.vision_id,
                    "project": self.project_id,
                    "version": self.version_id,
                    "format": "image"
                })
                .to_string();
                let args_esc = serde_json::to_string(&args).unwrap();
                format!(
                    "data: {{\"id\":\"m-{n}\",\"choices\":[{{\"index\":0,\"delta\":{{\"tool_calls\":[{{\"index\":0,\"id\":\"c-{n}\",\"type\":\"function\",\"function\":{{\"name\":\"file_inspect\",\"arguments\":{args_esc}}}}}]}},\"finish_reason\":\"tool_calls\"}}]}}\n\ndata: [DONE]\n\n"
                )
            } else {
                format!(
                    "data: {{\"id\":\"m-{n}\",\"choices\":[{{\"index\":0,\"delta\":{{\"content\":\"seen\"}},\"finish_reason\":\"stop\"}}]}}\n\ndata: [DONE]\n\n"
                )
            };
            Ok((200, Box::new(std::io::Cursor::new(body.into_bytes()))))
        }
        fn get(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            Err(Dispatch::NotSent)
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "eye")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![
                Preset {
                    name: "vision-m".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: true,
                    vision: true,
                    reasoning: false,
                    ..Default::default()
                },
                Preset {
                    name: "text-m".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: true,
                    vision: false,
                    reasoning: false,
                    ..Default::default()
                },
            ],
        },
    )?;

    let png: Vec<u8> = vec![
        0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44,
        0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00, 0x90,
        0x77, 0x53, 0xDE, 0x00, 0x00, 0x00, 0x0C, 0x49, 0x44, 0x41, 0x54, 0x08, 0xD7, 0x63, 0xF8,
        0xCF, 0xC0, 0x00, 0x00, 0x03, 0x01, 0x01, 0x00, 0x18, 0xDD, 0x8D, 0xB0, 0x00, 0x00, 0x00,
        0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE, 0x42, 0x60, 0x82,
    ];
    let project =
        Resources::new(&home, &key, &Inert).create(Kind::Project, Some(&target), "Pix", "")?;
    let vision = Resources::new(&home, &key, &Inert).create(
        Kind::Vision,
        Some(&target),
        "Inspect",
        "local",
    )?;
    let uploaded =
        Resources::new(&home, &key, &Inert).upload(&project.id, "img.png", None, &png)?;

    let spy = Arc::new(SpyHttp {
        captured: Mutex::new(Vec::new()),
        call_no: AtomicUsize::new(0),
        vision_id: vision.id.clone(),
        project_id: project.id.clone(),
        version_id: uploaded.id.clone(),
    });
    let mut ports = Ports::default();
    ports.connect(
        dalapp_resident::Connection {
            service: "svc".into(),
            revision: 1,
            protocol: dalapp_resident::Protocol::ChatCompletions,
            address: "https://vision.example/v1".into(),
            credential: "sk-test".into(),
            proxy: None,
            auth: dalapp_resident::Auth::default(),
        },
        spy.clone(),
    )?;
    struct VisionHost;
    impl ResourceHost for VisionHost {
        fn available(&self, service: &dalapp_kernel::resources::Item) -> bool {
            service.kind == Kind::Vision
        }
        fn inspect(&self, kind: &str, bytes: &[u8]) -> dalapp_kernel::Result<Value> {
            Ok(json!({"kind": kind, "bytes": bytes.len()}))
        }
    }
    let ports = ports.with_resources(VisionHost);
    let resident = Resident::start(home, key, ports)?;
    let tv = serde_json::to_value(&target).unwrap();

    // 1. Vision-capable preset (`vision: true`) + Vision grant -> actual HTTP request carries data:image/png!
    assert_eq!(
        call(
            &resident,
            json!({"action":"choose","target":tv,"service":"svc","model":"vision-m","expected":0})
        )["ok"],
        1
    );
    let m1 = call(&resident, json!({"action":"models","target":tv}))["ok"].clone();
    let run_v = call(
        &resident,
        json!({
            "action":"send","target":tv,"request":"req-v","text":"look at img",
            "selection":m1["revision"],"policy":m1["policy"],"history":m1["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &tv, run_v, &["Answered"])["phase"],
        "Answered"
    );
    {
        let reqs = spy.captured.lock().unwrap();
        assert_eq!(reqs.len(), 2);
        let second = reqs[1].to_string();
        assert!(
            second.contains("data:image/png;base64,iVBORw0KGgo"),
            "vision preset did not send actual image payload: {second}"
        );
    }

    // 2. Non-vision preset (`vision: false`) -> actual HTTP request contains ZERO images!
    assert_eq!(
        call(
            &resident,
            json!({"action":"choose","target":tv,"service":"svc","model":"text-m","expected":1})
        )["ok"],
        2
    );
    let m2 = call(&resident, json!({"action":"models","target":tv}))["ok"].clone();
    let run_t = call(
        &resident,
        json!({
            "action":"send","target":tv,"request":"req-t","text":"look without vision",
            "selection":m2["revision"],"policy":m2["policy"],"history":m2["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &tv, run_t, &["Answered"])["phase"],
        "Answered"
    );
    {
        let reqs = spy.captured.lock().unwrap();
        assert_eq!(reqs.len(), 4);
        let fourth = reqs[3].to_string();
        assert!(
            !fourth.contains("data:image/png;base64,"),
            "text-only preset unexpectedly sent image payload: {fourth}"
        );
    }
    resident.request_shutdown()?;
    Ok(())
}

#[test]
fn skill_activation_history_search_and_per_project_permissions_work_end_to_end()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let alice = home.create_assistant(&key, "alice")?;
    let bob = home.create_assistant(&key, "bob")?;
    home.allow_writes(&key, &alice, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                reasoning: false,
                ..Default::default()
            }],
        },
    )?;
    for target in [&alice, &bob] {
        let (rev, _) = home.model_selection(&key, target)?;
        home.select_model(&key, target, rev, "svc", "m")?;
    }

    let raw = Resources::new(&home, &key, &Inert);
    let skill = raw.create(
        Kind::Skill,
        Some(&alice),
        "CodeReview",
        "ALWAYS_CHECK_INVARIANTS_V1",
    )?;
    let skill_id = skill.id.clone();

    let captured_systems = Arc::new(Mutex::new(Vec::<String>::new()));
    let captured_tools = Arc::new(Mutex::new(Vec::<Vec<String>>::new()));
    let captured_history = Arc::new(Mutex::new(None::<Value>));
    struct K6Model {
        skill_id: String,
        systems: Arc<Mutex<Vec<String>>>,
        tools: Arc<Mutex<Vec<Vec<String>>>>,
        history_hit: Arc<Mutex<Option<Value>>>,
        step: std::sync::atomic::AtomicUsize,
    }
    impl ChatModel for K6Model {
        fn generate(
            &self,
            _: &str,
            req: &dalapp_kernel::chat::Request,
            _: &mut dyn FnMut(Delta) -> bool,
        ) -> dalapp_kernel::Result<Turn> {
            self.systems.lock().unwrap().push(req.system.clone());
            self.tools
                .lock()
                .unwrap()
                .push(req.tools.iter().map(|t| t.name.clone()).collect());
            for msg in &req.messages {
                if let dalapp_kernel::chat::Message::Tool { id, value } = msg
                    && id == "c-hist"
                {
                    *self.history_hit.lock().unwrap() = Some(value.clone());
                }
            }
            match self.step.fetch_add(1, Ordering::SeqCst) {
                0 => Ok(Turn {
                    text: "BOB_ONLY_SECRET_777".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "r-0".into(),
                }),
                1 => Ok(Turn {
                    text: "ALICE_DECISION_ALPHA".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "r-1".into(),
                }),
                2 => Ok(Turn {
                    text: String::new(),
                    reasoning: None,
                    calls: vec![
                        ToolCall {
                            id: "c-skill".into(),
                            name: "skill_read".into(),
                            arguments: json!({"id": self.skill_id}),
                        },
                        ToolCall {
                            id: "c-hist".into(),
                            name: "history_search".into(),
                            arguments: json!({"query": "DECISION_ALPHA", "limit": 5}),
                        },
                        ToolCall {
                            id: "c-hist-bob".into(),
                            name: "history_search".into(),
                            arguments: json!({"query": "BOB_ONLY_SECRET_777", "limit": 5}),
                        },
                        ToolCall {
                            id: "source-alice".into(),
                            name: "history_read".into(),
                            arguments: json!({"seq":2}),
                        },
                        ToolCall {
                            id: "source-bob".into(),
                            name: "history_read".into(),
                            arguments: json!({"seq":1}),
                        },
                    ],
                    receipt: "r-2".into(),
                }),
                3 => {
                    let bob_hits = req
                        .messages
                        .iter()
                        .find_map(|m| match m {
                            dalapp_kernel::chat::Message::Tool { id, value }
                                if id == "c-hist-bob" =>
                            {
                                Some(value["total"].as_u64().unwrap())
                            }
                            _ => None,
                        })
                        .unwrap();
                    assert_eq!(bob_hits, 0, "alice leaked bob history");
                    let source = |name: &str| {
                        req.messages
                            .iter()
                            .find_map(|m| match m {
                                dalapp_kernel::chat::Message::Tool { id, value } if id == name => {
                                    Some(value)
                                }
                                _ => None,
                            })
                            .unwrap()
                    };
                    assert!(
                        source("source-alice")["text"]
                            .as_str()
                            .unwrap()
                            .contains("ALICE_DECISION_ALPHA")
                    );
                    assert!(source("source-bob")["error"].is_string());
                    assert!(
                        !req.messages
                            .iter()
                            .any(|m| json!(m).to_string().contains("BOB_ONLY_SECRET_777")
                                && matches!(m, dalapp_kernel::chat::Message::Tool { .. }))
                    );
                    Ok(Turn {
                        text: "Checked skill and history.".into(),
                        reasoning: None,
                        calls: vec![],
                        receipt: "r-3".into(),
                    })
                }
                _ => Ok(Turn {
                    text: "ok".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "r-x".into(),
                }),
            }
        }
    }

    let mut ports = Ports::default();
    ports.bind(
        "svc",
        1,
        K6Model {
            skill_id,
            systems: captured_systems.clone(),
            tools: captured_tools.clone(),
            history_hit: captured_history.clone(),
            step: std::sync::atomic::AtomicUsize::new(0),
        },
        None,
    )?;
    let resident = Resident::start(home, key, ports)?;
    let av = serde_json::to_value(&alice).unwrap();
    let bv = serde_json::to_value(&bob).unwrap();

    // Per-project permissions: create read-only shared project DocsRO and writable private project AppRW.
    let p_ro = call(
        &resident,
        json!({"action":"project","target":av,"name":"DocsRO","shared":true,"access":"read"}),
    )["ok"]
        .clone();
    let p_rw = call(
        &resident,
        json!({"action":"project","target":av,"name":"AppRW","shared":false,"access":"write"}),
    )["ok"]
        .clone();
    let perms = call(
        &resident,
        json!({"action":"project_permissions","target":av}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(perms.len(), 3);
    assert_eq!(perms[0]["name"], "AppRW");
    assert_eq!(perms[0]["writable"], true);
    assert_eq!(perms[1]["name"], "DocsRO");
    assert_eq!(perms[1]["writable"], false);
    assert_eq!(perms[1]["shared"], true);
    let alice_space = &perms[2]["space"];
    assert_eq!(alice_space["target"], av);
    assert_eq!(perms[2]["shared"], false);
    assert_eq!(perms[2]["writable"], true);
    let destinations = || call(
        &resident,
        json!({"action":"project_permissions","target":av,"destination":true}),
    )["ok"].clone();
    assert_eq!(destinations(), json!([perms[0], perms[2]]));

    // Grant DocsRO write to Bob (shared project!) and downgrade AppRW to read for Alice.
    let p_ro_id = p_ro["id"].as_str().unwrap().to_owned();
    let p_rw_id = p_rw["id"].as_str().unwrap().to_owned();
    assert!(
        call(
            &resident,
            json!({"action":"set_project_access","target":bv,"project":p_ro_id,"access":"write"})
        )["ok"]
            .is_number()
    );
    let bob_perms = call(
        &resident,
        json!({"action":"project_permissions","target":bv}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(bob_perms.len(), 2);
    assert_eq!(bob_perms[0]["space"]["project"], p_ro_id);
    assert_eq!(bob_perms[0]["space"]["target"], bv);
    assert_eq!(bob_perms[0]["writable"], true);
    assert_eq!(bob_perms[1]["space"]["target"], bv);
    assert_eq!(bob_perms[1]["shared"], false);
    assert_ne!(bob_perms[1]["space"]["project"], alice_space["project"]);
    assert_eq!(bob_perms[1]["writable"], true);
    // With every project read-only there must be no write tool, including
    // for the private workspace assigned at creation.
    assert!(
        call(
            &resident,
            json!({"action":"set_project_access","target":av,"project":alice_space["project"],"access":"read"})
        )["ok"]
            .is_number()
    );
    assert!(
        call(
            &resident,
            json!({"action":"set_project_access","target":av,"project":p_rw_id,"access":"read"})
        )["ok"]
            .is_number()
    );
    let alice_after = call(
        &resident,
        json!({"action":"project_permissions","target":av}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(alice_after.len(), perms.len());
    assert!(alice_after.iter().all(|row| row["writable"] == false));
    assert_eq!(destinations(), json!([]));
    assert_ne!(alice_after[2]["space"]["epoch"], alice_space["epoch"]);

    // Run 1: Bob seeds secret; Run 2: Alice seeds decision; Run 3: Alice activates skill + searches history.
    let mb = call(&resident, json!({"action":"models","target":bv}))["ok"].clone();
    let r_bob = call(
        &resident,
        json!({
            "action":"send","target":bv,"request":"b-1","text":"remember bob secret",
            "selection":mb["revision"],"policy":mb["policy"],"history":mb["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &bv, r_bob, &["Answered"])["phase"],
        "Answered"
    );

    let ma1 = call(&resident, json!({"action":"models","target":av}))["ok"].clone();
    let r_a1 = call(
        &resident,
        json!({
            "action":"send","target":av,"request":"a-1","text":"record alpha decision",
            "selection":ma1["revision"],"policy":ma1["policy"],"history":ma1["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &av, r_a1, &["Answered"])["phase"],
        "Answered"
    );

    let ma2 = call(&resident, json!({"action":"models","target":av}))["ok"].clone();
    let r_a2 = call(
        &resident,
        json!({
            "action":"send","target":av,"request":"a-2","text":"activate review skill and search history",
            "selection":ma2["revision"],"policy":ma2["policy"],"history":ma2["history_epoch"]
        }),
    )["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &av, r_a2, &["Answered"])["phase"],
        "Answered"
    );

    // Inspect captured systems & tools!
    let systems = captured_systems.lock().unwrap();
    assert!(!systems[2].contains("ALWAYS_CHECK_INVARIANTS_V1"));
    assert!(
        systems[3].contains("# Active skills") && systems[3].contains("ALWAYS_CHECK_INVARIANTS_V1"),
        "active skill not projected after confirmed skill_read: {}",
        systems[3]
    );
    let tools = captured_tools.lock().unwrap();
    assert!(tools[2].iter().any(|n| n == "file_read"));
    assert!(tools[2].iter().any(|n| n == "history_search"));
    assert!(!tools[2].iter().any(|n| n == "file_write"));

    let hit = captured_history
        .lock()
        .unwrap()
        .clone()
        .expect("history hit");
    assert_eq!(hit["total"], 1);
    assert!(
        hit["items"][0]["answer"]
            .as_str()
            .unwrap()
            .contains("ALICE_DECISION_ALPHA")
    );

    resident.request_shutdown()?;
    Ok(())
}
