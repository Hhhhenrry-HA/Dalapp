//! What the owner's tool settings pages display. Credentials and saved header
//! values never leave Rust; a page learns only whether one is stored.
use super::protocol::ToolStamp;
use dalapp_kernel::resources::Item;
use dalapp_kernel::{Error, Result};
use dalapp_resident::{ImageProfile, ToolConfig};
use serde::Serialize;

#[derive(Serialize)]
pub(super) struct DrawingModels {
    pub models: Vec<String>,
}

#[derive(Serialize)]
pub(super) struct DrawingMapping {
    pub nodes: String,
}

#[derive(Serialize)]
pub(super) struct McpDiscovery {
    pub tools: Vec<ToolInfo>,
}

/// One service's standing, decided here and only rendered by the page.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum ToolStatus {
    Multiple,
    Disabled,
    Incomplete,
    Missing,
    Paused,
    Offline,
    DeviceMissing,
    Installed,
    Unassigned,
    Authorized,
}

impl ToolStatus {
    pub(crate) fn access(grants: &[String]) -> Self {
        if grants.is_empty() {
            Self::Unassigned
        } else {
            Self::Authorized
        }
    }
}

/// Whether an assistant's portrait page may try the selected drawing channel.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum Trial {
    Unavailable,
    Unauthorized,
    Allowed,
}

#[derive(Serialize)]
pub(super) struct ChannelChoice {
    pub key: String,
    pub provider: String,
    /// Only for a second endpoint of the same provider.
    pub name: Option<String>,
}

/// An allowlist, not a redacted connection record. New vault fields are private
/// unless explicitly added here. Header values are never part of this type.
#[derive(Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub(super) enum ToolFields {
    WebSearch {
        endpoint: String,
        max_results: usize,
    },
    WebFetch,
    Image {
        endpoint: String,
        profile: ImageProfile,
    },
    MediaGen {
        endpoint: String,
        model: String,
    },
    Mcp {
        endpoint: String,
    },
}

impl ToolFields {
    pub(super) fn view(config: &ToolConfig) -> Result<(Self, bool, Vec<String>)> {
        let mut names = Vec::new();
        let (fields, key) = match config {
            ToolConfig::WebSearch {
                endpoint,
                max_results,
                credential,
                ..
            } => (
                Self::WebSearch {
                    endpoint: endpoint.clone(),
                    max_results: *max_results,
                },
                !credential.is_empty(),
            ),
            ToolConfig::WebFetch { .. } => (Self::WebFetch, false),
            ToolConfig::Image {
                endpoint,
                profile,
                credential,
            } => (
                Self::Image {
                    endpoint: endpoint.clone(),
                    profile: *profile.clone(),
                },
                !credential.is_empty(),
            ),
            ToolConfig::MediaGen {
                endpoint,
                model,
                credential,
                ..
            } => (
                Self::MediaGen {
                    endpoint: endpoint.clone(),
                    model: model.clone(),
                },
                !credential.is_empty(),
            ),
            ToolConfig::Mcp {
                endpoint,
                credential,
                headers,
                ..
            } => {
                names.extend(headers.keys().cloned());
                (
                    Self::Mcp {
                        endpoint: endpoint.clone(),
                    },
                    credential.as_ref().is_some_and(|s| !s.is_empty()),
                )
            }
            ToolConfig::Retrieval { .. } => return Err(Error::Invalid),
        };
        Ok((fields, key, names))
    }
}

/// The selected channel's editable fields without its credential or proxy.
#[derive(Serialize)]
pub(super) struct ChannelSummary {
    pub provider: String,
    pub config: ToolFields,
    pub has_key: bool,
    pub item: Option<Item>,
    pub grant: Vec<String>,
    pub max_results: usize,
}

#[derive(Serialize)]
pub(super) struct ChannelState {
    pub portrait_limit: usize,
    pub surcharge: bool,
    pub choices: Vec<ChannelChoice>,
    pub stamp: Vec<ToolStamp>,
    pub missing: Vec<Item>,
    pub status: ToolStatus,
    pub authorized: usize,
    pub trial: Option<Trial>,
    pub selected: String,
    pub current: Option<ChannelSummary>,
    pub available: bool,
}

/// One owner-configured MCP server.
#[derive(Serialize)]
pub(super) struct ToolRow {
    pub item: Item,
    pub config: Option<ToolFields>,
    pub has_key: bool,
    pub header_names: Vec<String>,
    pub enabled: bool,
    pub available: bool,
    pub grant: Vec<String>,
    pub status: ToolStatus,
    pub authorized: usize,
}

/// Counts and labels for the settings hub.
#[derive(Serialize)]
pub(super) struct ToolSummary {
    pub web: Option<String>,
    pub image: Option<String>,
    pub mcp: usize,
    pub skills: usize,
}

/// One image's metadata in the JNI frame header; image bytes follow the header unchanged.
#[derive(Serialize)]
pub(super) struct TrialDrawingHeader {
    #[serde(flatten)]
    pub image: dalapp_kernel::resources::FileImage,
    pub size: usize,
}

/// A tool a previewed MCP server offers.
#[derive(Serialize)]
pub(super) struct ToolInfo {
    pub name: String,
    pub description: String,
}
