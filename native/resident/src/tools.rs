//! Ordinary-startup ResourceHost assembly for external and local tool services
//! (Web search/fetch, MCP over HTTP, local retrieval corpora, media generation,
//! and an optional platform delegate such as isolated host commands).
//!
//! Credentials, endpoints and proxies live in the host's private store, never in
//! the home database or tool calls. Every installed binding matches the exact
//! resource `(id, revision, kind)`; updating or deleting the resource in the home
//! immediately invalidates availability and dispatch.
pub(crate) mod sources;
use super::{Dispatch, Http, HttpBody, HttpRequest};
use dalapp_adapters::{
    image::{Engine, Profile, image_route},
    mcp::{Exchange, Mcp},
    media_gen::MediaGen,
    search::{Corpus, Document, Tavily, WebFetch, WireReply},
};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Item, Kind, MAX_FILE_BYTES, McpTool, Outcome, Request, ResourceHost},
};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    io::{BufRead, Cursor, Read},
    sync::{
        Arc, RwLock,
        atomic::{AtomicBool, Ordering},
    },
};

const MAX_RESPONSE_BYTES: usize = MAX_FILE_BYTES * 2;
const MAX_MCP_BYTES: usize = 2 << 20;
type McpSession<'a> =
    Box<dyn FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<Cursor<Vec<u8>>>> + 'a>;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct RetrievalDoc {
    pub source: String,
    pub text: String,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum ToolConfig {
    /// Tavily-compatible `/search` endpoint.
    WebSearch {
        #[serde(default)]
        exa: bool,
        endpoint: String,
        credential: String,
        #[serde(default)]
        proxy: Option<String>,
        #[serde(default = "default_max_results")]
        max_results: usize,
    },
    /// Bounded HTTP GET web page fetcher (rejects private/loopback literals).
    WebFetch {
        #[serde(default)]
        proxy: Option<String>,
    },
    /// Streamable HTTP JSON-RPC MCP server endpoint.
    Mcp {
        #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
        headers: BTreeMap<String, String>,
        endpoint: String,
        #[serde(default)]
        credential: Option<String>,
        #[serde(default)]
        proxy: Option<String>,
    },
    /// Local immutable document corpus for `retrieve`.
    Retrieval { documents: Vec<RetrievalDoc> },
    Image {
        endpoint: String,
        credential: String,
        profile: Box<Profile>,
    },
    /// OpenAI-compatible image/audio or verified binary media generation endpoint.
    MediaGen {
        endpoint: String,
        credential: String,
        #[serde(default)]
        proxy: Option<String>,
        model: String,
    },
}

impl ToolConfig {
    pub fn search(exa: bool, endpoint: String, credential: String) -> Self {
        Self::WebSearch {
            exa,
            endpoint,
            credential,
            proxy: None,
            max_results: default_max_results(),
        }
    }
}

fn default_max_results() -> usize {
    5
}

impl std::fmt::Debug for ToolConfig {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::WebSearch {
                endpoint,
                max_results,
                ..
            } => f
                .debug_struct("WebSearch")
                .field("endpoint", endpoint)
                .field("max_results", max_results)
                .finish_non_exhaustive(),
            Self::WebFetch { proxy } => f.debug_struct("WebFetch").field("proxy", proxy).finish(),
            Self::Mcp { endpoint, .. } => f
                .debug_struct("Mcp")
                .field("endpoint", endpoint)
                .finish_non_exhaustive(),
            Self::Retrieval { documents } => f
                .debug_struct("Retrieval")
                .field("documents", &documents.len())
                .finish(),
            Self::Image { .. } => f.write_str("Image(..)"),
            Self::MediaGen {
                endpoint, model, ..
            } => f
                .debug_struct("MediaGen")
                .field("endpoint", endpoint)
                .field("model", model)
                .finish_non_exhaustive(),
        }
    }
}

/// Host-stored connection record for one registered resource item revision.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ToolBinding {
    pub id: String,
    pub revision: i64,
    pub kind: Kind,
    pub config: ToolConfig,
}

impl ToolBinding {
    /// A channel can be selected before its required fields are filled.
    /// Such drafts stay in the vault, never in the tool catalog.
    pub fn channel_ready(&self) -> Result<bool> {
        match &self.config {
            ToolConfig::WebSearch {
                endpoint,
                credential,
                ..
            } if endpoint.is_empty() || credential.is_empty() => {
                if !endpoint.is_empty() {
                    check_http_url(endpoint)?;
                }
                check_secret(credential, false)?;
                return Ok(false);
            }
            ToolConfig::Image {
                endpoint,
                credential,
                profile,
            } => {
                let missing = endpoint.is_empty()
                    || match profile.engine {
                        Engine::Comfly => {
                            profile.workflow.trim().is_empty() || profile.nodes.trim().is_empty()
                        }
                        Engine::Responses => {
                            profile.main_model.trim().is_empty() || profile.model.trim().is_empty()
                        }
                        _ => profile.model.trim().is_empty(),
                    };
                if missing {
                    if !endpoint.is_empty() {
                        check_http_url(endpoint)?;
                    }
                    check_secret(credential, false)?;
                    return Ok(false);
                }
                profile.parameters()?;
            }
            ToolConfig::WebSearch { .. } | ToolConfig::MediaGen { .. } => {}
            _ => return Err(Error::Invalid),
        }
        self.check()?;
        Ok(true)
    }

