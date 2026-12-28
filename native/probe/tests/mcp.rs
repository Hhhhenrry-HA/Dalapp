//! Real JSON-RPC bytes, real resource journal, no network or processes.
use dalapp_kernel::{
    Credential, Error, Phase, Result,
    chat::{self, ChatModel, Delta, Runtime, ToolCall, Tools, Turn},
    resources::{
        Access, Control, Decision, Effect, Item, Kind, McpTool, Outcome, Request, ResourceHost,
        Resources, Review,
    },
};
use dalapp_probe::{
    Lab, Sample,
    mcp::{Exchange, Mcp},
};
use serde_json::{Value, json};
use std::{
    io::Cursor,
    sync::{Arc, Mutex},
};

const REGISTRY: &str = "offline-registry";
const OP: &str = "private-tool-operation";
const ARG: &str = "只传给已授权的工具";

#[derive(Clone, Copy)]
enum Case {
    Ok,
    RejectedRpc,
    RejectedTool,
    Mismatched,
    DuplicateKeys,
    AckOnly,
    Lost,
    NotSent,
    BadVersion,
    RepeatCursor,
    DuplicateTool,
    Oversize,
}

type Log = Arc<Mutex<Vec<Value>>>;
type Wire = Box<dyn FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<Cursor<Vec<u8>>>>>;
type Open = Box<dyn Fn(&str) -> Result<Wire> + Sync>;

fn rpc(id: &Value, result: Value) -> Value {
    json!({"jsonrpc":"2.0","id":id,"result":result})
}

fn bytes(value: &Value) -> Exchange<Cursor<Vec<u8>>> {
    Exchange::Reply(Cursor::new(serde_json::to_vec(value).unwrap()))
}

