//! Only an attached foreground conversation can consume its own browser work.
//! Pages, claims and file choices die with the window, never with a database row.
mod access;
mod control;
mod fetch;
mod operation;
mod profiles;
mod protocol;
use operation::{BrowserMode, BrowserNext, BrowserWork};
use protocol::BrowserCommand;
mod sites;
use access::Access;
use fetch::ResourceRequest;

use super::{Bridge, Code};
use dalapp_kernel::{
    Error, Result, Target,
    resources::{Audience, Control, MAX_FILE_BYTES, Outcome, ResourceHost, Review},
};
use jni::{JNIEnv, objects::JObject};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    sync::{Arc, Condvar, Mutex},
    time::{Duration, Instant},
};

const KEY: &str = "!browser";
const PROFILE: &str = "dalapp.browser.";
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq, PartialOrd, Ord)]
struct Site {
    assistant: String,
    origin: String,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
struct SiteClear {
    site: String,
    revision: u64,
}
#[derive(Clone, Serialize, Deserialize)]
struct Login {
    enabled: bool,
    revision: u64,
    profile: String,
    grants: std::collections::BTreeSet<Site>,
    // A confirmed site wipe must survive the gap before WebView's callback.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    clearing: Option<SiteClear>,
}
impl Login {
    fn persist(&mut self, env: &mut JNIEnv, vault: &JObject) -> Bridge<()> {
        self.revision = self.revision.checked_add(1).ok_or(Code::Storage)?;
        let saved = serde_json::to_vec(self).map_err(|_| Code::Storage)?;
        if saved.len() > 1 << 20 {
            return Err(Code::Budget);
        }
        super::assembly::stage(env, vault, KEY, &saved).map_err(Code::from)
    }
}
fn profile(env: &mut JNIEnv, temporary: bool) -> Bridge<String> {
    let uuid = env
        .call_static_method("java/util/UUID", "randomUUID", "()Ljava/util/UUID;", &[])
        .and_then(|v| v.l())
        .map_err(|_| Code::Storage)?;
    let raw = env
        .call_method(uuid, "toString", "()Ljava/lang/String;", &[])
        .and_then(|v| v.l())
        .map_err(|_| Code::Storage)?;
    let id: String = env
        .get_string(&raw.into())
        .map_err(|_| Code::Storage)?
        .into();
    let kind = if temporary { "temp." } else { "" };
    Ok(format!("{PROFILE}{kind}{id}"))
}

#[derive(Clone)]
pub(super) struct Browser(
    Arc<(Mutex<Desk>, Condvar)>,
    Arc<super::network::Network>,
    Option<jni::objects::GlobalRef>,
);

#[derive(Default)]
struct Desk {
    login: Option<Login>,
    serial: u64,
    window: Option<Window>,
    pending: Vec<Pending>,
    pages: BTreeMap<String, Page>,
    profiles: profiles::Profiles,
}
struct Window {
    token: u64,
    audience: Audience,
    assistant: Option<String>,
}
struct Page {
    manual: bool,
    revision: u64,
    access: Option<Access>,
    mode: BrowserMode,
    assistant: String,
    run: i64,
}
impl Drop for Page {
    fn drop(&mut self) {
        if let Some(access) = &self.access {
            access.stop();
        }
    }
}
struct Pending {
    access: Option<Access>,
    operation: String,
    work: BrowserWork,
    claimed: bool,
    closed: bool,
    returned: bool,
    result: Option<Outcome>,
}
impl Pending {
    fn close(&mut self) {
        self.closed = true;
        if let Some(access) = &self.access {
            access.stop();
        }
    }