    pub fn check(&self) -> Result<()> {
        if self.id.is_empty() || self.revision < 1 {
            return Err(Error::Invalid);
        }
        match (&self.kind, &self.config) {
            (
                Kind::Web,
                ToolConfig::WebSearch {
                    endpoint,
                    credential,
                    proxy,
                    max_results,
                    ..
                },
            ) => {
                check_http_url(endpoint)?;
                check_secret(credential, true)?;
                check_proxy(proxy.as_deref())?;
                if !(1..=dalapp_kernel::resources::MAX_WEB_RESULTS).contains(max_results) {
                    return Err(Error::Invalid);
                }
            }
            (Kind::Web, ToolConfig::WebFetch { proxy }) => {
                check_proxy(proxy.as_deref())?;
            }
            (
                Kind::Image,
                ToolConfig::Image {
                    endpoint,
                    credential,
                    profile,
                },
            ) => {
                check_http_url(&profile.path(endpoint)?)?;
                check_secret(credential, false)?;
            }
            (
                Kind::Mcp,
                ToolConfig::Mcp {
                    headers,
                    endpoint,
                    credential,
                    proxy,
                },
            ) => {
                check_http_url(endpoint)?;
                check_mcp(endpoint, headers, credential.as_deref())?;
                if let Some(c) = credential {
                    check_secret(c, false)?;
                }
                check_proxy(proxy.as_deref())?;
            }
            (Kind::Retrieval, ToolConfig::Retrieval { documents }) => {
                let docs = documents
                    .iter()
                    .map(|d| Document {
                        source: d.source.clone(),
                        text: d.text.clone(),
                    })
                    .collect();
                let _ = Corpus::new(docs)?;
            }
            (
                Kind::Image | Kind::Audio | Kind::Video,
                ToolConfig::MediaGen {
                    endpoint,
                    credential,
                    proxy,
                    model,
                },
            ) => {
                check_http_url(endpoint)?;
                check_secret(credential, false)?;
                check_proxy(proxy.as_deref())?;
                if model.trim().is_empty()
                    || model.len() > 256
                    || model.chars().any(char::is_control)
                {
                    return Err(Error::Invalid);
                }
            }
            _ => return Err(Error::Invalid),
        }
        Ok(())
    }
}

pub enum SavedTool {
    Absent,
    Unreadable,
    Found(ToolBinding),
}

impl ToolConfig {
    pub fn image_catalog(&self, http: &dyn Http) -> Result<Vec<String>> {
        let Self::Image {
            endpoint,
            credential,
            profile,
        } = self
        else {
            return Err(Error::Invalid);
        };
        let protocol = match profile.engine {
            Engine::Responses => super::Protocol::Responses,
            Engine::Images => super::Protocol::ChatCompletions,
            #[cfg(feature = "gemini")]
            Engine::Gemini => super::Protocol::GenerateContent,
            _ => return Err(Error::Invalid),
        };
        let base = profile.api_base(endpoint)?;
        let address = base.split_once('?').map_or(base.as_str(), |(url, _)| url);
        let connection = super::Connection {
            service: "drawing".into(),
            revision: 1,
            protocol,
            address: address.into(),
            credential: credential.clone(),
            auth: super::Auth::Native,
            proxy: None,
        };
        connection.check()?;
        super::connect::collect_models(&connection, http, Arc::default(), |cursor| {
            let mut url = image_route(&base, "/models");
            super::connect::append_cursor(&mut url, cursor)?;
            Ok(url)
        })
    }
}

enum Installed {
    WebSearch {
        exa: bool,
        endpoint: String,
        credential: String,
        proxy: Option<String>,
        max_results: usize,
    },
    WebFetch {
        proxy: Option<String>,
    },
    Mcp {
        headers: BTreeMap<String, String>,
        endpoint: String,
        credential: Option<String>,
        proxy: Option<String>,
        observed: RwLock<Option<dalapp_kernel::resources::McpCost>>,
    },
    Retrieval(Corpus),
    Image {
        endpoint: String,
        credential: String,
        profile: Box<Profile>,
        parameters: serde_json::Value,
    },
    MediaGen {
        endpoint: String,
        credential: String,
        proxy: Option<String>,
        model: String,
    },
}

struct Entry {
    revision: i64,
    kind: Kind,
    backend: Installed,
}

type PortraitRenderer = dyn Fn(&[u8], bool) -> Result<Vec<u8>> + Send + Sync;
type ImageDecoder = dyn Fn(&[u8]) -> Result<serde_json::Value> + Send + Sync;

/// Composable `ResourceHost` assembled on ordinary startup.
pub struct ToolHost {
    http: Arc<dyn Http>,
    image_decoder: Option<Box<ImageDecoder>>,
    portrait_renderer: Option<Box<PortraitRenderer>>,
    speech: Option<Box<dyn dalapp_kernel::resources::VoiceGenerator>>,
    entries: RwLock<BTreeMap<String, Arc<Entry>>>,
    device_mcp: Option<Box<dyn ResourceHost + Send + Sync>>,
    extra: Option<Box<dyn ResourceHost + Send + Sync>>,
}

impl ToolHost {
    pub fn new(http: Arc<dyn Http>) -> Self {
        Self {
            http,
            entries: RwLock::default(),
            image_decoder: None,
            portrait_renderer: None,
            speech: None,
            device_mcp: None,
            extra: None,
        }
    }

    pub fn with_portrait_renderer(
        mut self,
        renderer: impl Fn(&[u8], bool) -> Result<Vec<u8>> + Send + Sync + 'static,
    ) -> Self {
        self.portrait_renderer = Some(Box::new(renderer));
        self
    }
    pub fn with_image_decoder(
        mut self,
        decoder: impl Fn(&[u8]) -> Result<serde_json::Value> + Send + Sync + 'static,
    ) -> Self {
        self.image_decoder = Some(Box::new(decoder));
        self
    }

