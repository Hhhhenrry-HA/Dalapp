//! A saved service connection and the platform's HTTP port. The host's store
//! keeps the connection (credential protected per user) and every start
//! installs it through `Ports::connect`. Endpoint and authentication rules
//! follow the original `ProviderEndpoints` / `providerAuth`.
use super::{Fault, Health, Ports, Protocol};
mod upstream;
use dalapp_adapters::discovery::{self, CursorParam, is_version_segment};
use dalapp_kernel::{
    Credential, Error, Home, Result,
    chat::{Preset, Service},
};
use serde::{Deserialize, Serialize};
use std::{
    io::{BufRead, Read},
    net::IpAddr,
    sync::{Arc, atomic::AtomicBool},
};

const ANTHROPIC_VERSION: &str = "2023-06-01";
const DISCOVERY_LIMIT: usize = 4 << 20;
/// Statuses the original treats as transient: the provider answered without
/// producing a generation, so a later attempt may succeed.
const TRANSIENT: [u16; 12] = [408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 529];

/// How the saved credential is presented on the wire. `Native` uses each
/// protocol's standard header (`Authorization: Bearer`, `x-api-key`, or
/// `x-goog-api-key`); `Bearer` forces `Authorization: Bearer` (used by Google
/// Vertex and Bearer relays).
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Auth {
    #[default]
    Native,
    Bearer,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Connection {
    pub service: String,
    /// The registered service revision this connection was saved for.
    pub revision: i64,
    pub protocol: Protocol,
    /// Base address as the owner entered it; empty selects the protocol default.
    pub address: String,
    /// Empty sends no authentication header (for example a local engine).
    pub credential: String,
    /// `host:port` of an HTTP proxy. None uses the platform's own proxy settings.
    pub proxy: Option<String>,
    /// Authentication header mode (`native` by default; `bearer` for Vertex/relays).
    #[serde(default)]
    pub auth: Auth,
}
impl std::fmt::Debug for Connection {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Connection")
            .field("service", &self.service)
            .field("revision", &self.revision)
            .field("protocol", &self.protocol)
            .finish_non_exhaustive()
    }
}

/// One POST as the platform must send it: no redirects, no retries.
pub struct HttpRequest<'a> {
    pub url: &'a str,
    pub headers: &'a [(&'a str, String)],
    pub body: &'a [u8],
    pub proxy: Option<&'a str>,
    /// The worker's stop signal. Observe it while waiting for the first byte too.
    pub cancel: &'a Arc<AtomicBool>,
}

/// A transport failure without an HTTP status.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Dispatch {
    /// Proven that no request bytes reached the server (name, connect, TLS, proxy).
    NotSent,
    /// Anything else, including timeouts and cancellation after sending started.
    Unknown,
}

pub type HttpBody = Box<dyn BufRead + Send>;
pub trait Http: Send + Sync {
    fn post(&self, request: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch>;
    /// A single initialize/list/call exchange can have its own ephemeral session.
    fn mcp_post(
        &self,
        request: &HttpRequest<'_>,
    ) -> std::result::Result<(u16, HttpBody, Option<String>), Dispatch> {
        self.post(request)
            .map(|(status, body)| (status, body, None))
    }
    /// Optional GET transport used by model discovery and read-only lookups.
    fn get(&self, _request: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        Err(Dispatch::NotSent)
    }
    /// An agent-selected anonymous page, distinct from an owner's configured
    /// service (which can be a LAN model). Platforms can enforce at dial time.
    fn get_public(
        &self,
        request: &HttpRequest<'_>,
    ) -> std::result::Result<(u16, HttpBody), Dispatch> {
        self.get(request)
    }
    fn public_reader(&self) -> Option<&dyn dalapp_kernel::resources::PublicReader> {
        None
    }
    /// Whether this platform build can reach such an address at all.
    fn supports(&self, url: &str) -> bool;
}

/// Public destinations permitted for anonymous page and media reads.
pub fn public_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            !ip.is_private()
                && !ip.is_loopback()
                && !ip.is_link_local()
                && !ip.is_documentation()
                && !matches!(
                    ip.octets(),
                    [0 | 224..=255, ..]
                        | [100, 64..=127, ..]
                        | [168, 63, 129, 16]
                        | [192, 0, 0, _]
                        | [192, 88, 99, _]
                        | [198, 18..=19, ..]
                )
        }
        IpAddr::V6(ip) => {
            matches!(ip.segments()[0], 0x2000..=0x3fff)
                && !matches!(
                    ip.segments(),
                    [0x2002, ..] | [0x2001, 0..=0x1ff | 0xdb8, ..] | [0x3fff, 0..=0x0fff, ..]
                )
        }
    }
}

