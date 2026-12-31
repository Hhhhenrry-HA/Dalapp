pub(crate) mod dns;
mod node;
mod prepare;
mod route;
mod web;

use super::{
    Bridge, Code,
    assembly::{load_bytes, stage, transport},
};
use dalapp_resident::{Http, HttpRequest};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JValue},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    io::Read,
    sync::{Arc, RwLock},
    time::Instant,
};
use url::Url;

const KEY: &str = "!network";
const MAX: usize = 1 << 20;
const TEST: &str = "https://www.gstatic.com/generate_204";

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Node {
    id: String,
    name: String,
    source_id: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    reality_pq: Option<bool>,
    config: Value,
}
#[derive(Clone, Serialize, Deserialize)]
struct Source {
    id: String,
    name: String,
    url: Option<String>,
}
#[derive(Default, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct State {
    revision: u64,
    // Only live sockets, tabs and first-connection checks refer to this value.
    #[serde(skip)]
    route_epoch: u64,
    enabled: bool,
    domestic_direct: bool,
    selected_id: Option<String>,
    nodes: Vec<Node>,
    sources: Vec<Source>,
    serial: u64,
}
impl State {
    fn load(env: &mut JNIEnv, vault: &JObject) -> Bridge<Option<Self>> {
        match load_bytes(env, vault, KEY).map_err(Code::from)? {
            None => Ok(Some(Self::default())),
            Some(data) => Ok(serde_json::from_slice(&data).ok()),
        }
    }

