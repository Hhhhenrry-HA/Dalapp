//! Owner-only in-process commands. Peers and browser sessions must never be
//! allowed to submit this envelope directly. OS handles, clock and keys are not
//! deserializable fields. Human messages are not part of this protocol.
use super::{Core, Resident, approvals::Answer, pump};
use dalapp_kernel::{
    Error, Phase, Result, Submission, Target, Ticket, Version,
    channels::{self, Schedule},
    chat,
    resources::{
        Access, Audience, Kind, MemoryBook, MemoryCursor, MemoryEdit, MemoryKey, Reply, SkillDraft,
        SkillSource,
    },
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::sync::atomic::Ordering;

pub const PROTOCOL: u32 = 1;
#[derive(Serialize, Debug, Clone, Copy, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum Code {
    Unsupported,
    Unavailable,
    WebDns,
    WebTls,
    WebTimeout,
    WebRedirect,
    WebSocks,
    WebHttp(u16),
    Locked,
    Denied,
    Invalid,
    Conflict,
    Busy,
    Stale,
    Missing,
    Content,
    Unconfirmed,
    Budget,
    Storage,
    Format,
    Retryable,
}
impl From<Error> for Code {
    fn from(value: Error) -> Self {
        match value {
            Error::Locked => Self::Locked,
            Error::Denied => Self::Denied,
            Error::Invalid => Self::Invalid,
            Error::Conflict => Self::Conflict,
            Error::Busy => Self::Busy,
            Error::Stale => Self::Stale,
            Error::Missing => Self::Missing,
            Error::Content => Self::Content,
            Error::Unconfirmed => Self::Unconfirmed,
            Error::Budget => Self::Budget,
            Error::Format => Self::Format,
            Error::Retryable => Self::Retryable,
            Error::Storage
            | Error::Database(_)
            | Error::Io(_)
            | Error::Poisoned
            | Error::Random => Self::Storage,
        }
    }
}
#[derive(Serialize, Debug)]
#[serde(rename_all = "snake_case")]
pub enum Response {
    Ok(Value),
    Error(Code),
}
impl Response {
    pub fn encode(&self) -> Vec<u8> {
        match serde_json::to_vec(self) {
            Ok(bytes) if bytes.len() <= 16 << 20 => bytes,
            Ok(_) => Self::Error(Code::Budget).encode(),
            Err(_) => Self::Error(Code::Invalid).encode(),
        }
    }
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Envelope {
    pub protocol: u32,
    pub home: Option<String>,
    pub intent: Intent,
}
impl Envelope {
    // Escaped Markdown can occupy six JSON bytes per source byte. Other
    // commands keep the existing 1 MiB wire budget.
    pub const MAX_WIRE: usize = 6 * dalapp_kernel::resources::MAX_SKILL_BYTES + 65536;