fn clean(value: &str) -> bool {
    !value.chars().any(|c| c.is_control() || c.is_whitespace())
}

pub(super) fn append_cursor(url: &mut String, cursor: Option<(CursorParam, &str)>) -> Result<()> {
    if let Some((param, value)) = cursor {
        if value.is_empty() || !clean(value) || value.contains(['&', '#', '?']) {
            return Err(Error::Invalid);
        }
        url.push(if url.contains('?') { '&' } else { '?' });
        url.push_str(param.as_str());
        url.push('=');
        url.push_str(value);
    }
    Ok(())
}

fn versioned(base: &str) -> bool {
    base.rsplit('/').next().is_some_and(is_version_segment)
}

/// Vertex AI endpoints put `/v1` earlier in the path, e.g.
/// `https://us-central1-aiplatform.googleapis.com/v1/projects/p/locations/us-central1/publishers/google`.
fn has_version_in_path(base: &str) -> bool {
    let after_scheme = base.split_once("://").map_or(base, |(_, rest)| rest);
    after_scheme.split('/').skip(1).any(is_version_segment)
}

impl Protocol {
    pub fn default_address(self) -> &'static str {
        match self {
            Self::ChatCompletions | Self::Responses => "https://api.openai.com/v1",
            Self::Messages => "https://api.anthropic.com",
            #[cfg(feature = "gemini")]
            Self::GenerateContent => "https://generativelanguage.googleapis.com",
        }
    }
}

impl Connection {
    fn base(&self) -> Result<String> {
        let raw = self.address.trim().trim_end_matches('/');
        let base = if raw.is_empty() {
            self.protocol.default_address()
        } else {
            raw
        };
        let lower = base.to_ascii_lowercase();
        let rest = lower
            .strip_prefix("https://")
            .or_else(|| lower.strip_prefix("http://"))
            .ok_or(Error::Invalid)?;
        let authority = rest.split('/').next().unwrap_or("");
        // No embedded user info, query or fragment: the credential travels in a header only.
        if authority.is_empty() || !clean(base) || base.contains(['@', '?', '#']) {
            return Err(Error::Invalid);
        }
        Ok(base.to_owned())
    }