fn descriptor(name: &str) -> Value {
    json!({"name":name,"inputSchema":{"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}})
}

fn session(case: Case, log: Log) -> Wire {
    // A new transport closure has no negotiated state. No list or call may bypass
    // initialize and the actual id-less initialized notification on that session.
    let mut state = 0;
    Box::new(move |body, cancelled| {
        assert!(!cancelled());
        let request: Value = serde_json::from_slice(body).unwrap();
        assert_eq!(request["jsonrpc"], "2.0");
        log.lock().unwrap().push(request.clone());
        let id = &request["id"];
        let params = &request["params"];
        match request["method"].as_str().unwrap() {
            "initialize" => {
                assert_eq!(state, 0);
                assert_eq!(params["protocolVersion"], "2025-06-18");
                assert_eq!(params["capabilities"], json!({}));
                assert_eq!(params["clientInfo"]["name"], "Dalapp");
                state = 1;
                Ok(bytes(&rpc(
                    id,
                    json!({
                        "protocolVersion":if matches!(case, Case::BadVersion) { "unsupported" } else { "2025-06-18" },
                        "capabilities":{"tools":{}},"serverInfo":{"name":"offline-peer","version":"1"}
                    }),
                )))
            }
            "notifications/initialized" => {
                assert_eq!(state, 1);
                assert_eq!(
                    request,
                    json!({"jsonrpc":"2.0","method":"notifications/initialized"})
                );
                state = 2;
                Ok(Exchange::Accepted)
            }
            "tools/list" => match state {
                2 => {
                    assert_eq!(params, &json!({}));
                    state = 3;
                    Ok(bytes(&rpc(
                        id,
                        json!({"tools":[descriptor("first")],"nextCursor":"分页:第二页"}),
                    )))
                }
                3 => {
                    assert_eq!(params, &json!({"cursor":"分页:第二页"}));
                    state = 4;
                    let mut page = json!({"tools":[descriptor("echo.second")]});
                    match case {
                        Case::RepeatCursor => page["nextCursor"] = "分页:第二页".into(),
                        Case::DuplicateTool => page["tools"] = json!([descriptor("first")]),
                        _ => {}
                    }
                    Ok(bytes(&rpc(id, page)))
                }
                _ => panic!("unexpected extra catalog request"),
            },
            "tools/call" => {
                assert_eq!(state, 2);
                assert!(id.as_str().is_some());
                assert_eq!(
                    params,
                    &json!({"name":"echo.second","arguments":{"text":ARG}})
                );
                assert_eq!(request.as_object().unwrap().len(), 4);
                state = 5;
                match case {
                    Case::RejectedRpc => Ok(bytes(&json!({"jsonrpc":"2.0","id":id,"error":{"code":-32602,"message":"rejected"}}))),
                    Case::RejectedTool => Ok(bytes(&rpc(id, json!({"isError":true,"content":[{"type":"text","text":"rejected"}]})))),
                    Case::Mismatched => Ok(bytes(&rpc(&json!("some-other-operation"), json!({"content":[]})))),
                    Case::DuplicateKeys => Ok(Exchange::Reply(Cursor::new(format!(r#"{{"jsonrpc":"2.0","id":{id},"result":{{"content":[],"content":[]}}}}"#).into_bytes()))),
                    Case::AckOnly => Ok(Exchange::Accepted),
                    Case::Lost => Err(std::io::Error::from(std::io::ErrorKind::BrokenPipe).into()),
                    Case::NotSent => Ok(Exchange::NotSent),
                    Case::Oversize => Ok(Exchange::Reply(Cursor::new(vec![b' '; 256 * 1024 + 1]))),
                    _ => Ok(bytes(&rpc(id, json!({
                        "content":[{"type":"text","text":ARG,"_meta":{"opaque":true}}],
                        "structuredContent":{"text":ARG},"_meta":{"opaque":true}
                    })))),
                }
            }
            _ => panic!("unknown or unsolicited protocol method"),
        }
    })
}

struct Host<'a> {
    mcp: Mcp<Open>,
    owner: &'a Credential,
    deny: bool,
}

impl<'a> Host<'a> {
    fn new(owner: &'a Credential, case: Case) -> (Self, Log) {
        let log = Log::default();
        let copy = log.clone();
        let open: Open = Box::new(move |key| {
            assert_eq!(key, REGISTRY);
            Ok(session(case, copy.clone()))
        });
        (
            Self {
                mcp: Mcp::new(open),
                owner,
                deny: false,
            },
            log,
        )
    }
}

impl ResourceHost for Host<'_> {
    fn available(&self, service: &Item) -> bool {
        service.kind == Kind::Mcp && service.body == REGISTRY
    }

    fn review(&self, _: &Review, cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        assert!(!cancelled());
        Ok(if self.deny {
            Decision::Reject(self.owner)
        } else {
            Decision::Approve(self.owner)
        })
    }

    fn discover(&self, service: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        self.mcp.discover(service, cancelled)
    }

    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        self.mcp.invoke(operation, service, request, control)
    }
}

fn fixture() -> Result<(tempfile::TempDir, Lab)> {
    let root = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(root.path(), &Sample::load(), 1)?;
    Ok((root, lab))
}

fn tool(name: &str) -> ToolCall {
    ToolCall {
        id: "first-call".into(),
        name: name.into(),
        arguments: json!({"text":ARG}),
    }
}

/// Fixed private tools (such as memory_create) may remain; no remote tool may.
fn no_mcp(specs: Vec<chat::ToolSpec>) -> bool {
    specs.iter().all(|s| !s.name.starts_with("mcp_"))
}

struct Model;
impl ChatModel for Model {
    fn generate(
        &self,
        operation: &str,
        request: &chat::Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        let (text, calls) = if let Some(chat::Message::Tool { id, value }) = request.messages.last()
        {
            assert_eq!(id, "first-call");
            assert_eq!(
                value,
                &json!({"content":[{"type":"text","text":ARG}],"structuredContent":{"text":ARG}})
            );
            ("已完成".into(), vec![])
        } else {
            let name = request
                .tools
                .iter()
                .find(|s| s.description.contains("echo.second"))
                .unwrap()
                .name
                .as_str();
            (String::new(), vec![tool(name)])
        };
        Ok(Turn {
            text,
            calls,
            reasoning: None,
            receipt: format!("model:{operation}"),
        })
    }
}

#[test]
fn approved_registry_session_drives_a_complete_chat_tool_round() -> Result<()> {
    let (_root, lab) = fixture()?;
    let (host, log) = Host::new(&lab.owner, Case::Ok);
    let resources = Resources::new(&lab.home, &lab.owner, &host);
    resources.create(Kind::Mcp, Some(&lab.target), "offline", REGISTRY)?;
    lab.home.register_service(
        &lab.owner,
        &chat::Service {
            id: "lab".into(),
            revision: 1,
            models: vec![chat::Preset {
                name: "script".into(),
                window: 4 << 20,
                reserve: 4096,
                tools: true,
                reasoning: false,
                ..chat::Preset::default()
            }],
        },
    )?;
    lab.home
        .select_model(&lab.owner, &lab.target, 0, "lab", "script")?;
    let run = lab.direct(&lab.submit)?;
    assert_eq!(
        lab.home
            .converse(run, &Runtime::new("lab", &Model).with_tools(&resources))?,
        Phase::Answered
    );
    let operation = lab
        .home
        .operations(&lab.owner, run)?
        .into_iter()
        .find(|op| op.call.is_some())
        .unwrap();
    assert_eq!(operation.outcome, chat::Outcome::Confirmed);
    let effect = resources.action(&operation.id)?;
    assert_eq!(effect.state, Effect::Done);
    assert_eq!(effect.receipt, operation.receipt);
    assert_eq!(effect.receipt, Some(format!("mcp:{}", operation.id)));
    let log = log.lock().unwrap();
    let methods: Vec<_> = log.iter().map(|m| m["method"].as_str().unwrap()).collect();
    assert_eq!(
        methods,
        [
            "initialize",
            "notifications/initialized",
            "tools/list",
            "tools/list",
            "initialize",
            "notifications/initialized",
            "tools/call"
        ]
    );
    assert_eq!(log.last().unwrap()["id"], operation.id);
    assert!(
        log.iter()
            .all(|message| !message.to_string().contains(REGISTRY))
    );
    Ok(())
}

#[test]
fn detached_or_malformed_replies_never_confirm_or_resend_a_call() -> Result<()> {
    for (case, expected, has_receipt) in [
        (Case::RejectedRpc, Effect::Failed, true),
        (Case::RejectedTool, Effect::Failed, true),
        (Case::Mismatched, Effect::Unknown, false),
        (Case::DuplicateKeys, Effect::Unknown, false),
        (Case::AckOnly, Effect::Unknown, false),
        (Case::Lost, Effect::Unknown, false),
        (Case::Oversize, Effect::Unknown, false),
        (Case::NotSent, Effect::Failed, false),
    ] {
        let (_root, lab) = fixture()?;
        let (host, log) = Host::new(&lab.owner, case);
        let resources = Resources::new(&lab.home, &lab.owner, &host);
        resources.create(Kind::Mcp, Some(&lab.target), "offline", REGISTRY)?;
        let run = lab.direct(&lab.submit)?;
        let specs = resources.catalog(&lab.target, run)?;
        let chosen = &specs
            .iter()
            .find(|spec| spec.description.contains("echo.second"))
            .unwrap()
            .name;
        let selected = tool(chosen);
        let outcome = resources.execute(OP, &lab.target, run, &selected, &|| false);
        assert!(outcome.is_err());
        assert_eq!(
            matches!(outcome, Err(Error::Unconfirmed)),
            expected == Effect::Unknown
        );
        let state = resources.action(OP)?;
        assert_eq!(state.state, expected);
        assert_eq!(
            state.receipt.as_deref(),
            has_receipt.then_some("mcp:private-tool-operation")
        );
        assert!(
            resources
                .execute(OP, &lab.target, run, &selected, &|| false)
                .is_err()
        );
        assert_eq!(
            log.lock()
                .unwrap()
                .iter()
                .filter(|m| m["method"] == "tools/call")
                .count(),
            1
        );
    }
    Ok(())
}

#[test]
fn discovery_rejects_invalid_full_catalog_and_never_sends_a_call() -> Result<()> {
    for (case, length) in [
        (Case::BadVersion, 1),
        (Case::RepeatCursor, 4),
        (Case::DuplicateTool, 4),
    ] {
        let (_root, lab) = fixture()?;
        let (host, log) = Host::new(&lab.owner, case);
        let resources = Resources::new(&lab.home, &lab.owner, &host);
        resources.create(Kind::Mcp, Some(&lab.target), "offline", REGISTRY)?;
        let run = lab.direct(&lab.submit)?;
        assert!(no_mcp(resources.catalog(&lab.target, run)?));
        assert_eq!(log.lock().unwrap().len(), length);
    }
    Ok(())
}

#[test]
fn oversized_call_fails_before_opening_an_execution_session() -> Result<()> {
    let (_root, lab) = fixture()?;
    let (host, log) = Host::new(&lab.owner, Case::Ok);
    let resources = Resources::new(&lab.home, &lab.owner, &host);
    resources.create(Kind::Mcp, Some(&lab.target), "offline", REGISTRY)?;
    let run = lab.direct(&lab.submit)?;
    let specs = resources.catalog(&lab.target, run)?;
    let name = &specs
        .iter()
        .find(|spec| spec.description.contains("echo.second"))
        .unwrap()
        .name;
    let mut call = tool(name);
    call.arguments["text"] = "x".repeat(300 * 1024).into();
    let before = log.lock().unwrap().len();
    assert!(matches!(
        resources.execute(OP, &lab.target, run, &call, &|| false),
        Err(Error::Denied)
    ));
    assert_eq!(resources.action(OP)?.receipt, None);
    assert_eq!(log.lock().unwrap().len(), before);
    Ok(())
}

#[test]
fn registry_resolution_stays_behind_grant_and_review() -> Result<()> {
    let (_root, lab) = fixture()?;
    let (mut host, log) = Host::new(&lab.owner, Case::Ok);
    host.deny = true;
    let resources = Resources::new(&lab.home, &lab.owner, &host);
    let item = resources.create(Kind::Mcp, None, "offline", REGISTRY)?;
    let run = lab.direct(&lab.submit)?;
    assert!(no_mcp(resources.catalog(&lab.target, run)?));
    assert!(log.lock().unwrap().is_empty());
    resources.grant(&lab.target, &item.id, Access::Write)?;
    assert!(no_mcp(resources.catalog(&lab.target, run)?));
    assert!(log.lock().unwrap().is_empty());
    let mut submission = lab.submit.clone();
    submission.request.push_str("-new");
    // Grants deliberately take effect only for later runs; use a fresh isolated owner run.
    let other = lab
        .home
        .add_assistant(&lab.owner, "other", &[], "initial document")?;
    resources.grant(&other, &item.id, Access::Write)?;
    submission.target = other.clone();
    let run = lab.direct(&submission)?;
    let specs = resources.catalog(&other, run)?;
    let selected = tool(
        &specs
            .iter()
            .find(|spec| spec.description.contains("echo.second"))
            .unwrap()
            .name,
    );
    assert!(matches!(
        resources.execute(OP, &other, run, &selected, &|| false),
        Err(Error::Denied)
    ));
    assert!(
        log.lock()
            .unwrap()
            .iter()
            .all(|m| m["method"] != "tools/call")
    );
    Ok(())
}