    pub fn with_voice(
        mut self,
        voice: impl dalapp_kernel::resources::VoiceGenerator + 'static,
    ) -> Self {
        self.speech = Some(Box::new(voice));
        self
    }

    pub fn with_device_mcp(mut self, host: impl ResourceHost + Send + 'static) -> Self {
        self.device_mcp = Some(Box::new(host));
        self
    }

    fn delegate(&self, item: &Item) -> Option<&(dyn ResourceHost + Send + Sync)> {
        self.device_mcp
            .as_deref()
            .filter(|host| matches!(item.kind, Kind::Mcp | Kind::Command) && host.available(item))
            .or(self.extra.as_deref())
    }

    pub fn with_extra(mut self, extra: impl ResourceHost + Send + 'static) -> Self {
        self.extra = Some(Box::new(extra));
        self
    }

    /// Install a verified host binding matching the exact registered `Item`.
    pub fn bind(&mut self, item: &Item, binding: ToolBinding) -> Result<()> {
        if self
            .entries
            .get_mut()
            .map_err(|_| Error::Poisoned)?
            .contains_key(&item.id)
        {
            return Err(Error::Conflict);
        }
        self.replace(item, binding)
    }

    pub fn unbind(&self, id: &str) {
        self.entries
            .write()
            .unwrap_or_else(|e| e.into_inner())
            .remove(id);
    }

    /// Publish the committed revision. Calls already dispatched retain their
    /// original connection, without holding a lock across transport I/O.
    pub fn replace(&self, item: &Item, binding: ToolBinding) -> Result<()> {
        self.replace_on_commit(|prepare| prepare(item, binding))?.1
    }

    /// Prepare the complete runtime entry inside the caller's edit transaction.
    /// Do not hold the entries lock while taking the database lock. A failed
    /// live publication is independent of the committed registration.
    pub fn replace_on_commit<T>(
        &self,
        commit: impl FnOnce(&mut dyn FnMut(&Item, ToolBinding) -> Result<()>) -> Result<T>,
    ) -> Result<(T, Result<()>)> {
        let mut next = None;
        let result = commit(&mut |item, binding| {
            next = Some((
                item.id.clone(),
                Arc::new(self.prepare_entry(item, binding)?),
            ));
            Ok(())
        })?;
        let live = if let Some((id, entry)) = next {
            self.entries
                .write()
                .map(|mut entries| {
                    entries.insert(id, entry);
                })
                .map_err(|_| Error::Poisoned)
        } else {
            Ok(())
        };
        Ok((result, live))
    }

    fn prepare_entry(&self, item: &Item, binding: ToolBinding) -> Result<Entry> {
        binding.check()?;
        if binding.id != item.id || binding.revision != item.revision || binding.kind != item.kind {
            return Err(Error::Stale);
        }
        let backend = match binding.config {
            ToolConfig::WebSearch {
                exa,
                endpoint,
                credential,
                proxy,
                max_results,
            } => {
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::WebSearch {
                    exa,
                    endpoint,
                    credential,
                    proxy,
                    max_results,
                }
            }
            ToolConfig::WebFetch { proxy } => {
                if !self.http.supports("https://example.com/") {
                    return Err(Error::Denied);
                }
                Installed::WebFetch { proxy }
            }
            ToolConfig::Mcp {
                headers,
                endpoint,
                credential,
                proxy,
            } => {
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::Mcp {
                    headers,
                    endpoint,
                    credential,
                    proxy,
                    observed: RwLock::default(),
                }
            }
            ToolConfig::Image {
                endpoint,
                credential,
                profile,
            } => {
                let endpoint = profile.path(&endpoint)?;
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::Image {
                    endpoint,
                    credential,
                    parameters: profile.parameters()?,
                    profile,
                }
            }
            ToolConfig::Retrieval { documents } => {
                let docs = documents
                    .into_iter()
                    .map(|d| Document {
                        source: d.source,
                        text: d.text,
                    })
                    .collect();
                Installed::Retrieval(Corpus::new(docs)?)
            }
            ToolConfig::MediaGen {
                endpoint,
                credential,
                proxy,
                model,
            } => {
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::MediaGen {
                    endpoint,
                    credential,
                    proxy,
                    model,
                }
            }
        };
        Ok(Entry {
            revision: item.revision,
            kind: item.kind,
            backend,
        })
    }

    /// Ordinary startup assembly across registered service items. One unreadable,
    /// outdated, or unsupported service never prevents other services from loading.
    pub fn install(
        &mut self,
        items: &[Item],
        mut load: impl FnMut(&str) -> Result<SavedTool>,
    ) -> Result<()> {
        for item in items {
            if !matches!(
                item.kind,
                Kind::Web | Kind::Mcp | Kind::Retrieval | Kind::Image | Kind::Audio | Kind::Video
            ) {
                continue;
            }
            match load(&item.id)? {
                SavedTool::Found(binding) => {
                    let _ = self.bind(item, binding);
                }
                SavedTool::Absent | SavedTool::Unreadable => (),
            }
        }
        Ok(())
    }

    fn lookup(&self, item: &Item) -> Option<Arc<Entry>> {
        self.entries
            .read()
            .unwrap_or_else(|e| e.into_inner())
            .get(&item.id)
            .filter(|e| e.revision == item.revision && e.kind == item.kind)
            .cloned()
    }