    /// The fixed request address. Only generateContent names the model in it.
    pub fn url(&self, model: Option<&str>) -> Result<String> {
        let base = self.base()?;
        let v = versioned(&base);
        Ok(match self.protocol {
            Protocol::ChatCompletions | Protocol::Responses => {
                let root = if v { base } else { format!("{base}/v1") };
                let path = if self.protocol == Protocol::Responses {
                    "responses"
                } else {
                    "chat/completions"
                };
                format!("{root}/{path}")
            }
            Protocol::Messages => {
                if base.ends_with("/v1") {
                    format!("{base}/messages")
                } else {
                    format!("{base}/v1/messages")
                }
            }
            #[cfg(feature = "gemini")]
            Protocol::GenerateContent => {
                let model = model.ok_or(Error::Invalid)?;
                if model.is_empty()
                    || !model
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b"-._~@".contains(&b))
                {
                    return Err(Error::Invalid);
                }
                let root = if has_version_in_path(&base) {
                    base
                } else if self.auth == Auth::Bearer {
                    format!("{base}/v1")
                } else {
                    format!("{base}/v1beta")
                };
                format!("{root}/models/{model}:streamGenerateContent?alt=sse")
            }
        })
    }

    fn auth_header(&self) -> Option<(&'static str, String)> {
        let key = self.credential.trim();
        if key.is_empty() {
            return None;
        }
        if self.auth == Auth::Bearer {
            return Some(("Authorization", format!("Bearer {key}")));
        }
        Some(match self.protocol {
            Protocol::ChatCompletions | Protocol::Responses => {
                ("Authorization", format!("Bearer {key}"))
            }
            Protocol::Messages => ("x-api-key", key.to_owned()),
            #[cfg(feature = "gemini")]
            Protocol::GenerateContent => ("x-goog-api-key", key.to_owned()),
        })
    }

    fn headers(&self) -> Vec<(&'static str, String)> {
        let mut headers = vec![
            ("Content-Type", "application/json".to_owned()),
            ("Accept", "text/event-stream".to_owned()),
        ];
        if let Some(auth) = self.auth_header() {
            headers.push(auth);
        }
        if self.protocol == Protocol::Messages {
            headers.push(("anthropic-version", ANTHROPIC_VERSION.to_owned()));
        }
        headers
    }

    /// Model discovery endpoint for this connection, with an optional pagination cursor.
    pub fn models_url(&self, cursor: Option<(CursorParam, &str)>) -> Result<String> {
        let base = self.base()?;
        let v = versioned(&base);
        let mut url = match self.protocol {
            Protocol::ChatCompletions | Protocol::Responses => {
                let root = if v { base } else { format!("{base}/v1") };
                format!("{root}/models")
            }
            Protocol::Messages => {
                if base.ends_with("/v1") {
                    format!("{base}/models")
                } else {
                    format!("{base}/v1/models")
                }
            }
            #[cfg(feature = "gemini")]
            Protocol::GenerateContent => {
                let root = if has_version_in_path(&base) {
                    base
                } else if self.auth == Auth::Bearer {
                    format!("{base}/v1")
                } else {
                    format!("{base}/v1beta")
                };
                format!("{root}/models")
            }
        };
        append_cursor(&mut url, cursor)?;
        Ok(url)
    }

    fn models_headers(&self) -> Vec<(&'static str, String)> {
        let mut headers = vec![("Accept", "application/json".to_owned())];
        if let Some(auth) = self.auth_header() {
            headers.push(auth);
        }
        if self.protocol == Protocol::Messages {
            headers.push(("anthropic-version", ANTHROPIC_VERSION.to_owned()));
        }
        headers
    }

    /// Everything that can be checked without sending: address, header-safe
    /// credential and proxy form. Configuration and startup both use it.
    pub fn check(&self) -> Result<()> {
        if self.service.is_empty() || self.revision < 1 {
            return Err(Error::Invalid);
        }
        self.base()?;
        if self.credential.trim().chars().any(char::is_control) {
            return Err(Error::Invalid);
        }
        if let Some(proxy) = &self.proxy {
            let host = proxy.strip_prefix("http://").unwrap_or(proxy);
            if host.is_empty() || !clean(host) || host.contains(['@', '/', '?', '#']) {
                return Err(Error::Invalid);
            }
        }
        Ok(())
    }

    fn proxy(&self) -> Option<&str> {
        self.proxy
            .as_deref()
            .map(|p| p.strip_prefix("http://").unwrap_or(p))
    }
}

/// What a platform store holds for one registered service.
pub enum Saved {
    Absent,
    /// Present but cannot be decrypted or parsed.
    Unreadable,
    Found(Connection),
}

impl Ports {
    /// The one assembly every start uses on every platform: normal start,
    /// restart after stop or a crash, background wake. Services are
    /// independent: one unreadable or outdated connection never blocks another.
    /// A service already bound by this launch keeps that binding.
    pub fn install(
        &mut self,
        services: &[Service],
        mut load: impl FnMut(&str) -> Result<Saved>,
        http: &Arc<dyn Http>,
    ) -> Result<()> {
        for service in services {
            let fault = match load(&service.id)? {
                Saved::Absent => continue,
                Saved::Unreadable => Fault::Unreadable,
                Saved::Found(c) if c.service != service.id => Fault::Unreadable,
                Saved::Found(c) if c.revision != service.revision => Fault::Outdated,
                Saved::Found(c) if c.check().is_err() => Fault::Unreadable,
                Saved::Found(c) => match self.connect(c, http.clone()) {
                    Ok(()) | Err(Error::Conflict) => continue,
                    Err(e) => return Err(e),
                },
            };
            self.refuse(&service.id, service.revision, fault);
        }
        Ok(())
    }
}

