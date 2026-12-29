//! Owner-only in-process commands. Peers and browser sessions must never be
//! allowed to submit this envelope directly. OS handles, clock and keys are not
//! deserializable fields. Human messages are not part of this protocol.
use super::{Core, Resident, pump};
use dalapp_kernel::{
    Error, Phase, Result, Submission, Target, Ticket, Version,
    channels::{self, Schedule},
    chat,
    resources::{Access, Audience, Kind, Reply},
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
#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum Intent {
    Identify {},
    Outbox {
        address: String,
        change: dalapp_kernel::outbox::Change,
    },
    Agent {
        target: Target,
        address: String,
        run: String,
        event: dalapp_kernel::chat::agent::Action,
    },
    Jobs {
        target: Target,
        command: dalapp_kernel::jobs::Command,
    },
    Shutdown {},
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
        /// The model selection revision shown when the owner pressed send.
        selection: i64,
        /// Execution policy revision (writable + approval mode) seen in the composer.
        policy: i64,
        /// History epoch seen in the composer; stale fails closed.
        history: i64,
    },
    PreviewCompression {
        target: Target,
        keep: usize,
    },
    ApplyCompression {
        plan: chat::Compression,
        summary: String,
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
    History {
        target: Target,
        search: Option<String>,
        after: Option<chat::Cursor>,
        limit: usize,
    },
    LatestPrivate {
        target: Target,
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
    Versions {
        target: Target,
        root: i64,
    },
    Activate {
        target: Target,
        expected: i64,
        version: i64,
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
        members: Vec<Target>,
        moderated: bool,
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
    Remember {
        target: Target,
        name: String,
        body: String,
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
    DocumentChunk {
        target: Target,
        version: Version,
        offset: usize,
    },
}
impl Resident {
    pub fn exchange(&self, bytes: &[u8]) -> Vec<u8> {
        if bytes.len() > 1 << 20 {
            return Response::Error(Code::Budget).encode();
        }
        match serde_json::from_slice::<Envelope>(bytes) {
            Ok(request) => self.accept(request),
            Err(_) => Response::Error(Code::Invalid),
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
    fn handle(&self, intent: Intent) -> Result<Value> {
        use Intent::*;
        let (h, k) = (&self.home, &self.owner);
        // Reading must not drive the scheduler. Only writes which can create
        // work or free a lane need to wake it.
        let result = match intent {
            Identify {} => return Ok(json!({"home":self.id,"protocol":PROTOCOL})),
            Shutdown {} => return Err(Error::Denied),
            Outbox { address, change } => return output(h.outbox(k, &address, change)?),
            Agent {
                target,
                address,
                run,
                event,
            } => return h.agent(k, &target, &address, &run, event),
            Jobs { target, command } => return h.jobs(k, &target, command),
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
                let (revision, selected) = h.model_selection(k, &target)?;
                let (policy, writable, history_epoch) = h.chat_preconditions(k, &target)?;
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
                return Ok(
                    json!({"revision":revision,"selected":selected,"available":services,
                    "faults":faults,"policy":policy,"writable":writable,"history_epoch":history_epoch}),
                );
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
            Profile { target } => output(h.profile(k, &target)?)?,
            SetProfile { target, profile } => output(h.set_profile(k, &target, &profile)?)?,
            Send {
                target,
                request,
                text,
                base,
                selection,
                policy,
                history,
            } => output(h.submit_chat_checked(
                k,
                &Submission {
                    target,
                    request,
                    text,
                    base,
                },
                &self.models()?.installed(),
                selection,
                policy,
                history,
            )?)?,
            PreviewCompression { target, keep } => {
                return output(h.compression_preview(k, &target, keep)?);
            }
            ApplyCompression { plan, summary } => {
                h.apply_compression(k, &plan, &summary)?;
                return Ok(Value::Null);
            }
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
            Run { target, run } => {
                h.check_run_target(k, run, &target)?;
                let status = h.status(k, run)?;
                let (progress, thought) = if status.phase == Phase::Requesting {
                    let live = self.live.lock().map_err(|_| Error::Poisoned)?;
                    let entry = live.get(&run);
                    (
                        output(entry)?,
                        entry.and_then(|l| l.thought().map(str::to_owned)),
                    )
                } else {
                    (Value::Null, None)
                };
                let review = if status.phase == Phase::Requesting {
                    self.inbox.operation(&target, run)?
                } else {
                    None
                };
                let resume_step = if status.phase == Phase::Failed {
                    match self.selected(&target) {
                        Ok(_) => h.resume_step(k, &target, run)?,
                        Err(Error::Missing) => None,
                        Err(error) => return Err(error),
                    }
                } else {
                    None
                };
                return Ok(
                    json!({"run":run,"phase":status.phase,"origin":status.origin,"forwarded":status.forwarded,"question":status.question,
                    "delivery":status.delivery,"over_budget":status.over_budget,"service":status.service,"model":status.model,"usage":status.usage,
                    "progress":progress,"thought":thought,"operations":h.operations(k,run)?,"review":review,"resume_step":resume_step}),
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
            Versions { target, root } => return output(h.answer_versions(k, &target, root)?),
            Activate {
                target,
                expected,
                version,
            } => {
                h.choose_answer(k, &target, expected, version)?;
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
                let private_media = resources.inspect_private_media(&view)?;
                let summary = resources.inspect_summary(&view)?;
                let source = h.status(k, run)?;
                return Ok(
                    json!({"target":view.target,"run":view.run,"operation":view.operation,"file":file,
                        "large_write":large_write,"reply":reply,"private_media":private_media,
                        "summary":summary,"forwarded_question":source.forwarded.then_some(source.question)}),
                );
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
                self.inbox.decide(&target, run, &operation, true)?;
                Value::Null
            }
            ApprovePrivateMedia {
                target,
                run,
                operation,
                parts_sha256,
            } => {
                let view = self.inbox.inspect(&target, run, &operation)?;
                let inspected = self
                    .resources()
                    .inspect_private_media(&view)?
                    .ok_or(Error::Stale)?;
                if inspected.get("parts_sha256").and_then(Value::as_str)
                    != Some(parts_sha256.as_str())
                {
                    return Err(Error::Stale);
                }
                self.inbox.decide(&target, run, &operation, true)?;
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
                self.inbox.decide(&target, run, &operation, true)?;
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
                self.inbox.decide(&target, run, &operation, true)?;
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
                self.inbox.decide(&target, run, &operation, approve)?;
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
            CreateGroup {
                title,
                members,
                moderated,
            } => return output(h.create_group(k, &title, &members, moderated)?),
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
            Posts { room } => return output(h.group_posts(k, &h.group(k, room)?)?),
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
                members,
                moderated,
            } => {
                let group = self.group_at(room, revision)?;
                let group = h.update_group(k, &group, &title, &members, moderated)?;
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
            SetChannelMode { target, mode } => {
                h.set_channel_mode(k, &target, mode)?;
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
            Remember { target, name, body } => {
                return output(self.resources().create(
                    Kind::Memory,
                    Some(&target),
                    &name,
                    &body,
                )?);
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
            NewUpload { choice, bytes } => {
                return output(self.resources().import(&choice, &bytes)?);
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
