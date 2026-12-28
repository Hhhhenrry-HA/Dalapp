use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    chat::{self, ToolCall},
    resources::*,
};
use dalapp_probe::formats;
use serde_json::{Value, json};
use std::sync::atomic::{AtomicUsize, Ordering};

// No sockets, credentials, child commands or vendor interfaces. This host can query
// a small fixed corpus, count input bytes, and hand over offline format samples.
type ReviewHook<'a> = dyn Fn(&Review) -> Result<()> + Sync + 'a;
type InvokeHook<'a> = dyn Fn(&str, &Control<'_>) -> Result<()> + Sync + 'a;

pub struct Restricted<'a> {
    pub reviewer: &'a Credential,
    pub review_hook: Option<&'a ReviewHook<'a>>,
    pub invoke_hook: Option<&'a InvokeHook<'a>>,
    pub deny: bool,
    pub sends: AtomicUsize,
    pub discoveries: AtomicUsize,
    pub approvals: AtomicUsize,
}

impl<'a> Restricted<'a> {
    pub fn new(reviewer: &'a Credential) -> Self {
        Self {
            reviewer,
            review_hook: None,
            invoke_hook: None,
            deny: false,
            sends: AtomicUsize::new(0),
            discoveries: AtomicUsize::new(0),
            approvals: AtomicUsize::new(0),
        }
    }
    pub fn count(&self) -> usize {
        self.sends.load(Ordering::SeqCst)
    }
}

impl ResourceHost for Restricted<'_> {
    fn available(&self, service: &Item) -> bool {
        matches!(
            service.body.as_str(),
            "local" | "other" | "large" | "offline" | "broken" | "full"
        )
    }
    fn review(&self, preview: &Review, cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        assert!(!cancelled());
        self.approvals.fetch_add(1, Ordering::SeqCst);
        if let Some(hook) = self.review_hook {
            hook(preview)?;
        }
        if self.deny {
            Ok(Decision::Reject(self.reviewer))
        } else {
            Ok(Decision::Approve(self.reviewer))
        }
    }
    fn discover(&self, service: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        self.discoveries.fetch_add(1, Ordering::SeqCst);
        assert!(!cancelled());
        if service.body == "offline" {
            return Err(Error::Missing);
        }
        if service.body == "full" {
            // Fills a writable private run's catalog together with history_search, memory_create and skill_create.
            return Ok((0..chat::MAX_TOOLS - 3)
                .map(|n| McpTool {
                    name: format!("tool{n}"),
                    description: String::new(),
                    input_schema: json!({"type":"object"}),
                })
                .collect());
        }
        Ok(vec![McpTool {
            name: "size".into(),
            description: if service.body == "large" {
                "x".repeat(2 * 1024 * 1024)
            } else {
                "Byte count".into()
            },
            input_schema: json!({"type":"object","properties":{"text":{"type":"string"}},"required":["text"]}),
        }])
    }
    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        if control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        self.sends.fetch_add(1, Ordering::SeqCst);
        let receipt = format!("lab:{operation}");
        if let Some(hook) = self.invoke_hook {
            hook(operation, control)?;
        }
        if control.cancelled() {
            return Ok(Outcome::Stopped { receipt });
        }
        match request {
            Request::Command {
                input, arguments, ..
            } => {
                if arguments != ["size"] {
                    return Ok(Outcome::NotSent);
                }
                let count = input.map_or(0, |f| f.bytes.len());
                Ok(Outcome::Exited {
                    receipt,
                    code: 0,
                    stdout: count.to_string().into_bytes(),
                    stderr: vec![],
                })
            }
            Request::Mcp {
                remote: "size",
                arguments,
            } => {
                let text = arguments["text"].as_str().ok_or(Error::Invalid)?;
                Ok(Outcome::Data {
                    receipt,
                    value: json!({"size":text.len(),"server":service.id}),
                })
            }
            Request::Mcp { .. } => Ok(Outcome::NotSent),
            Request::Retrieve { query } | Request::WebSearch { query } => {
                let rows = [("a", "定稿：周三"), ("b", "预算：周五")];
                let hit = rows
                    .iter()
                    .filter(|(_, body)| body.contains(query))
                    .map(|(id, body)| json!({"source":id,"body":body}))
                    .collect::<Vec<_>>();
                Ok(Outcome::Data {
                    receipt,
                    value: json!({"hits":hit,"channel":service.kind}),
                })
            }
            Request::Generate { kind, .. } => {
                let bytes = if service.body == "broken" {
                    b"not an image".to_vec()
                } else {
                    super::media(kind)
                };
                Ok(Outcome::Bytes { receipt, bytes })
            }
        }
    }
    fn render(&self, kind: &str, spec: &Value, source: Option<&[u8]>) -> Result<Vec<u8>> {
        formats::render(kind, spec, source)
    }
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<Value> {
        formats::inspect(kind, bytes)
    }
}

pub fn config(home: &Home, owner: &Credential, target: &Target, tools: bool) -> Result<()> {
    home.register_service(
        owner,
        &chat::Service {
            id: "lab".into(),
            revision: 1,
            models: vec![chat::Preset {
                name: "script".into(),
                window: 4 << 20,
                reserve: 4096,
                tools,
                reasoning: false,
                ..chat::Preset::default()
            }],
        },
    )?;
    home.select_model(owner, target, 0, "lab", "script")?;
    Ok(())
}

pub fn call(id: &str, name: &str, arguments: Value) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: name.into(),
        arguments,
    }
}
pub fn invoke(r: &Resources<'_>, target: &Target, run: i64, call: &ToolCall) -> Result<Value> {
    chat::Tools::execute(r, &call.id, target, run, call, &|| false).map(|result| result.value)
}
pub fn version(value: Value) -> FileVersion {
    serde_json::from_value(value["version"].clone()).unwrap()
}
pub fn product(id: &str, kind: &str, service: &str, project: &str, path: &str) -> ToolCall {
    call(
        id,
        &format!("generate_{kind}"),
        json!({"service":service,"spec":{},"destination":{"project":project,"path":path}}),
    )
}

pub struct Script<F>(pub F);
impl<F: Fn(&chat::Request) -> Vec<ToolCall>> chat::ChatModel for Script<F> {
    fn generate(
        &self,
        operation: &str,
        request: &chat::Request,
        _progress: &mut dyn FnMut(chat::Delta) -> bool,
    ) -> Result<chat::Turn> {
        let calls = (self.0)(request);
        Ok(chat::Turn {
            text: if calls.is_empty() {
                "已完成".into()
            } else {
                String::new()
            },
            reasoning: None,
            calls,
            receipt: format!("model:{operation}"),
        })
    }
}