/// What the owner submits from service settings on any platform: the models
/// and the connection for a new revision of one service.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Setting {
    #[serde(skip_serializing_if = "String::is_empty")]
    pub home: String,
    pub service: String,
    /// The owner's edit count: any change of models or connection needs a higher one.
    pub revision: i64,
    pub models: Vec<Preset>,
    pub protocol: Protocol,
    pub address: String,
    pub credential: String,
    pub proxy: Option<String>,
    #[serde(default)]
    pub auth: Auth,
}

impl Setting {
    pub fn prepare(self) -> Result<(Service, Connection)> {
        let mut setting = self;
        // The editor submits the chosen output cap. Only the protocol adapter
        // knows when a thinking request needs a larger effective allowance.
        if matches!(setting.protocol, Protocol::Messages) {
            use dalapp_adapters::rules::{self, AnthropicThinking, ReasoningMode};
            for preset in &mut setting.models {
                if preset.token_budget
                    && preset.record.is_some()
                    && let ReasoningMode::On(level) = rules::reasoning_mode(&preset.settings())
                    && rules::anthropic_thinking(&preset.name) == AnthropicThinking::Manual
                {
                    preset.reserve =
                        rules::anthropic_manual_limits(preset.max_output, level).0 as usize;
                }
            }
        }
        let service = Service {
            id: setting.service,
            revision: setting.revision,
            models: setting.models,
        };
        let connection = Connection {
            service: service.id.clone(),
            revision: service.revision,
            protocol: setting.protocol,
            address: setting.address,
            credential: setting.credential,
            proxy: setting.proxy,
            auth: setting.auth,
        };
        connection.check()?;
        Ok((service, connection))
    }
}

impl super::Resident {
    pub fn remove_service(&self, home: &str, service: &str, revision: i64) -> Result<()> {
        self.remove_service_committed(home, service, revision)?
    }

    /// The outer result confirms the database edit; the inner result is the live wake-up.
    pub fn remove_service_committed(
        &self,
        home: &str,
        service: &str,
        revision: i64,
    ) -> Result<Result<()>> {
        if home != self.identity() {
            return Err(Error::Denied);
        }
        let _guard = self.core.gate.write().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(std::sync::atomic::Ordering::Acquire) {
            return Err(Error::Stale);
        }
        let mut live = self
            .core
            .ports
            .registry
            .write()
            .map_err(|_| Error::Poisoned)?;
        self.core
            .home
            .retire_service(&self.core.owner, service, revision)?;
        live.models.remove(service);
        Ok(self
            .core
            .interrupt_stopping()
            .and_then(|()| self.core.signal()))
    }

    /// A local settings change shares admission's gate. Existing calls own
    /// their adapter; a different service or a forwarder is never torn down.
    pub fn save_service(
        &self,
        setting: Setting,
        http: Arc<dyn Http>,
        stage: impl FnOnce(&Connection) -> Result<()>,
    ) -> Result<()> {
        self.save_service_committed(setting, http, stage)?
    }

    /// The outer result confirms the database edit; the inner result is the live wake-up.
    pub fn save_service_committed(
        &self,
        setting: Setting,
        http: Arc<dyn Http>,
        stage: impl FnOnce(&Connection) -> Result<()>,
    ) -> Result<Result<()>> {
        if setting.home != self.identity() {
            return Err(Error::Denied);
        }
        let (service, connection) = setting.prepare()?;
        let _guard = self.core.gate.write().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(std::sync::atomic::Ordering::Acquire) {
            return Err(Error::Stale);
        }
        let home = &self.core.home;
        let owner = &self.core.owner;
        let (current, _) = home.service_definition(owner, &service.id)?;
        if current.checked_add(1) != Some(service.revision) {
            return Err(Error::Stale);
        }
        let mut prepared = Ports::default();
        if http.supports(&connection.url(Some("model"))?) {
            prepared
                .registry
                .get_mut()
                .map_err(|_| Error::Poisoned)?
                .health = self.core.ports.health();
            prepared.connect_checked(connection.clone(), http)?;
        }
        let mut next = prepared
            .registry
            .into_inner()
            .map_err(|_| Error::Poisoned)?;
        let mut live = self
            .core
            .ports
            .registry
            .write()
            .map_err(|_| Error::Poisoned)?;
        home.register_service_with(owner, &service, || stage(&connection))?;
        let id = &service.id;
        live.models.remove(id);
        if let Some(binding) = next.models.remove(id) {
            live.models.insert(id.clone(), binding);
        } else {
            live.health
                .report(id, service.revision, Some(Fault::NoTransport));
        }
        drop(live);
        Ok(self.core.signal())
    }
}