    pub fn decode(bytes: &[u8]) -> std::result::Result<Self, Code> {
        if bytes.len() > Self::MAX_WIRE {
            return Err(Code::Budget);
        }
        let request = serde_json::from_slice::<Self>(bytes);
        if bytes.len() > 1 << 20
            && !matches!(
                &request,
                Ok(Self {
                    intent: Intent::ImportSkill { .. } | Intent::SaveSkill { .. },
                    ..
                })
            )
        {
            return Err(Code::Budget);
        }
        request.map_err(|_| Code::Invalid)
    }
}
#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum Intent {
    Identify {},
    /// Separate from Identify: this read requires a confirmed managing owner.
    PhoneActions {},
    PendingLocal {
        address: String,
        after: Option<i64>,
    },
    Outbox {
        address: String,
        change: dalapp_kernel::outbox::Change,
    },
    PostLocal {
        target: Target,
        post: dalapp_kernel::outbox::Post,
    },
    CompressionPreference {},
    PeerDialog {
        target: Target,
        after: Option<chat::Cursor>,
        focus: Option<(i64, i64)>,
        #[serde(default)]
        owner_notes: bool,
    },
    Commission {
        target: Target,
        request: String,
        title: String,
        text: String,
        selection: i64,
        policy: i64,
    },
    CommissionReceipt {
        target: Target,
        request: String,
    },
    CommissionState {
        target: Target,
        request: String,
        revoke: bool,
    },
    PublicFeed {
        room: i64,
        revision: i64,
        after: i64,
    },
    PostReceipt {
        room: i64,
        request: String,
    },
    MaintenanceDue {},
    MaintenanceWake {},
    SetCompressionPreference {
        seen: chat::CompactionChoice,
        choice: chat::CompactionChoice,
    },
    WorkList {
        target: Target,
        before: Option<i64>,
        limit: usize,
    },
    ContinueWork {
        target: Target,
        input: channels::WorkSubmission,
        file: Option<dalapp_kernel::resources::WorkspaceFile>,
    },
    CompactWork {
        target: Target,
        input: channels::WorkCompression,
    },
    LookupWork {
        target: Target,
        id: i64,
        request: String,
    },
    WorkPage {
        target: Target,
        id: i64,
        before: Option<i64>,
        limit: usize,
    },
    LocateWork {
        target: Target,
        id: i64,
        seq: i64,
        limit: usize,
    },
    LocatePost {
        room: i64,
        id: i64,
        limit: usize,
    },
    SearchWork {
        target: Target,
        query: String,
        before: Option<i64>,
        limit: usize,
    },
    FindMessages {
        scope: channels::JournalScope,
        query: String,
        after: Option<channels::JournalCursor>,
        limit: usize,
    },
    JournalLocation {
        seq: i64,
    },
    DeleteWork {
        target: Target,
        id: i64,
        expected: i64,
    },
    Shutdown {},
    Attachment {
        target: Target,
        thread: Option<i64>,
        id: String,
        offset: usize,
    },
    Inbox {},
    PhoneControls {
        edit: Option<(channels::PhoneControls, channels::PhoneControls)>,
    },
    PhoneWidget {
        id: i32,
        edit: Option<(String, channels::WidgetAction)>,
    },
    DeleteWidgets {
        ids: Vec<i32>,
    },
    PhoneSignals {
        foreground: bool,
    },
    QuickQuestion {
        target: Target,
        request: String,
        text: String,
        system: bool,
    },
    QuickAnswer {
        target: Target,
        request: String,
        run: i64,
    },
    AcceptShare {
        address: String,
        text: String,
        files: Vec<Value>,
    },
    DiscardShare {
        files: Vec<String>,
    },
    PhoneReply {
        notice: channels::Notice,
        text: String,
    },
    KeepPhoneReply {
        notice: channels::Notice,
        text: String,
    },
    ReplyDraft {
        address: String,
        run: Option<i64>,
        accept: Option<bool>,
    },
    Diagnostics {},
    ContextReading {
        target: Target,
        thread: Option<i64>,
        draft: dalapp_kernel::inbox::Draft,
        base: Option<dalapp_kernel::chat::Reading>,
    },
    ClearDiagnostics {},
    ReplySettings {},
    SetReplySettings {
        revision: i64,
        enabled: bool,
        requirements: Option<String>,
    },
    InspectAttachment {
        id: String,
        name: String,
        mime: String,
        #[serde(default)]
        shared: bool,
    },
    DeleteContact {
        target: Target,
        name: String,
        history: i64,
    },
    Draft {
        address: String,
        edit: Option<dalapp_kernel::inbox::Draft>,
    },
    Display {
        address: String,
        change: dalapp_kernel::inbox::Change,
    },
    Contacts {
        after: Option<String>,
        limit: usize,
    },
    Create {
        name: String,
    },
    Models {
        target: Target,
    },
    ProviderCatalog {},
    SuggestModels {
        ids: Vec<String>,
    },
    ChooseEffort {
        target: Target,
        expected: i64,
        effort: chat::ReasoningEffort,
    },
    ChoosePreset {
        target: Target,
        expected: i64,
        service: String,
        service_revision: i64,
        model: String,
    },
    ServiceDefinition {
        service: String,
    },
    Choose {
        target: Target,
        expected: i64,
        service: String,
        model: String,
    },
    Send {
        target: Target,
        request: String,
        text: String,
        base: Option<Version>,
        file: Option<dalapp_kernel::resources::WorkspaceFile>,
        /// The model selection revision shown when the owner pressed send.
        selection: i64,
        /// Execution policy revision (writable + approval mode) seen in the composer.
        policy: i64,
        /// History epoch seen in the composer; stale fails closed.
        history: i64,
        compaction: Option<chat::CompactionChoice>,
    },
    OfferInput {
        target: Target,
        run: i64,
        token: String,
        input: chat::Input,
    },
    CompactPrivate {
        target: Target,
        request: String,
        seen: chat::Seen,
        #[serde(default)]
        retry_rejected: bool,
    },
    Appearance {},
    DisplaySettings {},
    SetDisplaySettings {
        value: dalapp_kernel::Display,
    },
    SetNickname {
        name: String,
    },
    SetAvatar {
        address: String,
        staged: Option<String>,
    },
    OwnerProfile {},
    SetOwnerProfile {
        revision: i64,
        body: String,
    },
    Profile {
        target: Target,
    },
    SetProfile {
        target: Target,
        /// `revision` is the one the owner edited; a concurrent edit is Stale.
        profile: chat::Profile,
    },
    Lookup {
        target: Target,
        origin: Option<i64>,
        request: String,
    },
    Forwarders {
        target: Target,
        after: Option<i64>,
    },
    RevokeForwarder {
        target: Target,
        origin: i64,
    },
    Timeline {
        target: Target,
        search: Option<String>,
        after: Option<chat::Cursor>,
        limit: usize,
    },
    MediaRules {
        target: Target,
    },
    TranslateMessage {
        target: Target,
        input: chat::Translate,
    },
    SetMediaRules {
        target: Target,
        revision: i64,
        rules: chat::MediaRules,
    },
    LocateTurn {
        target: Target,
        seq: i64,
        revision: i64,
        limit: usize,
    },
    History {
        target: Target,
        search: Option<String>,
        after: Option<chat::Cursor>,
        limit: usize,
    },
    LatestPrivate {
        target: Target,
    },
    TurnProgress {
        target: Target,
        run: i64,
        thread: Option<i64>,
    },
    DismissTurnIssue {
        target: Target,
        run: i64,
        thread: Option<i64>,
        issue: String,
    },
    Run {
        target: Target,
        run: i64,
    },
    CheckPrivateStep {
        target: Target,
        run: i64,
        step: String,
    },
    CommandTail {
        target: Target,
        run: i64,
        operation: String,
    },
    Stop {
        target: Target,
        run: i64,
    },
    Replace {
        target: Target,
        expected: i64,
        request: String,
        edit: Option<String>,
    },
    PrepareReplacement {
        target: Target,
        expected: i64,
        request: String,
        edit: Option<String>,
        seen: chat::Seen,
    },
    StartPrepared {
        target: Target,
        run: i64,
    },
    Resume {
        target: Target,
        run: i64,
        step: String,
    },
    Forget {
        target: Target,
        root: i64,
    },
    NewTopic {
        target: Target,
        revision: i64,
    },
    ClearPrivate {
        target: Target,
        revision: i64,
    },
    Pin {
        target: Target,
        seq: i64,
        revision: i64,
        pinned: bool,
    },
    Approvals {},
    InspectReview {
        target: Target,
        run: i64,
        operation: String,
    },
    ApproveChange {
        target: Target,
        run: i64,
        operation: String,
    },
    ApprovePrivateReply {
        target: Target,
        run: i64,
        operation: String,
    },
    ApprovePrivateMedia {
        target: Target,
        run: i64,
        operation: String,
        parts_sha256: String,
    },
    ApproveScopedParts {
        target: Target,
        run: i64,
        operation: String,
        audience: Audience,
        parts_sha256: String,
    },
    ApproveWrite {
        target: Target,
        run: i64,
        operation: String,
    },
    ApproveLargeWrite {
        target: Target,
        run: i64,
        operation: String,
        after_sha256: String,
        #[serde(default)]
        previous_id: Option<String>,
    },
    ReadReviewWrite {
        target: Target,
        run: i64,
        operation: String,
        side: dalapp_kernel::resources::WriteSide,
        offset: usize,
        limit: usize,
    },
    ReadReviewReply {
        target: Target,
        run: i64,
        operation: String,
        position: usize,
        offset: usize,
        limit: usize,
    },
    Decide {
        target: Target,
        ticket: Ticket,
        approve: bool,
    },
    Review {
        target: Target,
        run: i64,
        operation: String,
        approve: bool,
    },
    Released {
        target: Target,
        run: i64,
        audience: Audience,
    },
    Download {
        target: Target,
        reply: Reply,
        position: usize,
        offset: usize,
    },
    Withdraw {
        target: Target,
        run: i64,
    },
    Reconcile {
        target: Target,
        run: i64,
        operation: String,
        receipt: String,
    },
    EndUnconfirmedModel {
        target: Target,
        run: i64,
        operation: String,
    },
    Notices {
        foreground: bool,
    },
    AcknowledgeNotices {
        foreground: bool,
        handled: Vec<channels::Notice>,
    },
    ReplyToNotice {
        notice: channels::Notice,
        text: String,
    },
    TaskOptions {},
    TaskSignals {
        foreground: bool,
    },
    ShownTaskAlerts {
        foreground: bool,
        shown: Vec<channels::TaskAlert>,
    },
    TaskEntry {
        link: channels::TaskLink,
    },
    TaskTranscript {
        run: i64,
    },
    SavePlan {
        edit: channels::PlanEdit,
    },
    Calendars {
        after: Option<i64>,
        limit: usize,
    },
    TaskEntries {
        active: bool,
        before: Option<channels::BeforeTask>,
        limit: usize,
    },
    ChangeTimer {
        stamp: channels::PlanStamp,
        change: channels::ClockChange,
    },
    Schedule {
        target: Target,
        spec: Schedule,
    },
    ScheduleWithModel {
        target: Target,
        spec: Schedule,
        service: String,
        service_revision: i64,
        model: String,
    },
    Plan {
        id: i64,
    },
    Plans {
        after: Option<i64>,
        limit: usize,
    },
    PlanRuns {
        id: i64,
        before: Option<i64>,
        limit: usize,
    },
    Pause {
        id: i64,
        revision: i64,
    },
    ResumePlan {
        id: i64,
        revision: i64,
    },
    ResumePlanWithModel {
        id: i64,
        revision: i64,
        service: String,
        service_revision: i64,
        model: String,
    },
    Reschedule {
        id: i64,
        revision: i64,
        timing: channels::Timing,
    },
    RunPlan {
        id: i64,
        revision: i64,
        request: String,
    },
    DeletePlan {
        id: i64,
        revision: i64,
    },
    Task {
        run: i64,
    },
    SuspendTask {
        target: Target,
        run: i64,
    },
    ResumeTask {
        cursor: channels::Cursor,
    },
    Group {
        room: i64,
    },
    CreateGroup {
        title: String,
        announcement: Option<String>,
        members: Vec<Target>,
        moderated: bool,
    },
    PairedGroup {
        request: String,
        title: String,
        announcement: String,
        members: Vec<Target>,
    },
    SendGroup {
        room: i64,
        revision: i64,
        input: channels::GroupInput,
    },
    GroupAttachment {
        room: i64,
        post: i64,
        id: String,
        offset: i64,
    },
    GroupUsage {
        room: i64,
        revision: i64,
        #[serde(default)]
        details: bool,
        #[serde(default)]
        draft: channels::GroupMeterDraft,
    },
    CompactGroup {
        room: i64,
        revision: i64,
        target: Target,
        request: String,
        seen: channels::GroupStamp,
    },
    GroupActivity {
        room: i64,
    },
    Post {
        room: i64,
        revision: i64,
        request: String,
        body: String,
        mentions: Vec<Target>,
    },
    Posts {
        room: i64,
        search: Option<String>,
        before: Option<i64>,
        limit: Option<usize>,
    },
    Mention {
        room: i64,
        revision: i64,
        post: i64,
        target: Target,
    },
    Return {
        target: Target,
        receipt: i64,
    },
    Groups {
        after: Option<i64>,
        limit: usize,
    },
    /// Rename, invite existing assistants or remove members at the shown revision.
    UpdateGroup {
        room: i64,
        revision: i64,
        title: String,
        announcement: Option<String>,
        members: Vec<Target>,
        moderated: bool,
    },
    GroupWork {
        room: i64,
        revision: i64,
        member: Target,
    },
    StopGroup {
        room: i64,
        revision: i64,
    },
    ClearGroup {
        room: i64,
        revision: i64,
    },
    DeleteGroup {
        room: i64,
        revision: i64,
    },
    /// Offer the owner the committed files of a failed or stopped member run.
    RecoverGroupFiles {
        target: Target,
        run: i64,
    },
    Handoffs {
        target: Target,
        source: i64,
    },
    DelegationPanel {
        target: Target,
        source: i64,
    },
    Followup {
        target: Target,
        source: i64,
    },
    CancelFollowups {
        target: Target,
    },
    RevokeHandoff {
        target: Target,
        receipt: i64,
    },
    DeleteHandoffs {
        target: Target,
        source: i64,
    },
    SetChannelMode {
        target: Target,
        policy: i64,
        mode: channels::ApprovalMode,
    },
    Project {
        target: Target,
        name: String,
        #[serde(default)]
        shared: bool,
        #[serde(default)]
        access: Option<Access>,
    },
    ProjectPermissions {
        target: Target,
    },
    SystemDocuments {
        operation: dalapp_kernel::resources::DocumentAction,
    },
    Workspace {
        space: dalapp_kernel::resources::Workspace,
        operation: dalapp_kernel::resources::WorkspaceAction,
    },
    SetProjectAccess {
        target: Target,
        project: String,
        access: Access,
    },
    EnableOffice {
        target: Target,
        name: String,
    },
    EnableMedia {
        target: Target,
        name: String,
    },
    Resources {
        target: Target,
        kind: Kind,
        query: String,
    },
    RevokeResource {
        target: Target,
        id: String,
    },
    Projects {
        target: Target,
        query: String,
    },
    ProjectFiles {
        target: Target,
        project: String,
        query: String,
    },
    WrittenFiles {
        target: Target,
        run: i64,
    },
    WrittenChunk {
        target: Target,
        run: i64,
        version: dalapp_kernel::resources::FileVersion,
        offset: usize,
    },
    FileHead {
        project: String,
        name: String,
    },
    Skills {
        target: Option<Target>,
        thread: Option<i64>,
    },
    Skill {
        source: SkillSource,
    },
    SkillIdentifier {
        name: String,
        custom: Option<String>,
    },
    ImportSkill {
        filename: String,
        markdown: String,
    },
    SaveSkill {
        source: Option<SkillSource>,
        draft: SkillDraft,
    },
    EnableSkill {
        source: SkillSource,
        enabled: bool,
    },
    DeleteSkill {
        source: SkillSource,
    },
    Memories {
        book: MemoryBook,
        query: String,
        after: Option<MemoryCursor>,
    },
    Memory {
        book: MemoryBook,
        key: MemoryKey,
    },
    SaveMemory {
        book: MemoryBook,
        edit: MemoryEdit,
    },
    DeleteMemory {
        book: MemoryBook,
        key: MemoryKey,
    },
    Remember {
        target: Target,
        name: String,
        body: String,
    },
    MemoryChanges {
        target: Target,
        before: Option<i64>,
    },
    MemoryChange {
        target: Target,
        id: i64,
    },
    UndoMemory {
        target: Target,
        id: i64,
    },
    RetryMemory {
        target: Target,
        through: i64,
    },
    Recall {
        target: Target,
        query: String,
    },
    RemoveResource {
        id: String,
        revision: i64,
    },
    /// A memory or skill. `shared` creates the owner's entry and grants it to `target`.
    CreateEntry {
        target: Target,
        kind: Kind,
        shared: bool,
        name: String,
        body: String,
    },
    Entries {
        target: Target,
        kind: Kind,
        query: String,
    },
    Entry {
        target: Target,
        id: String,
    },
    UpdateEntry {
        id: String,
        revision: i64,
        name: String,
        body: String,
    },
    GrantEntry {
        target: Target,
        id: String,
        access: Access,
    },
    FindFiles {
        target: Target,
        project: String,
        pattern: String,
        offset: usize,
        limit: usize,
    },
    SearchFiles {
        target: Target,
        project: String,
        text: String,
        prefix: String,
        offset: usize,
        limit: usize,
    },
    RemoveFile {
        project: String,
        path: String,
        base: String,
    },
    PrepareImport {
        target: Target,
        project: String,
        name: String,
        base: Option<String>,
    },
    NewUpload {
        choice: dalapp_kernel::resources::ImportTarget,
        bytes: Vec<u8>,
    },
    Receive {
        block: crate::transfer::Block,
    },
    UploadText {
        choice: dalapp_kernel::resources::ImportTarget,
        text: String,
    },
    DocumentChunk {
        target: Target,
        version: Version,
        offset: usize,
    },
}
impl Intent {
    /// Same allow-list on the phone and in the Linux owner client.
    /// None = not a management operation. Only reads can be retried on disconnect.
    pub fn phone_read(&self) -> Option<bool> {
        use Intent::*;
        use dalapp_kernel::resources::WorkspaceAction as W;
        match self {
            CommissionState { revoke, .. } => Some(!revoke),
            PhoneActions {}
            | PeerDialog { .. }
            | FindMessages {
                scope: channels::JournalScope::Private { .. },
                ..
            }
            | Lookup { origin: None, .. }
            | CommissionReceipt { .. }
            | WorkList { .. }
            | WorkPage { .. }
            | LookupWork { .. }
            | Group { .. }
            | Groups { .. }
            | Posts { .. }
            | PublicFeed { .. }
            | PostReceipt { .. }
            | OwnerProfile {}
            | CompressionPreference {}
            | Memories {
                book: MemoryBook::Paired,
                ..
            }
            | Memory {
                book: MemoryBook::Paired,
                ..
            }
            | Released { .. }
            | Download { .. }
            | Contacts { .. }
            | Profile { .. }
            | MediaRules { .. }
            | Models { .. }
            | ProviderCatalog {}
            | ServiceDefinition { .. }
            | Skills { .. }
            | Skill { .. }
            | ProjectPermissions { .. }
            | TaskOptions {}
            | Plans { .. }
            | PlanRuns { .. }
            | Resources {
                kind: Kind::Web | Kind::Retrieval | Kind::Mcp | Kind::Command,
                ..
            } => Some(true),
            Workspace { operation, .. } => match operation {
                W::List { .. }
                | W::Preview { .. }
                | W::Edit { .. }
                | W::New { .. }
                | W::Export { .. } => Some(true),
                W::Folder { .. } | W::Remove { .. } | W::Relocate { .. } => Some(false),
                W::Quote { .. } => None,
            },
            Send { base: None, .. }
            | TranslateMessage { .. }
            | Commission { .. }
            | ContinueWork { .. }
            | CreateGroup { .. }
            | PairedGroup { .. }
            | UpdateGroup { .. }
            | SendGroup { .. }
            | Post { .. }
            | SetOwnerProfile { .. }
            | SetCompressionPreference { .. }
            | SaveMemory {
                book: MemoryBook::Paired,
                ..
            }
            | DeleteMemory {
                book: MemoryBook::Paired,
                ..
            }
            | Create { .. }
            | SetProfile { .. }
            | SetMediaRules { .. }
            | DeleteContact { .. }
            | ChoosePreset { .. }
            | EnableSkill { .. }
            | DeleteSkill { .. }
            | SaveSkill { .. }
            | Project { .. }
            | Receive { .. }
            | UploadText { .. }
            | SavePlan {
                edit:
                    channels::PlanEdit {
                        previous: None,
                        assignment: channels::Assignment::Assistant { .. },
                        ..
                    },
            }
            | DeletePlan { .. }
            | Pause { .. }
            | ResumePlan { .. } => Some(false),
            _ => None,
        }
    }