    fn independent(&self) -> bool {
        if self.work.consent || (self.work.create && self.work.mode.native()) {
            return false;
        }
        matches!(
            self.work.tool.as_str(),
            "browser_open" | "browser_read" | "browser_capture" | "browser_evaluate"
        )
    }
}
impl Desk {
    fn matches(&self, target: &Target, audience: Audience) -> bool {
        self.window.as_ref().is_some_and(|w| {
            w.audience == audience
                && (matches!(audience, Audience::Group(_))
                    || w.assistant.as_ref() == Some(&target.assistant))
        })
    }
    fn check(&self, token: u64) -> Bridge<()> {
        if self.window.as_ref().is_some_and(|w| w.token == token) {
            Ok(())
        } else {
            Err(Code::Stale)
        }
    }
    fn clear(&mut self) {
        for access in self.pending.iter().filter_map(|p| p.access.as_ref()) {
            access.stop();
        }
        self.window = None;
        self.pending.clear();
        self.pages.clear();
        self.profiles.release(|_, _| true);
    }
}
impl Browser {
    pub(super) fn restore(
        env: &mut JNIEnv,
        vault: &JObject,
        network: Arc<super::network::Network>,
        home: &dalapp_kernel::Home,
        owner: &dalapp_kernel::Credential,
    ) -> Bridge<Self> {
        let mut login = match super::assembly::load_bytes(env, vault, KEY).map_err(Code::from)? {
            Some(data) => serde_json::from_slice(&data).ok(),
            None => Some(Login {
                enabled: true,
                revision: 0,
                profile: profile(env, false)?,
                grants: Default::default(),
                clearing: None,
            }),
        };
        if let Some(saved) = login.as_mut().filter(|v| !v.grants.is_empty()) {
            // Recovery if contact deletion committed before the device vault write.
            let mut unseen: std::collections::BTreeSet<_> = saved
                .grants
                .iter()
                .map(|site| site.assistant.clone())
                .collect();
            let mut after = String::new();
            while !unseen.is_empty() {
                let contacts = home.contacts(owner, &after, 256).map_err(Code::from)?;
                for row in &contacts {
                    unseen.remove(&row.target.assistant);
                }
                if contacts.len() < 256 {
                    break;
                }
                after.clone_from(&contacts[255].target.assistant);
            }
            if !unseen.is_empty() {
                saved
                    .grants
                    .retain(|site| !unseen.contains(&site.assistant));
                saved.persist(env, vault)?;
            }
        }
        Ok(Self(
            Arc::new((
                Mutex::new(Desk {
                    login,
                    ..Default::default()
                }),
                Condvar::new(),
            )),
            network,
            (!vault.is_null())
                .then(|| env.new_global_ref(vault))
                .transpose()
                .map_err(|_| Code::Storage)?,
        ))
    }
    pub(super) fn retire(&self, env: &mut JNIEnv, who: &str) -> Bridge<()> {
        let mut desk = self.0.0.lock().map_err(|_| Code::Storage)?;
        desk.pages.retain(|_, page| page.assistant != who);
        desk.profiles.release(|owner, _| owner == who);
        for pending in &mut desk.pending {
            if pending.work.assistant == who {
                pending.close();
            }
        }
        if desk.window.as_ref().and_then(|w| w.assistant.as_deref()) == Some(who) {
            desk.clear();
            self.0.1.notify_all();
        }
        if let Some(login) = &mut desk.login {
            let prior = login.grants.len();
            login.grants.retain(|site| site.assistant != who);
            if prior != login.grants.len() {
                login.persist(env, self.2.as_ref().ok_or(Code::Storage)?.as_obj())?;
            }
        }
        Ok(())
    }
    pub(super) fn exchange(
        &self,
        env: &mut JNIEnv,
        vault: &JObject,
        raw: &[u8],
        bytes: Option<Vec<u8>>,
    ) -> Bridge<Vec<u8>> {
        let request: BrowserCommand = serde_json::from_slice(raw).map_err(|_| Code::Invalid)?;
        if let BrowserCommand::Resource {
            window,
            page,
            url,
            method,
            main,
            initial,
            agent,
        } = &request
        {
            let access = self.access(*window, page)?;
            if access.download {
                return Err(Code::Denied);
            }
            return access.fetch(
                &self.1,
                &ResourceRequest {
                    url,
                    method,
                    main: *main,
                    initial: *initial,
                    agent: agent.as_deref(),
                },
            );
        }
        let reply = self.command(env, vault, request, bytes)?;
        serde_json::to_vec(&reply).map_err(|_| Code::Invalid)
    }