    fn post_bytes(
        &self,
        url: &str,
        headers: &[(&str, String)],
        body: &[u8],
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        Self::transfer(
            &self.http,
            url,
            headers,
            Some(body),
            proxy,
            cancelled,
            limit,
        )
    }

    fn get_bytes(
        &self,
        url: &str,
        headers: &[(&str, String)],
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        Self::transfer(&self.http, url, headers, None, proxy, cancelled, limit)
    }

    /// Anonymous reads never inherit a provider's headers. Keep the same
    /// cancellation and byte limits for the registered and built-in entries.
    pub fn fetch_public(
        http: &dyn Http,
        url: &str,
        proxy: Option<&str>,
        control: &Control<'_>,
        media: bool,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        let (accept, limit) = if media {
            ("image/*", MAX_FILE_BYTES)
        } else {
            ("text/html, text/plain, application/json", 512 << 10)
        };
        Self::cancellable(&|| control.cancelled(), |cancel| {
            let (status, stream) = http.get_public(&HttpRequest {
                url,
                headers: &[("Accept", accept.to_owned())],
                body: &[],
                proxy,
                cancel,
            })?;
            Ok((status, read_bounded(stream, limit, cancel)?))
        })
    }

    // The kernel callback borrows the running turn. Poll it on its own thread
    // while a scoped transport worker may be blocked inside open/status/read.
    pub fn transfer(
        http: &Arc<dyn Http>,
        url: &str,
        headers: &[(&str, String)],
        body: Option<&[u8]>,
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        Self::cancellable(cancelled, |signal| {
            let req = HttpRequest {
                url,
                headers,
                body: body.unwrap_or_default(),
                proxy,
                cancel: signal,
            };
            let (status, stream) = if body.is_some() {
                http.post(&req)
            } else {
                http.get(&req)
            }?;
            Ok((status, read_bounded(stream, limit, signal)?))
        })
    }

    pub fn cancellable<T: Send>(
        cancelled: &dyn Fn() -> bool,
        action: impl FnOnce(&Arc<AtomicBool>) -> std::result::Result<T, Dispatch> + Send,
    ) -> std::result::Result<T, Dispatch> {
        if cancelled() {
            return Err(Dispatch::NotSent);
        }
        let cancel = Arc::new(AtomicBool::new(false));
        std::thread::scope(|scope| {
            use std::sync::mpsc::{RecvTimeoutError, channel};
            let (done, wait) = channel::<()>();
            let signal = cancel.clone();
            let worker = std::thread::Builder::new()
                .name("dalapp-tool-http".into())
                .spawn_scoped(scope, move || {
                    let _done = done;
                    if signal.load(Ordering::Acquire) {
                        return Err(Dispatch::NotSent);
                    }
                    action(&signal)
                })
                .map_err(|_| Dispatch::NotSent)?;
            while matches!(
                wait.recv_timeout(std::time::Duration::from_millis(20)),
                Err(RecvTimeoutError::Timeout)
            ) {
                if cancelled() {
                    cancel.store(true, Ordering::Release);
                    break;
                }
            }
            worker.join().unwrap_or(Err(Dispatch::Unknown))
        })
    }

    fn workflow(
        &self,
        base: &str,
        profile: &Profile,
        credential: &str,
        body: &[u8],
        cancelled: &dyn Fn() -> bool,
        operation: &str,
    ) -> Result<Outcome> {
        use base64::{Engine as _, engine::general_purpose::STANDARD};
        use percent_encoding::{NON_ALPHANUMERIC, utf8_percent_encode};
        use std::time::{Duration, Instant};
        let mut headers = vec![];
        if !credential.is_empty() {
            if !credential.contains(':') {
                return Ok(Outcome::NotSent);
            }
            headers.push((
                "Authorization",
                format!("Basic {}", STANDARD.encode(credential)),
            ));
        }
        let output = profile.output_node()?;
        let mut submission = headers.clone();
        submission.push(("Content-Type", "application/json".to_owned()));
        let (status, reply) = match self.post_bytes(
            &image_route(base, "/prompt"),
            &submission,
            body,
            None,
            cancelled,
            1 << 20,
        ) {
            Ok(out) => out,
            Err(Dispatch::NotSent) => return Ok(Outcome::NotSent),
            Err(Dispatch::Unknown) => return Err(Error::Unconfirmed),
        };
        let failed = || Outcome::Failed {
            receipt: operation.to_owned(),
        };
        if !(200..300).contains(&status) {
            return Ok(failed());
        }
        let submitted: serde_json::Value =
            serde_json::from_slice(&reply).map_err(|_| Error::Unconfirmed)?;
        let id = submitted["prompt_id"]
            .as_str()
            .filter(|s| !s.trim().is_empty())
            .ok_or(Error::Unconfirmed)?;
        let until = Instant::now() + Duration::from_secs(300);
        let get = |path: &str, limit| {
            let (code, bytes) = self
                .get_bytes(
                    &image_route(base, &format!("/{path}")),
                    &headers,
                    None,
                    cancelled,
                    limit,
                )
                .map_err(|_| Error::Unconfirmed)?;
            if !(200..300).contains(&code) {
                return Err(Error::Unconfirmed);
            }
            Ok(bytes)
        };
        while Instant::now() < until && !cancelled() {
            std::thread::sleep(Duration::from_millis(500));
            let history: serde_json::Value =
                serde_json::from_slice(&get("history", MAX_RESPONSE_BYTES)?)
                    .map_err(|_| Error::Unconfirmed)?;
            let Some(entry) = history.get(id) else {
                continue;
            };
            if entry["status"]["status_str"] == "error" {
                return Ok(failed());
            }
            if let Some(outputs) = entry["outputs"][&output]["images"]
                .as_array()
                .filter(|v| !v.is_empty())
            {
                let mut images = Vec::new();
                let encode = |s: &str| utf8_percent_encode(s, NON_ALPHANUMERIC).to_string();
                for image in outputs {
                    if cancelled() {
                        return Err(Error::Unconfirmed);
                    }
                    if images.len() == dalapp_kernel::resources::MAX_REPLY_FILES {
                        break;
                    }
                    let Some(name) = image["filename"].as_str().filter(|n| !n.is_empty()) else {
                        continue;
                    };
                    let path = format!(
                        "view?filename={}&subfolder={}&type={}",
                        encode(name),
                        encode(image["subfolder"].as_str().unwrap_or("")),
                        encode(image["type"].as_str().unwrap_or("output"))
                    );
                    if let Ok(bytes) = get(&path, MAX_FILE_BYTES)
                        && self.inspect("image", &bytes).is_ok()
                    {
                        images.push(bytes);
                    }
                }
                return Ok(match (images.len(), outputs.len()) {
                    (0, _) => failed(),
                    (1, 1) => Outcome::Bytes {
                        receipt: operation.to_owned(),
                        bytes: images.remove(0),
                    },
                    (n, total) => Outcome::Images {
                        receipt: operation.to_owned(),
                        images,
                        unavailable: total - n,
                    },
                });
            }
            if entry["status"]["completed"] == true {
                return Ok(failed());
            }
        }
        Err(Error::Unconfirmed)
    }

