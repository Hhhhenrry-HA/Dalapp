//! Owner inputs from the Android device pages. No SSH keys or grants are
//! accepted from an assistant, terminal or invited peer.
use super::{
    owner::HostAction,
    peers::{contract::PeerOperation, letters::MailOperation},
};
use dalapp_kernel::{Target, chat};
use dalapp_resident::{generated::web, management::Snapshot};
use serde::{Deserialize, Serialize};

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PcAction {
    Preview { qr: String },
    Pair { qr: String },
    Forget,
    Relay { input: PcRelay },
    Jobs { input: PcJob },
    Check,
    Approvals,
    Decide { input: web::DecideInput },
    Stop { input: web::StopInput },
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PcRelay {
    On { account: String, pin: String },
    Off,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct JobServer {
    pub account: String,
    pub pin: String,
    pub server: String,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PcJob {
    List,
    Contacts {
        source: JobServer,
    },
    Remove {
        source: JobServer,
        id: String,
    },
    Link {
        source: JobServer,
        name: String,
        sender: String,
        target: Target,
        title: String,
    },
}

#[derive(Deserialize)]
#[serde(tag = "method", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum TerminalAction {
    Read,
    Write { input: String },
    Close,
}

#[derive(Deserialize)]
#[serde(tag = "method", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum RemoteFileAction {
    List {
        path: String,
        after: Option<String>,
    },
    Read {
        path: String,
    },
    Mkdir {
        path: String,
        name: String,
    },
    Create {
        path: String,
        name: String,
        text: String,
    },
    Save {
        path: String,
        nonce: u64,
        text: String,
    },
}

#[derive(Deserialize)]
#[serde(tag = "method", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PhoneAction {
    Status {
        ip: Option<String>,
    },
    Open {
        ip: Option<String>,
    },
    Invite {
        ip: Option<String>,
        assistant: String,
    },
    CancelInvite,
    Close,
    Rights {
        id: String,
        send: bool,
    },
    Revoke {
        id: String,
    },
    Clients,
    Join {
        letter: String,
    },
    Visit {
        id: String,
        after: Option<chat::Cursor>,
    },
    ForgetVisit {
        id: String,
        pending: Option<String>,
    },
    Send {
        id: String,
        text: String,
        seen: chat::Seen,
    },
    Receipt {
        id: String,
        request: String,
    },
    Dismiss {
        id: String,
        request: String,
    },
}

#[derive(Deserialize, Serialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub(crate) struct ShellStamp {
    pub session: i64,
    pub epoch: u64,
    pub scope: String,
    pub id: Option<String>,
    pub revision: Option<i64>,
    pub grant: Vec<String>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct DeviceRoute {
    pub account: String,
    pub pin: Option<String>,
    pub windows: bool,
    pub seen: Option<Snapshot>,
    /// Present for a previously paired server, not for the SSH management page.
    pub paired: Option<String>,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum DeviceCommand {
    Overview,
    Probe {
        name: String,
        host: String,
        port: String,
        user: String,
        root: String,
        previous: Option<String>,
        previous_pin: Option<String>,
        /// The owner asks to keep the saved credential; Rust decides whether it applies.
        keep: bool,
    },
    Login {
        nonce: u64,
        password: Option<String>,
        key: Option<String>,
    },
    TestAccount {
        account: String,
        pin: String,
    },
    ForgetAccount {
        account: String,
        pin: String,
    },
    SshGrant {
        account: String,
        pin: String,
        seen: ShellStamp,
        grant: Vec<String>,
    },
    Inspect {
        account: String,
        pin: String,
        package: String,
        version: String,
        args: String,
        installed: Option<String>,
    },
    Install {
        nonce: u64,
        entry: String,
    },
    Verify {
        id: String,
        revision: i64,
    },
    Start {
        id: String,
        revision: i64,
    },
    Stop {
        id: String,
        revision: i64,
    },
    Grant {
        id: String,
        revision: i64,
        grant: Vec<String>,
    },
    Uninstall {
        id: String,
        revision: i64,
    },
    Forget {
        id: String,
        revision: i64,
    },
    TerminalOpen {
        visit: String,
        account: String,
        pin: String,
    },
    LocalTerminal {
        visit: String,
        assistant: String,
    },
    Terminal {
        visit: String,
        input: TerminalAction,
    },
    Files {
        account: String,
        pin: String,
        input: RemoteFileAction,
    },
    Friends {
        input: MailOperation,
    },
    PhoneLink {
        input: PhoneAction,
    },
    Host {
        route: DeviceRoute,
        input: HostAction,
    },
    Computer {
        route: DeviceRoute,
        input: PcAction,
    },
    Collaborate {
        route: DeviceRoute,
        data: PeerOperation,
    },
}
