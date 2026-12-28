//! Ordinary-startup ResourceHost assembly for external and local tool services
//! (Web search/fetch, MCP over HTTP, local retrieval corpora, media generation,
//! and an optional platform delegate such as isolated host commands).
//!
//! Credentials, endpoints and proxies live in the host's private store, never in
//! the home database or tool calls. Every installed binding matches the exact
//! resource `(id, revision, kind)`; updating or deleting the resource in the home
//! immediately invalidates availability and dispatch.
use super::{Dispatch, Http, HttpBody, HttpRequest};
use dalapp_adapters::{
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
    io::{Cursor, Read},
    sync::{
        Arc,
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
        endpoint: String,
        #[serde(default)]
        credential: Option<String>,
        #[serde(default)]
        proxy: Option<String>,
    },
    /// Local immutable document corpus for `retrieve`.
    Retrieval { documents: Vec<RetrievalDoc> },
    /// OpenAI-compatible image/audio or verified binary media generation endpoint.
    MediaGen {
        endpoint: String,
        credential: String,
        #[serde(default)]
        proxy: Option<String>,
        model: String,
    },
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
                },
            ) => {
                check_http_url(endpoint)?;
                check_secret(credential, true)?;
                check_proxy(proxy.as_deref())?;
                if !(1..=10).contains(max_results) {
                    return Err(Error::Invalid);
                }
            }
            (Kind::Web, ToolConfig::WebFetch { proxy }) => {
                check_proxy(proxy.as_deref())?;
            }
            (
                Kind::Mcp,
                ToolConfig::Mcp {
                    endpoint,
                    credential,
                    proxy,
                },
            ) => {
                check_http_url(endpoint)?;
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

enum Installed {
    WebSearch {
        endpoint: String,
        credential: String,
        proxy: Option<String>,
        max_results: usize,
    },
    WebFetch {
        proxy: Option<String>,
    },
    Mcp {
        endpoint: String,
        credential: Option<String>,
        proxy: Option<String>,
    },
    Retrieval(Corpus),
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

/// Composable `ResourceHost` assembled on ordinary startup.
pub struct ToolHost {
    http: Arc<dyn Http>,
    entries: BTreeMap<String, Entry>,
    extra: Option<Box<dyn ResourceHost + Send + Sync>>,
}

impl ToolHost {
    pub fn new(http: Arc<dyn Http>) -> Self {
        Self {
            http,
            entries: BTreeMap::new(),
            extra: None,
        }
    }

    pub fn with_extra(mut self, extra: impl ResourceHost + Send + 'static) -> Self {
        self.extra = Some(Box::new(extra));
        self
    }

    /// Install a verified host binding matching the exact registered `Item`.
    pub fn bind(&mut self, item: &Item, binding: ToolBinding) -> Result<()> {
        binding.check()?;
        if binding.id != item.id || binding.revision != item.revision || binding.kind != item.kind {
            return Err(Error::Stale);
        }
        if self.entries.contains_key(&item.id) {
            return Err(Error::Conflict);
        }
        let backend = match binding.config {
            ToolConfig::WebSearch {
                endpoint,
                credential,
                proxy,
                max_results,
            } => {
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::WebSearch {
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
                endpoint,
                credential,
                proxy,
            } => {
                if !self.http.supports(&endpoint) {
                    return Err(Error::Denied);
                }
                Installed::Mcp {
                    endpoint,
                    credential,
                    proxy,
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
        self.entries.insert(
            item.id.clone(),
            Entry {
                revision: item.revision,
                kind: item.kind,
                backend,
            },
        );
        Ok(())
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

    fn lookup(&self, item: &Item) -> Option<&Entry> {
        self.entries
            .get(&item.id)
            .filter(|e| e.revision == item.revision && e.kind == item.kind)
    }

    fn post_bytes(
        &self,
        url: &str,
        headers: &[(&'static str, String)],
        body: &[u8],
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        self.transfer(url, headers, Some(body), proxy, cancelled, limit)
    }

    fn get_bytes(
        &self,
        url: &str,
        headers: &[(&'static str, String)],
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        self.transfer(url, headers, None, proxy, cancelled, limit)
    }

    // The kernel callback borrows the running turn. Poll it on its own thread
    // while a scoped transport worker may be blocked inside open/status/read.
    fn transfer(
        &self,
        url: &str,
        headers: &[(&'static str, String)],
        body: Option<&[u8]>,
        proxy: Option<&str>,
        cancelled: &dyn Fn() -> bool,
        limit: usize,
    ) -> std::result::Result<(u16, Vec<u8>), Dispatch> {
        if cancelled() {
            return Err(Dispatch::NotSent);
        }
        let cancel = Arc::new(AtomicBool::new(false));
        std::thread::scope(|scope| {
            use std::sync::mpsc::{RecvTimeoutError, channel};
            let (done, wait) = channel::<()>();
            let signal = cancel.clone();
            let http = &self.http;
            let worker = std::thread::Builder::new()
                .name("dalapp-tool-http".into())
                .spawn_scoped(scope, move || {
                    let _done = done;
                    let req = HttpRequest {
                        url,
                        headers,
                        body: body.unwrap_or_default(),
                        proxy,
                        cancel: &signal,
                    };
                    if signal.load(Ordering::Acquire) {
                        return Err(Dispatch::NotSent);
                    }
                    let (status, stream) = if body.is_some() {
                        http.post(&req)
                    } else {
                        http.get(&req)
                    }?;
                    let bytes = read_bounded(stream, limit, &signal)?;
                    Ok((status, bytes))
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

    fn mcp_client<'a>(
        &'a self,
        endpoint: &'a str,
        credential: Option<&'a str>,
        proxy: Option<&'a str>,
    ) -> Mcp<impl Fn(&str) -> Result<McpSession<'a>> + 'a> {
        Mcp::new(move |_body| {
            let http = self;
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
                match http.post_bytes(endpoint, &headers, wire, proxy, cancelled, MAX_MCP_BYTES) {
                    Err(Dispatch::NotSent) => Ok(Exchange::NotSent),
                    Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
                    Ok((202, _)) => Ok(Exchange::Accepted),
                    Ok((status, raw)) if (200..300).contains(&status) => {
                        let json_bytes = unwrap_mcp_payload(raw)?;
                        Ok(Exchange::Reply(Cursor::new(json_bytes)))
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
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<serde_json::Value> {
        dalapp_adapters::formats::inspect(kind, bytes)
    }

    fn available(&self, service: &Item) -> bool {
        self.lookup(service).is_some()
            || self
                .extra
                .as_deref()
                .is_some_and(|extra| extra.available(service))
    }

    fn discover(&self, service: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        if let Some(Entry {
            backend:
                Installed::Mcp {
                    endpoint,
                    credential,
                    proxy,
                },
            ..
        }) = self.lookup(service)
        {
            let client = self.mcp_client(endpoint, credential.as_deref(), proxy.as_deref());
            return client.discover(service, cancelled);
        }
        if let Some(extra) = self.extra.as_deref() {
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
            return match self.extra.as_deref() {
                Some(extra) => extra.invoke(operation, service, request, control),
                None => Ok(Outcome::NotSent),
            };
        };
        let cancelled = || control.cancelled();
        match (&entry.backend, request) {
            (
                Installed::WebSearch {
                    endpoint,
                    credential,
                    proxy,
                    max_results,
                },
                Request::WebSearch { query },
            ) => {
                let tavily = Tavily::new(*max_results, |wire| {
                    let headers = [
                        ("Content-Type", "application/json".to_owned()),
                        ("Authorization", format!("Bearer {credential}")),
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
                match tavily.invoke(query, control) {
                    Err(Error::Denied) => Ok(Outcome::NotSent),
                    other => other,
                }
            }
            (Installed::WebFetch { proxy }, Request::WebSearch { query }) => {
                let fetch = WebFetch::new(|url| {
                    let headers = [(
                        "Accept",
                        "text/html, text/plain, application/json".to_owned(),
                    )];
                    match self.get_bytes(url, &headers, proxy.as_deref(), &cancelled, 512 << 10) {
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
                    endpoint,
                    credential,
                    proxy,
                },
                req @ Request::Mcp { .. },
            ) => {
                let client = self.mcp_client(endpoint, credential.as_deref(), proxy.as_deref());
                client.invoke(operation, service, req, control)
            }
            (Installed::Retrieval(corpus), Request::Retrieve { query }) => {
                Ok(corpus.invoke(query, operation.to_owned(), control))
            }
            (
                Installed::MediaGen {
                    endpoint,
                    credential,
                    proxy,
                    model,
                },
                Request::Generate { kind, spec },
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

/// Accept plain JSON or the first JSON-RPC data payload in a Streamable HTTP SSE stream.
fn unwrap_mcp_payload(raw: Vec<u8>) -> Result<Vec<u8>> {
    let trimmed = std::str::from_utf8(&raw)
        .map_err(|_| Error::Content)?
        .trim();
    if trimmed.starts_with('{') {
        return Ok(raw);
    }
    let mut data_lines = Vec::new();
    for line in trimmed.lines() {
        let line = line.trim_end_matches('\r');
        if let Some(rest) = line.strip_prefix("data:") {
            data_lines.push(rest.strip_prefix(' ').unwrap_or(rest));
        } else if line.is_empty() && !data_lines.is_empty() {
            break;
        }
    }
    if data_lines.is_empty() {
        return Err(Error::Content);
    }
    Ok(data_lines.join("\n").into_bytes())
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
