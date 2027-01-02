use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct NetworkRequest {
    pub revision: u64,
    pub core_installed: bool,
    pub operation: NetworkAction,
}

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub(super) enum NetworkAction {
    Read,
    ReleaseRoute,
    Reset,
    Test,
    Enable {
        value: bool,
    },
    Domestic {
        value: bool,
    },
    Select {
        id: String,
    },
    Delete {
        id: String,
    },
    Refresh {
        id: String,
    },
    Source {
        id: String,
        name: String,
        url: Option<String>,
    },
    Add {
        name: String,
        input: String,
    },
    Node {
        id: String,
        name: String,
        fields: BTreeMap<String, String>,
        link: Option<String>,
    },
}

#[derive(Serialize)]
pub(super) struct ReleaseRoute {
    pub route: Option<super::TransportRoute>,
}

#[derive(Clone, Copy, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum NetworkPanelStatus {
    Broken,
    Choose,
    NoChannel,
    System,
    Unselected,
    MissingCore,
    Split,
    Node,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct NetworkPanelNode {
    pub id: String,
    pub name: String,
    pub source_id: String,
    /// Owner-only editable values. Generated logging must not expose them.
    pub secret: BTreeMap<String, String>,
    pub copy_on_edit: bool,
    pub selected: bool,
    pub active: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct NetworkPanelSource {
    pub id: String,
    pub name: String,
    /// Complete subscription URL, which may include a private token.
    pub secret: Option<String>,
    pub edit_node: Option<String>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct NetworkPanel {
    pub revision: u64,
    pub enabled: bool,
    pub status: NetworkPanelStatus,
    pub selected: Option<String>,
    pub nodes: Vec<NetworkPanelNode>,
    pub sources: Vec<NetworkPanelSource>,
    pub skipped_nodes: usize,
    pub rules_unavailable: bool,
    pub can_toggle: bool,
    pub can_test: bool,
    pub split: bool,
    pub can_split: bool,
    pub test_url: String,
}

#[derive(Serialize)]
pub(super) struct NetworkLatency {
    pub elapsed: i64,
    pub revision: u64,
}

#[derive(Serialize)]
#[serde(untagged)]
pub(super) enum NetworkManagementReply {
    Panel(NetworkPanel),
    Latency(NetworkLatency),
}
