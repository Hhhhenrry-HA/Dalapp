//! What the owner's SSH account page and the Android SSH channel exchange.
//! Credentials cross only inside `SshLogin`; account rows and replies carry none.
use super::protocol::ShellStamp;
use crate::assembly::ToolStatus;
use crate::network::TransportRoute;
use dalapp_kernel::{Error, Result, resources::Item};
use serde::{Deserialize, Serialize};

/// A saved or probed login as the owner sees it.
#[derive(Serialize)]
pub(crate) struct Endpoint {
    pub id: String,
    pub name: String,
    pub ready: bool,
    pub stored: bool,
    pub pin: String,
    pub host: String,
    pub port: u16,
    pub user: String,
}

#[derive(Serialize)]
pub(crate) struct AccountRow {
    #[serde(flatten)]
    pub endpoint: Endpoint,
    pub root: String,
    pub invalid_root: bool,
    pub paired: bool,
    pub shell: ShellStamp,
}

/// A server login whose management grant is paired with this phone.
#[derive(Serialize)]
pub(crate) struct ServerRow {
    #[serde(flatten)]
    pub endpoint: Endpoint,
    pub server: String,
    /// Relaying a computer and linking jobs need a login other than root.
    pub member_login: bool,
}

/// A paired Windows computer.
#[derive(Serialize)]
pub(crate) struct ComputerRow {
    pub id: String,
    pub pin: String,
    pub windows: bool,
}

/// The computer a scanned pairing code names, before the owner pairs it.
#[derive(Serialize)]
pub(crate) struct PairingCheck {
    /// The characters both screens show for the owner to compare.
    pub check: String,
    pub home: String,
}

#[derive(Serialize)]
pub(crate) struct DeviceOverview {
    pub accounts: Vec<AccountRow>,
    pub services: Vec<DeviceService>,
}

/// The program an MCP registration runs on its SSH login.
#[derive(Serialize)]
pub(crate) struct InstalledPlan {
    pub account: String,
    pub package: String,
    pub version: String,
    pub entry: String,
    pub arguments: Vec<String>,
    /// The host key checked when the package was inspected.
    pub pin: String,
}

#[derive(Clone, Copy, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum CallOutcome {
    Ok,
    Unsent,
    Failed,
    Unknown,
}

/// One tool call this process sent to a device MCP server.
#[derive(Clone, Serialize)]
pub(crate) struct McpCall {
    pub tool: String,
    pub outcome: CallOutcome,
}

/// An MCP server installed on one of the owner's SSH logins.
#[derive(Serialize)]
pub(crate) struct DeviceService {
    pub item: Item,
    /// None when the local installation record is missing.
    pub plan: Option<InstalledPlan>,
    /// Present while this process runs the server.
    pub tools: Option<Vec<String>>,
    pub grant: Vec<String>,
    pub log: Vec<McpCall>,
    pub authorized: usize,
    pub status: ToolStatus,
    pub available: bool,
    pub running: bool,
    pub needs_check: bool,
}

/// The result of an account command. Nothing was saved unless it is `Ok` or `Saved`.
#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum AccountReply {
    Ok,
    Saved {
        account: String,
    },
    /// The host key to confirm. `reuse`: the saved credential will be used;
    /// `resets`: saving revokes this login's shell and MCP grants;
    /// `unpairs`: the VPS pairing does not follow the changed login.
    Probe {
        nonce: u64,
        account: Endpoint,
        reuse: bool,
        resets: bool,
        unpairs: bool,
    },
    /// Nothing has been sent; Android must allow local network access first.
    Permission {
        host: String,
    },
    Unavailable,
    InvalidRoot,
    Stale,
    Changed,
    Connection,
    Login,
    Key,
}

impl AccountReply {
    /// A login check with a known host key ends in one of these outcomes.
    pub(super) fn checked(outcome: SshOutcome) -> Result<Self> {
        Ok(match outcome {
            SshOutcome::Ok => Self::Ok,
            SshOutcome::Connection => Self::Connection,
            SshOutcome::Changed => Self::Changed,
            SshOutcome::Login => Self::Login,
            SshOutcome::Key => Self::Key,
            SshOutcome::Probe { .. }
            | SshOutcome::NoSftp
            | SshOutcome::NoShell
            | SshOutcome::Connected { .. } => return Err(Error::Content),
        })
    }
}

/// The transport Android prepares before any credential is sent.
#[derive(Serialize)]
pub(crate) struct SshSetup {
    pub host: String,
    pub port: u16,
    pub user: String,
    pub route: Option<TransportRoute>,
}

/// Sent only after Rust rechecked cancellation and the active route. An
/// empty pin asks for the host key; `verify_only` closes after login.
#[derive(Serialize)]
pub(crate) struct SshLogin {
    pub pin: String,
    pub password: String,
    pub private_key: String,
    pub verify_only: bool,
    pub sftp: bool,
    pub loopback: Option<u16>,
    pub shell_start: Option<String>,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum SshOutcome {
    Connection,
    Probe { pin: String },
    Changed,
    Login,
    Key,
    Ok,
    NoSftp,
    NoShell,
    Connected { server_key: String },
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum TerminalOpenReply {
    Permission { host: String },
    Connected { recovered: bool },
    Unavailable,
    Busy,
    Stale,
    Connection,
    Changed,
    Login,
    Key,
    NoShell,
    LocalBusy,
    LocalFailed,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum TerminalEnd {
    Local,
    CheckRoot,
    Lost,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum TerminalReply {
    Written,
    Output { text: String },
    End { text: String, reason: TerminalEnd },
    Route,
    Stale,
    Unconfirmed,
    Lost,
    LocalFailed,
    Closed,
    Copy { folder: String },
    LocalEntry,
    LocalLarge,
    LocalBusy,
    LocalPending,
    CloseUnconfirmed,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum McpInstallProblem {
    Login,
    Changed,
    Connection,
    Busy,
    Runtime,
    Package,
    Platform,
    Upload,
    Exec,
    Registry,
    Entry,
    Mismatch,
    Folder,
    Key,
    Install,
    Timeout,
    Unconfirmed,
    Unavailable,
    Denied,
    Stale,
    Invalid,
    Empty,
    #[serde(other)]
    Failed,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum McpInstallReply {
    Permission {
        host: String,
    },
    Inspected {
        nonce: u64,
        version: String,
        node: String,
        npm: String,
        engine: String,
        entries: Vec<String>,
        default_entry: Option<String>,
    },
    Current,
    Ok,
    Failed {
        problem: McpInstallProblem,
    },
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum McpManageReply {
    Permission { host: String },
    Ok {
        /// Only a committed deletion can authorize Android to erase both slots.
        #[serde(skip_serializing_if = "Option::is_none")]
        removed: Option<String>,
    },
    Failed { problem: McpInstallProblem },
}
