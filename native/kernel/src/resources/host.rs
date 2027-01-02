//! Host-owned ports. Service identities are approved registry keys; endpoint resolution,
//! credentials, transport, sandboxing and process ownership never come from a tool call.
use super::{Audience, File, FileVersion, Item, Kind};
use crate::{Credential, Error, Result, Target, chat::ToolCall};
use serde_json::Value;

#[derive(Clone)]
pub struct Review {
    pub operation: String,
    pub target: Target,
    pub run: i64,
    /// A work thread has its own approval view, never a private release route.
    pub personal: bool,
    pub private: bool,
    pub call: ToolCall,
    pub(super) remote_tool: Option<String>,
    pub audience: Option<Audience>,
    pub browser_stamp: Option<(u64, u64)>,
    pub resources: Vec<Item>,
    pub previous: Option<FileVersion>,
    pub(super) scene: Option<super::portraits::Scene>,
    pub voice: Option<crate::chat::ContactVoice>,
    pub(super) references: Vec<super::references::Source>,
    pub source: Option<FileVersion>,
    pub(super) proposal: Option<Box<super::proposals::Proposal>>,
}

impl Review {
    pub fn delivery(&self) -> bool {
        self.call.name == super::tools::RELEASE_REPLY
    }

    pub fn owner_change(&self) -> bool {
        self.proposal.is_some()
    }

    /// An omitted preview for these operations must not be treated as
    /// permission to render an ordinary one-click owner decision.
    pub fn needs_content(&self) -> bool {
        matches!(
            self.call.name.as_str(),
            super::tools::FILE_WRITE | super::tools::FILE_EDIT | super::tools::RELEASE_REPLY
        )
    }
}

pub enum Decision<'a> {
    Approve(&'a Credential),
    Reject(&'a Credential),
}

#[derive(Clone, Debug)]
pub struct McpTool {
    pub name: String,
    pub description: String,
    pub input_schema: Value,
}

/// Commands are registered operations, not scripts. The host only gets an optional
/// approved file snapshot, not a path into the home. No shell fallback exists.
pub enum Request<'a> {
    Command {
        project: &'a str,
        input: Option<&'a File>,
        arguments: &'a [String],
    },
    Mcp {
        remote: &'a str,
        arguments: &'a Value,
    },
    Retrieve {
        query: &'a str,
    },
    WebSearch {
        query: &'a str,
        max_results: Option<usize>,
    },
    Generate {
        kind: Kind,
        spec: &'a Value,
        references: &'a [ImageReference],
        preview: bool,
    },
}

pub struct ImageReference {
    pub mime: String,
    pub bytes: Vec<u8>,
}
impl ImageReference {
    pub fn base64(&self) -> String {
        super::encode_image(&self.bytes)
    }
}

pub struct Control<'a> {
    pub(crate) cancelled: &'a dyn Fn() -> bool,
    pub(crate) output: &'a dyn Fn(&[u8]) -> Result<()>,
}
impl Control<'_> {
    /// A single owner-started preview with no project, shell or durable output.
    pub fn preview(cancelled: &dyn Fn() -> bool) -> Control<'_> {
        Control {
            cancelled,
            output: &|_| Err(crate::Error::Denied),
        }
    }
    /// Check just before send/spawn, then while waiting. A true result is a request to
    /// terminate, not proof of termination. Return Stopped only after confirmation.
    pub fn cancelled(&self) -> bool {
        (self.cancelled)()
    }
    pub fn output(&self, bytes: &[u8]) -> Result<()> {
        (self.output)(bytes)
    }
}

pub enum Outcome {
    /// A definite refusal before dispatch. Transport loss is never NotSent.
    NotSent,
    Stopped {
        receipt: String,
    },
    Failed {
        receipt: String,
    },
    /// A definite tool failure with model-visible, credential-free detail.
    ToolError {
        receipt: String,
        detail: Value,
    },
    Data {
        receipt: String,
        value: Value,
    },
    Bytes {
        receipt: String,
        bytes: Vec<u8>,
    },
    Download {
        receipt: String,
        name: String,
        mime: String,
        bytes: Vec<u8>,
    },
    Images {
        receipt: String,
        images: Vec<Vec<u8>>,
        unavailable: usize,
    },
    Exited {
        receipt: String,
        code: i32,
        stdout: Vec<u8>,
        stderr: Vec<u8>,
    },
}

