//! One resident per home. Clients submit intents and read facts; they never
//! supply execution backends, credentials, destinations, or dispatch callbacks.
#![forbid(unsafe_code)]

mod api;
mod approvals;
mod connect;
pub mod desktop_link;
pub mod dialog;
pub mod generated;
pub mod management;
pub use connect::{
    Auth, Connection, Dispatch, Http, HttpBody, HttpRequest, Saved, Setting, configure,
    discover_models, public_ip,
};
mod forward;
pub use forward::{FORWARD_LIMIT, ForwardMessage};
mod pump;
mod releases;
mod stream;
mod tools;
mod transfer;
mod zones;
pub use api::TaskDraft;
pub use api::{
    Code, CommissionView, ContactRow, Envelope, Intent, ModelChoices, PROTOCOL, Response,
    ServiceCatalog, ServiceEntry,
};
use approvals::Inbox;
pub use dalapp_adapters::formats::{document_preview, document_text};
pub use dalapp_adapters::image::{Engine as ImageEngine, Profile as ImageProfile};
pub use dalapp_adapters::mcp::{Exchange as McpExchange, Mcp};
pub use dalapp_adapters::search::extract_text as web_text;
use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    channels::Zones,
    chat::{ChatModel, Selection},
    resources::{FileVersion, ResourceHost, Resources},
};
use std::{
    collections::BTreeMap,
    path::Path,
    sync::{
        Arc, Mutex, RwLock,
        atomic::{AtomicBool, Ordering},
        mpsc::{SyncSender, TrySendError, sync_channel},
    },
    thread::{Builder, JoinHandle},
};
pub use stream::{Protocol, Upload};
pub use tools::sources::{McpSource, SourceIssue, mcp_sources};
pub use tools::{RetrievalDoc, SavedTool, ToolBinding, ToolConfig, ToolHost};
pub use transfer::{Block, ReceiveReceipt};
pub use zones::{FixedZones, TzifZones};

/// A trusted platform installs an adapter for ONE administratively registered
/// service revision. Opening the home never changes or reactivates its settings.
type Model = Arc<dyn ChatModel + Send + Sync>;
struct Binding {
    revision: i64,
    open: Box<dyn Fn(Arc<AtomicBool>) -> Model + Send + Sync>,
    vision: Option<String>,
    preset_vision: bool,
}
const OFFICE: &str = "local_office";
const MEDIA: &str = "local_media";
struct Unavailable;
impl ResourceHost for Unavailable {}

/// Why a registered service revision cannot be used right now. `State` is the
/// owner's next step; the fault is the locatable reason within that step.
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Fault {
    /// Registered, but this host holds no connection for it.
    Unconfigured,
    /// The saved connection belongs to another revision of the service.
    Outdated,
    /// The saved connection cannot be read or is malformed.
    Unreadable,
    /// The provider refused the saved credential.
    Rejected,
    /// The provider could not be reached or refused for capacity, before any effect.
    Unreachable,
    /// This platform build has no transport for the configured address.
    NoTransport,
}
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Deserialize, serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    /// Set up a connection for this service.
    Unconfigured,
    /// Fix or replace the saved connection; new requests are refused meanwhile.
    Invalid,
    /// Nothing to change; a later request may succeed.
    Unavailable,
}
impl Fault {
    pub fn state(self) -> State {
        match self {
            Self::Unconfigured => State::Unconfigured,
            Self::Outdated | Self::Unreadable | Self::Rejected => State::Invalid,
            Self::Unreachable | Self::NoTransport => State::Unavailable,
        }
    }
}

/// Per-process service health. Startup assembly records why a revision was not
/// installed; installed transports report runtime refusals and recoveries.
/// Never persisted: every start re-derives it from the home and the host's store.
#[derive(Clone, Default)]
pub struct Health(Arc<Mutex<BTreeMap<String, (i64, Fault)>>>);
impl Health {
    pub fn report(&self, service: &str, revision: i64, fault: Option<Fault>) {
        let mut map = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if map.get(service).is_some_and(|(r, _)| *r > revision) {
            return;
        }
        match fault {
            Some(fault) => {
                map.insert(service.into(), (revision, fault));
            }
            // A success clears a transient fault only; a rejected credential
            // stays until the owner saves a new revision.
            None => {
                if map
                    .get(service)
                    .is_some_and(|(r, f)| *r == revision && f.state() == State::Unavailable)
                {
                    map.remove(service);
                }
            }
        }
    }
    fn fault(&self, service: &str, revision: i64) -> Option<Fault> {
        let map = self.0.lock().unwrap_or_else(|e| e.into_inner());
        map.get(service)
            .filter(|(r, _)| *r == revision)
            .map(|(_, f)| *f)
    }
}

