//! Requests from owner-only Android screens. Neither credentials nor policy
//! decisions are part of a chat intent.
use crate::{
    backup::ArchiveCommand,
    devices::{DeviceCommand, dsh::DshCommand},
};
use dalapp_kernel::{Target, resources::Kind};
use dalapp_resident::ImageProfile;
use serde::{Deserialize, Serialize};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct OwnerRequest {
    pub home: String,
    pub input: OwnerAction,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum OwnerAction {
    Backup {
        input: ArchiveCommand,
        copy: Option<String>,
    },
    Dsh {
        input: DshCommand,
    },
    Device {
        input: DeviceCommand,
        lan: bool,
        manifest: Option<String>,
    },
    Tools {
        input: ToolCommand,
    },
}

#[derive(Deserialize, Serialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub(super) struct ToolStamp {
    pub id: String,
    pub revision: i64,
    pub grant: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct ChannelSelection {
    pub selected: String,
    pub stamp: Vec<ToolStamp>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct ChannelEdit {
    pub name: String,
    pub endpoint: String,
    pub token: String,
    pub clear: bool,
    pub grant: Vec<String>,
    pub max_results: Option<usize>,
    pub profile: Option<ImageProfile>,
    pub model: Option<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct ChannelChange {
    pub kind: Kind,
    pub seen: ChannelSelection,
    pub next: String,
    pub label: String,
    pub edit: Option<ChannelEdit>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct McpDraft {
    pub previous: Option<ToolStamp>,
    pub endpoint: String,
    pub token: String,
    pub keep_key: bool,
    pub retain_headers: Vec<String>,
    pub header_rows: Vec<(String, String)>,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum ToolCommand {
    Summary,
    Channels {
        kind: Kind,
        friend: Option<Target>,
    },
    SelectChannel {
        change: ChannelChange,
    },
    DrawingFields {
        profile: ImageProfile,
        endpoint: String,
    },
    MapNode {
        nodes: String,
        role: String,
        id: String,
    },
    McpSources {
        input: String,
    },
    SaveMcp {
        name: String,
        draft: McpDraft,
        grant: Vec<String>,
    },
    ToggleMcp {
        seen: ToolStamp,
        enabled: bool,
    },
    Inventory {
        kind: Option<Kind>,
    },
    Remove {
        id: String,
        revision: i64,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct DrawingDraft {
    pub seen: ChannelSelection,
    pub edit: ChannelEdit,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum ToolPreview {
    Mcp {
        draft: McpDraft,
    },
    Models {
        draft: DrawingDraft,
    },
    Image {
        draft: DrawingDraft,
        prompt: String,
    },
    Portrait {
        friend: Target,
        revision: i64,
        seen: ChannelSelection,
        prompt: String,
        photos: bool,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct PreviewRequest {
    pub home: String,
    pub input: ToolPreview,
}