/// Stopped owner edit. Stage only an inactive slot under the registration
/// transaction. Replaying an identical committed edit does not rewrite it.
pub fn configure(
    home: &Home,
    owner: &Credential,
    setting: Setting,
    load: impl FnOnce(&str, i64) -> Result<Saved>,
    stage: impl FnOnce(&Connection) -> Result<()>,
) -> Result<()> {
    if home.identity(owner)? != setting.home {
        return Err(Error::Denied);
    }
    let (service, connection) = setting.prepare()?;
    if let Some(current) = home.services(owner)?.iter().find(|s| s.id == service.id)
        && current.revision == service.revision
    {
        return match load(&service.id, service.revision)? {
            Saved::Found(s) if *current == service && s == connection => Ok(()),
            _ => Err(Error::Stale),
        };
    }
    home.register_service_with(owner, &service, || stage(&connection))
}

impl Ports {
    /// Install a saved connection for its registered revision. A connection
    /// this build cannot reach is recorded as such instead of being installed.
    pub fn connect(&mut self, connection: Connection, http: Arc<dyn Http>) -> Result<()> {
        connection.check()?;
        if !http.supports(&connection.url(Some("model"))?) {
            self.refuse(&connection.service, connection.revision, Fault::NoTransport);
            return Ok(());
        }
        self.connect_checked(connection, http)
    }

    fn connect_checked(&mut self, connection: Connection, http: Arc<dyn Http>) -> Result<()> {
        let (service, revision, protocol) = (
            connection.service.clone(),
            connection.revision,
            connection.protocol,
        );
        let health = self.health();
        let id = service.clone();
        let connection = Arc::new(connection);
        self.measured_stream(
            &service,
            revision,
            protocol,
            None,
            move |upload, cancel, info| {
                let url = connection.url(upload.model)?;
                let headers = connection.headers();
                let reply = http.post(&HttpRequest {
                    url: &url,
                    headers: &headers,
                    body: upload.body,
                    proxy: connection.proxy(),
                    cancel: &cancel,
                });
                let reply = reply
                    .map(|(code, body)| (code, upstream::observe(info, &connection, code, body)));
                classify(&health, &id, revision, reply)
            },
        )?;
        // All four built-in protocol adapters serialize Message::Image; gate actual
        // image dispatch on the selected Preset::vision capability + Vision grant.
        self.enable_preset_vision(&service);
        Ok(())
    }
}

/// One provider answer, as the runner and the owner must see it. Refusals of
/// the credential mark the service "fix it"; capacity and connection failures
/// before any effect are retryable; a lost dispatch stays unknown.
fn classify(
    health: &Health,
    service: &str,
    revision: i64,
    reply: std::result::Result<(u16, HttpBody), Dispatch>,
) -> Result<HttpBody> {
    let (fault, result) = match reply {
        Ok((200..=299, body)) => (None, Ok(body)),
        Ok((401 | 403, _)) => (Some(Fault::Rejected), Err(Error::Invalid)),
        Ok((status, _)) if TRANSIENT.contains(&status) => {
            (Some(Fault::Unreachable), Err(Error::Retryable))
        }
        // A definite answer that this request is not acceptable.
        Ok(_) => return Err(Error::Invalid),
        Err(Dispatch::NotSent) => (Some(Fault::Unreachable), Err(Error::Retryable)),
        Err(Dispatch::Unknown) => return Err(Error::Unconfirmed),
    };
    health.report(service, revision, fault);
    result
}

