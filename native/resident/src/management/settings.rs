//! Owner-only configuration exchanged with a paired host. Only categories and
//! public resource revisions go back to a client, never a binding or its secrets.
use super::Method;
use crate::ToolConfig;
use dalapp_kernel::{
    Target,
    resources::{Item, Kind},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::BTreeMap;

// The receiving manager supplies the authenticated home before decoding an edit.
// Direct calls to the stopped host must supply it themselves.
#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ServiceRevision {
    #[serde(skip_serializing_if = "String::is_empty")]
    pub home: String,
    pub service: String,
    pub revision: i64,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ResourceRemoval {
    #[serde(skip_serializing_if = "String::is_empty")]
    pub home: String,
    pub id: String,
    pub revision: i64,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ResourceSetting {
    #[serde(skip_serializing_if = "String::is_empty")]
    pub home: String,
    pub id: Option<String>,
    pub revision: Option<i64>,
    pub kind: Kind,
    pub name: String,
    pub owner: Option<Target>,
    #[serde(default)]
    pub grant: Vec<Target>,
    pub spec: ResourceSpec,
}

impl ResourceSetting {
    pub fn private(
        owner: Target,
        id: Option<String>,
        revision: Option<i64>,
        kind: Kind,
        name: String,
        spec: ResourceSpec,
    ) -> Self {
        Self {
            home: String::new(),
            id,
            revision,
            kind,
            name,
            grant: vec![owner.clone()],
            owner: Some(owner),
            spec,
        }
    }
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum ResourceSpec {
    Command {
        project: String,
        program: String,
        #[serde(default)]
        args: Vec<String>,
        #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
        env: BTreeMap<String, String>,
        cwd: String,
        timeout_ms: u64,
        #[serde(default)]
        allow_input: bool,
    },
    #[serde(untagged)]
    Tool(ToolConfig),
}

const WEB_SEARCH: &str = "host_web_search";
const WEB_FETCH: &str = "host_web_fetch";

impl ResourceSpec {
    pub fn registry_key(&self) -> &'static str {
        match self {
            Self::Command { .. } => "host_command",
            Self::Tool(config) => match config {
                ToolConfig::WebSearch { .. } => WEB_SEARCH,
                ToolConfig::WebFetch { .. } => WEB_FETCH,
                ToolConfig::Mcp { .. } => "host_mcp",
                ToolConfig::Retrieval { .. } => "host_retrieval",
                ToolConfig::MediaGen { .. } => "host_media_gen",
                ToolConfig::Image { .. } => "host_image",
            },
        }
    }
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum HostToolKind {
    Page,
    Search,
    Mcp,
    Library,
    Command,
}

impl HostToolKind {
    pub fn kind(self) -> Kind {
        match self {
            Self::Page | Self::Search => Kind::Web,
            Self::Mcp => Kind::Mcp,
            Self::Library => Kind::Retrieval,
            Self::Command => Kind::Command,
        }
    }

    pub fn includes(self, item: &dalapp_kernel::resources::Item) -> bool {
        item.kind == self.kind()
            && match self {
                Self::Page => item.body.starts_with(WEB_FETCH),
                Self::Search => item.body.starts_with(WEB_SEARCH),
                _ => true,
            }
    }
}

/// A missing method queries a possibly unconfirmed write without resending it.
#[derive(Deserialize, Serialize)]
pub struct BindingCall {
    pub id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub method: Option<Method>,
    #[serde(default, skip_serializing_if = "Value::is_null")]
    pub input: Value,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct ResourceRevision {
    pub id: String,
    pub revision: i64,
}

/// A null result is a confirmed edit with no resource returned. An absent
/// result is not a confirmation: this distinction also survives a restart.
#[derive(Clone, Deserialize, Serialize)]
#[serde(untagged)]
pub enum BindingResult {
    // Linux confirms the full public item or service revision. Windows
    // confirms only the assigned tool revision, or null for a model edit.
    Registered(Item),
    Resource(ResourceRevision),
    Service(ServiceRevision),
    Done(()),
}

/// Follow-up work is separate from the committed service edit.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum BindingStep {
    BindingCleanup,
    BindingRuntime,
    BindingRestart,
}

/// A missing code means the host stopped before it could confirm this step.
/// Only the public failure code is recorded, never the binding or stderr.
#[derive(Clone, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct BindingIssue {
    pub step: BindingStep,
    pub code: Option<String>,
}

#[derive(Clone, Deserialize, Serialize)]
#[serde(untagged, deny_unknown_fields)]
pub enum BindingReceipt {
    Applied {
        id: String,
        result: BindingResult,
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        issues: Vec<BindingIssue>,
    },
    Rejected {
        id: String,
        error: String,
        // A stopped host still has to come back up after a rejected edit.
        #[serde(default, skip_serializing_if = "Vec::is_empty")]
        issues: Vec<BindingIssue>,
    },
    Pending { id: String },
}

impl BindingReceipt {
    pub fn id(&self) -> &str {
        match self {
            Self::Pending { id } | Self::Rejected { id, .. } | Self::Applied { id, .. } => id,
        }
    }

    pub fn applied(
        id: String,
        method: Method,
        reply: Value,
        issues: Vec<BindingIssue>,
    ) -> dalapp_kernel::Result<Self> {
        use BindingResult::*;
        let result = serde_json::from_value(reply).map_err(|_| dalapp_kernel::Error::Content)?;
        match (method, &result) {
            (Method::ConfigureResource, Registered(_) | Resource(_))
            | (Method::ConfigureService, Service(_) | Done(()))
            | (Method::RemoveResource | Method::RemoveService, Done(())) => {
                Ok(Self::Applied { id, result, issues })
            }
            _ => Err(dalapp_kernel::Error::Content),
        }
    }

    pub fn rejected(id: String, error: String) -> Self {
        Self::Rejected { id, error, issues: Vec::new() }
    }

    /// Persist all outstanding steps with the original outcome before doing
    /// the work. A crash during restart cannot turn rejection into success.
    pub fn settle(&mut self, step: BindingStep, error: Option<String>) {
        let issues = match self {
            Self::Applied { issues, .. } | Self::Rejected { issues, .. } => issues,
            Self::Pending { .. } => return,
        };
        issues.retain(|issue| issue.step != step);
        if let Some(code) = error {
            issues.push(BindingIssue { step, code: Some(code) });
        }
    }
}
