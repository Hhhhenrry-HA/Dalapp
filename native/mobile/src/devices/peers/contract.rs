//! Android-specific collaboration inputs. The phone supplies drafts, never
//! receipt identifiers, credentials or a compaction policy for another home.
use dalapp_kernel::{
    Target,
    channels::{GroupInput, WorkSubmission},
    chat,
    resources::{EntryKey, Reply, Workspace},
};
use dalapp_resident::Intent;
use serde::{Deserialize, Serialize};

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct BindingSource {
    pub name: String,
    pub revision: i64,
    pub model: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub kind: Option<dalapp_kernel::resources::Kind>,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct PublishedBinding {
    pub source: BindingSource,
    pub target: Option<Target>,
    pub revision: i64,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub service: Option<String>,
}

/// What the phone shares with the server now, and what it could share next.
#[derive(Serialize)]
pub(crate) struct BindingState {
    pub published: std::collections::BTreeMap<String, PublishedBinding>,
    pub available: std::collections::BTreeMap<String, BindingSource>,
}

#[derive(Deserialize)]
#[serde(tag = "method", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum GuestOperation {
    List,
    Preview {
        token: String,
    },
    Join {
        token: String,
        name: String,
    },
    Forget {
        id: String,
    },
    Read {
        id: String,
        after: Option<chat::Cursor>,
    },
    Receipt {
        id: String,
    },
    Dismiss {
        id: String,
        request: String,
    },
    Send {
        id: String,
        input: PeerMessage,
    },
}

#[derive(Clone, PartialEq, Eq, Deserialize)]
#[serde(tag = "channel", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PeerAddress {
    Send { target: Target },
    Commission { target: Target },
    SendGroup { room: i64 },
    ContinueWork { target: Target, id: i64 },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct PeerMessage {
    target: Target,
    text: String,
    selection: i64,
    policy: i64,
    history: i64,
}