#[derive(Default)]
struct Models {
    models: BTreeMap<String, Arc<Binding>>,
    health: Health,
}

enum ResourcePort {
    Platform(Box<dyn ResourceHost + Send>),
    Editable(ToolHost),
}
impl ResourcePort {
    fn host(&self) -> &dyn ResourceHost {
        match self {
            Self::Platform(host) => host.as_ref(),
            Self::Editable(host) => host,
        }
    }
}

pub struct Ports {
    jobs: Option<Arc<dyn dalapp_kernel::channels::RemoteJobs>>,
    registry: RwLock<Models>,
    resources: ResourcePort,
    place: Option<String>,
    zones: Box<dyn Zones + Send + Sync>,
    public_http: Option<Arc<dyn Http>>,
    retry: Option<Vec<std::time::Duration>>,
}
impl Default for Ports {
    fn default() -> Self {
        Self {
            jobs: None,
            registry: RwLock::default(),
            resources: ResourcePort::Platform(Box::new(Unavailable)),
            place: None,
            zones: Box::new(FixedZones),
            public_http: None,
            retry: None,
        }
    }
}
impl Ports {
    pub fn with_remote_jobs(mut self, jobs: Arc<dyn dalapp_kernel::channels::RemoteJobs>) -> Self {
        self.jobs = Some(jobs);
        self
    }
    /// Waits before automatic retries of a model step the service confirmed it
    /// did not perform. Without this the kernel waits 1, 2 and 4 seconds.
    pub fn with_retry_delays(mut self, delays: Vec<std::time::Duration>) -> Self {
        self.retry = Some(delays);
        self
    }
    pub fn with_public_http(mut self, http: Arc<dyn Http>) -> Self {
        self.public_http = Some(http);
        self
    }
    pub fn with_resources(mut self, resources: impl ResourceHost + Send + 'static) -> Self {
        self.resources = ResourcePort::Platform(Box::new(resources));
        self
    }
    pub fn with_editable_tools(mut self, tools: ToolHost) -> Self {
        self.resources = ResourcePort::Editable(tools);
        self
    }
    /// The zone database for plan calendars, e.g. `TzifZones` over the
    /// platform's zoneinfo directory. Without it only fixed-offset zones work.
    pub fn with_zones(mut self, zones: impl Zones + Send + Sync + 'static) -> Self {
        self.zones = Box::new(zones);
        self
    }
    /// The device this resident runs on, as the model should understand it
    /// (for example "the owner's Android phone"). The platform host decides it.
    pub fn with_place(mut self, place: impl Into<String>) -> Self {
        self.place = Some(place.into());
        self
    }
    pub fn bind(
        &mut self,
        service: &str,
        revision: i64,
        adapter: impl ChatModel + Send + Sync + 'static,
        vision: Option<String>,
    ) -> Result<()> {
        let adapter: Model = Arc::new(adapter);
        self.factory(service, revision, vision, move |_| adapter.clone())
    }
    fn factory(
        &mut self,
        service: &str,
        revision: i64,
        vision: Option<String>,
        open: impl Fn(Arc<AtomicBool>) -> Model + Send + Sync + 'static,
    ) -> Result<()> {
        if service.is_empty() || revision < 1 {
            return Err(Error::Invalid);
        }
        let registry = self.registry.get_mut().map_err(|_| Error::Poisoned)?;
        if registry.models.contains_key(service) {
            return Err(Error::Conflict);
        }
        registry.models.insert(
            service.into(),
            Arc::new(Binding {
                revision,
                open: Box::new(open),
                vision,
                preset_vision: false,
            }),
        );
        Ok(())
    }
    fn enable_preset_vision(&mut self, service: &str) {
        if let Some(binding) = self
            .registry
            .get_mut()
            .expect("exclusive assembly")
            .models
            .get_mut(service)
            .and_then(Arc::get_mut)
        {
            binding.preset_vision = true;
        }
    }
    /// The shared handle installed transports use to report runtime health.
    pub fn health(&self) -> Health {
        self.registry
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .health
            .clone()
    }
    /// Startup assembly: this registered revision was deliberately not installed.
    pub fn refuse(&mut self, service: &str, revision: i64, fault: Fault) {
        self.health().report(service, revision, Some(fault));
    }
}
impl Models {
    fn installed(&self) -> Vec<(&str, i64)> {
        self.models
            .iter()
            .filter(|(id, b)| self.usable(id, b.revision))
            .map(|(id, b)| (id.as_str(), b.revision))
            .collect()
    }
    /// Installed and not known to be misconfigured. A temporarily unreachable
    /// service stays usable; its next request decides.
    fn usable(&self, service: &str, revision: i64) -> bool {
        self.models
            .get(service)
            .is_some_and(|b| b.revision == revision)
            && self
                .health
                .fault(service, revision)
                .is_none_or(|f| f.state() != State::Invalid)
    }
    /// What the owner should do about a registered revision, if anything.
    fn fault(&self, service: &str, revision: i64) -> Option<Fault> {
        match self.health.fault(service, revision) {
            Some(fault) => Some(fault),
            None if self
                .models
                .get(service)
                .is_some_and(|b| b.revision == revision) =>
            {
                None
            }
            None => Some(Fault::Unconfigured),
        }
    }
}

