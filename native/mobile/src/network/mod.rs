pub(crate) mod dns;
mod node;
mod prepare;
mod protocol;
mod route;
mod transport;
mod web;

pub(crate) use transport::{TransportRoute, WebGateway, WebRoute};

use super::{
    Bridge, Code,
    assembly::{load_bytes, stage, transport},
};
use dalapp_resident::{Http, HttpRequest};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject, JValue},
};
use protocol::{
    NetworkAction, NetworkLatency, NetworkManagementReply, NetworkPanel, NetworkPanelNode,
    NetworkPanelSource, NetworkPanelStatus, NetworkRequest,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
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
    fn view(&self, skipped: usize, broken: bool, channel: bool, installed: bool) -> NetworkPanel {
        use NetworkPanelStatus as Status;
        use std::collections::{BTreeMap, BTreeSet};
        let selected = self.selected();
        let active = self.enabled && selected.is_some();
        let can_split = active && route::available();
        let split = can_split && self.domestic_direct;
        let status = if broken {
            Status::Broken
        } else if self.enabled && selected.is_none() {
            Status::Choose
        } else if !channel {
            Status::NoChannel
        } else if !self.enabled {
            if selected.is_some() {
                Status::System
            } else {
                Status::Unselected
            }
        } else if !installed && selected.is_some_and(Node::requires_core) {
            Status::MissingCore
        } else if split {
            Status::Split
        } else {
            Status::Node
        };
        let subscriptions: BTreeSet<_> = self
            .sources
            .iter()
            .filter(|source| source.url.is_some())
            .map(|source| source.id.as_str())
            .collect();
        let mut single_nodes = BTreeMap::new();
        let nodes = self
            .nodes
            .iter()
            .map(|node| {
                single_nodes
                    .entry(node.source_id.as_str())
                    .and_modify(|entry| *entry = None)
                    .or_insert(Some(node.id.as_str()));
                let checked = Some(&node.id) == self.selected_id.as_ref();
                NetworkPanelNode {
                    id: node.id.clone(),
                    name: node.name.clone(),
                    source_id: node.source_id.clone(),
                    secret: node::fields(&node.config),
                    copy_on_edit: subscriptions.contains(node.source_id.as_str()),
                    selected: checked,
                    active: self.enabled && checked,
                }
            })
            .collect();
        let sources = self
            .sources
            .iter()
            .map(|source| {
                let edit_node = if source.url.is_none() {
                    single_nodes
                        .get(source.id.as_str())
                        .copied()
                        .flatten()
                        .map(str::to_owned)
                } else {
                    None
                };
                NetworkPanelSource {
                    id: source.id.clone(),
                    name: source.name.clone(),
                    secret: source.url.clone(),
                    edit_node,
                }
            })
            .collect();
        NetworkPanel {
            revision: self.revision,
            enabled: self.enabled,
            status,
            selected: selected.map(|node| node.name.clone()),
            nodes,
            sources,
            skipped_nodes: skipped,
            rules_unavailable: active && !can_split,
            can_toggle: !broken && (self.enabled || selected.is_some()),
            can_test: matches!(status, Status::Node | Status::Split),
            split,
            can_split,
            test_url: TEST.to_owned(),
        }
    }
    fn replace(&mut self, id: &str, nodes: Vec<Node>) {
        self.nodes.retain(|node| node.source_id != id);
        self.nodes.extend(nodes);
        if self.selected().is_none() {
            self.selected_id = None;
        }
    }
    fn edit(&mut self, action: &NetworkAction, io: &mut Inputs<'_, '_>) -> Bridge<usize> {
        fn label(name: &str) -> Bridge<&str> {
            let text = name.trim();
            if text.is_empty() || text.chars().any(char::is_control) || text.chars().count() > 256 {
                return Err(Code::Invalid);
            }
            Ok(text)
        }
        match action {
            NetworkAction::Enable { value } => {
                if *value && self.selected().is_none() {
                    return Err(Code::Missing);
                }
                self.enabled = *value;
            }
            NetworkAction::Domestic { value } => {
                if !self.enabled || self.selected().is_none() {
                    return Err(Code::Missing);
                }
                if *value && !route::available() {
                    return Err(Code::Content);
                }
                self.domestic_direct = *value;
            }
            NetworkAction::Select { id } => {
                if !self.nodes.iter().any(|n| &n.id == id) {
                    return Err(Code::Stale);
                }
                self.selected_id = Some(id.clone());
            }
            NetworkAction::Delete { id } => {
                let index = self
                    .sources
                    .iter()
                    .position(|s| &s.id == id)
                    .ok_or(Code::Stale)?;
                self.sources.remove(index);
                self.replace(id, Vec::new());
            }
            NetworkAction::Add { input, name } => {
                let input = input.trim();
                if input.len() > MAX {
                    return Err(Code::Budget);
                }
                let url = subscription(input, false)?;
                let id = self.new_id()?;
                let (mut nodes, skipped) = io.nodes(&id, input, url.as_ref())?;
                let label = if name.trim().is_empty() {
                    url.as_ref()
                        .and_then(Url::host_str)
                        .unwrap_or(&nodes[0].name)
                        .to_string()
                } else {
                    label(name)?.to_string()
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
            NetworkAction::Refresh { id } | NetworkAction::Source { id, .. } => {
                let source = self
                    .sources
                    .iter_mut()
                    .find(|s| &s.id == id)
                    .ok_or(Code::Stale)?;
                let raw = if let NetworkAction::Source { name, url, .. } = action {
                    source.name = label(name)?.to_owned();
                    if url == &source.url {
                        return Ok(0);
                    }
                    url.as_deref()
                } else {
                    source.url.as_deref()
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
            NetworkAction::Node {
                id,
                name,
                fields,
                link,
            } => {
                let id = id.as_str();
                let label = label(name)?;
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
                let config = node::edited(&original.config, fields, link.as_deref())?;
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
    fn change(
        self: &Arc<Self>,
        env: &mut JNIEnv,
        req: &NetworkRequest,
        vault: &JObject,
        codec: &JObject,
        http: Arc<dyn Http>,
        browser: &super::browser::Browser,
    ) -> Bridge<NetworkManagementReply> {
        let action = &req.operation;
        let mut old = self.state.read().map_err(|_| Code::Storage)?.clone();
        if old.is_none() && matches!(action, NetworkAction::Read | NetworkAction::Reset) {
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
        let installed = req.core_installed;
        let channel = self.raw.is_some();
        if matches!(action, NetworkAction::Read) {
            return Ok(NetworkManagementReply::Panel(
                state.view(0, broken, channel, installed),
            ));
        }
        if broken != matches!(action, NetworkAction::Reset) {
            return Err(Code::Stale);
        }
        if req.revision != state.revision {
            return Err(Code::Stale);
        }
        let mut io = Inputs { env, codec, http };
        if matches!(action, NetworkAction::Test) {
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
            return Ok(NetworkManagementReply::Latency(NetworkLatency {
                elapsed: i64::try_from(start.elapsed().as_millis()).map_err(|_| Code::Budget)?,
                revision: state.revision,
            }));
        }
        let skipped = if broken {
            0
        } else {
            state.edit(action, &mut io)?
        };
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
        Ok(NetworkManagementReply::Panel(
            state.view(skipped, false, channel, installed),
        ))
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
    let req: NetworkRequest = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let (network, browser) = {
        let current = super::slot()?;
        current.resident(handle)?;
        (
            current.network.clone().ok_or(Code::Denied)?,
            current.browser.clone().ok_or(Code::Denied)?,
        )
    };
    if matches!(req.operation, NetworkAction::ReleaseRoute) {
        // Only the owner-operated Android installer can use this platform bridge.
        let route = network
            .transport("https://github.com/", &Arc::default())
            .map_err(|_| Code::Unavailable)?;
        let reply = protocol::ReleaseRoute { route };
        return super::output(env, &serde_json::to_vec(&reply).map_err(|_| Code::Invalid)?);
    }
    let http = transport(env, channel, Some(network.clone()))?;
    let state = network.change(env, &req, vault, codec, http, &browser)?;
    super::output(env, &serde_json::to_vec(&state).map_err(|_| Code::Invalid)?)
}