    fn mcp_client<'a>(
        &'a self,
        custom: &'a BTreeMap<String, String>,
        endpoint: &'a str,
        credential: Option<&'a str>,
        proxy: Option<&'a str>,
    ) -> Mcp<impl Fn(&str) -> Result<McpSession<'a>> + 'a> {
        Mcp::new(move |_body| {
            let mut session: Option<String> = None;
            let mut protocol: Option<&'static str> = None;
            let closure = move |wire: &[u8],
                                cancelled: &dyn Fn() -> bool|
                  -> Result<Exchange<Cursor<Vec<u8>>>> {
                let mut headers = vec![
                    ("Content-Type", "application/json".to_owned()),
                    ("Accept", "application/json, text/event-stream".to_owned()),
                ];
                if let Some(secret) = credential
                    && !secret.is_empty()
                {
                    headers.push(("Authorization", format!("Bearer {secret}")));
                }
                headers.extend(custom.iter().map(|(k, v)| (k.as_str(), v.clone())));
                if let Some(version) = protocol {
                    headers.push(("MCP-Protocol-Version", version.into()));
                    if let Some(id) = &session {
                        headers.push(("Mcp-Session-Id", id.clone()));
                    }
                }
                let message: serde_json::Value =
                    serde_json::from_slice(wire).map_err(|_| Error::Invalid)?;
                let id = message.get("id");
                let result = Self::cancellable(cancelled, |cancel| {
                    let (status, stream, token) = self.http.mcp_post(&HttpRequest {
                        url: endpoint,
                        headers: &headers,
                        body: wire,
                        proxy,
                        cancel,
                    })?;
                    let reply = match id {
                        Some(expected) if (200..300).contains(&status) && status != 202 => {
                            read_mcp(stream, expected, cancel)?
                        }
                        _ => vec![],
                    };
                    Ok((status, reply, token))
                });
                match result {
                    Err(Dispatch::NotSent) => Ok(Exchange::NotSent),
                    Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    Ok((200..=299, _, _)) if id.is_none() => Ok(Exchange::Accepted),
                    Ok((202, _, _)) => Ok(Exchange::Accepted),
                    Ok((200..=299, raw, token)) => {
                        if protocol.is_none() {
                            let reply: serde_json::Value =
                                serde_json::from_slice(&raw).map_err(|_| Error::Content)?;
                            protocol = Some(dalapp_adapters::mcp::negotiated(&reply["result"])?);
                            session = token;
                        }
                        Ok(Exchange::Reply(Cursor::new(raw)))
                    }
                    Ok(_) => Err(Error::Content),
                }
            };
            Ok(Box::new(closure)
                as Box<
                    dyn FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<Cursor<Vec<u8>>>> + 'a,
                >)
        })
    }
}

