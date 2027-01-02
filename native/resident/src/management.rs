//! One wire definition for owner operations over a pinned, authenticated SSH
//! channel. This envelope is never accepted by the resident's assistant API.
pub mod settings;
use crate::generated::web;
use dalapp_kernel::{Target, chat};
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// The SSH channel carries one newline-terminated frame at a time. Account
/// for escaped skill text and the outer management envelope on both ends.
pub fn owner_frame_limit() -> usize {
    crate::Envelope::MAX_WIRE.max(6 << 20) + 65536
}

pub const MEMBER_FRAME_LIMIT: usize = 1 << 20;

/// The envelope of a completed remote exchange, shared by the direct and
/// relayed desktop link and SSH. Local permission prompts are not wire replies.
pub fn valid_reply(reply: &Value) -> bool {
    match reply["status"].as_str() {
        Some("ok") => reply.get("value").is_some(),
        Some("error") => reply["code"].is_string() || reply["code"].is_object(),
        _ => false,
    }
}

/// A completed management command over SSH. A failed transport has no reply.
#[derive(Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub enum ManagementReply<T> {
    Ok { value: T },
    Error { code: String, step: String },
}

/// Invitations grant a single dialog, never the owner's full command space.
#[derive(Deserialize, Serialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum MemberRequest {
    PeerDialog {
        home: String,
        after: Option<chat::Cursor>,
    },
    Lookup {
        home: String,
        request: String,
    },
    Send {
        home: String,
        request: String,
        target: Target,
        text: String,
        selection: i64,
        policy: i64,
        history: i64,
    },
}

/// A relay can only be registered or removed through the VPS owner grant.
#[derive(Serialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum RelayEdit<'a> {
    Add {
        desktop: &'a str,
        port: u16,
        key: &'a str,
    },
    Remove {
        desktop: &'a str,
    },
}

#[derive(Serialize)]
pub struct RelayReceipt<'a> {
    pub desktop: &'a str,
    pub enabled: bool,
}

/// Owner operations that grant or withdraw a desktop's assignment-only login.
#[derive(Serialize)]
#[serde(tag = "op", rename_all = "snake_case")]
pub enum FamilyJobCall<'a> {
    Link {
        id: &'a str,
        target: Target,
        name: String,
        key: String,
        send: bool,
    },
    Remove {
        id: &'a str,
    },
}

/// A desktop's restricted assignment channel. The recipient is fixed by the member grant.
#[derive(Deserialize, Serialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum AssignmentRequest {
    Submit {
        home: String,
        request: String,
        text: String,
    },
    Status {
        home: String,
        request: String,
    },
    #[serde(other)]
    Unknown,
}

pub use dalapp_kernel::channels::AssignmentStatus;

#[derive(Serialize)]
pub struct MemberPage {
    #[serde(flatten)]
    pub page: crate::dialog::DialogPage,
    #[serde(flatten)]
    pub access: MemberAccess,
}

#[derive(Serialize)]
pub struct MemberAccess {
    pub target: Target,
    pub send: bool,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum WebEdit {
    List,
    Enable {
        origin: String,
        url: String,
    },
    Disable {
        origin: String,
    },
    Scan {
        origin: String,
        code: String,
    },
    Reject {
        origin: String,
        code: String,
    },
    Approve {
        origin: String,
        code: String,
        rights: web::DeskRights,
    },
    Revoke {
        origin: String,
        id: String,
    },
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "kebab-case")]
pub enum Method {
    Inspect,
    ProtectLocal,
    Install,
    Upgrade,
    Resume,
    Rollback,
    Authorize,
    Revoke,
    Start,
    Stop,
    Restart,
    Enable,
    Disable,
    Uninstall,
    Logs,
    ConfigureService,
    RemoveService,
    ConfigureResource,
    RemoveResource,
    Request,
    WebAdmin,
    Family,
    Relay,
    Binding,
}
impl Method {
    pub fn setting(self) -> Option<&'static str> {
        match self {
            Self::ConfigureService => Some("configure-service"),
            Self::RemoveService => Some("remove-service"),
            Self::ConfigureResource => Some("configure-resource"),
            Self::RemoveResource => Some("remove-resource"),
            _ => None,
        }
    }
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Request {
    pub method: Method,
    pub secret: Option<String>,
    #[serde(default)]
    pub home: String,
    pub slot: Option<String>,
    pub generation: Option<String>,
    pub switch: Option<String>,
    pub manifest: Option<String>,
    pub replace: Option<bool>,
    pub protect: Option<bool>,
    pub isolated: Option<bool>,
    pub more: Option<bool>,
    // Forwarded to the relevant domain decoder, e.g. Envelope::decode for
    // assistant intents. No resident payload can supply owner credentials.
    #[serde(default)]
    pub data: Value,
}

/// What the service manager recorded, without message text or command lines.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum ServiceEventKind {
    Start,
    Stop,
    Restart,
    Exit,
    Event,
}

#[derive(Clone, Copy, Debug, Serialize)]
pub struct ServiceEvent {
    /// Milliseconds since the epoch.
    pub time: u64,
    pub kind: ServiceEventKind,
    pub error: bool,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Snapshot {
    pub home: String,
    pub arch: String,
    pub authorized: bool,
    pub linked: bool,
    pub generation: Option<String>,
    pub slot: Option<String>,
    pub pending: bool,
    pub switch: Option<String>,
    pub rollback: bool,
    pub manifest: Option<String>,
    pub active: bool,
    pub failed: bool,
    pub enabled: bool,
    pub linger: bool,
    pub pid: Option<u32>,
    pub protect: bool,
    pub isolated: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub relayed: Option<bool>,
}
impl Snapshot {
    pub fn request(&self, method: Method, secret: Option<String>, data: Value) -> Request {
        Request {
            method,
            secret,
            data,
            home: self.home.clone(),
            slot: self.slot.clone(),
            switch: self.switch.clone(),
            generation: self.generation.clone(),
            replace: Some(self.linked),
            protect: Some(self.protect),
            isolated: Some(self.isolated),
            manifest: None,
            more: None,
        }
    }
}