#[derive(Deserialize)]
#[serde(tag = "channel", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PeerDraft {
    Send {
        input: PeerMessage,
    },
    Commission {
        target: Target,
        title: String,
        text: String,
        selection: i64,
        policy: i64,
    },
    SendGroup {
        room: i64,
        revision: i64,
        body: String,
        mentions: Vec<Target>,
    },
    ContinueWork {
        target: Target,
        id: i64,
        text: String,
        expected: i64,
        selection: i64,
        policy: i64,
    },
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct RoomStamp {
    pub home: String,
    pub id: i64,
    pub revision: i64,
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum TransferSource {
    Workspace {
        space: Workspace,
        entry: EntryKey,
    },
    Released {
        target: Target,
        reply: Reply,
        position: usize,
    },
}

/// These are also the sorted string keys in the sealed collaboration book.
#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum SyncKind {
    Compression,
    Memory,
    Profile,
    Skills,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum PeerOperation {
    Guest {
        input: GuestOperation,
    },
    Friends,
    Conversation {
        target: Target,
        viewed: bool,
    },
    Read {
        remote: bool,
        input: Intent,
    },
    Translate {
        remote: bool,
        input: Intent,
    },
    Submit {
        remote: bool,
        input: PeerDraft,
    },
    Receipt {
        remote: bool,
        input: PeerAddress,
    },
    Dismiss {
        remote: bool,
        input: PeerAddress,
        request: String,
    },
    People {
        remote: bool,
    },
    RoomCounts,
    RoomPlan {
        room: i64,
        revision: i64,
        mentions: Vec<String>,
        everyone: bool,
        text: bool,
        files: bool,
        visible: Option<Vec<String>>,
        seen_revision: Option<i64>,
        candidates: Vec<String>,
    },
    RoomRoster {
        id: String,
        room: i64,
        revision: i64,
    },
    RoomLink {
        room: i64,
        forget: Option<String>,
    },
    Rooms,
    PairRoom {
        phone: RoomStamp,
        server: RoomStamp,
    },
    UnpairRoom {
        id: String,
    },
    Room {
        id: String,
        before: Option<i64>,
    },
    CreateRoom {
        remote: bool,
        members: Vec<Target>,
        title: String,
    },
    InviteRoom {
        id: Option<String>,
        room: i64,
        revision: i64,
        members: Vec<Target>,
    },
    RoomPost {
        id: String,
        room: i64,
        revision: i64,
        server_revision: i64,
        input: GroupInput,
        mentions: Vec<String>,
    },
    Transfer {
        remote: bool,
        source: TransferSource,
        space: Workspace,
        directory: EntryKey,
        name: String,
    },
    Invite {
        target: Target,
        name: String,
        send: bool,
    },
    Members,
    Accept {
        reply: String,
        hash: String,
    },
    InspectReply {
        reply: String,
    },
    Remove {
        id: String,
    },
    Sync,
    Settings,
    Scope {
        kind: SyncKind,
        enabled: bool,
    },
    Resolve {
        kind: SyncKind,
        version: String,
        phone: bool,
    },
    Sources,
    ModelChoices {
        target: Target,
    },
    Publish {
        key: String,
        seen: BindingSource,
        target: Option<Target>,
    },
    Withdraw {
        key: String,
        seen: PublishedBinding,
    },
}

/// The outcome of dispatching a draft or checking a saved request.
#[derive(Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
pub(crate) enum PeerDispatch {
    None,
    Pending { request: String },
    Found,
    Sent,
}

impl PeerAddress {
    pub(super) fn receipt(self, request: String) -> Intent {
        match self {
            Self::Send { target } => Intent::Lookup {
                target,
                request,
                origin: None,
            },
            Self::Commission { target } => Intent::CommissionReceipt { target, request },
            Self::SendGroup { room } => Intent::PostReceipt { room, request },
            Self::ContinueWork { target, id } => Intent::LookupWork {
                target,
                id,
                request,
            },
        }
    }
}

impl PeerMessage {
    pub(super) fn member(
        self,
        home: String,
        request: String,
    ) -> dalapp_resident::management::MemberRequest {
        dalapp_resident::management::MemberRequest::Send {
            home,
            request,
            target: self.target,
            text: self.text,
            selection: self.selection,
            policy: self.policy,
            history: self.history,
        }
    }

    pub(super) fn target(&self) -> &Target {
        &self.target
    }

    pub(super) fn send(self, request: String) -> Intent {
        Intent::Send {
            target: self.target,
            request,
            text: self.text,
            selection: self.selection,
            policy: self.policy,
            history: self.history,
            base: None,
            file: None,
            compaction: None,
        }
    }
}

impl PeerDraft {
    pub(super) fn address(&self) -> PeerAddress {
        match self {
            Self::Send { input } => PeerAddress::Send {
                target: input.target.clone(),
            },
            Self::Commission { target, .. } => PeerAddress::Commission {
                target: target.clone(),
            },
            Self::SendGroup { room, .. } => PeerAddress::SendGroup { room: *room },
            Self::ContinueWork { target, id, .. } => PeerAddress::ContinueWork {
                target: target.clone(),
                id: *id,
            },
        }
    }

    pub(super) fn finish(
        self,
        link: &mut super::Link<'_, '_, '_, '_>,
        remote: bool,
        request: String,
    ) -> super::Flow<Intent> {
        Ok(match self {
            Self::Send { input } => input.send(request),
            Self::Commission {
                target,
                title,
                text,
                selection,
                policy,
            } => Intent::Commission {
                request,
                target,
                title,
                text,
                selection,
                policy,
            },
            Self::SendGroup {
                room,
                revision,
                body,
                mentions,
            } => Intent::SendGroup {
                room,
                revision,
                input: GroupInput {
                    request,
                    body,
                    mentions,
                    files: Vec::new(),
                },
            },
            Self::ContinueWork {
                target,
                id,
                text,
                expected,
                selection,
                policy,
            } => {
                let preference = link.forward(remote, Intent::CompressionPreference {})?;
                Intent::ContinueWork {
                    target,
                    file: None,
                    input: WorkSubmission {
                        request,
                        id,
                        text,
                        expected,
                        selection,
                        policy,
                        compaction: serde_json::from_value(preference)
                            .map_err(|_| dalapp_kernel::Error::Content)?,
                    },
                }
            }
        })
    }
}
