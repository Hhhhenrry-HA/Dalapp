//! K5 (Google + Vertex proxy/settings/usage + 7 failure/recovery/version transitions)
//! and K9 (group + delegation full owner control lifecycle) end-to-end tests.
use dalapp_kernel::{
    Credential, Home,
    chat::{ChatModel, Delta, Preset, ReasoningEffort, Service, Temperature, ToolCall, Turn},
    resources::{Kind, ResourceHost, Resources},
};
use dalapp_resident::{
    Auth, Connection, Dispatch, Http, HttpBody, HttpRequest, PROTOCOL, Ports, Protocol, Resident,
    ToolBinding, ToolConfig, ToolHost,
};
use serde_json::{Value, json};
use std::{
    io::{self, BufRead, Cursor, Read},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, AtomicUsize, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

struct Inert;
impl ResourceHost for Inert {}

fn call(resident: &Resident, intent: Value) -> Value {
    let raw = json!({
        "protocol": PROTOCOL,
        "home": resident.identity(),
        "intent": intent,
    });
    serde_json::from_slice(&resident.exchange(raw.to_string().as_bytes())).unwrap()
}

fn send_checked(resident: &Resident, target: &Value, request: &str, text: &str) -> i64 {
    let m = call(resident, json!({"action":"models","target":target}))["ok"].clone();
    let reply = call(
        resident,
        json!({
            "action":"send",
            "target":target,
            "request":request,
            "text":text,
            "selection":m["revision"],
            "policy":m["policy"],
            "history":m["history_epoch"]
        }),
    );
    reply["ok"]["Admitted"]["run"]
        .as_i64()
        .unwrap_or_else(|| panic!("send {request} failed: {reply}"))
}

fn wait_phase(resident: &Resident, target: &Value, run: i64, wanted: &[&str]) -> Value {
    let deadline = Instant::now() + Duration::from_secs(6);
    loop {
        let reply = call(resident, json!({"action":"run","target":target,"run":run}));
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
fn k5_google_and_vertex_proxy_settings_and_reported_usage() -> dalapp_kernel::Result<()> {
    #[derive(Clone)]
    struct Recorded {
        url: String,
        headers: Vec<(String, String)>,
        proxy: Option<String>,
        body: Value,
    }
    struct SpyGeminiHttp {
        recorded: Mutex<Vec<Recorded>>,
    }
    impl Http for SpyGeminiHttp {
        fn supports(&self, url: &str) -> bool {
            url.starts_with("https://")
        }
        fn post(
            &self,
            request: &HttpRequest<'_>,
        ) -> std::result::Result<(u16, HttpBody), Dispatch> {
            let body: Value = serde_json::from_slice(request.body).unwrap();
            let headers = request
                .headers
                .iter()
                .map(|(k, v)| ((*k).to_owned(), v.clone()))
                .collect();
            self.recorded.lock().unwrap().push(Recorded {
                url: request.url.to_owned(),
                headers,
                proxy: request.proxy.map(str::to_owned),
                body,
            });
            let sse = "data: {\"responseId\":\"g-resp-1\",\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"gemini ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":41,\"candidatesTokenCount\":19,\"cachedContentTokenCount\":7,\"thoughtsTokenCount\":5}}\n\n";
            Ok((200, Box::new(Cursor::new(sse.as_bytes().to_vec()))))
        }
        fn get(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            Err(Dispatch::NotSent)
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let home_dir = dir.path().join("h");
    let key_raw = [0x11u8; 32];
    let key = Credential::restore(key_raw);
    let home = Home::create(&home_dir, &key)?;
    let target = home.create_assistant(&key, "gem")?;
    home.register_service(
        &key,
        &Service {
            id: "google".into(),
            revision: 1,
            models: vec![Preset {
                record: None,
                token_budget: false,
                name: "gemini-2.5-flash".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                vision: true,
                reasoning: true,
                temperature: Some(Temperature::from_hundredths(40).unwrap()),
                max_output: Some(256),
                reasoning_effort: Some(ReasoningEffort::Medium),
            }],
        },
    )?;
    home.register_service(
        &key,
        &Service {
            id: "vertex".into(),
            revision: 1,
            models: vec![Preset {
                record: None,
                token_budget: false,
                name: "gemini-2.5-pro@001".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                vision: true,
                reasoning: true,
                temperature: Some(Temperature::from_hundredths(25).unwrap()),
                max_output: Some(512),
                reasoning_effort: Some(ReasoningEffort::High),
            }],
        },
    )?;

    let spy = Arc::new(SpyGeminiHttp {
        recorded: Mutex::new(Vec::new()),
    });
    let mut ports = Ports::default();
    ports.connect(
        Connection {
            service: "google".into(),
            revision: 1,
            protocol: Protocol::GenerateContent,
            address: String::new(),
            credential: "goog-api-key".into(),
            proxy: None,
            auth: Auth::Native,
        },
        spy.clone(),
    )?;
    ports.connect(
        Connection {
            service: "vertex".into(),
            revision: 1,
            protocol: Protocol::GenerateContent,
            address: "https://us-central1-aiplatform.googleapis.com/v1/projects/demo/locations/us-central1/publishers/google".into(),
            credential: "vertex-oauth-token".into(),
            proxy: Some("proxy.corp:8080".into()),
            auth: Auth::Bearer,
        },
        spy.clone(),
    )?;

    let resident = Resident::start(home, key, ports)?;
    let tv = serde_json::to_value(&target).unwrap();

    // 1. Google AI native endpoint + x-goog-api-key + generationConfig + reported usage
    assert_eq!(
        call(
            &resident,
            json!({"action":"choose","target":tv,"service":"google","model":"gemini-2.5-flash","expected":0})
        )["ok"],
        1
    );
    let r1 = send_checked(&resident, &tv, "g-1", "hello google");
    let st1 = wait_phase(&resident, &tv, r1, &["Answered"]);
    assert_eq!(st1["usage"]["source"], "reported");
    assert_eq!(st1["usage"]["input"], 41);
    assert_eq!(st1["usage"]["output"], 24);
    assert_eq!(st1["usage"]["cached"], 7);
    assert_eq!(st1["usage"]["reasoning"], 5);

    // 2. Vertex AI publisher URL (no bogus /v1beta!) + Bearer auth + HTTP proxy + @ model version
    assert_eq!(
        call(
            &resident,
            json!({"action":"choose","target":tv,"service":"vertex","model":"gemini-2.5-pro@001","expected":1})
        )["ok"],
        2
    );
    let r2 = send_checked(&resident, &tv, "v-1", "hello vertex");
    let st2 = wait_phase(&resident, &tv, r2, &["Answered"]);
    assert_eq!(st2["usage"]["source"], "reported");
    assert_eq!(st2["usage"]["input"], 41);

    let reqs = spy.recorded.lock().unwrap().clone();
    assert_eq!(reqs.len(), 2);
    assert_eq!(
        reqs[0].url,
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"
    );
    assert!(
        reqs[0]
            .headers
            .iter()
            .any(|(k, v)| k == "x-goog-api-key" && v == "goog-api-key")
    );
    assert_eq!(reqs[0].proxy, None);
    assert_eq!(reqs[0].body["generationConfig"]["maxOutputTokens"], 256);

    assert_eq!(
        reqs[1].url,
        "https://us-central1-aiplatform.googleapis.com/v1/projects/demo/locations/us-central1/publishers/google/models/gemini-2.5-pro@001:streamGenerateContent?alt=sse"
    );
    assert!(
        reqs[1]
            .headers
            .iter()
            .any(|(k, v)| k == "Authorization" && v == "Bearer vertex-oauth-token")
    );
    assert_eq!(reqs[1].proxy.as_deref(), Some("proxy.corp:8080"));
    assert_eq!(reqs[1].body["generationConfig"]["maxOutputTokens"], 512);

    // Reopen home and verify reported usage survived persistence.
    resident.close()?;
    let key_reopen = Credential::restore(key_raw);
    let reopened = Resident::start(
        Home::open(&home_dir, &key_reopen)?,
        key_reopen,
        Ports::default(),
    )?;
    let hist = call(
        &reopened,
        json!({"action":"history","target":tv,"limit":10}),
    )["ok"]
        .clone();
    let records = hist["records"].as_array().unwrap();
    assert_eq!(records.len(), 2);
    assert_eq!(records[0]["usage"]["source"], "reported");
    assert_eq!(records[0]["usage"]["input"], 41);
    assert_eq!(records[1]["usage"]["output"], 24);
    reopened.close()?;
    Ok(())
}

#[test]
fn k5_edge_transitions_first_byte_fail_tool_refusal_partial_stop_restart_edit_and_discard_old()
-> dalapp_kernel::Result<()> {
    struct PartialDropReader {
        emitted: bool,
    }
    impl Read for PartialDropReader {
        fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
            if !self.emitted {
                self.emitted = true;
                let chunk = b"data: {\"id\":\"mid-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"half answer\"}}]}\n\n";
                buf[..chunk.len()].copy_from_slice(chunk);
                Ok(chunk.len())
            } else {
                Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    "connection dropped mid-stream",
                ))
            }
        }
    }
    impl BufRead for PartialDropReader {
        fn fill_buf(&mut self) -> io::Result<&[u8]> {
            Err(io::Error::new(
                io::ErrorKind::BrokenPipe,
                "connection dropped mid-stream",
            ))
        }
        fn consume(&mut self, _: usize) {}
    }

    struct BlockingCancellableReader {
        cancel: Arc<AtomicBool>,
        entered: Arc<AtomicBool>,
    }
    impl Read for BlockingCancellableReader {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            self.entered.store(true, Ordering::Release);
            let deadline = Instant::now() + Duration::from_secs(5);
            while !self.cancel.load(Ordering::Acquire) {
                if Instant::now() >= deadline {
                    return Err(io::Error::new(io::ErrorKind::TimedOut, "never cancelled"));
                }
                thread::sleep(Duration::from_millis(5));
            }
            Err(io::Error::new(io::ErrorKind::ConnectionAborted, "stopped"))
        }
    }

    struct ScenarioHttp {
        step: AtomicUsize,
        blocking_entered: Arc<AtomicBool>,
    }
    impl Http for ScenarioHttp {
        fn supports(&self, url: &str) -> bool {
            url.starts_with("https://")
        }
        fn post(
            &self,
            request: &HttpRequest<'_>,
        ) -> std::result::Result<(u16, HttpBody), Dispatch> {
            let n = self.step.fetch_add(1, Ordering::SeqCst);
            match n {
                // 0: Fail BEFORE first byte (HTTP 400 -> Failed without auto-retry; owner must explicitly retry)
                0 => Ok((400, Box::new(Cursor::new(b"{\"error\":\"bad request\"}".to_vec())))),
                // 1: Retry succeeds -> first confirmed answer "answer v1"
                1 => Ok((
                    200,
                    Box::new(Cursor::new(
                        b"data: {\"id\":\"r-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer v1\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".to_vec(),
                    )),
                )),
                // 2: Edit q-1 -> "edited answer v2"
                2 => Ok((
                    200,
                    Box::new(Cursor::new(
                        b"data: {\"id\":\"r-edit\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"edited answer v2\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".to_vec(),
                    )),
                )),
                // 3: Call history_search (local confirmed tool!)
                3 => Ok((
                    200,
                    Box::new(Cursor::new(
                        b"data: {\"id\":\"r-2\",\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc-1\",\"type\":\"function\",\"function\":{\"name\":\"history_search\",\"arguments\":\"{\\\"query\\\":\\\"answer v1\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n".to_vec(),
                    )),
                )),
                // 4: Post-tool refusal (HTTP 400 after confirmed tool) -> Phase::Failed,
                // confirmed tool is preserved once and NEVER re-executed!
                4 => Ok((400, Box::new(Cursor::new(b"{\"error\":\"post-tool refusal\"}".to_vec())))),
                // 5: Stream drops mid-reply -> Unconfirmed (draft must NOT enter formal history!)
                5 => Ok((
                    200,
                    Box::new(io::BufReader::new(PartialDropReader { emitted: false })),
                )),
                // 6: Blocking stream cancelled by owner `stop`
                _ => Ok((
                    200,
                    Box::new(io::BufReader::new(BlockingCancellableReader {
                        cancel: request.cancel.clone(),
                        entered: self.blocking_entered.clone(),
                    })),
                )),
            }
        }
        fn get(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            Err(Dispatch::NotSent)
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let home_dir = dir.path().join("h");
    let key_raw = [0x11u8; 32];
    let key = Credential::restore(key_raw);
    let home = Home::create(&home_dir, &key)?;
    let target = home.create_assistant(&key, "k5")?;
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

    let blocking_entered = Arc::new(AtomicBool::new(false));
    let http = Arc::new(ScenarioHttp {
        step: AtomicUsize::new(0),
        blocking_entered: blocking_entered.clone(),
    });
    let mut ports = Ports::default();
    ports.connect(
        Connection {
            service: "svc".into(),
            revision: 1,
            protocol: Protocol::ChatCompletions,
            address: "https://k5.example/v1".into(),
            credential: "sk-k5".into(),
            proxy: None,
            auth: Auth::Native,
        },
        http.clone(),
    )?;
    let resident = Resident::start(home, key, ports)?;
    let tv = serde_json::to_value(&target).unwrap();

    // 1. Fail before first byte -> Failed -> explicit replace(retry) -> Answered without duplicate question!
    let r1 = send_checked(&resident, &tv, "q-1", "first question");
    assert_eq!(
        wait_phase(&resident, &tv, r1, &["Failed"])["phase"],
        "Failed"
    );
    let r1_retry = call(
        &resident,
        json!({
            "action":"replace","target":tv,"expected":r1,"request":"q-1-retry","edit":null
        }),
    )["ok"]
        .as_i64()
        .unwrap();
    assert_eq!(
        wait_phase(&resident, &tv, r1_retry, &["Answered"])["phase"],
        "Answered"
    );

    // 2. Editing changes the sole question. The old reply is gone, including after restart.
    let r_edit_reply = call(
        &resident,
        json!({
            "action":"replace","target":tv,"expected":r1_retry,"request":"q-1-edit","edit":"edited first question"
        }),
    );
    let r_edit = r_edit_reply["ok"]
        .as_i64()
        .unwrap_or_else(|| panic!("edit failed: {r_edit_reply}"));
    assert_eq!(
        wait_phase(&resident, &tv, r_edit, &["Answered"])["phase"],
        "Answered"
    );
    // 3. Old clients cannot bring back a paid response or dispatch another request.
    for retired in [
        json!({"action":"versions","target":tv,"root":r1}),
        json!({"action":"activate","target":tv,"expected":r_edit,"version":r1_retry}),
    ] {
        assert_eq!(call(&resident, retired)["error"], "invalid");
    }
    let old = call(
        &resident,
        json!({"action":"history","target":tv,"limit":10,"search":"answer v1"}),
    );
    assert!(old["ok"]["records"].as_array().unwrap().is_empty());

    // 4. Tool call confirmed, then post-tool refusal (400) -> Failed; confirmed tool is NOT re-executed!
    let r2 = send_checked(&resident, &tv, "q-2", "use history tool");
    let st2 = wait_phase(&resident, &tv, r2, &["Failed"]);
    let tool_ops: Vec<_> = st2["operations"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|o| o["call"] == "tc-1")
        .collect();
    assert_eq!(tool_ops.len(), 1, "confirmed tool must not be re-executed");
    assert_eq!(tool_ops[0]["outcome"], "Confirmed");
    assert!(
        st2["resume_step"].is_null(),
        "permanent refusal must not offer blind resume"
    );

    // 5. Mid-stream drop -> Unconfirmed, draft does NOT replace formal history!
    let r3 = send_checked(&resident, &tv, "q-3", "drop mid stream");
    let st3 = wait_phase(&resident, &tv, r3, &["Unconfirmed"]);
    assert_eq!(st3["phase"], "Unconfirmed");
    let hist_mid = call(
        &resident,
        json!({"action":"history","target":tv,"limit":10}),
    )["ok"]
        .clone();
    assert!(
        !hist_mid["records"].to_string().contains("half answer"),
        "unconfirmed partial draft leaked into formal history"
    );
    // Unconfirmed tail blocks new sends until the unknown operation is explicitly reconciled!
    let m_busy = call(&resident, json!({"action":"models","target":tv}))["ok"].clone();
    assert_eq!(
        call(
            &resident,
            json!({
                "action":"send","target":tv,"request":"q-blocked","text":"blocked",
                "selection":m_busy["revision"],"policy":m_busy["policy"],"history":m_busy["history_epoch"]
            })
        )["error"],
        "busy"
    );
    let unk_op = st3["operations"]
        .as_array()
        .unwrap()
        .iter()
        .find(|o| o["outcome"] == "Unknown")
        .expect("unknown operation on dropped stream")["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let rec3 = call(
        &resident,
        json!({"action":"reconcile","target":tv,"run":r3,"operation":unk_op,"receipt":"owner-checked-dropped"}),
    );
    assert!(rec3.get("ok").is_some(), "reconcile r3 failed: {rec3}");

    // 6. Active stop on blocking run -> stopped cleanly without retry
    let r4 = send_checked(&resident, &tv, "q-4", "stop me");
    let deadline = Instant::now() + Duration::from_secs(3);
    while !blocking_entered.load(Ordering::Acquire) {
        assert!(Instant::now() < deadline, "blocking reader never entered");
        thread::sleep(Duration::from_millis(5));
    }
    let stopped = call(&resident, json!({"action":"stop","target":tv,"run":r4}));
    assert!(stopped.get("ok").is_some(), "stop r4 failed: {stopped}");
    let st4 = wait_phase(
        &resident,
        &tv,
        r4,
        &["Unconfirmed", "Failed", "Interrupted"],
    );
    assert_ne!(st4["phase"], "Answered");

    // 7. Restart Resident and verify the edit is active and no re-dispatch occurs!
    let calls_before_restart = http.step.load(Ordering::SeqCst);
    resident.close()?;
    let key_reopen = Credential::restore(key_raw);
    let reopened = Resident::start(
        Home::open(&home_dir, &key_reopen)?,
        key_reopen,
        Ports::default(),
    )?;
    let hist = call(
        &reopened,
        json!({"action":"history","target":tv,"limit":10}),
    )["ok"]
        .clone();
    let records = hist["records"].as_array().unwrap();
    let q1_record = records
        .iter()
        .find(|r| r["version"] == r_edit)
        .unwrap_or_else(|| panic!("q1 restored missing in {records:?}"));
    assert_eq!(q1_record["question"], "edited first question");
    assert_eq!(q1_record["answer"], "edited answer v2");
    assert_eq!(http.step.load(Ordering::SeqCst), calls_before_restart);
    reopened.close()?;
    Ok(())
}

#[test]
fn k9_group_and_delegation_full_owner_lifecycle() -> dalapp_kernel::Result<()> {
    const TINY_PNG_B64: &str = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
    struct FakeHttp(Vec<u8>);
    impl Http for FakeHttp {
        fn supports(&self, url: &str) -> bool {
            url.starts_with("https://")
        }
        fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            Ok((200, Box::new(Cursor::new(self.0.clone()))))
        }
        fn get(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            Err(Dispatch::NotSent)
        }
    }

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let home_dir = dir.path().join("h");
    let key_raw = [0x11u8; 32];
    let key = Credential::restore(key_raw);
    let home = Home::create(&home_dir, &key)?;
    let alice = home.create_assistant(&key, "alice")?;
    let bob = home.create_assistant(&key, "bob")?;
    home.allow_writes(&key, &alice, true)?;
    home.allow_writes(&key, &bob, true)?;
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
    for t in [&alice, &bob] {
        let (rev, _) = home.model_selection(&key, t)?;
        home.select_model(&key, t, rev, "svc", "m")?;
    }

    let raw = Resources::new(&home, &key, &Inert);
    let project = raw.create(Kind::Project, Some(&alice), "GroupArt", "")?;
    let img_svc = raw.create(Kind::Image, Some(&alice), "Draw", "draw")?;
    let img_reply = format!(r#"{{"data":[{{"b64_json":"{TINY_PNG_B64}"}}]}}"#);
    let mut host = ToolHost::new(Arc::new(FakeHttp(img_reply.into_bytes())));
    host.bind(
        &img_svc,
        ToolBinding {
            id: img_svc.id.clone(),
            revision: img_svc.revision,
            kind: Kind::Image,
            config: ToolConfig::MediaGen {
                endpoint: "https://img.example/v1/images/generations".into(),
                credential: "sk-img".into(),
                proxy: None,
                model: "img-1".into(),
            },
        },
    )?;

    let bob_seen_prompts = Arc::new(Mutex::new(Vec::<String>::new()));
    let delegate_release = Arc::new(AtomicBool::new(false));
    struct K9Model {
        alice_id: String,
        bob_id: String,
        project_id: String,
        img_id: String,
        alice_group_step: AtomicUsize,
        alice_priv_step: AtomicUsize,
        bob_seen: Arc<Mutex<Vec<String>>>,
        delegate_release: Arc<AtomicBool>,
    }
    impl ChatModel for K9Model {
        fn generate(
            &self,
            _: &str,
            req: &dalapp_kernel::chat::Request,
            _: &mut dyn FnMut(Delta) -> bool,
        ) -> dalapp_kernel::Result<Turn> {
            let prompt_dump = serde_json::to_string(&req.messages).unwrap();
            let is_alice = req.system.contains("You are alice");
            let is_group = req.system.contains("Group chat:");
            let is_delegated = req.system.contains("Delegated by another assistant:");
            if is_alice && is_group {
                match self.alice_group_step.fetch_add(1, Ordering::SeqCst) {
                    0 => Ok(Turn {
                        text: String::new(),
                        reasoning: None,
                        calls: vec![ToolCall {
                            id: "g-img".into(),
                            name: "generate_image".into(),
                            arguments: json!({
                                "service": self.img_id,
                                "destination": {"project": self.project_id, "path": "banner.png", "base": null},
                                "spec": {"prompt": "group banner"},
                                "preview": false
                            }),
                        }],
                        receipt: "ag-0".into(),
                    }),
                    1 => {
                        let ver = req
                            .messages
                            .iter()
                            .rev()
                            .find_map(|m| match m {
                                dalapp_kernel::chat::Message::Tool { value, .. } => {
                                    value.get("version").cloned()
                                }
                                _ => None,
                            })
                            .expect("banner version");
                        Ok(Turn {
                            text: String::new(),
                            reasoning: None,
                            calls: vec![ToolCall {
                                id: "g-rel".into(),
                                name: "release_reply".into(),
                                arguments: json!({
                                    "parts": [
                                        {"text": "Published banner for group"},
                                        {"file": ver}
                                    ]
                                }),
                            }],
                            receipt: "ag-1".into(),
                        })
                    }
                    _ => Ok(Turn {
                        text: "Group reply done.".into(),
                        reasoning: None,
                        calls: vec![],
                        receipt: "ag-2".into(),
                    }),
                }
            } else if is_alice {
                // Alice private chat delegates to Bob!
                if self.alice_priv_step.fetch_add(1, Ordering::SeqCst) == 0 {
                    Ok(Turn {
                        text: String::new(),
                        reasoning: None,
                        calls: vec![ToolCall {
                            id: "d-1".into(),
                            name: "delegate_task".into(),
                            arguments: json!({
                                "target": self.bob_id,
                                "instruction": "prepare delegate summary",
                                "follow": true
                            }),
                        }],
                        receipt: "ap-0".into(),
                    })
                } else {
                    Ok(Turn {
                        text: "Delegated to bob.".into(),
                        reasoning: None,
                        calls: vec![],
                        receipt: "ap-1".into(),
                    })
                }
            } else if is_delegated {
                let deadline = Instant::now() + Duration::from_secs(4);
                while !self.delegate_release.load(Ordering::Acquire) && Instant::now() < deadline {
                    thread::sleep(Duration::from_millis(10));
                }
                Ok(Turn {
                    text: "Bob finished delegated work independently.".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "bd-0".into(),
                })
            } else {
                // Bob in group chat: capture every message Bob sees!
                let _ = &self.alice_id;
                self.bob_seen.lock().unwrap().push(prompt_dump);
                Ok(Turn {
                    text: "Bob saw only allowed group history.".into(),
                    reasoning: None,
                    calls: vec![],
                    receipt: "bg-0".into(),
                })
            }
        }
    }

    let mut ports = Ports::default().with_resources(host);
    ports.bind(
        "svc",
        1,
        K9Model {
            alice_id: alice.assistant.clone(),
            bob_id: bob.assistant.clone(),
            project_id: project.id.clone(),
            img_id: img_svc.id.clone(),
            alice_group_step: AtomicUsize::new(0),
            alice_priv_step: AtomicUsize::new(0),
            bob_seen: bob_seen_prompts.clone(),
            delegate_release: delegate_release.clone(),
        },
        None,
    )?;
    let resident = Resident::start(home, key, ports)?;
    let av = serde_json::to_value(&alice).unwrap();
    let bv = serde_json::to_value(&bob).unwrap();

    // Use Automatic channel mode via the new Resident owner intent so delegation/group flows cleanly.
    for target in [&av, &bv] {
        let state = call(&resident, json!({"action":"models","target":target}));
        let result = call(
            &resident,
            json!({"action":"set_channel_mode","target":target,"policy":state["ok"]["policy"],"mode":"Automatic"}),
        );
        assert_eq!(result.get("ok"), Some(&Value::Null));
    }

    // 1. Create group with Alice and Bob; unmentioned post must NOT trigger any assistant run!
    let grp = call(
        &resident,
        json!({"action":"create_group","title":"Team","members":[av, bv],"moderated":false}),
    )["ok"]
        .clone();
    let room = grp["id"].as_i64().unwrap();
    let mut rev = grp["revision"].as_i64().unwrap();
    let p_silent = call(
        &resident,
        json!({"action":"post","room":room,"revision":rev,"request":"gp-1","body":"nobody mentioned","mentions":[]}),
    )["ok"]
        .clone();
    assert!(p_silent.is_number(), "expected post id, got {p_silent}");
    thread::sleep(Duration::from_millis(80));
    let work_alice_0 = call(
        &resident,
        json!({"action":"group_work","room":room,"revision":rev,"member":av}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert!(work_alice_0.is_empty(), "unmentioned member must not run");

    // 2. Mention Alice -> Alice generates PNG + releases original reply once; separated from Alice private chat!
    let p_alice = call(
        &resident,
        json!({"action":"post","room":room,"revision":rev,"request":"gp-2","body":"make banner","mentions":[av]}),
    )["ok"]
        .clone();
    assert!(p_alice.is_number(), "expected post id, got {p_alice}");
    // Approve Alice's generate_image + release_reply reviews cleanly!
    let deadline = Instant::now() + Duration::from_secs(6);
    loop {
        let posts = call(&resident, json!({"action":"posts","room":room}))["ok"]
            .as_array()
            .unwrap()
            .clone();
        if posts.len() >= 3 {
            break;
        }
        let approvals = call(&resident, json!({"action":"approvals"}))["ok"].clone();
        if let Some(tools) = approvals["tools"].as_array() {
            for item in tools {
                let intent = |action: &str| json!({"action":action,"target":item["target"],"run":item["run"],"operation":item["operation"]});
                let view = call(&resident, intent("inspect_review"));
                let mut approval = view["ok"]["approval"].clone();
                if item["delivery"] == true {
                    let mut bare = intent("review");
                    bare["approve"] = json!(true);
                    assert_eq!(call(&resident, bare)["error"], "denied");
                    assert_eq!(approval["audience"], json!({"group":room}));
                }
                for key in ["target", "run", "operation"] {
                    approval[key] = item[key].clone();
                }
                let decision = call(&resident, approval);
                assert!(decision.get("ok").is_some(), "{decision}");
            }
        }
        assert!(
            Instant::now() < deadline,
            "group banner reply never published"
        );
        thread::sleep(Duration::from_millis(15));
    }
    // Alice's private chat must still have 0 records (group work stays separate from private chat!).
    let alice_priv = call(
        &resident,
        json!({"action":"history","target":av,"limit":10}),
    )["ok"]
        .clone();
    assert!(alice_priv["records"].as_array().unwrap().is_empty());

    // 3. Remove Bob -> post ABSENCE_SECRET_999 -> re-invite Bob -> mention Bob -> Bob must NOT see ABSENCE_SECRET_999!
    let updated_rm = call(
        &resident,
        json!({"action":"update_group","room":room,"revision":rev,"title":"Team","members":[av],"moderated":false}),
    )["ok"]
        .clone();
    let old_rev = rev;
    rev = updated_rm["revision"].as_i64().unwrap();
    // Stale revision update must be rejected!
    assert_eq!(
        call(
            &resident,
            json!({"action":"update_group","room":room,"revision":old_rev,"title":"Stale","members":[av],"moderated":false})
        )["error"],
        "stale"
    );
    assert!(
        call(
            &resident,
            json!({"action":"post","room":room,"revision":rev,"request":"gp-secret","body":"ABSENCE_SECRET_999","mentions":[]})
        )["ok"]
            .is_number()
    );
    let updated_rejoin = call(
        &resident,
        json!({"action":"update_group","room":room,"revision":rev,"title":"Team","members":[av, bv],"moderated":false}),
    )["ok"]
        .clone();
    rev = updated_rejoin["revision"].as_i64().unwrap();
    let p_bob = call(
        &resident,
        json!({"action":"post","room":room,"revision":rev,"request":"gp-bob","body":"welcome back bob","mentions":[bv]}),
    )["ok"]
        .as_i64()
        .unwrap();
    let bob_mention = call(
        &resident,
        json!({"action":"mention","room":room,"revision":rev,"post":p_bob,"target":bv}),
    );
    assert!(
        bob_mention.get("ok").is_some(),
        "mention bob failed: {bob_mention}"
    );
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        if !bob_seen_prompts.lock().unwrap().is_empty() {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "bob never ran on mention after rejoin"
        );
        thread::sleep(Duration::from_millis(15));
    }
    let bob_prompt = bob_seen_prompts.lock().unwrap()[0].clone();
    assert!(
        !bob_prompt.contains("ABSENCE_SECRET_999"),
        "rejoined member saw messages posted during absence: {bob_prompt}"
    );

    // 4. Delegation + CancelFollowups (cancelling Alice's follow-up must NOT stop Bob!) + Restart!
    let r_del = send_checked(&resident, &av, "del-1", "delegate summary to bob");
    assert_eq!(
        wait_phase(&resident, &av, r_del, &["Answered"])["phase"],
        "Answered"
    );
    let handoffs = call(
        &resident,
        json!({"action":"handoffs","target":av,"source":r_del}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(handoffs.len(), 1);
    let receipt_id = handoffs[0]["id"].as_i64().unwrap();
    // Cancel Alice's follow-ups while Bob is still running!
    assert!(call(&resident, json!({"action":"cancel_followups","target":av}))["ok"].is_number());
    // Release Bob -> Bob finishes independently even though Alice's follow-up was cancelled!
    delegate_release.store(true, Ordering::Release);
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let ret = call(
            &resident,
            json!({"action":"return","target":av,"receipt":receipt_id}),
        )["ok"]
            .clone();
        if ret["status"]["Worker"] == "Answered" {
            assert_eq!(ret["answer"], "Bob finished delegated work independently.");
            break;
        }
        assert!(
            Instant::now() < deadline,
            "bob handoff did not finish: {ret}"
        );
        thread::sleep(Duration::from_millis(15));
    }
    // Restart Resident -> no duplicate re-dispatch, delete_handoffs succeeds cleanly!
    resident.close()?;
    let key_reopen = Credential::restore(key_raw);
    let reopened = Resident::start(
        Home::open(&home_dir, &key_reopen)?,
        key_reopen,
        Ports::default(),
    )?;
    let handoffs_after = call(
        &reopened,
        json!({"action":"handoffs","target":av,"source":r_del}),
    )["ok"]
        .as_array()
        .unwrap()
        .clone();
    assert_eq!(handoffs_after.len(), 1);
    assert!(
        call(
            &reopened,
            json!({"action":"delete_handoffs","target":av,"source":r_del})
        )["ok"]
            .is_null()
    );
    reopened.close()?;
    Ok(())
}
