//! Android projection of the restricted LAN dialog. The host never receives
//! the guest's local pending state, and Android never decodes a host page.
use dalapp_kernel::{Error, Phase, Result};
use dalapp_resident::generated::web;
use serde::Serialize;

/// A device the owner invited, and whether it may send messages.
#[derive(Serialize)]
pub(crate) struct VisitorRow {
    pub id: String,
    pub assistant: String,
    pub peer: String,
    pub send: bool,
}

/// An invitation this phone accepted from a phone or desktop.
#[derive(Serialize)]
pub(crate) struct GuestRow {
    pub id: String,
    pub home: String,
    pub assistant: String,
    pub pending: Option<String>,
    pub joined: bool,
}

#[derive(Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum VisitReply {
    Waiting,
    Approval,
    Stopped,
    Unknown,
}

impl VisitReply {
    fn of(phase: Phase) -> Option<Self> {
        use Phase::*;
        match phase {
            Accepted | Requesting | Writing | Stopping => Some(Self::Waiting),
            AwaitingApproval => Some(Self::Approval),
            Failed | Stopped | Rejected | Interrupted | Suspended | Changed => Some(Self::Stopped),
            Unconfirmed => Some(Self::Unknown),
            _ => None,
        }
    }
}

#[derive(Serialize)]
pub(crate) struct VisitLine {
    pub user: bool,
    pub text: String,
}

#[derive(Serialize)]
pub(crate) struct VisitTurn {
    pub lines: Vec<VisitLine>,
    pub reply: Option<VisitReply>,
}

#[derive(Serialize)]
pub(crate) struct VisitPage {
    pub records: Vec<VisitTurn>,
    pub next: Option<dalapp_kernel::chat::Cursor>,
    pub latest: bool,
    pub pending: Option<String>,
    /// Present only on a current page from which the user may send.
    pub send: Option<dalapp_kernel::chat::Seen>,
    pub waiting: bool,
}

impl VisitPage {
    pub(super) fn project(page: web::VisitDialog, latest: bool, pending: Option<String>) -> Result<Self> {
        let mut records = Vec::with_capacity(page.records.len());
        let mut waiting = false;
        for turn in page.records {
            let phase: Option<Phase> = serde_json::from_value(serde_json::json!(turn.phase))
                .map_err(|_| Error::Content)?;
            waiting |= phase.is_some_and(Phase::running);
            let lines = turn.lines.into_iter().map(|line| VisitLine {
                user: line.user == Some(true), text: line.text,
            }).collect();
            records.push(VisitTurn { lines, reply: phase.and_then(VisitReply::of) });
        }
        let current = latest && pending.is_none();
        Ok(Self {
            records,
            next: serde_json::from_value(serde_json::json!(page.next)).map_err(|_| Error::Content)?,
            latest, pending,
            send: (current && page.send && page.ready).then_some(dalapp_kernel::chat::Seen {
                selection: page.selection,
                policy: page.policy,
                history: page.history,
                compaction: None,
            }),
            waiting: current && waiting,
        })
    }
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum PhoneProblem {
    Offline,
    Identity,
    Busy,
    Stale,
    Denied,
    InvalidInvite,
    InvalidMessage,
    NotSent,
    Pending,
    SaveReceipt,
    ClearReceipt,
    SaveAccess,
    Other,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum PhoneRecovery {
    Keep,
    CloseDialog,
    ClearDraft,
    StopHosting,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum PhoneReply {
    /// Android must allow local network access first.
    Permission { host: String },
    Failed {
        problem: PhoneProblem,
        recovery: PhoneRecovery,
        /// The original send to reconcile. Never authorize a replay from this value.
        pending: Option<String>,
    },
    Hosting {
        active: bool,
        offered: bool,
        /// The network changed, so sharing stopped and any invitation lapsed.
        lan_changed: bool,
        letter: Option<String>,
        visitors: Vec<VisitorRow>,
    },
    Guests {
        clients: Vec<GuestRow>,
        page: Option<VisitPage>,
    },
    /// A subsequent read may fail without changing this durable result.
    Reopen {
        clients: Vec<GuestRow>,
        id: String,
        received: bool,
    },
}

impl PhoneReply {
    pub(super) fn failed(problem: PhoneProblem) -> Self {
        Self::unresolved(problem, None)
    }
    pub(super) fn unresolved(problem: PhoneProblem, pending: Option<String>) -> Self {
        let recovery = match problem {
            PhoneProblem::Identity | PhoneProblem::Denied => PhoneRecovery::CloseDialog,
            PhoneProblem::SaveReceipt => PhoneRecovery::ClearDraft,
            PhoneProblem::SaveAccess => PhoneRecovery::StopHosting,
            _ => PhoneRecovery::Keep,
        };
        Self::Failed { problem, recovery, pending }
    }
}
