//! Only an attached foreground conversation can consume its own browser work.
//! Pages, claims and file choices die with the window, never with a database row.
mod access;
mod control;
mod fetch;
mod operation;
mod profiles;
mod sites;
use access::Access;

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
#[derive(Clone, Serialize, Deserialize)]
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
    mode: String,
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
    payload: Value,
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
        if self.payload["consent"] == true {
            return false;
        }
        if self.payload["create"] == true
            && !matches!(
                self.payload["mode"].as_str(),
                Some("static" | "offline" | "public")
            )
        {
            return false;
        }
        matches!(
            self.payload["tool"].as_str(),
            Some("browser_open" | "browser_read" | "browser_capture" | "browser_evaluate")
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
            if pending.payload["assistant"] == who {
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
    pub(super) fn command(
        &self,
        env: &mut JNIEnv,
        vault: &JObject,
        request: Value,
        bytes: Option<Vec<u8>>,
    ) -> Bridge<Value> {
        let op = request["action"].as_str().ok_or(Code::Invalid)?;
        if op == "navigation" {
            let access = self.access(&request)?;
            return Ok(json!(access.destination(&request, true).is_ok()));
        }
        let (bytes, metadata) = if op == "download" {
            if bytes.is_some() {
                return Err(Code::Invalid);
            }
            let access = self.access(&request)?;
            if !access.download {
                return Err(Code::Denied);
            }
            let args = {
                let desk = self.0.0.lock().map_err(|_| Code::Storage)?;
                let pending = desk
                    .pending
                    .iter()
                    .find(|p| {
                        p.claimed
                            && p.result.is_none()
                            && request["operation"] == p.operation
                            && request["page"] == p.payload["page"]
                            && p.payload["download"] == true
                    })
                    .ok_or(Code::Stale)?;
                json!({"url":pending.payload["args"]["url"],"method":"GET","main":true,"initial":true})
            };
            let (data, fields) = access.fetch_with_metadata(&self.1, &args)?;
            (Some(data), fields)
        } else {
            (bytes, Value::Null)
        };
        let mut desk = self.0.0.lock().map_err(|_| Code::Storage)?;
        if op == "retired_profiles" {
            // Only reconcile a cold snapshot. Never touch profiles in a live
            // chat or discard anything if the encrypted login cannot be read.
            let current = &desk.login.as_ref().ok_or(Code::Storage)?.profile;
            let names: Vec<String> =
                serde_json::from_value(request["names"].clone()).map_err(|_| Code::Invalid)?;
            let retired: Vec<_> = names
                .into_iter()
                .filter(|name| {
                    desk.window.is_none() && name.starts_with(PROFILE) && name != current
                })
                .collect();
            return Ok(json!(retired));
        }
        if matches!(op, "settings" | "profile_cleanup") {
            let login = desk.login.as_ref().ok_or(Code::Storage)?;
            if op == "profile_cleanup" && login.revision == 0 && login.clearing.is_none() {
                return Ok(Value::Null);
            }
            return Ok(json!(login));
        }
        if op == "site_scope" {
            let input = request["input"].as_str().ok_or(Code::Invalid)?;
            return Ok(json!(sites::scope(env, input)?));
        }
        if matches!(op, "site_target" | "site_cleared") {
            let mut next = desk.login.clone().ok_or(Code::Storage)?;
            let wipe = next.clearing.as_ref().ok_or(Code::Stale)?;
            if request["site"] != wipe.site
                || request["profile"] != next.profile
                || request["revision"] != wipe.revision
            {
                return Err(Code::Stale);
            }
            if op == "site_target" {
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
        if matches!(op, "save_login" | "clear" | "erase" | "revoke" | "allow") {
            let mut next = desk.login.clone().ok_or(Code::Storage)?;
            if op != "allow" && request["revision"].as_u64() != Some(next.revision) {
                return Err(Code::Stale);
            }
            let mut persist = op != "allow";
            match op {
                "save_login" | "clear" => {
                    if op == "save_login" {
                        next.enabled = request["enabled"].as_bool().ok_or(Code::Invalid)?;
                    }
                    next.profile = profile(env, false)?;
                    next.grants.clear();
                    next.clearing = None;
                }
                "revoke" => {
                    let grant = serde_json::from_value(request["grant"].clone())
                        .map_err(|_| Code::Invalid)?;
                    if !next.grants.remove(&grant) {
                        return Err(Code::Stale);
                    }
                }
                "erase" => {
                    let input = request["input"].as_str().ok_or(Code::Invalid)?;
                    let site = sites::scope(env, input)?.ok_or(Code::Invalid)?;
                    if !next.enabled || next.clearing.is_some() || request["site"] != site {
                        return Err(Code::Stale);
                    }
                    sites::forget(&mut next, &site)?;
                    next.clearing = Some(SiteClear {
                        site,
                        revision: next.revision,
                    });
                }
                "allow" => {
                    desk.check(request["window"].as_u64().ok_or(Code::Invalid)?)?;
                    let pending = desk
                        .pending
                        .iter()
                        .find(|p| p.operation == request["operation"])
                        .ok_or(Code::Stale)?;
                    if !pending.claimed
                        || pending.closed
                        || pending.result.is_some()
                        || pending.payload["consent"] != true
                        || pending.payload["create"] != true
                        || (request["remember"] == true && pending.payload["rememberable"] != true)
                    {
                        return Err(Code::Denied);
                    }
                    // Persist the first shared profile even for a single visit,
                    // without turning a one-time permission into a site grant.
                    persist = request["remember"] == true
                        || next.revision == 0 && pending.payload["shared"] == true;
                    if request["remember"] == true {
                        next.grants.insert(
                            serde_json::from_value(pending.payload["site"].clone())
                                .map_err(|_| Code::Invalid)?,
                        );
                    }
                }
                _ => unreachable!(),
            }
            if persist {
                next.persist(env, vault)?;
                desk.login = Some(next.clone());
            }
            if op == "allow" {
                let pending = desk
                    .pending
                    .iter_mut()
                    .find(|p| p.operation == request["operation"])
                    .ok_or(Code::Stale)?;
                pending.access.as_mut().ok_or(Code::Stale)?.allow();
                pending.payload["consent"] = json!(false);
            } else {
                desk.clear();
                self.0.1.notify_all();
            }
            return Ok(json!(next));
        }
        if op == "attach" {
            let audience: Audience =
                serde_json::from_value(request["audience"].clone()).map_err(|_| Code::Invalid)?;
            if !matches!(
                audience,
                Audience::Private | Audience::Group(_) | Audience::Work(_)
            ) {
                return Err(Code::Denied);
            }
            let assistant = request["assistant"].as_str().map(str::to_owned);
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
        let token = request["window"].as_u64().ok_or(Code::Invalid)?;
        if op == "detach" && desk.check(token).is_err() {
            // Another window has already taken over. Its own sweep owns any
            // retired partitions; an old callback must not clear the new desk.
            return Ok(json!([]));
        }
        desk.check(token)?;
        if op == "detach" {
            desk.clear();
            self.0.1.notify_all();
            return Ok(json!(desk.profiles.take_retired()));
        }
        if matches!(op, "take" | "give" | "upload" | "close_task" | "close_page") {
            let result = desk.gesture(op, &request)?;
            self.0.1.notify_all();
            return Ok(result);
        }
        if op == "next" {
            if let Some(revisions) = request["revisions"].as_object() {
                for (id, value) in revisions {
                    if let Some(page) = desk.pages.get_mut(id) {
                        page.revision = page.revision.max(value.as_u64().ok_or(Code::Invalid)?);
                    }
                }
            }
            if request["running"].as_array().is_some_and(|ids| {
                ids.iter()
                    .any(|id| !desk.pending.iter().any(|p| p.claimed && *id == p.operation))
            }) {
                return Ok(Value::Null);
            }
            // A claimed create can still be moving into the desk. Reconcile only
            // between groups, never against the intermediate Android tab list.
            if !desk.pending.iter().any(|n| n.claimed) {
                let tabs = request["tabs"].as_array().ok_or(Code::Invalid)?;
                desk.pages
                    .retain(|id, _| tabs.iter().any(|v| v.as_str() == Some(id.as_str())));
                let closed: Vec<_> = tabs
                    .iter()
                    .filter_map(Value::as_str)
                    .filter(|id| !desk.pages.contains_key(*id))
                    .collect();
                if !closed.is_empty() {
                    return Ok(json!({"closed":closed}));
                }
                let retired = desk.profiles.take_retired();
                if !retired.is_empty() {
                    return Ok(json!({"retired":retired}));
                }
            }
            let Some(i) = desk.pending.iter().position(|p| !p.claimed && !p.closed) else {
                return Ok(Value::Null);
            };
            let next = &desk.pending[i];
            if i > 0
                && (!next.independent()
                    || desk.pending[..i]
                        .iter()
                        .any(|p| !p.independent() || p.payload["page"] == next.payload["page"]))
            {
                return Ok(Value::Null);
            }
            let Desk {
                pending,
                profiles,
                login,
                ..
            } = &mut *desk;
            let next = &mut pending[i];
            if next.payload["rememberable"] == true {
                let origin = next.payload["site"]["origin"]
                    .as_str()
                    .ok_or(Code::Invalid)?;
                if sites::scope(env, origin)?.is_none() {
                    // An updated suffix list can invalidate an older grant. Do
                    // not release a native WebView under that grant.
                    next.payload["rememberable"] = json!(false);
                    next.payload["consent"] = json!(true);
                    next.access.as_mut().ok_or(Code::Stale)?.require_consent();
                }
            }
            if next.payload["create"] == true
                && next.payload["download"] != true
                && next.payload["shared"] != true
            {
                let name = profiles.for_page(env, &next.payload)?;
                // A temporary partition can outlive a crash even if the owner
                // never saved a login. Commit the initial empty settings before
                // Android can create it, without recording the site or task.
                let current = login.as_mut().ok_or(Code::Storage)?;
                if current.revision == 0 {
                    let mut initial = current.clone();
                    initial.persist(env, vault)?;
                    *current = initial;
                }
                next.payload["profile"] = json!(name);
            }
            next.claimed = true;
            return Ok(next.payload.clone());
        }
        let Desk { pending, pages, .. } = &mut *desk;
        let pending = pending
            .iter_mut()
            .find(|p| request["operation"] == p.operation)
            .ok_or(Code::Stale)?;
        if !pending.claimed || pending.closed || pending.result.is_some() {
            return Err(Code::Stale);
        }
        let id = pending.payload["page"].as_str().ok_or(Code::Stale)?;
        if pending.payload["create"] != true && !pages.contains_key(id) {
            return Err(Code::Stale);
        }
        if op == "current" {
            return Ok(json!(true));
        }
        if !matches!(op, "finish" | "download") {
            return Err(Code::Invalid);
        }
        if request["failed"] != true {
            if pending.handoff() && !pending.returned {
                return Err(Code::Denied);
            }
            if let Some(revision) = request["revision"].as_u64() {
                if let Some(page) = pages.get_mut(id) {
                    page.revision = page.revision.max(revision);
                }
                pending.payload["finishedRevision"] = json!(revision);
            }
        }
        let receipt = pending.operation.clone();
        let download = pending.payload["download"] == true;
        if download && op != "download" && request["failed"] != true {
            return Err(Code::Denied);
        }
        let capture = pending.payload["tool"] == "browser_capture" || download;
        let limit = if download {
            dalapp_kernel::resources::MAX_INPUT_BYTES
        } else {
            MAX_FILE_BYTES
        };
        pending.result = Some(if request["failed"] == true {
            Outcome::Failed { receipt }
        } else if let Some(bytes) = bytes {
            if !capture || bytes.is_empty() || bytes.len() > limit {
                return Err(Code::Invalid);
            }
            if download {
                Outcome::Download {
                    receipt,
                    bytes,
                    name: metadata["filename"]
                        .as_str()
                        .ok_or(Code::Content)?
                        .to_owned(),
                    mime: metadata["mime"]
                        .as_str()
                        .unwrap_or("application/octet-stream")
                        .to_owned(),
                }
            } else {
                Outcome::Bytes { receipt, bytes }
            }
        } else {
            if capture {
                return Err(Code::Invalid);
            }
            Outcome::Data {
                receipt,
                value: request["result"].clone(),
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
                .fetch(
                    network,
                    &json!({"url":url,"method":"GET","initial":true,"main":true}),
                )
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
            let mut payload = json!({});
            operation::site(&desk, &target.assistant, args, &mut payload, false).is_ok()
                && matches!(payload["mode"].as_str(), Some("public" | "static"))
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
            let Ok(payload) = operation::prepare(&mut desk, view) else {
                return Ok(Outcome::NotSent);
            };
            desk.pending.push(Pending {
                access: Access::new(&payload, &self.1)?,
                operation: view.operation.clone(),
                payload,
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
            let missing = desk.pending[i].payload["create"] == false
                && desk.pending[i].payload["page"]
                    .as_str()
                    .is_none_or(|id| !desk.pages.contains_key(id));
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
                let page = pending.payload["page"]
                    .as_str()
                    .ok_or(Error::Invalid)?
                    .to_owned();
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
                                    revision: pending.payload["finishedRevision"]
                                        .as_u64()
                                        .unwrap_or(0),
                                    access: pending.access,
                                    mode: pending.payload["mode"]
                                        .as_str()
                                        .ok_or(Error::Invalid)?
                                        .into(),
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