struct Core {
    home: Home,
    owner: Credential,
    id: String,
    ports: Ports,
    inbox: Inbox,
    delivery: Mutex<Option<transfer::Incoming>>,
    live: Mutex<BTreeMap<i64, pump::Live>>,
    maintenance: pump::Maintenance,
    wake: SyncSender<()>,
    closing: Arc<AtomicBool>,
    gate: RwLock<()>,
}
impl Core {
    fn models(&self) -> Result<std::sync::RwLockReadGuard<'_, Models>> {
        self.ports.registry.read().map_err(|_| Error::Poisoned)
    }

    fn signal(&self) -> Result<()> {
        match self.wake.try_send(()) {
            Ok(()) | Err(TrySendError::Full(())) => Ok(()),
            Err(TrySendError::Disconnected(())) => Err(Error::Storage),
        }
    }
    fn resources(&self) -> Resources<'_> {
        Resources::new(&self.home, &self.owner, self)
    }
    fn selected(&self, target: &Target) -> Result<Selection> {
        let chosen = self
            .home
            .model_selection(&self.owner, target)?
            .1
            .ok_or(Error::Missing)?;
        let models = self.models()?;
        if !self
            .home
            .services(&self.owner)?
            .iter()
            .any(|s| s.id == chosen.service && models.usable(&s.id, s.revision))
        {
            return Err(Error::Missing);
        }
        Ok(chosen)
    }
}