impl ResourceHost for ToolHost {
    fn shell(&self, item: &Item) -> Option<&dyn dalapp_kernel::resources::RemoteShell> {
        self.device_mcp.as_deref()?.shell(item)
    }
    fn portrait_policy(&self, item: &Item) -> dalapp_kernel::resources::PortraitPolicy {
        self.lookup(item)
            .map_or_else(Default::default, |entry| match &entry.backend {
                Installed::Image { profile, .. } => profile.portrait_policy(),
                _ => Default::default(),
            })
    }
    fn image_output(&self, item: &Item, spec: &serde_json::Value) -> Result<serde_json::Value> {
        match &self.lookup(item).ok_or(Error::Missing)?.backend {
            Installed::Image { profile, .. } => profile.output_options(spec),
            _ => Ok(serde_json::Value::Null),
        }
    }
    fn image_reference_limit(&self, item: &Item) -> usize {
        self.lookup(item).map_or(0, |e| match &e.backend {
            Installed::Image { profile, .. } => profile.reference_limit(),
            _ => 0,
        })
    }
    fn image_parameters(&self, item: &Item) -> Option<serde_json::Value> {
        let entry = self.lookup(item)?;
        if let Installed::Image { parameters, .. } = &entry.backend {
            Some(parameters.clone())
        } else {
            None
        }
    }
    fn public_reader(&self) -> Option<&dyn dalapp_kernel::resources::PublicReader> {
        self.extra
            .as_ref()
            .and_then(|host| host.public_reader())
            .or_else(|| self.http.public_reader())
    }
    fn voice_generator(&self) -> Option<&dyn dalapp_kernel::resources::VoiceGenerator> {
        self.speech.as_deref()
    }
    fn release_pages(&self, run: i64) {
        if let Some(host) = &self.extra {
            host.release_pages(run);
        }
    }
    fn anonymous_page(&self, target: &dalapp_kernel::Target, args: &serde_json::Value) -> bool {
        self.extra
            .as_ref()
            .is_some_and(|host| host.anonymous_page(target, args))
    }
    fn browser_attached(
        &self,
        target: &dalapp_kernel::Target,
        audience: dalapp_kernel::resources::Audience,
    ) -> bool {
        self.extra
            .as_ref()
            .is_some_and(|h| h.browser_attached(target, audience))
    }
    fn browser_stamp(&self, page: Option<&str>) -> Result<Option<(u64, u64)>> {
        self.extra
            .as_ref()
            .ok_or(Error::Denied)?
            .browser_stamp(page)
    }
    fn browser(
        &self,
        view: &dalapp_kernel::resources::Review,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        self.extra
            .as_ref()
            .ok_or(Error::Denied)?
            .browser(view, control)
    }
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<serde_json::Value> {
        if kind == "image"
            && (bytes.starts_with(b"\xff\xd8") || bytes.starts_with(b"RIFF"))
            && let Some(decoder) = &self.image_decoder
        {
            return decoder(bytes);
        }
        dalapp_adapters::formats::inspect(kind, bytes)
    }

    fn available(&self, service: &Item) -> bool {
        self.lookup(service).is_some()
            || self
                .delegate(service)
                .is_some_and(|extra| extra.available(service))
    }

    fn mcp_destination(
        &self,
        item: &Item,
    ) -> Result<Option<dalapp_kernel::resources::ReviewedDevice>> {
        match self.device_mcp.as_deref() {
            Some(host) => host.mcp_destination(item),
            None => Ok(None),
        }
    }
    fn group_mcp(&self, service: &Item) -> bool {
        service.kind == Kind::Mcp
            && self
                .device_mcp
                .as_deref()
                .is_some_and(|host| host.available(service))
    }

    fn known_mcp(&self, service: &Item) -> Result<Option<dalapp_kernel::resources::McpCost>> {
        if let Some(Entry {
            backend: Installed::Mcp { observed, .. },
            ..
        }) = self.lookup(service).as_deref()
        {
            return Ok(*observed.read().map_err(|_| Error::Poisoned)?);
        }
        match self.delegate(service) {
            Some(extra) => extra.known_mcp(service),
            None => Ok(None),
        }
    }