    fn selected(&self) -> Option<&Node> {
        self.nodes
            .iter()
            .find(|n| Some(&n.id) == self.selected_id.as_ref())
    }
    fn new_id(&mut self) -> Bridge<String> {
        self.serial = self.serial.checked_add(1).ok_or(Code::Budget)?;
        Ok(self.serial.to_string())
    }
    fn active_route(&self) -> Option<(Option<&str>, bool)> {
        self.enabled.then(|| {
            (
                self.selected_id.as_deref(),
                self.domestic_direct && route::available(),
            )
        })
    }
    fn view(&self, skipped: usize, broken: bool, channel: bool, installed: bool) -> Value {
        let mut state = json!(self);
        let selected = self.selected();
        let active = self.enabled && selected.is_some();
        let split = active && self.domestic_direct && route::available();
        let status = if broken {
            "broken"
        } else if self.enabled && selected.is_none() {
            "choose"
        } else if !channel {
            "no_channel"
        } else if !self.enabled {
            if selected.is_some() {
                "system"
            } else {
                "unselected"
            }
        } else if !installed && selected.is_some_and(Node::requires_core) {
            "missing_core"
        } else if split {
            "split"
        } else {
            "node"
        };
        for (row, node) in state["nodes"]
            .as_array_mut()
            .expect("nodes")
            .iter_mut()
            .zip(&self.nodes)
        {
            row["config"] = node::fields(&node.config);
            let checked = Some(&node.id) == self.selected_id.as_ref();
            row["selected"] = json!(checked);
            row["active"] = json!(self.enabled && checked);
        }
        state["skippedNodes"] = json!(skipped);
        state["status"] = json!(status);
        state["selected"] = json!(selected.map(|n| &n.name));
        state["canToggle"] = json!(!broken && (self.enabled || selected.is_some()));
        state["canTest"] = json!(matches!(status, "node" | "split"));
        state["canSplit"] = json!(active && route::available());
        state["split"] = json!(split);
        state["rulesUnavailable"] = json!(active && !route::available());
        state["testUrl"] = json!(TEST);
        state
    }
    fn replace(&mut self, id: &str, nodes: Vec<Node>) {
        self.nodes.retain(|node| node.source_id != id);
        self.nodes.extend(nodes);
        if self.selected().is_none() {
            self.selected_id = None;
        }
    }
    fn edit(&mut self, req: &Value, io: &mut Inputs<'_, '_>) -> Bridge<usize> {
        let key = || req["id"].as_str().ok_or(Code::Invalid);
        let value = || req["value"].as_bool().ok_or(Code::Invalid);
        let name = || {
            req["name"]
                .as_str()
                .map(str::trim)
                .filter(|s| {
                    !s.is_empty() && !s.chars().any(char::is_control) && s.chars().count() <= 256
                })
                .ok_or(Code::Invalid)
        };
        match req["action"].as_str().ok_or(Code::Invalid)? {
            "enable" => {
                let enabled = value()?;
                if enabled && self.selected().is_none() {
                    return Err(Code::Missing);
                }
                self.enabled = enabled;
            }
            "domestic" => {
                if !self.enabled || self.selected().is_none() {
                    return Err(Code::Missing);
                }
                if value()? && !route::available() {
                    return Err(Code::Content);
                }
                self.domestic_direct = value()?;
            }
            "select" => {
                let id = key()?;
                if !self.nodes.iter().any(|n| n.id == id) {
                    return Err(Code::Stale);
                }
                self.selected_id = Some(id.into());
            }
            "delete" => {
                let id = key()?;
                let index = self
                    .sources
                    .iter()
                    .position(|s| s.id == id)
                    .ok_or(Code::Stale)?;
                self.sources.remove(index);
                self.replace(id, Vec::new());
            }
            "add" => {
                let input = req["input"].as_str().ok_or(Code::Invalid)?.trim();
                if input.len() > MAX {
                    return Err(Code::Budget);
                }
                let url = subscription(input, false)?;
                let id = self.new_id()?;
                let (mut nodes, skipped) = io.nodes(&id, input, url.as_ref())?;
                let label = if req["name"].as_str().is_none_or(|s| s.trim().is_empty()) {
                    url.as_ref()
                        .and_then(Url::host_str)
                        .unwrap_or(&nodes[0].name)
                        .to_string()
                } else {
                    name()?.to_string()
                };
                if url.is_none() && nodes.len() == 1 {
                    nodes[0].name = label.clone();
                }
                self.sources.push(Source {
                    id: id.clone(),
                    name: label,
                    url: url.map(Into::into),
                });
                self.replace(&id, nodes);
                return Ok(skipped);
            }
            op @ ("refresh" | "source") => {
                let id = key()?;
                let source = self
                    .sources
                    .iter_mut()
                    .find(|s| s.id == id)
                    .ok_or(Code::Stale)?;
                if op == "source" {
                    source.name = name()?.into();
                }
                if op == "refresh" || req["url"].as_str() != source.url.as_deref() {
                    let raw = if op == "refresh" {
                        source.url.as_deref()
                    } else {
                        req["url"].as_str()
                    }
                    .ok_or(Code::Invalid)?;
                    if source.url.is_none() {
                        return Err(Code::Invalid);
                    }
                    let url = subscription(raw.trim(), true)?.ok_or(Code::Invalid)?;
                    let (nodes, skipped) = io.nodes(id, "", Some(&url))?;
                    source.url = Some(url.into());
                    self.replace(id, nodes);
                    return Ok(skipped);
                }
            }
            "node" => {
                let id = key()?;
                let label = name()?;
                let index = self
                    .nodes
                    .iter()
                    .position(|n| n.id == id)
                    .ok_or(Code::Stale)?;
                let original = &self.nodes[index];
                let mut source = original.source_id.clone();
                let source_index = self
                    .sources
                    .iter()
                    .position(|s| s.id == source)
                    .ok_or(Code::Stale)?;
                let copy = self.sources[source_index].url.is_some();
                let config = node::edited(&original.config, req)?;
                if copy {
                    source = self.new_id()?;
                }
                let mut node = node::node(&source, config).ok_or(Code::Invalid)?;
                node.name = label.into();
                if copy {
                    self.sources.push(Source {
                        id: source,
                        name: label.into(),
                        url: None,
                    });
                    self.nodes.push(node);
                } else {
                    if node.id != id && self.nodes.iter().any(|n| n.id == node.id) {
                        return Err(Code::Conflict);
                    }
                    if self.selected_id.as_deref() == Some(id) {
                        self.selected_id = Some(node.id.clone());
                    }
                    if self.nodes.iter().filter(|n| n.source_id == source).count() == 1 {
                        self.sources[source_index].name = label.into();
                    }
                    self.nodes[index] = node;
                }
            }
            _ => return Err(Code::Invalid),
        }
        Ok(0)
    }
}