    fn command(
        &self,
        env: &mut JNIEnv,
        vault: &JObject,
        request: BrowserCommand,
        bytes: Option<Vec<u8>>,
    ) -> Bridge<Value> {
        use BrowserCommand::*;
        if let Navigation { window, page, url } = &request {
            let access = self.access(*window, page)?;
            return Ok(json!(access.destination(url, true).is_ok()));
        }
        let download = if let Download {
            window,
            page,
            operation,
        } = &request
        {
            if bytes.is_some() {
                return Err(Code::Invalid);
            }
            let access = self.access(*window, page)?;
            if !access.download {
                return Err(Code::Denied);
            }
            let url = {
                let desk = self.0.0.lock().map_err(|_| Code::Storage)?;
                let pending = desk
                    .pending
                    .iter()
                    .find(|p| {
                        p.claimed
                            && !p.closed
                            && p.result.is_none()
                            && operation == &p.operation
                            && p.work.page == *page
                            && p.work.download
                    })
                    .ok_or(Code::Stale)?;
                pending.work.url.clone().ok_or(Code::Invalid)?
            };
            let result = access
                .fetch_with_metadata(&self.1, &ResourceRequest::download(&url))
                .and_then(|(bytes, metadata)| {
                    let metadata = metadata.ok_or(Code::Content)?;
                    Ok((
                        bytes,
                        metadata.filename.ok_or(Code::Content)?,
                        metadata.mime,
                    ))
                });
            access.ensure_current(&self.1)?;
            Some(result)
        } else {
            None
        };
        let mut desk = self.0.0.lock().map_err(|_| Code::Storage)?;
        if let RetiredProfiles { names } = &request {
            // Only reconcile a cold snapshot. Never touch profiles in a live chat.
            let current = &desk.login.as_ref().ok_or(Code::Storage)?.profile;
            let retired: Vec<_> = names
                .iter()
                .filter(|name| {
                    desk.window.is_none() && name.starts_with(PROFILE) && *name != current
                })
                .collect();
            return Ok(json!(retired));
        }
        if matches!(request, Settings | ProfileCleanup) {
            let login = desk.login.as_ref().ok_or(Code::Storage)?;
            if matches!(request, ProfileCleanup) && login.revision == 0 && login.clearing.is_none()
            {
                return Ok(Value::Null);
            }
            return Ok(json!(login));
        }
        if let SiteScope { input } = &request {
            return Ok(json!(sites::scope(env, input)?));
        }
        if let SiteTarget { profile, wipe } | SiteCleared { profile, wipe } = &request {
            let mut next = desk.login.clone().ok_or(Code::Storage)?;
            if next.clearing.as_ref() != Some(wipe) || profile != &next.profile {
                return Err(Code::Stale);
            }
            if matches!(request, SiteTarget { .. }) {
                if sites::scope(env, &wipe.site)?.as_ref() != Some(&wipe.site) {
                    return Err(Code::Stale);
                }
                return Ok(json!(wipe.site));
            }
            next.clearing = None;
            next.persist(env, vault)?;
            desk.login = Some(next.clone());
            return Ok(json!(next));
        }
        if let SaveLogin { revision, .. }
        | Clear { revision }
        | Erase { revision, .. }
        | Revoke { revision, .. } = &request
        {
            let mut next = desk.login.clone().ok_or(Code::Storage)?;
            if *revision != next.revision {
                return Err(Code::Stale);
            }
            match request {
                SaveLogin { .. } | Clear { .. } => {
                    if let SaveLogin { enabled, .. } = request {
                        next.enabled = enabled;
                    }
                    next.profile = profile(env, false)?;
                    next.grants.clear();
                    next.clearing = None;
                }
                Revoke { grant, .. } => {
                    if !next.grants.remove(&grant) {
                        return Err(Code::Stale);
                    }
                }
                Erase { input, site, .. } => {
                    if !next.enabled
                        || next.clearing.is_some()
                        || sites::scope(env, &input)?.as_ref() != Some(&site)
                    {
                        return Err(Code::Stale);
                    }
                    sites::forget(&mut next, &site)?;
                    next.clearing = Some(SiteClear {
                        site,
                        revision: next.revision,
                    });
                }
                _ => unreachable!(),
            }
            next.persist(env, vault)?;
            desk.login = Some(next.clone());
            desk.clear();
            self.0.1.notify_all();
            return Ok(json!(next));
        }
        if let Allow {
            window,
            operation,
            remember,
        } = &request
        {
            desk.check(*window)?;
            let mut next = desk.login.clone().ok_or(Code::Storage)?;
            let pending = desk
                .pending
                .iter()
                .find(|p| &p.operation == operation)
                .ok_or(Code::Stale)?;
            if !pending.claimed
                || pending.closed
                || pending.result.is_some()
                || !pending.work.consent
                || !pending.work.create
                || (*remember && !pending.work.rememberable)
            {
                return Err(Code::Denied);
            }
            // A one-time permission does not grant subsequent visits.
            let persist = *remember || next.revision == 0 && pending.work.shared;
            if *remember {
                next.grants
                    .insert(pending.work.site.clone().ok_or(Code::Invalid)?);
            }
            if persist {
                next.persist(env, vault)?;
                desk.login = Some(next.clone());
            }
            let pending = desk
                .pending
                .iter_mut()
                .find(|p| &p.operation == operation)
                .ok_or(Code::Stale)?;
            pending.access.as_mut().ok_or(Code::Stale)?.allow();
            pending.work.consent = false;
            return Ok(json!(next));
        }
        if let Attach {
            audience,
            assistant,
        } = request
        {
            if !matches!(
                audience,
                Audience::Private | Audience::Group(_) | Audience::Work(_)
            ) {
                return Err(Code::Denied);
            }
            desk.clear();
            desk.serial += 1;
            let token = desk.serial;
            desk.window = Some(Window {
                token,
                assistant,
                audience,
            });
            self.0.1.notify_all();
            return Ok(json!(token));
        }
        if let Detach { window } = request {
            // Only the current window may retire profiles or cancel work.
            if desk.check(window).is_err() {
                return Ok(json!([]));
            }
            desk.clear();
            self.0.1.notify_all();
            return Ok(json!(desk.profiles.take_retired()));
        }
        if let Gesture { window, input } = request {
            desk.check(window)?;
            let result = desk.gesture(&input)?;
            self.0.1.notify_all();
            return Ok(result);
        }
        if let Next {
            window,
            revisions,
            running,
        } = request
        {
            desk.check(window)?;
            for (id, value) in &revisions {
                if let Some(page) = desk.pages.get_mut(id) {
                    page.revision = page.revision.max(*value);
                }
            }
            if running
                .iter()
                .any(|id| !desk.pending.iter().any(|p| p.claimed && id == &p.operation))
            {
                return Ok(json!(BrowserNext::Idle));
            }
            // A claimed create can still be moving into the desk. Reconcile only
            // between groups, never against the intermediate Android tab list.
            if !desk.pending.iter().any(|n| n.claimed) {
                desk.pages.retain(|id, _| revisions.contains_key(id));
                let pages: Vec<_> = revisions
                    .keys()
                    .filter(|id| !desk.pages.contains_key(*id))
                    .cloned()
                    .collect();
                if !pages.is_empty() {
                    return Ok(json!(BrowserNext::Closed { pages }));
                }
                let profiles = desk.profiles.take_retired();
                if !profiles.is_empty() {
                    return Ok(json!(BrowserNext::Retired { profiles }));
                }
            }
            let Some(i) = desk.pending.iter().position(|p| !p.claimed && !p.closed) else {
                return Ok(json!(BrowserNext::Idle));
            };
            let next = &desk.pending[i];
            if i > 0
                && (!next.independent()
                    || desk.pending[..i]
                        .iter()
                        .any(|p| !p.independent() || p.work.page == next.work.page))
            {
                return Ok(json!(BrowserNext::Idle));
            }
            let Desk {
                pending,
                profiles,
                login,
                ..
            } = &mut *desk;
            let next = &mut pending[i];
            if next.work.rememberable {
                let origin = &next.work.site.as_ref().ok_or(Code::Invalid)?.origin;
                if sites::scope(env, origin)?.is_none() {
                    // An updated suffix list can invalidate an older grant. Do
                    // not release a native WebView under that grant.
                    next.work.rememberable = false;
                    next.work.consent = true;
                    next.access.as_mut().ok_or(Code::Stale)?.require_consent();
                }
            }
            if next.work.create && !next.work.download && !next.work.shared {
                let name = profiles.for_page(env, &next.work)?;
                // A temporary partition can outlive a crash even if the owner
                // never saved a login. Commit the initial empty settings before
                // Android can create it, without recording the site or task.
                let current = login.as_mut().ok_or(Code::Storage)?;
                if current.revision == 0 {
                    let mut initial = current.clone();
                    initial.persist(env, vault)?;
                    *current = initial;
                }
                next.work.profile = Some(name);
            }
            next.claimed = true;
            return Ok(json!(BrowserNext::Work {
                work: next.work.clone()
            }));
        }
        let (window, operation) = match &request {
            Current { window, operation }
            | Download {
                window, operation, ..
            }
            | Finish {
                window, operation, ..
            } => (*window, operation),
            _ => return Err(Code::Invalid),
        };
        desk.check(window)?;
        let Desk { pending, pages, .. } = &mut *desk;
        let pending = pending
            .iter_mut()
            .find(|p| &p.operation == operation)
            .ok_or(Code::Stale)?;
        if !pending.claimed || pending.closed || pending.result.is_some() {
            return Err(Code::Stale);
        }
        let id = pending.work.page.as_str();
        if !pending.work.create && !pages.contains_key(id) {
            return Err(Code::Stale);
        }
        if let Some(download) = download {
            pending
                .access
                .as_ref()
                .ok_or(Code::Stale)?
                .ensure_current(&self.1)?;
            let receipt = pending.operation.clone();
            match download {
                Ok((bytes, name, mime)) => {
                    pending.result = Some(Outcome::Download {
                        receipt,
                        bytes,
                        name,
                        mime: mime.unwrap_or_else(|| "application/octet-stream".into()),
                    });
                }
                Err(Code::Stale) => return Err(Code::Stale),
                Err(issue) => {
                    // No URL, credentials or response body enter the assistant's
                    // feedback. JNI returns the same error for the user-facing UI.
                    pending.result = Some(Outcome::ToolError {
                        receipt,
                        detail: json!({"stage":"download", "code":issue}),
                    });
                    self.0.1.notify_all();
                    return Err(issue);
                }
            }
            self.0.1.notify_all();
            return Ok(Value::Null);
        }
        let (failed, revision, result) = match request {
            Current { .. } => return Ok(json!(true)),
            Finish {
                failed,
                revision,
                result,
                ..
            } => (failed, revision, result),
            _ => return Err(Code::Invalid),
        };
        if !failed {
            if pending.handoff() && !pending.returned {
                return Err(Code::Denied);
            }
            if let Some(revision) = revision {
                if let Some(page) = pages.get_mut(id) {
                    page.revision = page.revision.max(revision);
                }
                pending.work.finished = Some(revision);
            }
        }
        let receipt = pending.operation.clone();
        if pending.work.download && !failed {
            return Err(Code::Denied);
        }
        let capture = pending.work.tool == "browser_capture";
        pending.result = Some(if failed {
            Outcome::Failed { receipt }
        } else if let Some(bytes) = bytes {
            if !capture || bytes.is_empty() || bytes.len() > MAX_FILE_BYTES {
                return Err(Code::Invalid);
            }
            Outcome::Bytes { receipt, bytes }
        } else {
            if capture {
                return Err(Code::Invalid);
            }
            Outcome::Data {
                receipt,
                value: result.unwrap_or(Value::Null),
            }
        });
        self.0.1.notify_all();
        Ok(Value::Null)
    }
}

impl dalapp_kernel::resources::PublicReader for Browser {
    fn download(&self, url: &str, control: &Control<'_>) -> Result<Vec<u8>> {
        use dalapp_resident::{Dispatch, ToolHost};
        let network = &self.1;
        ToolHost::cancellable(&|| control.cancelled(), |cancel| {
            let access =
                Access::public(url, network, cancel.clone()).map_err(|_| Dispatch::NotSent)?;
            access
                .fetch(network, &ResourceRequest::download(url))
                .map_err(|_| Dispatch::Unknown)
        })
        .map_err(|_| Error::Content)
    }
    fn read_page(&self, url: &str, control: &Control<'_>) -> Result<String> {
        let raw = self.download(url, control)?;
        Ok(dalapp_resident::web_text(
            std::str::from_utf8(&raw).map_err(|_| Error::Content)?,
        ))
    }
}
impl ResourceHost for Browser {
    fn public_reader(&self) -> Option<&dyn dalapp_kernel::resources::PublicReader> {
        self.1
            .channel()
            .ok()
            .map(|_| self as &dyn dalapp_kernel::resources::PublicReader)
    }
    fn release_pages(&self, run: i64) {
        let mut desk = self.0.0.lock().unwrap_or_else(|error| error.into_inner());
        desk.pages.retain(|_, page| page.run != run);
        desk.profiles.release(|_, task| task == run);
    }
    fn anonymous_page(&self, target: &Target, args: &Value) -> bool {
        self.0.0.lock().is_ok_and(|desk| {
            operation::site(&desk, &target.assistant, args, false)
                .is_ok_and(|grant| !grant.mode.native())
        })
    }
    fn browser_attached(&self, target: &Target, audience: Audience) -> bool {
        self.0
            .0
            .lock()
            .is_ok_and(|desk| desk.matches(target, audience))
    }
    fn browser_stamp(&self, page: Option<&str>) -> Result<Option<(u64, u64)>> {
        self.0
            .0
            .lock()
            .map_err(|_| Error::Poisoned)?
            .stamp(page)
            .map(Some)
    }
    fn browser(&self, view: &Review, control: &Control<'_>) -> Result<Outcome> {
        let (lock, signal) = &*self.0;
        let window;
        {
            let mut desk = lock.lock().map_err(|_| Error::Poisoned)?;
            if !desk.matches(&view.target, view.audience.ok_or(Error::Denied)?)
                || desk.pending.iter().any(|p| p.operation == view.operation)
            {
                return Ok(Outcome::NotSent);
            }
            window = desk.window.as_ref().ok_or(Error::Denied)?.token;
            let Ok(work) = operation::prepare(&mut desk, view) else {
                return Ok(Outcome::NotSent);
            };
            desk.pending.push(Pending {
                access: Access::new(&work, &self.1)?,
                operation: view.operation.clone(),
                work,
                claimed: false,
                closed: false,
                returned: false,
                result: None,
            });
        }
        let start = Instant::now();
        loop {
            // Never take the database lock while holding the window lock.
            let stopped = control.cancelled() || start.elapsed() > Duration::from_secs(300);
            let mut desk = lock.lock().map_err(|_| Error::Poisoned)?;
            if desk.check(window).is_err() {
                return Err(Error::Unconfirmed);
            }
            let i = desk
                .pending
                .iter()
                .position(|p| p.operation == view.operation)
                .ok_or(Error::Stale)?;
            let missing = !desk.pending[i].work.create
                && !desk.pages.contains_key(&desk.pending[i].work.page);
            if stopped || missing || desk.pending[i].closed {
                let n = desk.pending.remove(i);
                // Closing a handoff terminates the request for control. It never
                // attests to anything the user might have done on the site.
                if missing && !stopped && n.handoff() {
                    return Ok(Outcome::Failed {
                        receipt: n.operation,
                    });
                }
                if let Some(a) = n.access {
                    a.stop();
                }
                let claimed = n.claimed;
                return if claimed {
                    Err(Error::Unconfirmed)
                } else {
                    Ok(Outcome::NotSent)
                };
            }
            if desk.pending[i].result.is_some() {
                let pending = desk.pending.remove(i);
                let page = pending.work.page.clone();
                let result = pending.result.ok_or(Error::Stale)?;
                if (view.call.name != "browser_open" || !matches!(&result, Outcome::Data { .. }))
                    && let Some(access) = &pending.access
                {
                    access.stop();
                }
                if matches!(&result, Outcome::Data { .. }) {
                    match view.call.name.as_str() {
                        "browser_open" => {
                            desk.pages.insert(
                                page,
                                Page {
                                    manual: false,
                                    revision: pending.work.finished.unwrap_or(0),
                                    access: pending.access,
                                    mode: pending.work.mode,
                                    assistant: view.target.assistant.clone(),
                                    run: view.run,
                                },
                            );
                        }
                        "browser_close" => {
                            desk.pages.remove(&page);
                        }
                        _ => (),
                    }
                }
                return Ok(result);
            }
            drop(
                signal
                    .wait_timeout(desk, Duration::from_millis(80))
                    .map_err(|_| Error::Poisoned)?,
            );
        }
    }
}