    fn discover(&self, service: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        if let Some(Entry {
            backend:
                Installed::Mcp {
                    headers,
                    endpoint,
                    credential,
                    proxy,
                    observed,
                },
            ..
        }) = self.lookup(service).as_deref()
        {
            let client =
                self.mcp_client(headers, endpoint, credential.as_deref(), proxy.as_deref());
            let result = client.discover(service, cancelled).and_then(|tools| {
                let cost = dalapp_kernel::resources::McpCost::measure(service, &tools)?;
                Ok((tools, cost))
            });
            // Scope the estimate to this installed revision. Removal or
            // rebinding drops it; actual calls always rediscover normally.
            *observed.write().map_err(|_| Error::Poisoned)? =
                result.as_ref().ok().map(|(_, cost)| *cost);
            return result.map(|(tools, _)| tools);
        }
        if let Some(extra) = self.delegate(service) {
            return extra.discover(service, cancelled);
        }
        Err(Error::Denied)
    }

    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Some(entry) = self.lookup(service) else {
            return match self.delegate(service) {
                Some(extra) => extra.invoke(operation, service, request, control),
                None => Ok(Outcome::NotSent),
            };
        };
        let cancelled = || control.cancelled();
        match (&entry.backend, request) {
            (
                Installed::WebSearch {
                    exa,
                    endpoint,
                    credential,
                    proxy,
                    max_results,
                },
                Request::WebSearch {
                    query,
                    max_results: limit,
                },
            ) => {
                let tavily = Tavily::new(limit.unwrap_or(*max_results), |wire| {
                    let headers = [
                        ("Content-Type", "application/json".to_owned()),
                        if *exa {
                            ("x-api-key", credential.clone())
                        } else {
                            ("Authorization", format!("Bearer {credential}"))
                        },
                    ];
                    match self.post_bytes(
                        endpoint,
                        &headers,
                        wire,
                        proxy.as_deref(),
                        &cancelled,
                        512 << 10,
                    ) {
                        Ok((status, body)) => Ok(WireReply {
                            status,
                            receipt: operation.to_owned(),
                            body,
                        }),
                        Err(Dispatch::NotSent) => Err(Error::Denied),
                        Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    }
                })?;
                match tavily.search(query, control, *exa) {
                    Err(Error::Denied) => Ok(Outcome::NotSent),
                    other => other,
                }
            }
            (
                Installed::WebFetch { proxy },
                Request::WebSearch {
                    query,
                    max_results: None,
                },
            ) => {
                let fetch = WebFetch::new(|url| {
                    match Self::fetch_public(&*self.http, url, proxy.as_deref(), control, false) {
                        Ok((status, body)) => Ok(WireReply {
                            status,
                            receipt: operation.to_owned(),
                            body,
                        }),
                        Err(Dispatch::NotSent) => Err(Error::Denied),
                        Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    }
                });
                match fetch.invoke(query, control) {
                    Err(Error::Denied) => Ok(Outcome::NotSent),
                    other => other,
                }
            }
            (
                Installed::Mcp {
                    headers,
                    endpoint,
                    credential,
                    proxy,
                    ..
                },
                req @ Request::Mcp { .. },
            ) => {
                let client =
                    self.mcp_client(headers, endpoint, credential.as_deref(), proxy.as_deref());
                client.invoke(operation, service, req, control)
            }
            (Installed::Retrieval(corpus), Request::Retrieve { query }) => {
                Ok(corpus.invoke(query, operation.to_owned(), control))
            }
            (
                Installed::Image {
                    endpoint,
                    credential,
                    profile,
                    parameters,
                },
                Request::Generate {
                    kind: Kind::Image,
                    spec,
                    references,
                    preview,
                },
            ) => {
                let rendered;
                let references = if profile.engine == Engine::Novelai && !references.is_empty() {
                    let [image] = references else {
                        return Ok(Outcome::NotSent);
                    };
                    let Some(renderer) = &self.portrait_renderer else {
                        return Ok(Outcome::NotSent);
                    };
                    let Ok(bytes) = renderer(&image.bytes, profile.stream()) else {
                        return Ok(Outcome::NotSent);
                    };
                    rendered = [dalapp_kernel::resources::ImageReference {
                        mime: "image/png".into(),
                        bytes,
                    }];
                    &rendered[..]
                } else {
                    references
                };
                let Ok(upload) = profile.upload(endpoint, spec, parameters, references, preview)
                else {
                    return Ok(Outcome::NotSent);
                };
                let endpoint = upload.url.as_str();
                let wire = upload.bytes;
                let mut headers = vec![("Content-Type", upload.content_type)];
                if profile.engine == Engine::Comfly {
                    return self
                        .workflow(endpoint, profile, credential, &wire, &cancelled, operation);
                }
                if profile.engine == Engine::Novelai {
                    headers.push(("User-Agent","Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36".into()));
                }
                if !credential.is_empty() {
                    headers.push(if profile.engine == Engine::Gemini {
                        ("x-goog-api-key", credential.clone())
                    } else {
                        ("Authorization", format!("Bearer {credential}"))
                    });
                }
                if profile.engine == Engine::Responses {
                    return match Self::cancellable(&cancelled, |signal| {
                        let (status, stream) = self.http.post(&HttpRequest {
                            url: endpoint,
                            headers: &headers,
                            body: &wire,
                            proxy: None,
                            cancel: signal,
                        })?;
                        if !(200..300).contains(&status) {
                            return Ok(Outcome::Failed {
                                receipt: operation.to_owned(),
                            });
                        }
                        Profile::decode_responses(stream, operation.to_owned(), |bytes| {
                            self.inspect("image", bytes).is_ok()
                        })
                        .ok_or(Dispatch::Unknown)
                    }) {
                        Ok(outcome) => Ok(outcome),
                        Err(Dispatch::NotSent) => Ok(Outcome::NotSent),
                        Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    };
                }
                match self.post_bytes(
                    endpoint,
                    &headers,
                    &wire,
                    None,
                    &cancelled,
                    MAX_RESPONSE_BYTES,
                ) {
                    Ok((status, body)) => Ok(profile.decode(
                        |url| self.public_reader()?.download(url, control).ok(),
                        |bytes| self.inspect("image", bytes).is_ok(),
                        WireReply {
                            status,
                            body,
                            receipt: operation.into(),
                        },
                    )),
                    Err(Dispatch::NotSent) => Ok(Outcome::NotSent),
                    Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                }
            }
            (
                Installed::MediaGen {
                    endpoint,
                    credential,
                    proxy,
                    model,
                },
                Request::Generate {
                    kind,
                    spec,
                    references: [],
                    ..
                },
            ) => {
                let media = MediaGen::new(kind, model.clone(), |wire| {
                    let mut headers = vec![("Content-Type", "application/json".to_owned())];
                    if !credential.is_empty() {
                        headers.push(("Authorization", format!("Bearer {credential}")));
                    }
                    match self.post_bytes(
                        endpoint,
                        &headers,
                        wire,
                        proxy.as_deref(),
                        &cancelled,
                        MAX_RESPONSE_BYTES,
                    ) {
                        Ok((status, body)) => Ok(WireReply {
                            status,
                            receipt: operation.to_owned(),
                            body,
                        }),
                        Err(Dispatch::NotSent) => Err(Error::Denied),
                        Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    }
                })?;
                match media.invoke(spec, control) {
                    Err(Error::Denied) => Ok(Outcome::NotSent),
                    other => other,
                }
            }
            _ => Ok(Outcome::NotSent),
        }
    }
}

fn read_bounded(
    mut stream: HttpBody,
    limit: usize,
    cancel: &AtomicBool,
) -> std::result::Result<Vec<u8>, Dispatch> {
    let mut out = Vec::new();
    let mut buf = [0u8; 8192];
    loop {
        if cancel.load(Ordering::Acquire) {
            return Err(Dispatch::Unknown);
        }
        let n = stream.read(&mut buf).map_err(|_| Dispatch::Unknown)?;
        if n == 0 {
            return Ok(out);
        }
        if out.len().saturating_add(n) > limit {
            cancel.store(true, Ordering::Release);
            return Err(Dispatch::Unknown);
        }
        out.extend_from_slice(&buf[..n]);
    }
}