/// Fetch the complete paginated model catalog for a validated connection using
/// the host's platform HTTP stack (honoring proxy, headers, and cancellation).
pub fn discover_models(
    connection: &Connection,
    http: &dyn Http,
    cancel: Arc<AtomicBool>,
) -> Result<Vec<String>> {
    connection.check()?;
    collect_models(connection, http, cancel, |cursor| {
        connection.models_url(cursor)
    })
}

/// Drawing profiles own their API paths, including a possible relay query.
pub(super) fn collect_models(
    connection: &Connection,
    http: &dyn Http,
    cancel: Arc<AtomicBool>,
    address: impl Fn(Option<(CursorParam, &str)>) -> Result<String>,
) -> Result<Vec<String>> {
    let first_url = address(None)?;
    if !http.supports(&first_url) {
        return Err(Error::Missing);
    }
    let headers = connection.models_headers();
    discovery::collect(|cursor| {
        let url = address(cursor)?;
        let reply = http.get(&HttpRequest {
            url: &url,
            headers: &headers,
            body: &[],
            proxy: connection.proxy(),
            cancel: &cancel,
        });
        let (status, body) = match reply {
            Ok(ok) => ok,
            Err(Dispatch::NotSent) => return Err(Error::Retryable),
            Err(Dispatch::Unknown) => return Err(Error::Unconfirmed),
        };
        match status {
            200..=299 => {
                let mut buf = Vec::new();
                body.take((DISCOVERY_LIMIT + 1) as u64)
                    .read_to_end(&mut buf)
                    .map_err(|_| Error::Unconfirmed)?;
                if buf.len() > DISCOVERY_LIMIT {
                    return Err(Error::Budget);
                }
                Ok(buf)
            }
            401 | 403 => Err(Error::Denied),
            s if TRANSIENT.contains(&s) => Err(Error::Retryable),
            _ => Err(Error::Invalid),
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    fn connection(protocol: Protocol, address: &str) -> Connection {
        Connection {
            service: "s".into(),
            revision: 1,
            protocol,
            address: address.into(),
            credential: "k".into(),
            proxy: None,
            auth: Auth::Native,
        }
    }

    #[test]
    fn rejected_summary_and_stream_error_belong_to_their_own_dispatch() {
        struct Relay(Mutex<Vec<(u16, &'static str)>>);
        impl Http for Relay {
            fn supports(&self, _: &str) -> bool {
                true
            }
            fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
                let (status, body) = self.0.lock().unwrap().remove(0);
                Ok((status, Box::new(std::io::Cursor::new(body.as_bytes()))))
            }
        }
        let relay = Relay(Mutex::new(vec![
            (
                400,
                r#"{"error":{"code":"bad_input","message":"missing reasoning_content"}}"#,
            ),
            (
                200,
                "data: {\"error\":{\"message\":\"invalid signature\"}}\n\n",
            ),
            (400, ""),
            (
                200,
                "data: {\"id\":\"partial\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}\n\n",
            ),
        ]));
        let mut ports = Ports::default();
        ports
            .connect(connection(Protocol::ChatCompletions, ""), Arc::new(relay))
            .unwrap();
        let binding = ports.registry.read().unwrap().models["s"].clone();
        let model = (binding.open)(Arc::default());
        let request = dalapp_kernel::chat::Request {
            model: "deepseek-chat".into(),
            messages: vec![dalapp_kernel::chat::Message::User("query".into())],
            ..Default::default()
        };
        for (status, message) in [
            (400, Some("reasoning_content")),
            (200, Some("invalid signature")),
            (400, None),
        ] {
            assert!(matches!(
                model.generate("op", &request, &mut |_| true),
                Err(Error::Invalid)
            ));
            assert_eq!(model.response_status(), Some(status));
            let detail = model.response_error();
            if let Some(expected) = message {
                assert!(detail.unwrap().contains(expected));
            } else {
                assert!(detail.is_none());
            }
        }
        assert!(matches!(
            model.generate("op", &request, &mut |_| true),
            Err(Error::Unconfirmed)
        ));
        assert_eq!(model.response_status(), Some(200));
        assert!(model.response_error().is_some_and(|s| !s.trim().is_empty()));
    }

    #[test]
    fn request_address_and_authentication_follow_the_provider_protocol() {
        let cases = [
            (
                Protocol::ChatCompletions,
                "",
                "https://api.openai.com/v1/chat/completions",
            ),
            (
                Protocol::ChatCompletions,
                "https://h.test/",
                "https://h.test/v1/chat/completions",
            ),
            (
                Protocol::ChatCompletions,
                "https://h.test/api/v3",
                "https://h.test/api/v3/chat/completions",
            ),
            (
                Protocol::Responses,
                "https://h.test/v1",
                "https://h.test/v1/responses",
            ),
            (
                Protocol::Messages,
                "",
                "https://api.anthropic.com/v1/messages",
            ),
            (
                Protocol::Messages,
                "https://h.test/v1",
                "https://h.test/v1/messages",
            ),
        ];
        for (protocol, address, url) in cases {
            assert_eq!(connection(protocol, address).url(None).unwrap(), url);
        }
        #[cfg(feature = "gemini")]
        {
            let c = connection(Protocol::GenerateContent, "");
            assert_eq!(
                c.url(Some("gemini-x")).unwrap(),
                "https://generativelanguage.googleapis.com/v1beta/models/gemini-x:streamGenerateContent?alt=sse"
            );
            assert!(c.url(Some("../x")).is_err());
            assert_eq!(c.headers()[2], ("x-goog-api-key", "k".to_owned()));
        }
        let headers = connection(Protocol::Messages, "").headers();
        assert!(headers.contains(&("x-api-key", "k".to_owned())));
        assert!(headers.contains(&("anthropic-version", ANTHROPIC_VERSION.to_owned())));
        let bearer = connection(Protocol::ChatCompletions, "").headers();
        assert!(bearer.contains(&("Authorization", "Bearer k".to_owned())));
        for bad in [
            "ftp://h",
            "https://u:p@h/v1",
            "https://h/v1?key=k",
            "h.test",
        ] {
            assert!(
                connection(Protocol::ChatCompletions, bad).check().is_err(),
                "{bad}"
            );
        }
    }

    struct Scripted(Mutex<Vec<std::result::Result<u16, Dispatch>>>);
    impl Http for Scripted {
        fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
            let next = self.0.lock().unwrap().remove(0)?;
            Ok((next, Box::new(std::io::Cursor::new(Vec::new()))))
        }
        fn supports(&self, _: &str) -> bool {
            true
        }
    }

    #[test]
    fn startup_installs_only_the_registered_revision_and_isolates_each_service() {
        let http: Arc<dyn Http> = Arc::new(Scripted(Mutex::new(Vec::new())));
        let service = |id: &str, revision| Service {
            id: id.into(),
            revision,
            models: Vec::new(),
        };
        let services = [
            service("old", 2),
            service("bad", 1),
            service("ok", 1),
            service("none", 1),
        ];
        let mut ports = Ports::default();
        ports
            .install(
                &services,
                |id| {
                    Ok(match id {
                        "old" => Saved::Found(Connection {
                            service: "old".into(),
                            ..connection(Protocol::ChatCompletions, "")
                        }),
                        "bad" => Saved::Unreadable,
                        "ok" => Saved::Found(Connection {
                            service: "ok".into(),
                            ..connection(Protocol::ChatCompletions, "")
                        }),
                        _ => Saved::Absent,
                    })
                },
                &http,
            )
            .unwrap();
        assert_eq!(ports.registry.read().unwrap().installed(), [("ok", 1)]);
        assert_eq!(
            ports.registry.read().unwrap().fault("old", 2),
            Some(Fault::Outdated)
        );
        assert_eq!(
            ports.registry.read().unwrap().fault("bad", 1),
            Some(Fault::Unreadable)
        );
        assert_eq!(
            ports.registry.read().unwrap().fault("none", 1),
            Some(Fault::Unconfigured)
        );
        assert_eq!(ports.registry.read().unwrap().fault("ok", 1), None);
    }

    #[test]
    fn provider_answers_map_to_owner_actions_and_unknown_dispatch_stays_unknown() {
        let script = vec![Ok(429), Ok(200), Ok(401), Err(Dispatch::Unknown), Ok(400)];
        let http = Arc::new(Scripted(Mutex::new(script)));
        let health = Health::default();
        let send = |http: &Arc<Scripted>| {
            let c = connection(Protocol::ChatCompletions, "");
            let headers = c.headers();
            let reply = http.post(&HttpRequest {
                url: "",
                headers: &headers,
                body: b"",
                proxy: None,
                cancel: &Arc::default(),
            });
            classify(&health, "s", 1, reply).map(|_| ())
        };
        assert!(matches!(send(&http), Err(Error::Retryable)));
        assert_eq!(health.fault("s", 1), Some(Fault::Unreachable));
        assert!(send(&http).is_ok());
        assert_eq!(health.fault("s", 1), None);
        assert!(matches!(send(&http), Err(Error::Invalid)));
        assert_eq!(health.fault("s", 1), Some(Fault::Rejected));
        assert!(matches!(send(&http), Err(Error::Unconfirmed)));
        assert!(matches!(send(&http), Err(Error::Invalid)));
        assert_eq!(health.fault("s", 1), Some(Fault::Rejected));
    }

    #[test]
    fn discover_models_paginates_and_supports_vertex_bearer_auth() {
        type RecordedCall = (String, Vec<(String, String)>);
        struct Paged(Mutex<Vec<RecordedCall>>);
        impl Http for Paged {
            fn supports(&self, _: &str) -> bool {
                true
            }
            fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
                Err(Dispatch::NotSent)
            }
            fn get(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
                self.0.lock().unwrap().push((
                    req.url.to_owned(),
                    req.headers
                        .iter()
                        .map(|(k, v)| (k.to_string(), v.clone()))
                        .collect(),
                ));
                let body: &'static [u8] = if req.url.contains("after_id=c1") {
                    br#"{"data":[{"id":"c2"}],"has_more":false}"#
                } else if req.url.contains("anthropic") {
                    br#"{"data":[{"id":"c1"}],"has_more":true,"last_id":"c1"}"#
                } else if req.url.contains("pageToken=tok2") {
                    br#"{"models":[{"name":"models/gemini-2.5-pro"}]}"#
                } else {
                    br#"{"models":[{"name":"models/gemini-2.5-flash"}],"nextPageToken":"tok2"}"#
                };
                Ok((200, Box::new(std::io::Cursor::new(body))))
            }
        }

        let http = Paged(Mutex::new(Vec::new()));
        let claude = connection(Protocol::Messages, "");
        let found = discover_models(&claude, &http, Arc::default()).unwrap();
        assert_eq!(found, vec!["c1", "c2"]);
        let seen = http.0.lock().unwrap();
        assert_eq!(seen[0].0, "https://api.anthropic.com/v1/models");
        assert_eq!(seen[1].0, "https://api.anthropic.com/v1/models?after_id=c1");
        assert!(seen[0].1.iter().any(|(k, v)| *k == "x-api-key" && v == "k"));
        drop(seen);

        #[cfg(feature = "gemini")]
        {
            let http = Paged(Mutex::new(Vec::new()));
            let mut vertex = connection(
                Protocol::GenerateContent,
                "https://us-central1-aiplatform.googleapis.com/v1",
            );
            vertex.auth = Auth::Bearer;
            let models = discover_models(&vertex, &http, Arc::default()).unwrap();
            assert_eq!(models, vec!["gemini-2.5-flash", "gemini-2.5-pro"]);
            let seen = http.0.lock().unwrap();
            assert_eq!(
                seen[0].0,
                "https://us-central1-aiplatform.googleapis.com/v1/models"
            );
            assert_eq!(
                seen[1].0,
                "https://us-central1-aiplatform.googleapis.com/v1/models?pageToken=tok2"
            );
            assert!(
                seen[0]
                    .1
                    .iter()
                    .any(|(k, v)| *k == "Authorization" && v == "Bearer k")
            );
        }
    }
}