/// Owned by the Android application/service or the background desktop process.
/// Closing a view has no effect on this object. A stopped resident cannot reopen
/// itself or automatically replay interrupted work.
pub struct Resident {
    core: Arc<Core>,
    manager: Option<JoinHandle<Result<()>>>,
}
impl Resident {
    pub fn start(home: Home, owner: Credential, ports: Ports) -> Result<Self> {
        let id = home.identity(&owner)?.to_string();
        let (wake, rx) = sync_channel(1);
        let core = Arc::new(Core {
            home,
            owner,
            id,
            ports,
            inbox: Inbox::default(),
            delivery: Mutex::default(),
            live: Mutex::default(),
            maintenance: pump::Maintenance::default(),
            wake,
            closing: Arc::default(),
            gate: RwLock::new(()),
        });
        let worker = core.clone();
        let manager = Builder::new()
            .name("dalapp-clock".into())
            .spawn(move || pump::supervise(worker, rx))?;
        Ok(Self {
            core,
            manager: Some(manager),
        })
    }
    pub fn identity(&self) -> &str {
        &self.core.id
    }
    pub fn contact_voice(
        &self,
        assistant: &str,
    ) -> Result<(i64, Option<dalapp_kernel::chat::ContactVoice>)> {
        let profile = self.core.home.profile(
            &self.core.owner,
            &Target {
                home: self.core.id.clone(),
                assistant: assistant.into(),
            },
        )?;
        Ok((profile.revision, profile.voice))
    }
    pub fn written_reply(
        &self,
        assistant: &str,
        run: i64,
        audience: dalapp_kernel::resources::Audience,
    ) -> Result<String> {
        let _guard = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core.resources().written_reply(
            &Target {
                home: self.core.id.clone(),
                assistant: assistant.into(),
            },
            run,
            audience,
        )
    }
    /// Local owner only. No credential or editable endpoint passes through
    /// the assistant protocol. This gate is never held over a network call.
    pub fn tool_settings<T>(
        &self,
        home: &str,
        edit: impl FnOnce(&Resources<'_>, &ToolHost) -> Result<T>,
    ) -> Result<T> {
        if home != self.identity() {
            return Err(Error::Denied);
        }
        let _guard = self.core.gate.write().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        let ResourcePort::Editable(host) = &self.core.ports.resources else {
            return Err(Error::Denied);
        };
        edit(&self.core.resources(), host)
    }
    pub fn stopping(&self) -> &AtomicBool {
        &self.core.closing
    }
    pub fn wake(&self) -> Result<()> {
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core.signal()
    }
    /// This is the trusted file-picker boundary. The network request surface
    /// does not expose arbitrary OS paths or project discovery.
    pub fn prepare_import(
        &self,
        target: &Target,
        project: &str,
        name: &str,
        base: Option<&str>,
    ) -> Result<dalapp_kernel::resources::ImportTarget> {
        let _gate = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core
            .resources()
            .prepare_import(target, project, name, base)
    }
    pub fn import(
        &self,
        choice: &dalapp_kernel::resources::ImportTarget,
        bytes: &[u8],
    ) -> Result<FileVersion> {
        let _gate = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core.resources().import(choice, bytes)
    }
    pub fn workspace_document(
        &self,
        read: &dalapp_kernel::resources::WorkspaceRead,
    ) -> Result<Option<Vec<u8>>> {
        let _gate = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        self.core.resources().workspace_document(read)
    }
    pub fn readable(&self, new_dir: &Path) -> Result<()> {
        self.core.home.export_readable(&self.core.owner, new_dir)
    }
    /// Only the platform chooses the private staging file. Release the JNI
    /// slot before projecting data or writing the archive.
    pub fn readable_exporter(
        &self,
    ) -> impl FnOnce(&dalapp_kernel::portable::BackupSelection, &Path) -> Result<()> + use<> {
        let core = Arc::clone(&self.core);
        move |selection, file| {
            let archive = core.home.readable_archive(&core.owner, selection)?;
            let output = std::fs::File::create_new(file)?;
            if let Err(error) = dalapp_adapters::formats::write_readable(output, archive)
                .and_then(|out| Ok(out.sync_all()?))
            {
                std::fs::remove_file(file)?;
                return Err(error);
            }
            Ok(())
        }
    }
    /// Local host capability. Release the JNI slot before snapshotting or
    /// encrypting; never accept filesystem paths through a resident intent.
    pub fn backup_exporter(
        &self,
    ) -> impl FnOnce(
        &dalapp_kernel::portable::BackupSelection,
        &str,
        &Path,
    ) -> Result<dalapp_kernel::portable::BackupReceipt>
    + use<> {
        let core = Arc::clone(&self.core);
        move |scope, passphrase, file| {
            core.home
                .export_backup(&core.owner, scope, passphrase, file)
        }
    }
    pub fn sample(&self, new_dir: &Path) -> Result<dalapp_kernel::portable::Seal> {
        self.core.home.recovery_sample(&self.core.owner, new_dir)
    }
    pub fn request_shutdown(&self) -> Result<()> {
        let _gate = self.core.gate.write().map_err(|_| Error::Poisoned)?;
        if !self.core.closing.swap(true, Ordering::AcqRel) {
            self.core.signal()?;
        }
        Ok(())
    }
    pub fn close(mut self) -> Result<()> {
        self.request_shutdown()?;
        self.manager
            .take()
            .ok_or(Error::Stale)?
            .join()
            .map_err(|_| Error::Poisoned)?
    }
}
impl Drop for Resident {
    fn drop(&mut self) {
        // Do not keep a process-wide writer alive after the last platform
        // reference goes away. Explicit `close` also reports teardown errors.
        if let Some(manager) = self.manager.take() {
            self.core.closing.store(true, Ordering::Release);
            let _ = self.core.signal();
            let _ = manager.join();
        }
    }
}
