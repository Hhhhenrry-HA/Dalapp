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
    /// Only reviews from this assistant's own conversation belong in its chat panel.
    pub private: bool,
    pub call: ToolCall,
    pub audience: Option<Audience>,
    pub resources: Vec<Item>,
    pub previous: Option<FileVersion>,
    pub source: Option<FileVersion>,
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
    },
    Generate {
        kind: Kind,
        spec: &'a Value,
    },
}

pub struct Control<'a> {
    pub(crate) cancelled: &'a dyn Fn() -> bool,
    pub(crate) output: &'a dyn Fn(&[u8]) -> Result<()>,
}
impl Control<'_> {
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
    Data {
        receipt: String,
        value: Value,
    },
    Bytes {
        receipt: String,
        bytes: Vec<u8>,
    },
    Exited {
        receipt: String,
        code: i32,
        stdout: Vec<u8>,
        stderr: Vec<u8>,
    },
}

pub trait ResourceHost: Sync {
    /// A local availability check only. An absent key, unavailable isolation or
    /// unsupported service must return false, even if a grant still exists.
    fn available(&self, _service: &Item) -> bool {
        false
    }
    fn review(&self, _preview: &Review, _cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        Err(Error::Denied)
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
}