pub trait VoiceGenerator: Send + Sync {
    /// Returns the current revision and supported speech parameters, never credentials.
    fn options(&self, voice: Option<&crate::chat::ContactVoice>) -> Result<Option<(u64, Value)>>;
    fn generate(&self, view: &Review, control: &Control<'_>) -> Result<Outcome>;
}

pub trait PublicReader: Sync {
    fn download(&self, url: &str, control: &Control<'_>) -> Result<Vec<u8>>;
    /// Read without owner credentials, login cookies or access to private networks.
    fn read_page(&self, url: &str, control: &Control<'_>) -> Result<String>;
}

#[derive(Default, Clone, Copy)]
pub struct PortraitPolicy {
    pub people: usize,
    pub photos: usize,
    pub novel: bool,
}

pub trait ResourceHost: Sync {
    /// An explicitly granted remote login, never a registered local command.
    fn shell(&self, _item: &Item) -> Option<&dyn super::RemoteShell> {
        None
    }
    fn portrait_policy(&self, _item: &Item) -> PortraitPolicy {
        PortraitPolicy::default()
    }
    fn image_output(&self, _item: &Item, _spec: &Value) -> Result<Value> {
        Ok(Value::Null)
    }
    fn image_reference_limit(&self, _item: &Item) -> usize {
        0
    }
    fn image_parameters(&self, _item: &Item) -> Option<Value> {
        None
    }
    fn public_reader(&self) -> Option<&dyn PublicReader> {
        None
    }
    fn voice_generator(&self) -> Option<&dyn VoiceGenerator> {
        None
    }
    /// Drop transient browser pages when the owning run leaves the worker.
    fn release_pages(&self, _run: i64) {}
    fn anonymous_page(&self, _target: &Target, args: &Value) -> bool {
        matches!(args["mode"].as_str(), Some("public" | "static"))
    }
    fn browser_attached(&self, _target: &Target, _audience: Audience) -> bool {
        false
    }
    /// Window and document revision at the time of review. Never persisted.
    fn browser_stamp(&self, _page: Option<&str>) -> Result<Option<(u64, u64)>> {
        Ok(None)
    }
    fn browser(&self, _review: &Review, _control: &Control<'_>) -> Result<Outcome> {
        Ok(Outcome::NotSent)
    }
    /// A local availability check only. An absent key, unavailable isolation or
    /// unsupported service must return false, even if a grant still exists.
    fn available(&self, _service: &Item) -> bool {
        false
    }
    fn review(&self, _preview: &Review, _cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        Err(Error::Denied)
    }
    /// Only services explicitly offered for use from a group can appear there.
    fn group_mcp(&self, _service: &Item) -> bool {
        false
    }
    fn mcp_destination(&self, _service: &Item) -> Result<Option<super::ReviewedDevice>> {
        Ok(None)
    }
    /// Locally observed size, never a substitute for discovery on a new run.
    fn known_mcp(&self, _service: &Item) -> Result<Option<super::McpCost>> {
        Ok(None)
    }
    fn discover(&self, _service: &Item, _cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        Err(Error::Denied)
    }
    /// A post-dispatch error leaves the outcome unknown. The caller does not retry.
    fn invoke(
        &self,
        _operation: &str,
        _service: &Item,
        _request: Request<'_>,
        _control: &Control<'_>,
    ) -> Result<Outcome> {
        Ok(Outcome::NotSent)
    }
    /// These two ports are pure, bounded local codecs, not remote operations.
    fn render(&self, _kind: &str, _spec: &Value, _source: Option<&[u8]>) -> Result<Vec<u8>> {
        Err(Error::Denied)
    }
    fn inspect(&self, _kind: &str, _bytes: &[u8]) -> Result<Value> {
        Err(Error::Denied)
    }
    fn document_text(&self, _bytes: &[u8]) -> Result<String> {
        Err(Error::Denied)
    }
}