fn subscription(input: &str, explicit: bool) -> Bridge<Option<Url>> {
    if input.contains(['\n', '\r'])
        || !input
            .get(..8)
            .is_some_and(|s| s.eq_ignore_ascii_case("https://"))
    {
        return if explicit {
            Err(Code::Invalid)
        } else {
            Ok(None)
        };
    }
    let authority = input[8..].split(['/', '?', '#']).next().unwrap_or_default();
    let url = Url::parse(input).map_err(|_| Code::Invalid)?;
    if !explicit
        && authority
            .rsplit_once(':')
            .is_some_and(|(_, port)| port.parse::<u16>().is_ok())
        && url.path() == "/"
        && url.query().is_none()
    {
        return Ok(None);
    }
    if authority.contains('@')
        || authority.ends_with(':')
        || !url.username().is_empty()
        || url.password().is_some()
        || url.host_str().is_none()
        || input.contains('\\')
    {
        return Err(Code::Invalid);
    }
    Ok(Some(url))
}

struct Inputs<'a, 'b> {
    env: &'a mut JNIEnv<'b>,
    codec: &'a JObject<'a>,
    http: Arc<dyn Http>,
}
impl Inputs<'_, '_> {
    fn get(&self, address: &str) -> Bridge<(u16, dalapp_resident::HttpBody)> {
        let request = HttpRequest {
            url: address,
            headers: &[("User-Agent", "Clash.Meta".into())],
            proxy: None,
            body: &[],
            cancel: &Arc::default(),
        };
        self.http.get(&request).map_err(|_| Code::Unavailable)
    }

    fn nodes(&mut self, id: &str, text: &str, url: Option<&Url>) -> Bridge<(Vec<Node>, usize)> {
        let mut source = String::new();
        let input = if let Some(url) = url {
            let (status, stream) = self.get(url.as_str())?;
            if !(200..300).contains(&status) {
                return Err(Code::Unavailable);
            }
            stream
                .take(MAX as u64 + 1)
                .read_to_string(&mut source)
                .map_err(|_| Code::Unavailable)?;
            if source.len() > MAX {
                return Err(Code::Budget);
            }
            source.as_str()
        } else {
            text
        };
        node::import(id, input, |raw| {
            let encoded = self
                .env
                .byte_array_from_slice(raw.as_bytes())
                .map_err(|_| Code::Storage)?;
            let result = self
                .env
                .call_method(self.codec, "decode", "([B)[B", &[JValue::Object(&encoded)])
                .and_then(|v| v.l());
            if self.env.exception_check().unwrap_or(true) {
                let _ = self.env.exception_clear();
                return Err(Code::Invalid);
            }
            let bytes = JByteArray::from(result.map_err(|_| Code::Invalid)?);
            let bytes = self
                .env
                .convert_byte_array(bytes)
                .map_err(|_| Code::Invalid)?;
            serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)
        })
    }
}

// A single encrypted, atomic record in the device vault. Snapshot for edits;
// a slow subscription download never locks the resident or request routing.
pub(super) struct Network {
    state: RwLock<Option<State>>,
    raw: Option<crate::http::JavaHttp>,
    vault: Option<jni::objects::GlobalRef>,
    vm: jni::JavaVM,
    probes: prepare::Probes,
}
impl Network {
    pub(crate) fn channel(&self) -> Bridge<&crate::http::JavaHttp> {
        self.raw.as_ref().ok_or(Code::Unavailable)
    }