/// A stream can stay open after the reply and can include notifications.
/// Bound the whole exchange including comments and ignored events.
fn read_mcp(
    stream: HttpBody,
    expected: &serde_json::Value,
    cancelled: &AtomicBool,
) -> std::result::Result<Vec<u8>, Dispatch> {
    let mut input = stream.take(MAX_MCP_BYTES as u64 + 1);
    let mut line = Vec::new();
    let mut data = Vec::new();
    loop {
        if cancelled.load(Ordering::Acquire) {
            return Err(Dispatch::Unknown);
        }
        line.clear();
        let done = input
            .read_until(b'\n', &mut line)
            .map_err(|_| Dispatch::Unknown)?
            == 0;
        if input.limit() == 0 {
            return Err(Dispatch::Unknown);
        }
        let text = std::str::from_utf8(&line)
            .map_err(|_| Dispatch::Unknown)?
            .trim_end_matches(['\r', '\n']);
        if data.is_empty() && text.trim_start().starts_with('{') {
            input
                .read_to_end(&mut line)
                .map_err(|_| Dispatch::Unknown)?;
            return if input.limit() == 0 {
                Err(Dispatch::Unknown)
            } else {
                Ok(line)
            };
        }
        if let Some(raw) = text.strip_prefix("data:") {
            if !data.is_empty() {
                data.push(b'\n');
            }
            data.extend_from_slice(raw.strip_prefix(' ').unwrap_or(raw).as_bytes());
        } else if text.is_empty() && !data.is_empty() {
            let reply: serde_json::Value =
                serde_json::from_slice(&data).map_err(|_| Dispatch::Unknown)?;
            if reply.get("id") == Some(expected) && reply.get("method").is_none() {
                return Ok(data);
            }
            data.clear();
        }
        if done {
            return Err(Dispatch::Unknown);
        }
    }
}

fn mcp_website(endpoint: &str) -> Result<bool> {
    let host = endpoint
        .split_once("://")
        .ok_or(Error::Invalid)?
        .1
        .split(['/', ':', '?'])
        .next()
        .unwrap_or_default()
        .trim_end_matches('.')
        .to_ascii_lowercase();
    Ok(endpoint
        .split('?')
        .next()
        .is_some_and(|path| path.to_ascii_lowercase().ends_with(".git"))
        || matches!(
            host.as_str(),
            "github.com"
                | "www.github.com"
                | "api.github.com"
                | "gist.github.com"
                | "raw.githubusercontent.com"
                | "codeload.github.com"
                | "npmjs.com"
                | "www.npmjs.com"
                | "registry.npmjs.org"
                | "pypi.org"
                | "gitlab.com"
                | "bitbucket.org"
        ))
}

fn check_mcp(
    endpoint: &str,
    headers: &BTreeMap<String, String>,
    credential: Option<&str>,
) -> Result<()> {
    if endpoint.contains(['#', '\\'])
        || endpoint.contains("${")
        || endpoint.contains("{{")
        || mcp_website(endpoint)?
        || headers.len() > 32
    {
        return Err(Error::Invalid);
    }
    let mut names = std::collections::HashSet::new();
    for (key, value) in headers {
        let field = key.to_ascii_lowercase();
        if key.is_empty()
            || key.len() > 128
            || !key
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"!#$%&'*+.^_`|~-".contains(&b))
            || value.len() > 8192
            || value.contains("${")
            || value.contains("{{")
            || !value.bytes().all(|c| c == b'\t' || (32..=126).contains(&c))
            || matches!(
                field.as_str(),
                "host"
                    | "accept"
                    | "content-length"
                    | "content-type"
                    | "transfer-encoding"
                    | "connection"
                    | "upgrade"
                    | "te"
                    | "trailer"
                    | "proxy-authorization"
                    | "proxy-authenticate"
                    | "proxy-connection"
                    | "mcp-session-id"
                    | "mcp-protocol-version"
                    | "accept-encoding"
                    | "keep-alive"
                    | "expect"
            )
            || field == "authorization" && credential.is_some_and(|s| !s.is_empty())
            || !names.insert(field)
        {
            return Err(Error::Invalid);
        }
    }
    Ok(())
}

fn check_http_url(url: &str) -> Result<()> {
    let trimmed = url.trim();
    if trimmed.is_empty()
        || trimmed != url
        || trimmed.len() > 2048
        || trimmed.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return Err(Error::Invalid);
    }
    let rest = trimmed
        .strip_prefix("https://")
        .or_else(|| trimmed.strip_prefix("http://"))
        .ok_or(Error::Invalid)?;
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return Err(Error::Invalid);
    }
    Ok(())
}

fn check_secret(value: &str, required: bool) -> Result<()> {
    if (required && value.is_empty())
        || value.len() > 4096
        || value.chars().any(|c| c.is_control() || c.is_whitespace())
    {
        return Err(Error::Invalid);
    }
    Ok(())
}

fn check_proxy(proxy: Option<&str>) -> Result<()> {
    let Some(proxy) = proxy else {
        return Ok(());
    };
    if proxy.is_empty()
        || proxy.len() > 512
        || proxy.chars().any(|c| c.is_control() || c.is_whitespace())
        || !proxy.contains(':')
    {
        return Err(Error::Invalid);
    }
    Ok(())
}
