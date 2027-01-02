//! The Android editor owns unsaved text. Only Rust builds a remote operation
//! and decides whether it can be retried after losing its reply.
use dalapp_kernel::{Error, Result, Target, chat::Preset, resources::Kind};
use dalapp_resident::{
    Auth, Intent, Protocol, RetrievalDoc, Setting, ToolConfig,
    management::settings::{
        BindingIssue, HostToolKind, ResourceRemoval, ResourceSetting, ResourceSpec, ServiceRevision,
    },
    management::{Method, Snapshot, WebEdit},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum HostRecovery {
    ConfirmRoster,
    Reconnect,
    Recheck,
    CheckReceipt,
    Protect,
    Edit,
}

/// Only the phone attaches an operation, based on its pending ledger. A
/// remote response cannot authorize a new write or supply an Android action.
#[derive(Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub(super) enum BindingProgress {
    NotSent,
    Pending,
    Rejected,
    Applied,
    SaveReceipt,
}

#[derive(Serialize)]
pub(super) struct BindingProblem {
    pub operation: String,
    pub progress: BindingProgress,
    pub issues: Vec<BindingIssue>,
    /// A refused or unsent edit is final even if clearing its local marker failed.
    pub clear_error: Option<String>,
}

#[derive(Serialize)]
pub(crate) struct HostFailure {
    code: String,
    recovery: HostRecovery,
    binding: Option<BindingProblem>,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
enum HostReply {
    Ok {
        value: Value,
    },
    Permission {
        host: String,
        denied: HostFailure,
    },
    Error {
        failure: HostFailure,
    },
}

pub(super) enum ReplyContext {
    RoomSync,
    General,
    EnableWeb,
    ScanWeb,
    DecideWeb,
}

impl HostAction {
    pub(super) fn reply_context(&self) -> ReplyContext {
        match self {
            Self::Web { edit: WebEdit::Enable { .. } } => ReplyContext::EnableWeb,
            Self::Web { edit: WebEdit::Scan { .. } } => ReplyContext::ScanWeb,
            Self::Web { edit: WebEdit::Approve { .. } | WebEdit::Reject { .. } } => ReplyContext::DecideWeb,
            _ => ReplyContext::General,
        }
    }
}

// Never let a remote reply choose the phone's recovery action. Permission
// challenges are handled by Android before attempting the operation.
pub(super) fn response(result: Result<Value>, binding: Option<BindingProblem>, context: ReplyContext) -> Result<Value> {
    let code = match result {
        Ok(reply) if binding.is_some() => reply["code"].as_str()
            .or_else(|| reply["status"].as_str()).unwrap_or("UNCONFIRMED").to_owned(),
        Ok(mut reply) => match reply["status"].as_str() {
            Some("ok") => {
                let value = reply.get_mut("value").ok_or(Error::Content)?.take();
                return Ok(json!(HostReply::Ok { value }));
            }
            Some("permission") => {
                let host = super::field(&reply, "host")?.to_owned();
                return Ok(json!(HostReply::Permission { host, denied: failure("permission".into(), None) }));
            }
            Some("error") => reply["code"].as_str().ok_or(Error::Content)?.to_owned(),
            Some(status) => status.to_owned(),
            None => return Err(Error::Content),
        },
        Err(e) => serde_json::to_value(dalapp_resident::Code::from(e))
            .map_err(|_| Error::Content)?
            .as_str()
            .ok_or(Error::Content)?
            .to_owned(),
    };
    if matches!(context, ReplyContext::RoomSync) {
        let mut failure = failure(code, binding);
        failure.recovery = match failure.code.as_str() {
            "ROSTER" => HostRecovery::ConfirmRoster,
            "busy" | "BUSY" | "connection" | "UNCONFIRMED" | "unconfirmed" | "io" => HostRecovery::Reconnect,
            _ => HostRecovery::Recheck,
        };
        return Ok(json!(HostReply::Error { failure }));
    }
    let code = match (context, code.as_str()) {
        (ReplyContext::EnableWeb, "invalid") => "WEB_SITE".into(),
        (ReplyContext::ScanWeb, "denied") => "WEB_WRONG_SITE".into(),
        (ReplyContext::ScanWeb | ReplyContext::DecideWeb, "stale") => "WEB_EXPIRED".into(),
        _ => code,
    };
    Ok(json!(HostReply::Error { failure: failure(code, binding) }))
}

pub(super) fn failure(code: String, binding: Option<BindingProblem>) -> HostFailure {
    let recovery = match code.as_str() {
        _ if binding.as_ref().is_some_and(|problem| problem.clear_error.is_some() || matches!(problem.progress,
            BindingProgress::Pending | BindingProgress::SaveReceipt)) => HostRecovery::CheckReceipt,
        _ if binding.as_ref().is_some_and(|problem| !problem.issues.is_empty()) => HostRecovery::Recheck,
        "PC_OFFLINE" | "busy" | "BUSY" | "connection" => HostRecovery::Reconnect,
        "LOCAL_GROUP_WRITE" => HostRecovery::Protect,
        "login"
        | "key"
        | "changed"
        | "permission"
        | "invalid"
        | "format"
        | "conflict"
        | "budget"
        | "content"
        | "unsupported"
        | "unavailable"
        | "INACTIVE"
        | "ACTIVE"
        | "UNCLEAN_EXIT"
        | "BOOT"
        | "RELAYED"
        | "RELAY_PORT"
        | "RELAY_IN_USE"
        | "RELAY_DOWN"
        | "PC_QR"
        | "PC_EXPIRED"
        | "WEB_EXPIRED"
        | "WEB_SITE"
        | "WEB_WRONG_SITE"
        | "EXPIRED"
        | "MEMBER"
        | "MEMBER_KEYS"
        | "MEMBER_LIMIT"
        | "MEMBER_LOGIN_REQUIRED"
        | "RECEIPT"
        | "ROOM_PENDING"
        | "ROOM_MODEL"
        | "PAIRED"
        | "USER"
        | "SERVICE_ACCOUNT"
        | "PACKAGE"
        | "PLATFORM"
        | "UPLOAD"
        | "EXEC"
        | "ARTIFACT_MISMATCH"
        | "MANIFEST_PIN" => HostRecovery::Edit,
        _ => HostRecovery::Recheck,
    };
    HostFailure { code, recovery, binding }
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum HostPhase {
    Locked,
    Pending,
    New,
    Retained,
    Failed,
    Running,
    Stopped,
}

/// Android never decides whether a partial switch can resume, or whether
/// another installation can replace the service. The host checks again at use.
#[derive(Serialize)]
pub(super) struct HostPanel {
    seen: Snapshot,
    phase: HostPhase,
    controls: Vec<Method>,
    tools: Vec<HostToolKind>,
    bundled: bool,
    relay_configured: bool,
    relay_saved: bool,
}

impl HostPanel {
    fn tools(allow_commands: bool) -> Vec<HostToolKind> {
        use HostToolKind::*;
        let mut tools = vec![Page, Search, Mcp, Library];
        if allow_commands {
            tools.push(Command);
        }
        tools
    }

    pub(super) fn linux(seen: Snapshot, pin: &str) -> Self {
        use Method::*;
        let bundled = !pin.is_empty();
        let mut controls = Vec::new();
        let phase = if !seen.home.is_empty() && !seen.authorized {
            controls.push(Authorize);
            HostPhase::Locked
        } else if seen.pending {
            controls.push(Resume);
            if seen.rollback {
                controls.push(Rollback);
            }
            HostPhase::Pending
        } else if seen.slot.is_none() {
            if bundled {
                controls.push(Install);
            }
            if seen.home.is_empty() {
                HostPhase::New
            } else {
                HostPhase::Retained
            }
        } else {
            if seen.active {
                controls.push(Stop);
            } else if !seen.failed {
                controls.push(Start);
            }
            controls.push(Restart);
            if seen.enabled {
                controls.push(Disable);
            } else if seen.active && seen.linger {
                controls.push(Enable);
            }
            if bundled && seen.manifest.as_deref() != Some(pin) {
                controls.push(Upgrade);
            }
            controls.push(Uninstall);
            if seen.failed {
                HostPhase::Failed
            } else if seen.active {
                HostPhase::Running
            } else {
                HostPhase::Stopped
            }
        };
        if seen.authorized {
            if seen.slot.is_some() {
                controls.push(Logs);
            }
            controls.push(Revoke);
        }
        Self {
            seen,
            phase,
            controls,
            tools: Self::tools(true),
            bundled,
            relay_configured: false,
            relay_saved: false,
        }
    }

    pub(super) fn desktop(
        value: dalapp_resident::desktop_link::PcLinkView,
        home: &str,
        relay_saved: bool,
    ) -> Result<Self> {
        if value.home != home || !value.authorized || !value.active {
            return Err(Error::Denied);
        }
        Ok(Self {
            seen: Snapshot {
                home: value.home,
                active: value.active,
                authorized: value.authorized,
                generation: Some(value.generation),
                relayed: Some(value.relayed),
                ..Snapshot::default()
            },
            phase: HostPhase::Running,
            controls: vec![Method::Revoke],
            tools: Self::tools(false),
            bundled: false,
            relay_configured: value.relay.is_some(),
            relay_saved,
        })
    }
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum HostAction {
    Control {
        method: Method,
    },
    Request {
        input: Intent,
    },
    Web {
        edit: WebEdit,
    },
    ConfigureService {
        draft: ServiceDraft,
    },
    RemoveService {
        service: String,
        revision: i64,
    },
    ListTools {
        target: Target,
        category: HostToolKind,
    },
    ConfigureResource {
        owner: Target,
        id: Option<String>,
        revision: Option<i64>,
        name: String,
        tool: HostTool,
    },
    RemoveResource {
        id: String,
        revision: i64,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct ServiceDraft {
    service: String,
    revision: i64,
    protocol: Protocol,
    address: String,
    credential: String,
    existing: Vec<Preset>,
    names: Vec<String>,
    window: Option<usize>,
    reserve: Option<usize>,
    tools: bool,
}

impl ServiceDraft {
    fn setting(self, home: &str) -> Result<Setting> {
        let mut models = Vec::<Preset>::new();
        for name in self.names {
            let name = name.trim();
            if name.is_empty() || models.iter().any(|m| m.name == name) {
                continue;
            }
            let model = match self.existing.iter().find(|m| m.name == name) {
                Some(previous) => previous.clone(),
                None => Preset {
                    name: name.to_owned(),
                    token_budget: true,
                    tools: self.tools,
                    window: self.window.ok_or(Error::Invalid)?,
                    reserve: self.reserve.ok_or(Error::Invalid)?,
                    ..Preset::default()
                },
            };
            models.push(model);
        }
        Ok(Setting {
            home: home.to_owned(),
            service: self.service,
            revision: self.revision.checked_add(1).ok_or(Error::Invalid)?,
            models,
            protocol: self.protocol,
            address: self.address.trim().into(),
            credential: self.credential.trim().into(),
            proxy: None,
            auth: Auth::Native,
        })
    }
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum HostTool {
    Page,
    Search {
        endpoint: String,
        credential: String,
    },
    Mcp {
        endpoint: String,
        credential: String,
    },
    Library {
        text: String,
    },
    Command {
        project: String,
        program: String,
        directory: String,
        args: String,
    },
}

impl HostTool {
    fn specification(self, name: &str) -> (Kind, ResourceSpec) {
        let (category, config) = match self {
            Self::Page => (HostToolKind::Page, ToolConfig::WebFetch { proxy: None }),
            Self::Search {
                endpoint,
                credential,
            } => (
                HostToolKind::Search,
                ToolConfig::search(false, endpoint.trim().into(), credential.trim().into()),
            ),
            Self::Mcp {
                endpoint,
                credential,
            } => (
                HostToolKind::Mcp,
                ToolConfig::Mcp {
                    endpoint: endpoint.trim().into(),
                    credential: (!credential.trim().is_empty()).then(|| credential.trim().into()),
                    proxy: None,
                    headers: Default::default(),
                },
            ),
            Self::Library { text } => (
                HostToolKind::Library,
                ToolConfig::Retrieval {
                    documents: vec![RetrievalDoc {
                        source: name.into(),
                        text,
                    }],
                },
            ),
            Self::Command {
                project,
                program,
                directory,
                args,
            } => {
                return (
                    Kind::Command,
                    ResourceSpec::Command {
                        project,
                        program: program.trim().into(),
                        cwd: directory.trim().into(),
                        timeout_ms: 30000,
                        env: Default::default(),
                        allow_input: false,
                        args: args
                            .lines()
                            .filter(|line| !line.is_empty())
                            .map(str::to_owned)
                            .collect(),
                    },
                );
            }
        };
        (category.kind(), ResourceSpec::Tool(config))
    }
}

#[derive(Serialize)]
pub(super) struct HostToolRow {
    id: String,
    revision: i64,
    name: String,
    replaceable: bool,
}

/// Keep the resident's ordinary Resources request on both transports. Only the
/// selected category and the actions allowed for this assistant reach the page.
pub(super) struct ToolList {
    category: HostToolKind,
    assistant: String,
}
impl ToolList {
    pub(super) fn project(self, value: &mut Value) -> Result<()> {
        let items: Vec<dalapp_kernel::resources::Item> =
            serde_json::from_value(value.take()).map_err(|_| Error::Content)?;
        let rows = items
            .into_iter()
            .filter(|item| self.category.includes(item))
            .map(|item| HostToolRow {
                id: item.id,
                revision: item.revision,
                name: item.name,
                replaceable: item.owner.as_deref() == Some(self.assistant.as_str()),
            })
            .collect::<Vec<_>>();
        *value = json!(rows);
        Ok(())
    }
}

pub(super) struct HostCall {
    pub method: Method,
    pub data: Value,
    pub read: bool,
    pub refresh_friends: bool,
    pub tools: Option<ToolList>,
}

impl HostAction {
    pub(super) fn prepare(self, home: &str) -> Result<HostCall> {
        use HostAction::*;
        let mut refresh_friends = false;
        let (method, data, read) = match self {
            Control { method } => {
                let read = match method {
                    Method::Inspect | Method::Logs => true,
                    Method::ProtectLocal
                    | Method::Install
                    | Method::Upgrade
                    | Method::Resume
                    | Method::Rollback
                    | Method::Authorize
                    | Method::Revoke
                    | Method::Start
                    | Method::Stop
                    | Method::Restart
                    | Method::Enable
                    | Method::Disable
                    | Method::Uninstall => false,
                    _ => return Err(Error::Denied),
                };
                (method, json!({}), read)
            }
            ListTools { target, category } => {
                let assistant = target.assistant.clone();
                let mut call = Request {
                    input: Intent::Resources {
                        target,
                        kind: category.kind(),
                        query: String::new(),
                    },
                }
                .prepare(home)?;
                call.tools = Some(ToolList {
                    category,
                    assistant,
                });
                return Ok(call);
            }
            Request { input } => {
                let read = input.phone_read().ok_or(Error::Denied)?;
                refresh_friends = matches!(
                    input,
                    Intent::Create { .. }
                        | Intent::SetProfile { .. }
                        | Intent::DeleteContact { .. }
                );
                (
                    Method::Request,
                    serde_json::to_value(input).map_err(|_| Error::Invalid)?,
                    read,
                )
            }
            Web { edit } => {
                let read = matches!(edit, WebEdit::List | WebEdit::Scan { .. });
                (Method::WebAdmin, json!(edit), read)
            }
            ConfigureService { draft } => {
                (Method::ConfigureService, json!(draft.setting(home)?), false)
            }
            RemoveService { service, revision } => (
                Method::RemoveService,
                json!(ServiceRevision {
                    home: String::new(),
                    service,
                    revision
                }),
                false,
            ),
            ConfigureResource {
                owner,
                id,
                revision,
                name,
                tool,
            } => {
                if owner.home != home {
                    return Err(Error::Denied);
                }
                let name = name.trim();
                let (kind, spec) = tool.specification(name);
                (
                    Method::ConfigureResource,
                    json!(ResourceSetting::private(
                        owner,
                        id,
                        revision,
                        kind,
                        name.into(),
                        spec
                    )),
                    false,
                )
            }
            RemoveResource { id, revision } => (
                Method::RemoveResource,
                json!(ResourceRemoval {
                    home: String::new(),
                    id,
                    revision
                }),
                false,
            ),
        };
        Ok(HostCall {
            method,
            data,
            read,
            refresh_friends,
            tools: None,
        })
    }
}