    pub(super) fn restore(
        env: &mut JNIEnv,
        vault: &JObject,
        channel: &JObject,
    ) -> Bridge<Arc<Self>> {
        // Keep outbound traffic blocked until the vault can be read. A
        // temporary storage failure must not prevent opening the settings page.
        let state = match State::load(env, vault) {
            Ok(record) => record,
            Err(Code::Storage) => None,
            Err(error) => return Err(error),
        };
        Ok(Arc::new(Self {
            state: RwLock::new(state),
            raw: (!channel.is_null())
                .then(|| crate::http::JavaHttp::new(env, channel, None))
                .transpose()?,
            vault: (!vault.is_null())
                .then(|| env.new_global_ref(vault))
                .transpose()
                .map_err(|_| Code::Storage)?,
            vm: env.get_java_vm().map_err(|_| Code::Storage)?,
            probes: Default::default(),
        }))
    }
    pub(super) fn change(
        self: &Arc<Self>,
        env: &mut JNIEnv,
        req: &Value,
        vault: &JObject,
        codec: &JObject,
        http: Arc<dyn Http>,
        browser: &super::browser::Browser,
    ) -> Bridge<Value> {
        let action = req["action"].as_str().ok_or(Code::Invalid)?;
        let mut old = self.state.read().map_err(|_| Code::Storage)?.clone();
        if old.is_none() && matches!(action, "read" | "reset") {
            // Empty bytes also cover an unavailable Android key. Re-read on
            // confirmation so a recovered configuration is never overwritten.
            let mut live = self.state.write().map_err(|_| Code::Storage)?;
            if live.is_none() {
                *live = State::load(env, vault)?;
            }
            old.clone_from(&live);
        }
        let broken = old.is_none();
        let mut state = old.unwrap_or_default();
        let installed = req["coreInstalled"] == true;
        let channel = self.raw.is_some();
        if action == "read" {
            return Ok(state.view(0, broken, channel, installed));
        }
        if broken != (action == "reset") {
            return Err(Code::Stale);
        }
        if req["revision"].as_u64() != Some(state.revision) {
            return Err(Code::Stale);
        }
        let mut io = Inputs { env, codec, http };
        if action == "test" {
            if !state.enabled || state.selected().is_none() {
                return Err(Code::Missing);
            }
            let start = Instant::now();
            let tested = self.test(state.selected().ok_or(Code::Missing)?, state.route_epoch);
            if self
                .state
                .read()
                .map_err(|_| Code::Storage)?
                .as_ref()
                .map(|s| s.revision)
                != Some(state.revision)
            {
                return Err(Code::Stale);
            }
            tested?;
            return Ok(json!({"elapsed":start.elapsed().as_millis(), "revision":state.revision}));
        }
        let skipped = if broken { 0 } else { state.edit(req, &mut io)? };
        let mut live = self.state.write().map_err(|_| Code::Storage)?;
        if live.as_ref().map(|s| s.revision) != (!broken).then_some(state.revision) {
            return Err(Code::Stale);
        }
        // Keep a simultaneous handshake only for byte-identical nodes. Changing
        // the endpoint or removing its source retires the learned setting.
        if let Some(current) = &*live {
            let learned: std::collections::HashMap<_, _> = current
                .nodes
                .iter()
                .filter_map(|n| Some((n.id.as_str(), n.reality_pq?)))
                .collect();
            for node in &mut state.nodes {
                node.reality_pq = learned.get(node.id.as_str()).copied();
            }
        }
        state.revision = state.revision.checked_add(1).ok_or(Code::Budget)?;
        let bytes = serde_json::to_vec(&state).map_err(|_| Code::Invalid)?;
        if bytes.len() > MAX {
            return Err(Code::Budget);
        }
        stage(env, vault, KEY, &bytes).map_err(Code::from)?;
        let switched = live
            .as_ref()
            .is_none_or(|old| old.active_route() != state.active_route());
        if switched {
            state.route_epoch = state.revision;
        }
        *live = Some(state.clone());
        drop(live);
        if switched {
            self.probes.retire(state.route_epoch);
            browser.retire_routes(state.route_epoch);
        }
        Ok(state.view(skipped, false, channel, installed))
    }
}

pub(super) fn request(
    env: &mut JNIEnv,
    handle: i64,
    request: &JByteArray,
    vault: &JObject,
    channel: &JObject,
    codec: &JObject,
) -> Bridge<jni::sys::jbyteArray> {
    if !(1..=MAX * 4).contains(&super::length(env, request)?) {
        return Err(Code::Budget);
    }
    let raw = env.convert_byte_array(request).map_err(|_| Code::Invalid)?;
    let req: Value = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let (network, browser) = {
        let current = super::slot()?;
        current.resident(handle)?;
        (
            current.network.clone().ok_or(Code::Denied)?,
            current.browser.clone().ok_or(Code::Denied)?,
        )
    };
    if req["action"] == "release_route" {
        // Only the owner-operated Android installer can use this platform bridge.
        let route = network
            .proxy("https://github.com/", None, &Arc::default())
            .map_err(|_| Code::Unavailable)?;
        return super::output(env, json!({"route":route}).to_string().as_bytes());
    }
    let http = transport(env, channel, Some(network.clone()))?;
    let state = network.change(env, &req, vault, codec, http, &browser)?;
    super::output(env, &serde_json::to_vec(&state).map_err(|_| Code::Invalid)?)
}