    /// Calls that may wait for an idle summary must not hold a host-wide lock.
    pub fn admission_target(&self) -> Option<&Target> {
        match self {
            Self::PostLocal { target, post } if post.private() => Some(target),
            Self::Send { target, .. } | Self::QuickQuestion { target, .. } => Some(target),
            // Android's PhoneReply broadcast has a hard deadline and keeps
            // an unaccepted busy reply for manual recovery.
            Self::ReplyToNotice { notice, .. } => match &notice.kind {
                channels::NoticeKind::Answer { target, .. } => Some(target),
                _ => None,
            },
            _ => None,
        }
    }
}
impl Resident {
    pub fn exchange(&self, bytes: &[u8]) -> Vec<u8> {
        match Envelope::decode(bytes) {
            Ok(request) => self.accept(request),
            Err(code) => Response::Error(code),
        }
        .encode()
    }
    pub fn accept(&self, request: Envelope) -> Response {
        if request.protocol != PROTOCOL {
            return Response::Error(Code::Unsupported);
        }
        if !matches!(request.intent, Intent::Identify {})
            && request.home.as_deref() != Some(self.identity())
        {
            return Response::Error(Code::Denied);
        }
        if matches!(request.intent, Intent::Shutdown {}) {
            return match self.request_shutdown() {
                Ok(()) => Response::Ok(Value::Null),
                Err(e) => Response::Error(e.into()),
            };
        }
        let _sending = match request
            .intent
            .admission_target()
            .map(|t| {
                self.core
                    .maintenance
                    .sending(&t.assistant, &self.core.closing)
            })
            .transpose()
        {
            Ok(guard) => guard,
            Err(error) => return Response::Error(error.into()),
        };
        let Ok(_guard) = self.core.gate.read() else {
            return Response::Error(Code::Storage);
        };
        if self.stopping().load(Ordering::Acquire) {
            return Response::Error(Code::Unavailable);
        }
        match self.core.handle(request.intent) {
            Ok(value) => Response::Ok(value),
            Err(e) => Response::Error(e.into()),
        }
    }
}
fn output(value: impl Serialize) -> Result<Value> {
    serde_json::to_value(value).map_err(|_| Error::Content)
}
impl Core {
    fn resume_step(&self, target: &Target, run: i64, phase: Phase) -> Result<Option<String>> {
        if phase != Phase::Failed {
            return Ok(None);
        }
        match self.selected(target) {
            Ok(_) => self.home.resume_step(&self.owner, target, run),
            Err(Error::Missing) => Ok(None),
            Err(error) => Err(error),
        }
    }

    fn progress(
        &self,
        target: &Target,
        run: i64,
        phase: Phase,
    ) -> Result<(Value, Option<String>, Option<String>)> {
        if phase != Phase::Requesting {
            return Ok((Value::Null, None, None));
        }
        let review = self.inbox.operation(target, run)?;
        let live = self.live.lock().map_err(|_| Error::Poisoned)?;
        let entry = live.get(&run);
        Ok((
            output(entry)?,
            entry.and_then(|l| l.thought().map(str::to_owned)),
            review,
        ))
    }

