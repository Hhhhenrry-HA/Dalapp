//! Model-independent chat. Only committed answers, paired tool steps and effect
//! receipts outlive a request. Transport credentials live exclusively in the host.
use crate::{Result, Target};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use serde_json::Value;

pub const MAX_TOOLS: usize = 128;

mod catalog;
mod effects;
pub use effects::{Operation, Outcome};
pub(crate) use effects::{register_unknown, valid_receipt};
pub(crate) use runner::{bind_resources, check_resources};
pub mod agent;
mod plan;
mod runner;
pub use runner::{Progress, Runtime};
mod context;
pub use context::Compression;
mod prompt;
pub use prompt::Profile;
mod history;
pub use history::{Cursor, Page, Record};
pub(crate) use history::{batch_messages, epoch as history_epoch, refused_pair, turn_usage_from};
mod versions;
pub use versions::AnswerVersion;
pub(crate) use versions::invalidate;
mod services;
pub use services::{
    ModelRecord, Preset, ReasoningEffort, Selection, Service, Settings, Temperature,
};
pub(crate) use services::{bind_turn, bind_turn_model};

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct ToolCall {
    pub id: String,
    pub name: String,
    pub arguments: Value,
}
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct ToolSpec {
    pub name: String,
    pub description: String,
    pub parameters: Value,
}
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub enum Message {
    User(String),
    Image {
        mime: String,
        data: String,
    },
    Assistant {
        text: String,
        reasoning: Option<String>,
        calls: Vec<ToolCall>,
    },
    Tool {
        id: String,
        value: Value,
    },
    Summary(String),
}
/// `system` is the assistant's standing context for this request: identity,
/// place and authorized catalogs. Adapters send it in the protocol's own
/// instruction slot, never as a conversation turn.
#[derive(Clone, Debug, Default, PartialEq, Serialize)]
pub struct Request {
    pub model: String,
    pub system: String,
    pub messages: Vec<Message>,
    pub tools: Vec<ToolSpec>,
    #[serde(default, skip_serializing_if = "Settings::is_default")]
    pub settings: Settings,
}
/// Token counts reported by a model protocol. Missing fields remain `None`, never `0`.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Usage {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub input: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub output: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub cached: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning: Option<u32>,
}

impl Usage {
    pub fn is_empty(&self) -> bool {
        self.input.is_none()
            && self.output.is_none()
            && self.cached.is_none()
            && self.reasoning.is_none()
    }
}

/// Distinguishes provider-measured counts from host estimates and unreported turns.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum UsageSource {
    Reported,
    Estimated,
    None,
}

impl UsageSource {
    pub(crate) fn as_str(self) -> &'static str {
        match self {
            Self::Reported => "reported",
            Self::Estimated => "estimated",
            Self::None => "none",
        }
    }

    pub(crate) fn parse(raw: &str) -> crate::Result<Self> {
        match raw {
            "reported" => Ok(Self::Reported),
            "estimated" => Ok(Self::Estimated),
            "none" => Ok(Self::None),
            _ => Err(crate::Error::Storage),
        }
    }
}

/// Persisted usage summary for a completed or in-progress chat run.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct TurnUsage {
    pub source: UsageSource,
    #[serde(flatten)]
    pub counts: Usage,
}

#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Turn {
    pub text: String,
    pub reasoning: Option<String>,
    pub calls: Vec<ToolCall>,
    pub receipt: String,
}
#[derive(Clone, Debug, PartialEq)]
pub enum Delta {
    Text(String),
    Reasoning(String),
}

/// `Format` means a definitively rejected full batch, never an ambiguous send.
/// After dispatch, a missing receipt must be reported as `Unconfirmed`.
pub trait ChatModel {
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn>;

    /// Provider-specific replay remains scoped to the chosen service and this exact
    /// generation. Adapter metadata is never projected into another conversation.
    fn generate_step(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>)> {
        if replay.len() != request.messages.len() || replay.iter().any(Option::is_some) {
            return Err(crate::Error::Stale);
        }
        self.generate(operation, request, progress)
            .map(|turn| (turn, None))
    }

    /// Like `generate_step`, also returning any provider-reported token counts
    /// for this exact operation so the kernel persists them durably.
    fn generate_reported(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        self.generate_step(operation, request, replay, progress)
            .map(|(turn, native)| (turn, native, None))
    }
}
#[derive(Debug, Clone, PartialEq)]
pub struct ToolResult {
    pub receipt: String,
    pub value: Value,
}
pub trait Tools {
    /// Fixed domain tools have priority over optional, whole service directories.
    fn fixed(&self, target: &Target, run: i64) -> Result<Vec<ToolSpec>>;
    fn extensions(&self, _target: &Target, _run: i64, _slots: usize) -> Result<Vec<ToolSpec>> {
        Ok(Vec::new())
    }
    fn catalog(&self, target: &Target, run: i64) -> Result<Vec<ToolSpec>> {
        let mut specs = self.fixed(target, run)?;
        let room = MAX_TOOLS
            .checked_sub(specs.len())
            .ok_or(crate::Error::Budget)?;
        specs.extend(self.extensions(target, run, room)?);
        if specs.len() > MAX_TOOLS {
            return Err(crate::Error::Budget);
        }
        Ok(specs)
    }
    /// Revalidate the exact file and permissions each time the model needs its pixels.
    /// A visual supplement never becomes a tool receipt or durable image copy.
    fn visual(&self, _target: &Target, _run: i64, _call: &ToolCall) -> Result<Option<Message>> {
        Ok(None)
    }
    fn execute(
        &self,
        operation: &str,
        target: &Target,
        run: i64,
        call: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult>;
    /// A host returns a shareable view of itself only for a call that reads,
    /// needs no review and causes no effect. Adjacent such calls may run at the
    /// same time; every other call runs alone, in model order. A call without
    /// this declaration counts as changing the run's result.
    fn concurrent(&self, _call: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        None
    }
    /// The call hands the run's result to its audience (a reply proposal or a
    /// task report). A plan with unchecked criteria holds it.
    fn delivers(&self, _call: &ToolCall) -> bool {
        false
    }
}

pub(crate) const PORTABLE_TABLES: &[&str] = &[
    "chat_services",
    "chat_selection",
    "chat_turns",
    "chat_answers",
    "chat_batches",
    "chat_operations",
    "chat_checkpoints",
];

pub(crate) fn disarm(db: &Connection) -> Result<()> {
    db.execute_batch(
        "UPDATE chat_turns SET resume_epoch=NULL,resource_stamp=NULL;
        UPDATE chat_batches SET replay=NULL;
        UPDATE chat_selection SET service=NULL,model=NULL,effort=NULL;
        UPDATE chat_services SET presets=NULL;",
    )?;
    Ok(())
}