    /// The window acts on the revision it showed, never on a newer plan.
    fn plan_at(&self, id: i64, revision: i64) -> Result<channels::Plan> {
        let plan = self.home.plan(&self.owner, id)?;
        if plan.revision != revision {
            return Err(Error::Stale);
        }
        Ok(plan)
    }
    /// Group controls act on the roster the window showed.
    fn group_at(&self, room: i64, revision: i64) -> Result<channels::Group> {
        let group = self.home.group(&self.owner, room)?;
        if group.revision != revision {
            return Err(Error::Stale);
        }
        Ok(group)
    }
    fn task_page(&self, page: channels::TaskPage, active: bool) -> Result<Value> {
        let (h, k) = (&self.home, &self.owner);
        let mut result = output(&page)?;
        if active {
            let tools = self.inbox.pending()?;
            let views = h.channel_approvals(k)?;
            for (index, item) in page.entries.iter().enumerate() {
                let Some(run) = item.run else { continue };
                let row = &mut result["entries"][index];
                row["review"] = output(views.iter().find(|v| v.ticket.run == run))?;
                row["tool"] = output(tools.iter().find(|v| v["run"] == run))?;
                if matches!(
                    item.status,
                    channels::EntryStatus::Agent(channels::TaskOutcome::Unknown)
                ) {
                    row["receipt"] = output(h.pending_receipt(k, run, Some(&item.instruction))?)?;
                }
            }
        }
        Ok(result)
    }
    fn handle(&self, intent: Intent) -> Result<Value> {
        use Intent::*;
        let (h, k) = (&self.home, &self.owner);
        // Reading must not drive the scheduler. Only writes which can create
        // work or free a lane need to wake it.
        let result = match intent {
            Identify {} => return Ok(json!({"home":self.id,"protocol":PROTOCOL})),
            PhoneActions {} => return Ok(json!({"home":self.id})),
            Shutdown {} => return Err(Error::Denied),
            PendingLocal { address, after } => return output(h.pending_local(k, &address, after)?),
            Outbox { address, change } => return output(h.outbox(k, &address, change)?),
            PostLocal { target, post } => {
                use dalapp_kernel::outbox::Posting;
                match h.post_local(k, &target, post, &self.models()?.installed())? {
                    Posting::Admitted(run) => json!({"run":run}),
                    Posting::Undelivered(error) => return Ok(json!({"failed":Code::from(error)})),
                }
            }
            CompressionPreference {} => return output(h.compression_preference(k)?),
            PeerDialog {
                target,
                after,
                focus,
                owner_notes,
            } => {
                let page = match (focus, after) {
                    (Some((seq, revision)), None) => h.history_at(k, &target, seq, revision)?,
                    (None, cursor) => h.history(k, &target, "", cursor.as_ref(), 8)?,
                    _ => return Err(Error::Invalid),
                };
                let view = h.composer(k, &target)?;
                if page.revision != view.history_epoch {
                    return Err(Error::Stale);
                }
                // Reuse the last matching provider reading. Do not walk an
                // entire private history on each phone status refresh.
                let mut context = Value::Null;
                if owner_notes
                    && let Some(selected) = &view.selected
                    && selected.model.token_budget
                    && let Some(last) = page.records.first()
                    && last.service.as_ref() == Some(&selected.service)
                    && last.model.as_ref() == Some(&selected.model.name)
                    && let Some(usage) = &last.usage
                    && matches!(usage.source, chat::UsageSource::Reported)
                    && let Some(input) = usage.counts.input
                {
                    context =
                        json!({"units": input, "limit": view.input_limit, "trigger": view.trigger});
                }
                let records=page.records.into_iter().map(|record| {
                    let additions=record.additions.iter().map(|v|json!({"text":v.text,"fragment":v.fragment})).collect::<Vec<_>>();
                    let files=match record.version{
                        Some(run) if record.has_reply=>self.resources().released_files(&target,run,Audience::Private)?,
                        _=>false,
                    };
                    let phase=match record.version{
                        Some(run) if record.answer.is_none() && !record.has_reply => Some(h.status(k,run)?.phase),
                        _=>None,
                    };
                    let mut row=json!({"seq":record.seq,"run":record.version,"question":record.question,"additions":additions,
                        "files":files,"phase":phase,"answer":record.answer,"answered":record.has_reply || record.answer.is_some()});
                    if owner_notes {
                        row["notes"] = h.dialog_notes(k, &target, &record)?;
                    }
                    Ok(row)
                }).collect::<Result<Vec<_>>>()?;
                let mut result = json!({"records":records,"next":page.next,"selection":view.revision,
                    "policy":view.policy,"history":page.revision,"ready":view.selected.is_some()});
                if !context.is_null() {
                    result["context"] = context;
                }
                return Ok(result);
            }
            Commission {
                target,
                request,
                text,
                title,
                selection,
                policy,
            } => output(h.commission(
                k,
                &Submission {
                    target,
                    request,
                    text,
                    base: None,
                },
                &title,
                selection,
                policy,
                &self.models()?.installed(),
            )?)?,
            CommissionReceipt { target, request } => {
                return output(h.commission_receipt(k, &target, &request)?);
            }
            CommissionState {
                target,
                request,
                revoke,
            } => {
                if !request.starts_with("link:") {
                    return Err(Error::Denied);
                }
                let run = h.commission_receipt(k, &target, &request)?;
                let (mut phase, mut answer, mut active) =
                    h.commission_state(k, &target, &request)?;
                if revoke && active {
                    self.stop_run(run)?;
                    (phase, answer, active) = h.commission_state(k, &target, &request)?;
                }
                return Ok(json!({"phase":phase,"active":active,"answer":answer}));
            }
            PublicFeed {
                room,
                revision,
                after,
            } => return output(h.public_feed(k, &self.group_at(room, revision)?, after)?),
            PostReceipt { room, request } => return output(h.post_receipt(k, room, &request)?),
            MaintenanceDue {} => return output(self.maintenance_due()?),
            MaintenanceWake {} => {
                self.signal()?;
                let due = self.maintenance_due()?;
                let now = pump::now()?;
                return output(due.is_some_and(|due| due <= now));
            }
            SetCompressionPreference { seen, choice } => {
                h.set_compression_preference(k, &seen, &choice)?;
                Value::Null
            }
            JournalLocation { seq } => return output(h.journal_location(k, seq)?),
            WorkList {
                target,
                before,
                limit,
            } => return output(h.work_list(k, &target, before, limit)?),
            ContinueWork {
                target,
                input,
                file,
            } => output(h.continue_with_file(
                k,
                &target,
                &input,
                &self.models()?.installed(),
                file.as_ref(),
            )?)?,
            CompactWork { target, input } => {
                output(h.compact_work(k, &target, &input, &self.models()?.installed())?)?
            }
            LookupWork {
                target,
                id,
                request,
            } => {
                return output(h.lookup_work(k, &target, id, &request)?);
            }
            WorkPage {
                target,
                id,
                before,
                limit,
            } => return output(h.work_page(k, &target, id, before, limit)?),
            LocateWork {
                target,
                id,
                seq,
                limit,
            } => return output(h.locate_work(k, &target, id, seq, limit)?),
            LocatePost { room, id, limit } => return output(h.locate_post(k, room, id, limit)?),
            SearchWork {
                target,
                query,
                before,
                limit,
            } => return output(h.search_work(k, &target, &query, before, limit)?),
            FindMessages {
                scope,
                query,
                after,
                limit,
            } => return output(h.find_messages(k, &scope, &query, after, limit)?),
            DeleteWork {
                target,
                id,
                expected,
            } => {
                h.delete_work(k, &target, id, expected)?;
                Value::Null
            }
            Draft { address, edit } => return output(h.draft(k, &address, edit)?),
            Attachment {
                target,
                thread,
                id,
                offset,
            } => return output(h.attachment(k, &target, thread, &id, offset)?),
            DeleteContact {
                target,
                name,
                history,
            } => json!({"documents_revoked":h.delete_contact(k, &target, &name, history)?}),
            InspectAttachment {
                id,
                name,
                mime,
                shared,
            } => {
                return output(h.inspect_input(k, id, name, mime, shared)?);
            }
            Diagnostics {} => return h.diagnostics(k),
            ContextReading {
                target,
                thread,
                draft,
                base,
            } => {
                return output(h.context_reading(
                    k,
                    &target,
                    thread,
                    draft,
                    base,
                    &self.context_meter(),
                )?);
            }
            ClearDiagnostics {} => output(h.clear_diagnostics(k)?)?,
            ReplySettings {} => return h.reply_settings(k),
            SetReplySettings {
                revision,
                enabled,
                requirements,
            } => return h.set_reply_settings(k, revision, enabled, requirements.as_deref()),
            PhoneControls { edit } => return output(h.phone_controls(k, edit)?),
            PhoneWidget { id, edit } => return h.widget(k, id, edit),
            DeleteWidgets { ids } => return output(h.delete_widgets(k, &ids)?),
            PhoneSignals { foreground } => return h.phone_signals(k, foreground),
            QuickQuestion {
                target,
                request,
                text,
                system,
            } => output(h.quick_question(
                k,
                &Submission {
                    target,
                    request,
                    text,
                    base: None,
                },
                system,
                &self.models()?.installed(),
            )?)?,
            QuickAnswer {
                target,
                request,
                run,
            } => return h.quick_answer(k, &target, run, &request),
            AcceptShare {
                address,
                text,
                files,
            } => return h.accept_share(k, &address, text, files),
            DiscardShare { files } => return output(h.discard_share(k, files)?),
            PhoneReply { notice, text } => {
                h.phone_reply(k, &notice, text, &self.models()?.installed())?
            }
            KeepPhoneReply { notice, text } => return output(h.keep_reply(k, &notice, &text)?),
            ReplyDraft {
                address,
                run,
                accept,
            } => return h.reply_draft(k, &address, run, accept),
            Inbox {} => {
                let mut entries = h.inbox(k)?;
                for item in &mut entries {
                    if let Some(run) = item.run {
                        let target = Target {
                            home: self.id.clone(),
                            assistant: item.address.clone(),
                        };
                        item.attention |= self.inbox.operation(&target, run)?.is_some();
                        item.hidden &= !item.attention;
                    }
                }
                return output(entries);
            }
            Display { address, change } => return output(h.display(k, &address, change)?),
            Contacts { after, limit } => {
                #[derive(Serialize)]
                struct Row {
                    #[serde(flatten)]
                    contact: dalapp_kernel::Contact,
                    review_needed: bool,
                }
                let contacts = h.contacts(k, after.as_deref().unwrap_or(""), limit)?;
                let mut rows = Vec::with_capacity(contacts.len());
                for contact in contacts {
                    // A transient hint, not the operation id or its proposed contents.
                    let review_needed = match contact.last_private {
                        Some(run) => self.inbox.operation(&contact.target, run)?.is_some(),
                        None => false,
                    };
                    rows.push(Row {
                        contact,
                        review_needed,
                    });
                }
                return output(rows);
            }
            LatestPrivate { target } => {
                return match h.latest(k, &target) {
                    Ok(run) => output(run),
                    Err(Error::Missing) => Ok(Value::Null),
                    Err(e) => Err(e),
                };
            }
            Create { name } => return output(h.create_assistant(k, &name)?),
            ChooseEffort {
                target,
                expected,
                effort,
            } => return output(h.select_effort(k, &target, expected, effort)?),
            ProviderCatalog {} => return Ok(json!({"services":h.services(k)?})),
            SuggestModels { ids } => {
                return output(
                    ids.iter()
                        .map(|id| dalapp_adapters::rules::suggest(id))
                        .collect::<Vec<_>>(),
                );
            }
            ChoosePreset {
                target,
                expected,
                service,
                service_revision,
                model,
            } => {
                // A private chat may configure a saved model offline. Sending
                // still requires the installed transport. The admission gate
                // excludes service edits between this check and selection.
                if h.service_definition(k, &service)?.0 != service_revision {
                    return Err(Error::Stale);
                }
                return output(h.select_model(k, &target, expected, &service, &model)?);
            }
            ServiceDefinition { service } => {
                let (revision, entry) = h.service_definition(k, &service)?;
                return Ok(json!({"revision":revision,"definition":entry}));
            }
            Models { target } => {
                let mut view = output(h.composer(k, &target)?)?;
                // Registered revisions with a known problem, with the owner's next
                // step. Only usable ones (possibly temporarily unreachable) are offered.
                let all = h.services(k)?;
                let models = self.models()?;
                let faults: Vec<_> = all
                    .iter()
                    .filter_map(|s| {
                        let fault = models.fault(&s.id, s.revision)?;
                        Some(json!({"service":s.id,"revision":s.revision,
                            "state":fault.state(),"fault":fault}))
                    })
                    .collect();
                let services: Vec<_> = all
                    .into_iter()
                    .filter(|s| models.usable(&s.id, s.revision))
                    .collect();
                view["available"] = output(services)?;
                view["faults"] = Value::Array(faults);
                return Ok(view);
            }
            Choose {
                target,
                expected,
                service,
                model,
            } => {
                let models = self.models()?;
                if !h
                    .services(k)?
                    .iter()
                    .any(|s| s.id == service && models.usable(&s.id, s.revision))
                {
                    return Err(Error::Missing);
                }
                output(h.select_model(k, &target, expected, &service, &model)?)?
            }
            Appearance {} => return output(h.appearance(k)?),
            DisplaySettings {} => return output(h.display_settings(k)?),
            SetDisplaySettings { value } => return output(h.set_display_settings(k, value)?),
            SetNickname { name } => return output(h.set_nickname(k, &name)?),
            SetAvatar { address, staged } => {
                return output(h.set_avatar(k, &address, staged.as_deref())?);
            }
            OwnerProfile {} => return output(h.owner_profile(k)?),
            SetOwnerProfile { revision, body } => {
                return output(h.set_owner_profile(k, revision, &body)?);
            }
            Profile { target } => output(h.profile(k, &target)?)?,
            TranslateMessage { target, input } => {
                let chosen = self.selected(&target)?;
                let adapter = self
                    .models()?
                    .models
                    .get(&chosen.service)
                    .cloned()
                    .ok_or(Error::Missing)?;
                let model = (adapter.open)(self.closing.clone());
                return output(h.translate_message(
                    k,
                    &target,
                    &input,
                    &chosen,
                    adapter.revision,
                    &*model,
                    &|| self.closing.load(Ordering::Acquire),
                )?);
            }
            MediaRules { target } => {
                let (revision, rules) = h.media_rules(k, &target)?;
                return Ok(json!({"revision":revision,"rules":rules}));
            }
            SetMediaRules {
                target,
                revision,
                rules,
            } => {
                return output(h.set_media_rules(k, &target, revision, rules)?);
            }
            SetProfile { target, profile } => output(h.set_profile(k, &target, &profile)?)?,
            Send {
                target,
                request,
                text,
                base,
                file,
                selection,
                policy,
                history,
                compaction,
            } => output(h.submit_with_file(
                k,
                &Submission {
                    target,
                    request,
                    text,
                    base,
                },
                &self.models()?.installed(),
                chat::Seen {
                    selection,
                    policy,
                    history,
                    compaction: match compaction {
                        Some(choice) => Some(choice),
                        None => Some(h.compression_preference(k)?),
                    },
                },
                file.as_ref(),
            )?)?,
            OfferInput {
                target,
                run,
                token,
                input,
            } => {
                h.offer_input(k, &target, run, &token, input)?;
                return Ok(Value::Null);
            }
            CompactPrivate {
                target,
                request,
                seen,
                retry_rejected,
            } => output(h.compact_private(
                k,
                &target,
                &request,
                &seen,
                &self.models()?.installed(),
                retry_rejected,
            )?)?,
            Lookup {
                target,
                origin,
                request,
            } => {
                return output(h.lookup_private(k, &target, origin, &request)?);
            }
            Forwarders { target, after } => {
                return output(h.forwarders(k, &target, after.unwrap_or(0))?);
            }
            RevokeForwarder { target, origin } => {
                h.revoke_forwarder(k, &target, origin)?;
                return Ok(Value::Null);
            }
            Timeline {
                target,
                search,
                after,
                limit,
            } => {
                return output(h.timeline(
                    k,
                    &target,
                    search.as_deref().unwrap_or(""),
                    after.as_ref(),
                    limit,
                )?);
            }
            LocateTurn {
                target,
                seq,
                revision,
                limit,
            } => return output(h.locate_turn(k, &target, seq, revision, limit)?),
            History {
                target,
                search,
                after,
                limit,
            } => {
                return output(h.history(
                    k,
                    &target,
                    search.as_deref().unwrap_or(""),
                    after.as_ref(),
                    limit,
                )?);
            }
            DismissTurnIssue { target, run, thread, issue } => {
                return output(h.dismiss_turn_issue(k, &target, run, thread, &issue)?);
            }
            TurnProgress {
                target,
                run,
                thread,
            } => {
                let turn = h.turn_progress(k, &target, run, thread)?;
                let (progress, thought, review) = self.progress(&target, run, turn.phase)?;
                let resume_step = if thread.is_none() {
                    self.resume_step(&target, run, turn.phase)?
                } else {
                    None
                };
                let receipt = if turn.phase == Phase::Unconfirmed {
                    h.pending_receipt(k, run, None)?
                } else {
                    None
                };
                return Ok(
                    json!({"turn":turn,"progress":progress,"thought":thought,"review":review,
                    "resume_step":resume_step,"receipt":receipt}),
                );
            }
            Run { target, run } => {
                h.check_run_target(k, run, &target)?;
                let status = h.status(k, run)?;
                let (progress, thought, review) = self.progress(&target, run, status.phase)?;
                let resume_step = self.resume_step(&target, run, status.phase)?;
                return Ok(
                    json!({"run":run,"phase":status.phase,"origin":status.origin,"forwarded":status.forwarded,"question":status.question,
                    "delivery":status.delivery,"over_budget":status.over_budget,"service":status.service,"model":status.model,"usage":status.usage,
                    "progress":progress,"thought":thought,"operations":h.operations(k,run)?,"review":review,"resume_step":resume_step,
                    "input_token":h.input_token(k,&target,run)?}),
                );
            }
            CheckPrivateStep { target, run, step } => {
                h.check_private_step(k, &target, run, &step)?;
                if self.inbox.operation(&target, run)?.is_some() {
                    return Err(Error::Busy);
                }
                return Ok(Value::Null);
            }
            CommandTail {
                target,
                run,
                operation,
            } => {
                h.check_run_target(k, run, &target)?;
                let resources = self.resources();
                if resources.action(&operation)?.run != run {
                    return Err(Error::Denied);
                }
                let tail = resources.tail(&operation)?;
                return Ok(json!({"total":tail.total,"bytes":tail.bytes}));
            }
            Stop { target, run } => {
                h.check_run_target(k, run, &target)?;
                output(self.stop_run(run)?)?
            }
            Replace {
                target,
                expected,
                request,
                edit,
            } => {
                self.selected(&target)?;
                output(h.replace_question(k, &target, expected, &request, edit.as_deref())?)?
            }
            PrepareReplacement {
                target,
                expected,
                request,
                edit,
                seen,
            } => {
                return output(h.prepare_replacement(
                    k,
                    &target,
                    expected,
                    &request,
                    edit.as_deref(),
                    &seen,
                )?);
            }
            StartPrepared { target, run } => {
                self.selected(&target)?;
                h.start_prepared(k, &target, run)?;
                Value::Null
            }
            Resume { target, run, step } => {
                self.selected(&target)?;
                h.resume_model(k, &target, run, &step)?;
                Value::Null
            }
            Forget { target, root } => {
                h.forget_question(k, &target, root)?;
                Value::Null
            }
            NewTopic { target, revision } => {
                h.new_topic(k, &target, revision)?;
                Value::Null
            }
            ClearPrivate { target, revision } => {
                h.clear_private(k, &target, revision)?;
                Value::Null
            }
            Pin {
                target,
                seq,
                revision,
                pinned,
            } => {
                h.pin_history(k, &target, seq, revision, pinned)?;
                Value::Null
            }
            Approvals {} => {
                return Ok(
                    json!({"channels":h.channel_approvals(k)?,"tools":self.inbox.pending()?}),
                );
            }
            InspectReview {
                target,
                run,
                operation,
            } => {
                h.check_run_target(k, run, &target)?;
                let view = self.inbox.inspect(&target, run, &operation)?;
                let resources = self.resources();
                let file = resources.inspect_write(&view)?;
                let large_write = resources.inspect_large_write(&view)?;
                let reply = resources.inspect_private_reply(&view)?;
                let media = resources.inspect_media(&view)?;
                let approval = if view.owner_change() {
                    json!({"action":"approve_change"})
                } else if file.is_some() {
                    json!({"action":"approve_write"})
                } else if reply.is_some() {
                    json!({"action":"approve_private_reply"})
                } else if let Some(large) = &large_write {
                    json!({"action":"approve_large_write","after_sha256":large["after_sha256"],"previous_id":large["previous"]["id"]})
                } else if let Some(media) = &media {
                    match view.audience.ok_or(Error::Stale)? {
                        Audience::Private => {
                            json!({"action":"approve_private_media","parts_sha256":media["parts_sha256"]})
                        }
                        audience => {
                            json!({"action":"approve_scoped_parts","audience":audience,"parts_sha256":media["parts_sha256"]})
                        }
                    }
                } else if view.needs_content() {
                    Value::Null
                } else {
                    json!({"action":"review","approve":true})
                };
                let summary = resources.inspect_summary(&view)?;
                let source = h.status(k, run)?;
                return Ok(
                    json!({"target":view.target,"run":view.run,"operation":view.operation,"call":view.call,"file":file,
                        "large_write":large_write,"reply":reply,"private_media":media.as_ref().filter(|_|view.private),
                        "scoped_parts":media.as_ref().filter(|_|!view.private),
                        "approval":approval,"summary":summary,"forwarded_question":source.forwarded.then_some(source.question)}),
                );
            }
            ApproveChange {
                target,
                run,
                operation,
            } => {
                h.check_run_target(k, run, &target)?;
                let view = self.inbox.inspect(&target, run, &operation)?;
                self.resources().inspect_summary(&view)?;
                self.inbox
                    .decide(&target, run, &operation, Answer::AcceptChange)?;
                Value::Null
            }
            ApprovePrivateReply {
                target,
                run,
                operation,
            } => {
                let view = self.inbox.inspect(&target, run, &operation)?;
                self.resources()
                    .inspect_private_reply(&view)?
                    .ok_or(Error::Stale)?;
                self.inbox.decide(&target, run, &operation, Answer::Allow)?;
                Value::Null
            }
            ApprovePrivateMedia {
                target,
                run,
                operation,
                parts_sha256,
            } => {
                let view = self.inbox.inspect(&target, run, &operation)?;
                if !view.private || view.audience != Some(Audience::Private) {
                    return Err(Error::Denied);
                }
                let inspected = self.resources().inspect_media(&view)?.ok_or(Error::Stale)?;
                if inspected.get("parts_sha256").and_then(Value::as_str)
                    != Some(parts_sha256.as_str())
                {
                    return Err(Error::Stale);
                }
                self.inbox.decide(&target, run, &operation, Answer::Allow)?;
                Value::Null
            }
            ApproveScopedParts {
                target,
                run,
                operation,
                audience,
                parts_sha256,
            } => {
                h.check_run_target(k, run, &target)?;
                let view = self.inbox.inspect(&target, run, &operation)?;
                if audience == Audience::Private || view.audience != Some(audience) {
                    return Err(Error::Denied);
                }
                let inspected = self.resources().inspect_media(&view)?.ok_or(Error::Stale)?;
                if inspected["parts_sha256"] != parts_sha256 {
                    return Err(Error::Stale);
                }
                self.inbox.decide(&target, run, &operation, Answer::Allow)?;
                Value::Null
            }
            ApproveWrite {
                target,
                run,
                operation,
            } => {
                // Unlike a full owner review, the panel identifies the destination
                // by its visible name. Resolve the same immutable operation again:
                // another window may have added a lookalike since inspection.
                let view = self.inbox.inspect(&target, run, &operation)?;
                self.resources().inspect_write(&view)?.ok_or(Error::Stale)?;
                self.inbox.decide(&target, run, &operation, Answer::Allow)?;
                Value::Null
            }
            ApproveLargeWrite {
                target,
                run,
                operation,
                after_sha256,
                previous_id,
            } => {
                let view = self.inbox.inspect(&target, run, &operation)?;
                let inspected = self
                    .resources()
                    .inspect_large_write(&view)?
                    .ok_or(Error::Stale)?;
                let actual_after = inspected.get("after_sha256").and_then(Value::as_str);
                let actual_prev = inspected
                    .get("previous")
                    .and_then(|p| p.get("id"))
                    .and_then(Value::as_str);
                if actual_after != Some(after_sha256.as_str())
                    || actual_prev != previous_id.as_deref()
                {
                    return Err(Error::Stale);
                }
                self.inbox.decide(&target, run, &operation, Answer::Allow)?;
                Value::Null
            }
            ReadReviewWrite {
                target,
                run,
                operation,
                side,
                offset,
                limit,
            } => {
                h.check_run_target(k, run, &target)?;
                let view = self.inbox.inspect(&target, run, &operation)?;
                return output(
                    self.resources()
                        .inspect_write_chunk(&view, side, offset, limit)?,
                );
            }
            ReadReviewReply {
                target,
                run,
                operation,
                position,
                offset,
                limit,
            } => {
                h.check_run_target(k, run, &target)?;
                let view = self.inbox.inspect(&target, run, &operation)?;
                return output(
                    self.resources()
                        .inspect_reply_chunk(&view, position, offset, limit)?,
                );
            }
            Decide {
                target,
                ticket,
                approve,
            } => {
                h.check_run_target(k, ticket.run, &target)?;
                output(h.decide_channel(k, &ticket, approve)?)?
            }
            Review {
                target,
                run,
                operation,
                approve,
            } => {
                h.check_run_target(k, run, &target)?;
                let answer = if approve {
                    // A delivery has its own recipient and content review.
                    if self.inbox.inspect(&target, run, &operation)?.delivery() {
                        return Err(Error::Denied);
                    }
                    Answer::Allow
                } else {
                    Answer::Refuse
                };
                self.inbox.decide(&target, run, &operation, answer)?;
                Value::Null
            }
            Released {
                target,
                run,
                audience,
            } => return output(self.resources().reply(&target, run, audience)?),
            Download {
                target,
                reply,
                position,
                offset,
            } => return output(self.resources().chunk(&target, &reply, position, offset)?),
            Withdraw { target, run } => {
                h.check_run_target(k, run, &target)?;
                self.resources().withdraw(run)?;
                Value::Null
            }
            Reconcile {
                target,
                run,
                operation,
                receipt,
            } => {
                h.check_run_target(k, run, &target)?;
                h.reconcile_operation(k, run, &operation, &receipt)?;
                Value::Null
            }
            EndUnconfirmedModel {
                target,
                run,
                operation,
            } => {
                h.check_run_target(k, run, &target)?;
                h.end_unconfirmed_model(k, run, &operation)?;
                Value::Null
            }
            Notices { foreground } => return output(h.pending_notices(k, foreground)?),
            AcknowledgeNotices {
                foreground,
                handled,
            } => {
                return output(h.acknowledge_notices(k, foreground, &handled)?);
            }
            ReplyToNotice { notice, text } => {
                output(h.reply_to_notice(k, &notice, text, &self.models()?.installed())?)?
            }
            TaskSignals { foreground } => {
                let mut signals = h.task_signals(k, foreground)?;
                if let Some(due) = h
                    .wake_plans(k, &self.models()?.installed(), 1)?
                    .first()
                    .and_then(|p| p.due)
                {
                    signals.next = Some(signals.next.map_or(due, |timer| timer.min(due)));
                }
                return output(signals);
            }
            ShownTaskAlerts { foreground, shown } => {
                return output(h.shown_task_alerts(k, foreground, &shown)?);
            }
            TaskEntry { link } => {
                let item = h.task_entry(k, link)?;
                let active = item.active;
                let mut result = self.task_page(
                    channels::TaskPage {
                        entries: vec![item],
                        more: None,
                    },
                    active,
                )?;
                return Ok(result["entries"][0].take());
            }
            TaskTranscript { run } => return output(h.task_transcript(k, run)?),
            TaskOptions {} => {
                let models = self.models()?;
                let services = h
                    .services(k)?
                    .into_iter()
                    .filter(|s| models.usable(&s.id, s.revision))
                    .collect::<Vec<_>>();
                let mut people = Vec::new();
                for row in h.inbox(k)?.into_iter().filter(|r| r.room.is_none()) {
                    let target = Target {
                        home: self.id.clone(),
                        assistant: row.address,
                    };
                    let selected = h.composer(k, &target)?;
                    let modes = match selected.mode {
                        channels::ApprovalMode::Ask => vec![channels::ApprovalMode::Ask],
                        channels::ApprovalMode::Automatic => vec![
                            channels::ApprovalMode::Ask,
                            channels::ApprovalMode::Automatic,
                        ],
                    };
                    let spaces: Vec<_> = self
                        .resources()
                        .project_permissions(&target)?
                        .into_iter()
                        .map(dalapp_kernel::resources::TaskSpace::from)
                        .collect();
                    people.push(json!({"target":target,"name":row.name,"policy":selected.policy,"modes":modes,
                        "personal":dalapp_kernel::resources::TaskSpace::personal(&spaces),"workspaces":spaces}));
                }
                return Ok(
                    json!({"people":people,"services":services,"title_limit":channels::MAX_TITLE,
                    "instruction_limit":channels::MAX_INSTRUCTION,"min_minutes":channels::MIN_INTERVAL_MS/60000}),
                );
            }
            SavePlan { edit } => {
                if let channels::Assignment::Assistant {
                    service,
                    service_revision,
                    ..
                } = &edit.assignment
                    && !self.models()?.usable(service, *service_revision)
                {
                    return Err(Error::Missing);
                }
                output(h.save_plan(k, &edit, &*self.ports.zones, pump::now()?)?)?
            }
            Calendars { after, limit } => {
                return output(h.calendars(
                    k,
                    after.unwrap_or(0),
                    limit,
                    &*self.ports.zones,
                    pump::now()?,
                )?);
            }
            TaskEntries {
                active,
                before,
                limit,
            } => {
                let page = h.task_entries(k, active, before, limit)?;
                return self.task_page(page, active);
            }
            ChangeTimer { stamp, change } => {
                output(h.change_timer(k, &stamp, change, &*self.ports.zones, pump::now()?)?)?
            }
            Schedule { target, spec } => {
                self.selected(&target)?;
                output(h.schedule(k, &target, &spec, &*self.ports.zones, pump::now()?)?)?
            }
            ScheduleWithModel {
                target,
                spec,
                service,
                service_revision,
                model,
            } => {
                // Service replacement takes the exclusive admission gate. Use the
                // revision the owner saw, independent of any concurrent chat choice.
                if !self.models()?.usable(&service, service_revision) {
                    return Err(Error::Missing);
                }
                output(h.schedule_model(
                    k,
                    &target,
                    &spec,
                    Some((&service, &model)),
                    &*self.ports.zones,
                    pump::now()?,
                )?)?
            }
            Plan { id } => return output(h.plan(k, id)?),
            Plans { after, limit } => return output(h.plans(k, after.unwrap_or(0), limit)?),
            PlanRuns { id, before, limit } => return output(h.plan_runs(k, id, before, limit)?),
            Pause { id, revision } => output(h.pause_plan(k, &self.plan_at(id, revision)?)?)?,
            ResumePlan { id, revision } => {
                let plan = self.plan_at(id, revision)?;
                let service = h
                    .services(k)?
                    .into_iter()
                    .find(|s| s.id == plan.service && s.models.iter().any(|m| m.name == plan.model))
                    .ok_or(Error::Missing)?;
                if !self.models()?.usable(&service.id, service.revision) {
                    return Err(Error::Missing);
                }
                output(h.confirm_plan(k, &plan, &*self.ports.zones, pump::now()?)?)?
            }
            ResumePlanWithModel {
                id,
                revision,
                service,
                service_revision,
                model,
            } => {
                if !self.models()?.usable(&service, service_revision) {
                    return Err(Error::Missing);
                }
                output(h.resume_plan(
                    k,
                    &self.plan_at(id, revision)?,
                    Some((&service, &model, service_revision)),
                    &*self.ports.zones,
                    pump::now()?,
                )?)?
            }
            Reschedule {
                id,
                revision,
                timing,
            } => output(h.reschedule_plan(
                k,
                &self.plan_at(id, revision)?,
                &timing,
                &*self.ports.zones,
                pump::now()?,
            )?)?,
            RunPlan {
                id,
                revision,
                request,
            } => output(h.run_plan_now(k, &self.plan_at(id, revision)?, &request)?)?,
            DeletePlan { id, revision } => {
                h.delete_plan(k, &self.plan_at(id, revision)?)?;
                Value::Null
            }
            Task { run } => return output(h.task_log(k, run)?),
            SuspendTask { target, run } => {
                h.check_run_target(k, run, &target)?;
                if let Some(slot) = self.live.lock().map_err(|_| Error::Poisoned)?.get(&run) {
                    slot.request_yield();
                    return Ok(json!({"yielding": true}));
                }
                return Ok(json!({"yielding": false, "cursor": h.suspend_task(k, run)?}));
            }
            ResumeTask { cursor } => output(h.resume_task(k, &cursor)?)?,
            Group { room } => return output(h.group(k, room)?),
            PairedGroup {
                request,
                title,
                announcement,
                members,
            } => {
                return output(h.paired_group(k, &request, &title, &announcement, &members)?);
            }
            CreateGroup {
                title,
                announcement,
                members,
                moderated,
            } => {
                return output(h.edit_group(
                    k,
                    None,
                    &title,
                    announcement.as_deref().unwrap_or_default(),
                    &members,
                    moderated,
                )?);
            }
            SendGroup {
                room,
                revision,
                input,
            } => {
                let group = self.group_at(room, revision)?;
                for member in &input.mentions {
                    self.selected(member)?;
                }
                output(h.send_group(k, &group, &input)?)?
            }
            GroupAttachment {
                room,
                post,
                id,
                offset,
            } => return output(h.group_attachment(k, room, post, &id, offset)?),
            GroupUsage {
                room,
                revision,
                details,
                draft,
            } => {
                return output(h.group_usage(
                    k,
                    &self.group_at(room, revision)?,
                    details,
                    draft,
                    &self.context_meter(),
                )?);
            }
            CompactGroup {
                room,
                revision,
                target,
                request,
                seen,
            } => output(h.compact_group(
                k,
                &self.group_at(room, revision)?,
                &target,
                &request,
                &seen,
                &self.models()?.installed(),
            )?)?,
            GroupActivity { room } => {
                let activity = h.group_activity(k, room)?;
                let running = !activity.waiting.is_empty()
                    || activity
                        .active
                        .iter()
                        .any(|item| item.phase != Phase::Unconfirmed);
                let editable = activity.waiting.is_empty() && activity.active.is_empty();
                let mut active = vec![];
                let tools = self.inbox.pending()?;
                let approvals = h.channel_approvals(k)?;
                for channels::MemberActivity {
                    assistant,
                    run,
                    phase,
                    question,
                    compacting,
                } in activity.active
                {
                    let ticket = approvals.iter().find(|a| a.ticket.run == run);
                    let tool = tools.iter().find(|item| item["run"] == run);
                    let receipt = if phase == Phase::Unconfirmed {
                        h.pending_receipt(k, run, Some(&question))?
                    } else {
                        None
                    };
                    active.push(json!({"assistant":assistant,"run":run,"replying":phase != Phase::Unconfirmed && !compacting,
                        "compacting":compacting,"review":ticket,"tool":tool,"receipt":receipt}));
                }
                let recovery = activity.recoverable.iter().map(|item| {
                    let ticket = approvals.iter().find(|a| a.ticket.run == item.run);
                    json!({"assistant":item.assistant,"run":item.run,"question":item.question,"review":ticket})
                }).collect::<Vec<_>>();
                return output(
                    json!({"active":active,"waiting":activity.waiting,"recoverable":recovery,"running":running,"editable":editable}),
                );
            }
            Post {
                room,
                revision,
                request,
                body,
                mentions,
            } => {
                let group = h.group(k, room)?;
                if group.revision != revision {
                    return Err(Error::Stale);
                }
                let post = h.post_to_group(k, &group, &request, &body, &mentions)?;
                output(post)?
            }
            Posts {
                room,
                before,
                search,
                limit,
            } => {
                return output(h.group_page(
                    k,
                    &h.group(k, room)?,
                    before,
                    search.as_deref().unwrap_or_default(),
                    limit.unwrap_or(32),
                )?);
            }
            Mention {
                room,
                revision,
                post,
                target,
            } => {
                let group = h.group(k, room)?;
                if group.revision != revision {
                    return Err(Error::Stale);
                }
                self.selected(&target)?;
                output(h.claim_mention(k, &group, post, &target)?)?
            }
            Return { target, receipt } => return output(h.handoff(k, &target, receipt)?),
            Groups { after, limit } => return output(h.groups(k, after.unwrap_or(0), limit)?),
            UpdateGroup {
                room,
                revision,
                title,
                announcement,
                members,
                moderated,
            } => {
                let group = self.group_at(room, revision)?;
                let group = h.edit_group(
                    k,
                    Some(&group),
                    &title,
                    announcement.as_deref().unwrap_or(&group.announcement),
                    &members,
                    moderated,
                )?;
                self.interrupt_stopping()?;
                output(group)?
            }
            GroupWork {
                room,
                revision,
                member,
            } => return output(h.group_work(k, &self.group_at(room, revision)?, &member)?),
            StopGroup { room, revision } => {
                h.stop_group(k, &self.group_at(room, revision)?)?;
                self.interrupt_stopping()?;
                Value::Null
            }
            ClearGroup { room, revision } => {
                h.erase_group(k, &self.group_at(room, revision)?, false)?;
                Value::Null
            }
            DeleteGroup { room, revision } => {
                h.delete_group(k, &self.group_at(room, revision)?)?;
                Value::Null
            }
            RecoverGroupFiles { target, run } => {
                h.check_run_target(k, run, &target)?;
                h.prepare_group_recovery(k, run)?;
                Value::Null
            }
            Handoffs { target, source } => return output(h.handoffs(k, &target, source)?),
            DelegationPanel { target, source } => {
                return output(h.delegation_panel(k, &target, source)?);
            }
            Followup { target, source } => return output(h.followup(k, &target, source)?),
            CancelFollowups { target } => return output(h.cancel_followups(k, &target)?),
            RevokeHandoff { target, receipt } => {
                h.revoke_handoff(k, &target, receipt)?;
                self.interrupt_stopping()?;
                Value::Null
            }
            DeleteHandoffs { target, source } => {
                h.handoffs(k, &target, source)?;
                h.delete_handoffs(k, source)?;
                Value::Null
            }
            SetChannelMode {
                target,
                policy,
                mode,
            } => {
                h.set_channel_mode(k, &target, policy, mode)?;
                Value::Null
            }
            Project {
                target,
                name,
                shared,
                access,
            } => {
                let r = self.resources();
                let item = r.create(Kind::Project, (!shared).then_some(&target), &name, "")?;
                let level = access.unwrap_or(Access::Write);
                if shared || level != Access::Write {
                    r.grant(&target, &item.id, level)?;
                }
                return output(item);
            }
            ProjectPermissions { target } => {
                return output(self.resources().project_permissions(&target)?);
            }
            SystemDocuments { operation } => return self.resources().system_documents(operation),
            Workspace { space, operation } => return self.resources().workspace(&space, operation),
            SetProjectAccess {
                target,
                project,
                access,
            } => {
                let item = self.resources().item(&project)?;
                if item.kind != Kind::Project {
                    return Err(Error::Invalid);
                }
                return output(self.resources().grant(&target, &project, access)?);
            }
            EnableOffice { target, name } => {
                let r = self.resources();
                return output(r.enable_office(&target, &name, super::OFFICE)?);
            }
            EnableMedia { target, name } => {
                return output(self.resources().create(
                    Kind::Vision,
                    Some(&target),
                    &name,
                    super::MEDIA,
                )?);
            }
            Resources {
                target,
                kind,
                query,
            } => {
                return output(self.resources().search(&target, kind, &query)?);
            }
            RevokeResource { target, id } => {
                return output(self.resources().grant(&target, &id, Access::None)?);
            }
            Projects { target, query } => {
                return output(self.resources().search(&target, Kind::Project, &query)?);
            }
            ProjectFiles {
                target,
                project,
                query,
            } => {
                return output(self.resources().project_files(&target, &project, &query)?);
            }
            WrittenFiles { target, run } => {
                h.check_run_target(k, run, &target)?;
                return output(self.resources().written_files(&target, run)?);
            }
            WrittenChunk {
                target,
                run,
                version,
                offset,
            } => {
                return output(
                    self.resources()
                        .written_chunk(&target, run, &version, offset)?,
                );
            }
            FileHead { project, name } => return output(self.resources().head(&project, &name)?),
            Skills { target, thread } => {
                return output(self.resources().skills(target.as_ref(), thread)?);
            }
            Skill { source } => return output(self.resources().skill(&source)?),
            SkillIdentifier { name, custom } => {
                let (id, valid) = self
                    .resources()
                    .skill_identifier(&name, custom.as_deref())?;
                return Ok(json!({"id":id,"valid":valid}));
            }
            ImportSkill { filename, markdown } => {
                return output(self.resources().import_skill(&filename, &markdown)?);
            }
            SaveSkill { source, draft } => {
                return output(self.resources().save_skill(source.as_ref(), &draft)?);
            }
            EnableSkill { source, enabled } => {
                return output(self.resources().enable_skill(&source, enabled)?);
            }
            DeleteSkill { source } => return output(self.resources().delete_skill(&source)?),
            Memories { book, query, after } => {
                return output(self.resources().memories(&book, &query, after)?);
            }
            Memory { book, key } => return output(self.resources().memory(&book, &key)?),
            SaveMemory { book, edit } => {
                return output(self.resources().save_memory(&book, &edit)?);
            }
            DeleteMemory { book, key } => {
                return output(self.resources().delete_memory(&book, &key)?);
            }
            Remember { target, name, body } => {
                return output(self.resources().create(
                    Kind::Memory,
                    Some(&target),
                    &name,
                    &body,
                )?);
            }
            MemoryChanges { target, before } => {
                return output(h.memory_changes(k, &target, before)?);
            }
            MemoryChange { target, id } => return output(h.memory_change(k, &target, id)?),
            UndoMemory { target, id } => {
                h.undo_memory(k, &target, id)?;
                Value::Null
            }
            RetryMemory { target, through } => {
                h.retry_memory(k, &target, through)?;
                Value::Null
            }
            Recall { target, query } => {
                return output(self.resources().search(&target, Kind::Memory, &query)?);
            }
            RemoveResource { id, revision } => {
                self.resources().delete(&id, revision)?;
                Value::Null
            }
            CreateEntry {
                target,
                kind,
                shared,
                name,
                body,
            } => {
                if !matches!(kind, Kind::Memory | Kind::Skill) {
                    return Err(Error::Invalid);
                }
                let r = self.resources();
                let item = r.create(kind, (!shared).then_some(&target), &name, &body)?;
                if shared {
                    r.grant(&target, &item.id, Access::Write)?;
                }
                return output(item);
            }
            Entries {
                target,
                kind,
                query,
            } => {
                if !matches!(kind, Kind::Memory | Kind::Skill) {
                    return Err(Error::Invalid);
                }
                return output(self.resources().search(&target, kind, &query)?);
            }
            Entry { target, id } => return output(self.resources().entry(&target, &id)?),
            UpdateEntry {
                id,
                revision,
                name,
                body,
            } => return output(self.resources().update(&id, revision, &name, &body)?),
            GrantEntry { target, id, access } => {
                return output(self.resources().grant(&target, &id, access)?);
            }
            FindFiles {
                target,
                project,
                pattern,
                offset,
                limit,
            } => {
                return output(
                    self.resources()
                        .find_files(&target, &project, &pattern, offset, limit)?,
                );
            }
            SearchFiles {
                target,
                project,
                text,
                prefix,
                offset,
                limit,
            } => {
                return output(
                    self.resources()
                        .search_files(&target, &project, &text, &prefix, offset, limit)?,
                );
            }
            RemoveFile {
                project,
                path,
                base,
            } => return output(self.resources().remove_file(&project, &path, &base)?),
            PrepareImport {
                target,
                project,
                name,
                base,
            } => {
                return output(self.resources().prepare_import(
                    &target,
                    &project,
                    &name,
                    base.as_deref(),
                )?);
            }
            Receive { block } => return self.receive(block),
            NewUpload { choice, bytes } => {
                return output(self.resources().import(&choice, &bytes)?);
            }
            UploadText { choice, text } => {
                if text.len() > dalapp_kernel::resources::PREVIEW_BYTES {
                    return Err(Error::Budget);
                }
                return output(self.resources().import(&choice, text.as_bytes())?);
            }
            DocumentChunk {
                target,
                version,
                offset,
            } => return output(h.chunk(k, &target, &version, offset)?),
        };
        self.signal()?;
        Ok(result)
    }
}
