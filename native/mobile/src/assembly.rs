//! Ordinary mobile assembly: system zone database and the owner's saved
//! service connections, the same `Ports::install` path the desktop host uses.
pub(super) mod channels;
mod protocol;
mod reply;
use super::{Bridge, http::JavaHttp, length};
use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    channels::Zones,
    resources::{Kind, ResourceHost, Resources, ServiceEdit},
};
use dalapp_resident::{
    Code, Connection, Dispatch, Http, HttpBody, HttpRequest, Ports, Saved, SavedTool, Setting,
    ToolBinding, ToolConfig, ToolHost,
};
use jni::{
    JNIEnv, JavaVM,
    objects::{JByteArray, JObject, JValue},
};
use protocol::{
    McpDraft, OwnerAction, OwnerRequest, PreviewRequest, ToolCommand, ToolPreview, ToolStamp,
};
pub(crate) use reply::ToolStatus;
use reply::{ToolInfo, ToolRow, ToolSummary, TrialDrawingHeader};
use serde_json::{Value, json};
use std::sync::Arc;

const CONNECTION: usize = 64 << 10;
const RESOURCE_BINDING: usize = 1 << 20;

// A disabled registry entry keeps its grants and encrypted binding but has
// no transport. Service edits append the revision to the registry key.
const DISABLED: &str = "mobile_disabled";
pub(super) fn enabled(item: &dalapp_kernel::resources::Item) -> bool {
    item.body != DISABLED
        && !item
            .body
            .strip_prefix(DISABLED)
            .is_some_and(|s| s.starts_with("_r"))
}

/// `java.util.TimeZone`, backed by the system's tzdata. `getTimeZone` answers
/// GMT for an unknown ID, so only an exact ID round-trip counts as known.
pub(super) struct JavaZones(JavaVM);
impl JavaZones {
    pub(super) fn new(env: &JNIEnv) -> Bridge<Self> {
        env.get_java_vm().map(Self).map_err(|_| Code::Storage)
    }
}
impl Zones for JavaZones {
    fn offset_ms(&self, zone: &str, utc_ms: i64) -> Result<i64> {
        if zone.is_empty() || zone.len() > 64 || !zone.is_ascii() || zone.contains('\0') {
            return Err(Error::Invalid);
        }
        let mut env = self.0.attach_current_thread().map_err(|_| Error::Storage)?;
        let found = env.with_local_frame(8, |env| -> jni::errors::Result<Option<i64>> {
            let id = env.new_string(zone)?;
            let tz = env
                .call_static_method(
                    "java/util/TimeZone",
                    "getTimeZone",
                    "(Ljava/lang/String;)Ljava/util/TimeZone;",
                    &[JValue::Object(&id)],
                )?
                .l()?;
            let back = env
                .call_method(&tz, "getID", "()Ljava/lang/String;", &[])?
                .l()?;
            let back: String = env.get_string(&back.into())?.into();
            if back != zone {
                return Ok(None);
            }
            let offset = env
                .call_method(&tz, "getOffset", "(J)I", &[JValue::Long(utc_ms)])?
                .i()?;
            Ok(Some(offset.into()))
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Error::Storage);
        }
        found.map_err(|_| Error::Storage)?.ok_or(Error::Invalid)
    }
}

/// The candidate package deliberately has no network permission (A1 owns the
/// request channel). A saved connection is therefore reported as unavailable
/// for want of a transport, never dropped silently.
struct NoNetwork;
impl Http for NoNetwork {
    fn post(&self, _: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        Err(Dispatch::NotSent)
    }
    fn supports(&self, _: &str) -> bool {
        false
    }
}

/// `ServiceConnections.load(byte[]) -> byte[]`: null when absent, empty when
/// the vault cannot open it.
fn load(env: &mut JNIEnv, vault: &JObject, service: &str) -> Result<Saved> {
    let bytes = env.with_local_frame(4, |env| -> jni::errors::Result<Option<Vec<u8>>> {
        let id = env.byte_array_from_slice(service.as_bytes())?;
        let value = env
            .call_method(vault, "load", "([B)[B", &[JValue::Object(&id)])?
            .l()?;
        if value.is_null() {
            return Ok(None);
        }
        let value = JByteArray::from(value);
        if !(0..=CONNECTION as i32).contains(&env.get_array_length(&value)?) {
            return Ok(Some(Vec::new()));
        }
        Ok(Some(env.convert_byte_array(value)?))
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Storage);
    }
    Ok(match bytes.map_err(|_| Error::Storage)? {
        None => Saved::Absent,
        Some(bytes) => match serde_json::from_slice::<Connection>(&bytes) {
            Ok(connection) => Saved::Found(connection),
            Err(_) => Saved::Unreadable,
        },
    })
}

pub(super) fn stage(env: &mut JNIEnv, vault: &JObject, key: &str, bytes: &[u8]) -> Result<()> {
    let saved = env.with_local_frame(4, |env| -> jni::errors::Result<()> {
        let id = env.byte_array_from_slice(key.as_bytes())?;
        let value = env.byte_array_from_slice(bytes)?;
        env.call_method(
            vault,
            "save",
            "([B[B)V",
            &[JValue::Object(&id), JValue::Object(&value)],
        )?;
        Ok(())
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Storage);
    }
    saved.map_err(|_| Error::Storage)?;
    Ok(())
}

pub(super) fn slot_key(id: &str, revision: i64) -> String {
    // At most two slots: even when interrupted, a stage never overwrites
    // the slot selected by the committed revision.
    if revision % 2 == 0 {
        format!("{id}\0even")
    } else {
        id.to_owned()
    }
}

pub(super) fn load_bytes(env: &mut JNIEnv, vault: &JObject, id: &str) -> Result<Option<Vec<u8>>> {
    if vault.is_null() {
        return Ok(None);
    }
    let bytes = env.with_local_frame(4, |env| -> jni::errors::Result<Option<Vec<u8>>> {
        let key = env.byte_array_from_slice(id.as_bytes())?;
        let value = env
            .call_method(vault, "load", "([B)[B", &[JValue::Object(&key)])?
            .l()?;
        if value.is_null() {
            return Ok(None);
        }
        let value = JByteArray::from(value);
        if !(0..=RESOURCE_BINDING as i32).contains(&env.get_array_length(&value)?) {
            return Ok(Some(Vec::new()));
        }
        Ok(Some(env.convert_byte_array(value)?))
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Storage);
    }
    bytes.map_err(|_| Error::Storage)
}

fn load_tool(env: &mut JNIEnv, vault: &JObject, id: &str) -> Result<SavedTool> {
    Ok(match load_bytes(env, vault, id)? {
        None => SavedTool::Absent,
        Some(bytes) => match serde_json::from_slice::<ToolBinding>(&bytes) {
            Ok(binding) => SavedTool::Found(binding),
            Err(_) => SavedTool::Unreadable,
        },
    })
}

pub(super) fn platform(env: &JNIEnv) -> Bridge<Ports> {
    Ok(Ports::default()
        .with_place("the owner's Android phone")
        .with_zones(JavaZones::new(env)?))
}

pub(super) fn transport(
    env: &JNIEnv,
    http_channel: &JObject,
    network: Option<Arc<super::network::Network>>,
) -> Bridge<Arc<dyn Http>> {
    Ok(if http_channel.is_null() {
        Arc::new(NoNetwork)
    } else {
        Arc::new(JavaHttp::new(env, http_channel, network)?)
    })
}

/// Every ordinary start: panel, cold open, system wake.
pub(super) fn assemble(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    vault: &JObject,
) -> Bridge<Ports> {
    let none = JObject::null();
    assemble_with(env, home, owner, vault, &none, &none, None)
}

/// Product/test assembly with optional resource vault (S2) and streaming HTTP channel (A1).
pub(super) fn assemble_with(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    vault: &JObject,
    resources_vault: &JObject,
    http_channel: &JObject,
    phone: Option<(
        Arc<super::network::Network>,
        super::browser::Browser,
        super::devices::Devices,
    )>,
) -> Bridge<Ports> {
    let mut ports = platform(env)?;
    let services = home.services(owner).map_err(Code::from)?;
    let http = transport(env, http_channel, phone.as_ref().map(|p| p.0.clone()))?;
    ports = ports.with_public_http(Arc::clone(&http));
    ports
        .install(
            &services,
            |id| {
                let service = services.iter().find(|s| s.id == id).ok_or(Error::Missing)?;
                load(env, vault, &slot_key(id, service.revision))
            },
            &http,
        )
        .map_err(Code::from)?;
    if !resources_vault.is_null() {
        struct Inert;
        impl ResourceHost for Inert {}
        let res = Resources::new(home, owner, &Inert);
        let items = res.service_items().map_err(Code::from)?;
        let mut host = super::images::install(env, ToolHost::new(Arc::clone(&http)))?;
        super::devices::reset_grants(&res, &items).map_err(Code::from)?;
        for item in &items {
            if super::devices::managed(item) {
                continue;
            }
            if !enabled(item) || matches!(item.kind, Kind::Office | Kind::Vision | Kind::Command) {
                continue;
            }
            if let SavedTool::Found(binding) =
                load_tool(env, resources_vault, &slot_key(&item.id, item.revision))
                    .map_err(Code::from)?
            {
                // Reopening must not publish a selected but unfinished channel.
                if matches!(
                    binding.config,
                    ToolConfig::WebSearch { .. } | ToolConfig::Image { .. }
                ) && !matches!(binding.channel_ready(), Ok(true))
                {
                    continue;
                }
                let _ = host.bind(item, binding);
            }
        }
        if let Some((_, browser, devices)) = phone {
            devices
                .restore_shells(
                    env,
                    resources_vault,
                    home.identity(owner).map_err(Code::from)?,
                    &res,
                    &items,
                )
                .map_err(Code::from)?;
            let voice = super::speech::Voice::new(env, resources_vault, http)?;
            host = host
                .with_extra(browser)
                .with_voice(voice)
                .with_device_mcp(devices);
        }
        ports = ports.with_editable_tools(host);
    }
    Ok(ports)
}

pub(super) fn edit_service(
    env: &mut JNIEnv,
    resident: &dalapp_resident::Resident,
    setting: &JByteArray,
    vault: &JObject,
    channel: &JObject,
    network: Option<Arc<super::network::Network>>,
) -> Bridge<()> {
    if !(1..=CONNECTION).contains(&length(env, setting)?) {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(setting).map_err(|_| Code::Invalid)?;
    let setting: Setting = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    resident
        .save_service(setting, transport(env, channel, network)?, |connection| {
            save_connection(env, vault, connection)
        })
        .map_err(Code::from)
}

/// Stopped setup uses the same staging rule as a live panel edit. An exact
/// replay does not touch the slot that is currently in use.
pub(super) fn configure(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    setting: &JByteArray,
    vault: &JObject,
    writer: &JObject,
) -> Bridge<()> {
    if !(1..=CONNECTION).contains(&length(env, setting)?) {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(setting).map_err(|_| Code::Invalid)?;
    let setting: Setting = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    if setting.home != home.identity(owner).map_err(Code::from)? {
        return Err(Code::Denied);
    }
    let (service, connection) = setting.prepare().map_err(Code::from)?;
    let key = slot_key(&service.id, service.revision);
    let (rev, old) = home
        .service_definition(owner, &service.id)
        .map_err(Code::from)?;
    if rev == service.revision
        && old.as_ref() == Some(&service)
        && matches!(load(env, vault, &key).map_err(Code::from)?, Saved::Found(c) if c == connection)
    {
        return Ok(());
    }
    if rev.checked_add(1) != Some(service.revision) {
        return Err(Code::Stale);
    }
    home.register_service_with(owner, &service, || {
        save_connection(env, writer, &connection)
    })
    .map_err(Code::from)
}

fn save_connection(env: &mut JNIEnv, vault: &JObject, connection: &Connection) -> Result<()> {
    let bytes = serde_json::to_vec(connection).map_err(|_| Error::Storage)?;
    if bytes.len() > CONNECTION {
        return Err(Error::Budget);
    }
    stage(
        env,
        vault,
        &slot_key(&connection.service, connection.revision),
        &bytes,
    )
}

/// Configure or update one external/local service resource on mobile (S2).
/// Input JSON: `{home, id?, revision?, kind, name, owner?, grant: [...], config}`.
/// Stages a revision in the host vault while the metadata transaction is open.
pub(super) fn configure_resource(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    setting: &JByteArray,
    vault: &JObject,
) -> Bridge<jni::sys::jbyteArray> {
    if !(1..=RESOURCE_BINDING).contains(&length(env, setting)?) {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(setting).map_err(|_| Code::Invalid)?;
    #[derive(serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    struct ResourceSetting {
        home: String,
        id: Option<String>,
        revision: Option<i64>,
        kind: Kind,
        name: String,
        owner: Option<Target>,
        #[serde(default)]
        grant: Vec<Target>,
        config: ToolConfig,
        enabled: Option<bool>,
    }
    let setting: ResourceSetting = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    if setting.home != home.identity(owner).map_err(Code::from)? {
        return Err(Code::Denied);
    }
    struct Inert;
    impl ResourceHost for Inert {}
    let res = Resources::new(home, owner, &Inert);
    let previous = match (setting.id.as_deref(), setting.revision) {
        (None, None) => None,
        (Some(id), Some(rev)) => Some((id, rev)),
        _ => return Err(Code::Invalid),
    };
    let mut active = true;
    if let Some((id, _)) = previous {
        let item = res.item(id).map_err(Code::from)?;
        if super::devices::managed(&item) {
            return Err(Code::Denied);
        }
        active = enabled(&item);
    }
    let edit = ServiceEdit {
        previous,
        kind: setting.kind,
        private: setting.owner.as_ref(),
        name: &setting.name,
        body: body_label(&setting.config, setting.enabled.unwrap_or(active)),
        grants: &setting.grant,
    };
    store_tool(env, &res, None, vault, edit, setting.config).map_err(Code::from)
}

fn saved_tool(
    env: &mut JNIEnv,
    vault: &JObject,
    item: &dalapp_kernel::resources::Item,
) -> Result<Option<ToolConfig>> {
    let SavedTool::Found(binding) = load_tool(env, vault, &slot_key(&item.id, item.revision))?
    else {
        return Ok(None);
    };
    if binding.id != item.id
        || binding.revision != item.revision
        || binding.kind != item.kind
        || binding.check().is_err()
    {
        return Ok(None);
    }
    Ok(Some(binding.config))
}

// The settings hub needs labels and counts, never credentials, endpoint
// drafts or the contents of a workflow. Reuse the channel selector's result.
fn settings_summary(
    env: &mut JNIEnv,
    resources: &Resources<'_>,
    host: &ToolHost,
    vault: &JObject,
) -> Result<Value> {
    let mut provider = |kind: Kind| -> Result<Option<String>> {
        let state = channels::settings(env, resources, host, kind, None, vault)?;
        Ok(state.current.map(|c| c.provider))
    };
    let services = resources.service_items()?;
    let mcp = services
        .iter()
        .filter(|item| {
            item.kind == Kind::Mcp
                && if super::devices::managed(item) {
                    host.available(item)
                } else {
                    enabled(item)
                }
        })
        .count();
    let skills = resources
        .skills(None, None)?
        .entries
        .iter()
        .filter(|entry| entry.draft.enabled)
        .count();
    Ok(json!(ToolSummary {
        web: provider(Kind::Web)?,
        image: provider(Kind::Image)?,
        mcp,
        skills,
    }))
}

pub(super) fn tool_settings(
    env: &mut JNIEnv,
    handle: i64,
    request: &JByteArray,
    vault: &JObject,
) -> Bridge<jni::sys::jbyteArray> {
    if !(1..=RESOURCE_BINDING).contains(&length(env, request)?) || vault.is_null() {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(request).map_err(|_| Code::Invalid)?;
    let OwnerRequest { home, input } = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    let home = home.as_str();
    let input = match input {
        OwnerAction::Backup { input, copy } => {
            let result = super::backup::request(env, handle, home, vault, input, copy.as_deref())?;
            return super::output(env, &result);
        }
        OwnerAction::Dsh { input } => {
            let result = super::devices::dsh::request(env, handle, home, vault, input)?;
            return super::output(env, result.to_string().as_bytes());
        }
        OwnerAction::Device {
            input,
            lan,
            manifest,
        } => {
            let result =
                super::devices::request(env, handle, home, vault, input, lan, manifest.as_deref())?;
            return super::output(env, result.to_string().as_bytes());
        }
        OwnerAction::Tools { input } => input,
    };
    let slot = super::slot()?;
    slot.resident(handle)?
        .tool_settings(home, |resources, host| {
            use ToolCommand::*;
            let result = match input {
                Summary => settings_summary(env, resources, host, vault)?,
                Channels { kind, friend } => {
                    if friend.as_ref().is_some_and(|target| target.home != home) {
                        return Err(Error::Denied);
                    }
                    json!(channels::settings(
                        env,
                        resources,
                        host,
                        kind,
                        friend.as_ref(),
                        vault
                    )?)
                }
                SelectChannel { change } => {
                    channels::select(env, resources, host, home, &change, vault)?
                }
                DrawingFields { profile, endpoint } => {
                    json!(channels::clean(profile).controls(endpoint.trim())?)
                }
                MapNode { nodes, role, id } => json!(reply::DrawingMapping {
                    nodes: dalapp_resident::ImageProfile::remap(&nodes, &role, id)?,
                }),
                McpSources { input } => json!(dalapp_resident::mcp_sources(&input)?),
                SaveMcp { name, draft, grant } => {
                    let grants = targets(home, &grant);
                    let (config, active) = mcp_draft(env, resources, &draft, vault)?;
                    let edit = ServiceEdit {
                        previous: draft
                            .previous
                            .as_ref()
                            .map(|stamp| (stamp.id.as_str(), stamp.revision)),
                        kind: Kind::Mcp,
                        private: None,
                        name: name.trim(),
                        grants: &grants,
                        body: body_label(&config, active),
                    };
                    return store_tool(env, resources, Some(host), vault, edit, config);
                }
                ToggleMcp {
                    seen,
                    enabled: active,
                } => {
                    let item = checked_mcp(resources, &seen)?;
                    if enabled(&item) == active {
                        return Err(Error::Stale);
                    }
                    let config = saved_tool(env, vault, &item)?.ok_or(Error::Missing)?;
                    let grants = targets(home, &seen.grant);
                    let edit = ServiceEdit {
                        previous: Some((&item.id, item.revision)),
                        kind: item.kind,
                        private: None,
                        name: &item.name,
                        grants: &grants,
                        body: body_label(&config, active),
                    };
                    return store_tool(env, resources, Some(host), vault, edit, config);
                }
                Inventory { kind } => {
                    let mut rows = Vec::new();
                    for item in resources.service_items()? {
                        if super::devices::managed(&item) {
                            continue;
                        }
                        if !matches!(item.kind, Kind::Web | Kind::Mcp | Kind::Image) {
                            continue;
                        }
                        if kind.is_some_and(|kind| item.kind != kind) {
                            continue;
                        }
                        let (config, has_key, header_names) = match saved_tool(env, vault, &item)? {
                            Some(saved) => {
                                let (fields, has_key, names) = reply::ToolFields::view(&saved)?;
                                (Some(fields), has_key, names)
                            }
                            None => (None, false, Vec::new()),
                        };
                        let grant = resources.service_grants(&item.id)?;
                        let available = host.available(&item);
                        let status = if config.is_none() {
                            ToolStatus::Missing
                        } else if !enabled(&item) {
                            ToolStatus::Paused
                        } else if !available {
                            ToolStatus::Offline
                        } else {
                            ToolStatus::access(&grant)
                        };
                        rows.push(ToolRow {
                            enabled: enabled(&item),
                            authorized: grant.len(),
                            item,
                            config,
                            has_key,
                            header_names,
                            available,
                            grant,
                            status,
                        });
                    }
                    json!(rows)
                }
                Remove { id, revision } => {
                    let item = resources.item(&id)?;
                    if super::devices::managed(&item)
                        || !matches!(item.kind, Kind::Web | Kind::Mcp | Kind::Image)
                    {
                        return Err(Error::Denied);
                    }
                    let out = super::output(env, b"{}").map_err(|_| Error::Storage)?;
                    resources.delete(&id, revision)?;
                    host.unbind(&id);
                    return Ok(out);
                }
            };
            super::output(env, result.to_string().as_bytes()).map_err(|_| Error::Storage)
        })
        .map_err(Code::from)
}

fn targets(home: &str, grants: &[String]) -> Vec<Target> {
    grants
        .iter()
        .map(|assistant| Target {
            home: home.to_owned(),
            assistant: assistant.clone(),
        })
        .collect()
}

fn checked_mcp(res: &Resources<'_>, seen: &ToolStamp) -> Result<dalapp_kernel::resources::Item> {
    let item = res.item(&seen.id)?;
    if item.kind != Kind::Mcp || super::devices::managed(&item) {
        return Err(Error::Denied);
    }
    if item.revision != seen.revision || res.service_grants(&seen.id)? != seen.grant {
        return Err(Error::Stale);
    }
    Ok(item)
}

fn mcp_draft(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    draft: &McpDraft,
    vault: &JObject,
) -> Result<(ToolConfig, bool)> {
    let mut headers = std::collections::BTreeMap::new();
    for (key, value) in &draft.header_rows {
        let key = key.trim();
        if key.is_empty() && value.is_empty() {
            continue;
        }
        if headers.insert(key.to_owned(), value.clone()).is_some() {
            return Err(Error::Invalid);
        }
    }
    let endpoint = draft.endpoint.trim().to_owned();
    let token = draft.token.trim();
    let mut credential = (!token.is_empty()).then(|| token.to_owned());
    let mut proxy = None;
    let mut original = None;
    let mut active = false;
    if let Some(stamp) = &draft.previous {
        let item = checked_mcp(res, stamp)?;
        active = enabled(&item);
        original = saved_tool(env, vault, &item)?;
    }
    let keep_key = draft.keep_key && credential.is_none();
    let keep = keep_key || !draft.retain_headers.is_empty();
    if let Some(ToolConfig::Mcp {
        endpoint: old,
        credential: key,
        headers: previous,
        proxy: route,
    }) = &original
    {
        if *old == endpoint {
            proxy.clone_from(route);
        } else if keep {
            return Err(Error::Denied);
        }
        if keep_key {
            credential.clone_from(key);
        }
        for name in &draft.retain_headers {
            let value = previous.get(name).ok_or(Error::Stale)?;
            if headers.insert(name.clone(), value.clone()).is_some() {
                return Err(Error::Invalid);
            }
        }
    } else if keep {
        return Err(Error::Missing);
    }
    let config = ToolConfig::Mcp {
        headers,
        endpoint,
        credential,
        proxy,
    };
    let unchanged = original.as_ref() == Some(&config);
    Ok((config, active && unchanged))
}

pub(super) fn body_label(config: &ToolConfig, active: bool) -> &'static str {
    match config {
        _ if !active => DISABLED,
        ToolConfig::WebSearch { .. } => "mobile_web_search",
        ToolConfig::WebFetch { .. } => "mobile_web_fetch",
        ToolConfig::Mcp { .. } => "mobile_mcp",
        ToolConfig::Retrieval { .. } => "mobile_retrieval",
        ToolConfig::MediaGen { .. } | ToolConfig::Image { .. } => "mobile_media_gen",
    }
}

pub(super) fn stage_tool(env: &mut JNIEnv, vault: &JObject, binding: &ToolBinding) -> Result<()> {
    let bytes = serde_json::to_vec(binding).map_err(|_| Error::Storage)?;
    if bytes.len() > RESOURCE_BINDING {
        return Err(Error::Budget);
    }
    let key = slot_key(&binding.id, binding.revision);
    stage(env, vault, &key, &bytes)
}

fn store_tool(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: Option<&ToolHost>,
    vault: &JObject,
    edit: ServiceEdit<'_>,
    config: ToolConfig,
) -> Result<jni::sys::jbyteArray> {
    let (out, item, binding) = res.configure_service(edit, |item| {
        let binding = ToolBinding {
            id: item.id.clone(),
            revision: item.revision,
            kind: item.kind,
            config,
        };
        binding.check()?;
        let reply = serde_json::to_vec(item).map_err(|_| Error::Storage)?;
        let out = super::output(env, &reply).map_err(|_| Error::Storage)?;
        stage_tool(env, vault, &binding)?;
        Ok((out, item.clone(), binding))
    })?;
    if let Some(host) = host {
        if !enabled(&item) {
            host.unbind(&item.id);
            return Ok(out);
        }
        match host.replace(&item, binding) {
            // Offline builds can edit the vault but cannot advertise a transport.
            Err(Error::Denied) => host.unbind(&item.id),
            other => other?,
        }
    }
    Ok(out)
}

pub(super) fn preview(
    env: &mut JNIEnv,
    handle: i64,
    request: &JByteArray,
    vault: &JObject,
    channel: &JObject,
) -> Bridge<jni::sys::jbyteArray> {
    use dalapp_kernel::resources::{Control, Item, Outcome, Request};
    if !(1..=RESOURCE_BINDING).contains(&length(env, request)?) {
        return Err(Code::Invalid);
    }
    let raw = env.convert_byte_array(request).map_err(|_| Code::Invalid)?;
    let PreviewRequest { home, input } = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let ((config, spec, references), http, browser) = {
        let slot = super::slot()?;
        let resident = slot.resident(handle)?;
        let config = resident
            .tool_settings(&home, |r, host| {
                use ToolPreview::*;
                match &input {
                    Portrait {
                        friend,
                        revision,
                        seen,
                        prompt,
                        photos,
                    } => {
                        if friend.home != home {
                            return Err(Error::Denied);
                        }
                        channels::trial(
                            env, r, host, seen, friend, *revision, prompt, *photos, vault,
                        )
                    }
                    Models { draft } => Ok((
                        channels::preview(env, r, draft, vault)?,
                        Value::Null,
                        vec![],
                    )),
                    Image { draft, prompt } => Ok((
                        channels::preview(env, r, draft, vault)?,
                        json!({"prompt": prompt}),
                        vec![],
                    )),
                    Mcp { draft } => Ok((mcp_draft(env, r, draft, vault)?.0, Value::Null, vec![])),
                }
            })
            .map_err(Code::from)?;
        (
            config,
            transport(env, channel, slot.network.clone())?,
            slot.browser.clone(),
        )
    };
    if matches!(input, ToolPreview::Models { .. }) {
        let models = config.image_catalog(&*http).map_err(Code::from)?;
        let bytes = serde_json::to_vec(&reply::DrawingModels { models }).map_err(|_| Code::Content)?;
        return super::output(env, &bytes);
    }
    let kind = match config {
        ToolConfig::Mcp { .. } => Kind::Mcp,
        ToolConfig::Image { .. } | ToolConfig::MediaGen { .. } => Kind::Image,
        _ => return Err(Code::Invalid),
    };
    let item = Item {
        id: "preview".into(),
        kind,
        owner: None,
        name: "preview".into(),
        body: "preview".into(),
        revision: 1,
    };
    let mut host = super::images::install(env, ToolHost::new(http))?;
    if let Some(browser) = browser {
        host = host.with_extra(browser);
    }
    host.bind(
        &item,
        ToolBinding {
            id: item.id.clone(),
            kind,
            revision: 1,
            config,
        },
    )
    .map_err(|e| match e {
        Error::Denied => Code::Unavailable,
        _ => e.into(),
    })?;
    // No resident or vault lock over a potentially long HTTP exchange.
    let cancelled = || !super::slot().is_ok_and(|slot| slot.resident(handle).is_ok());
    let bytes = if kind == Kind::Mcp {
        let tools = host.discover(&item, &cancelled).map_err(Code::from)?;
        let names = tools
            .into_iter()
            .map(|t| ToolInfo {
                name: t.name,
                description: t.description,
            })
            .collect::<Vec<_>>();
        serde_json::to_vec(&reply::McpDiscovery { tools: names }).map_err(|_| Code::Storage)?
    } else {
        let (images, unavailable) = match host
            .invoke(
                "preview",
                &item,
                Request::Generate {
                    kind,
                    spec: &spec,
                    references: &references,
                    preview: true,
                },
                &Control::preview(&cancelled),
            )
            .map_err(Code::from)?
        {
            Outcome::Bytes { bytes, .. } => (vec![bytes], 0),
            Outcome::Images {
                images,
                unavailable,
                ..
            } => (images, unavailable),
            Outcome::NotSent => return Err(Code::Unavailable),
            _ => return Err(Code::Unconfirmed),
        };
        if images.is_empty() {
            return Err(Code::Unconfirmed);
        }
        let options = host.image_output(&item, &spec).map_err(Code::from)?;
        let mut metadata = Vec::new();
        for (index, bytes) in images.iter().enumerate() {
            let info = host.inspect("image", bytes).map_err(Code::from)?;
            let image = dalapp_kernel::resources::image_delivery(
                &options,
                &info,
                if index == 0 { unavailable } else { 0 },
            )
            .map_err(Code::from)?;
            metadata.push(TrialDrawingHeader {
                image,
                size: bytes.len(),
            });
        }
        let header = serde_json::to_vec(&metadata).map_err(|_| Code::Storage)?;
        let mut frame =
            Vec::with_capacity(4 + header.len() + images.iter().map(Vec::len).sum::<usize>());
        frame.extend_from_slice(&(header.len() as u32).to_be_bytes());
        frame.extend_from_slice(&header);
        for bytes in images {
            frame.extend_from_slice(&bytes);
        }
        frame
    };
    super::output(env, &bytes)
}

/// Remove a resource item from the stopped home; caller erases its vault entry afterwards.
pub(super) fn remove_resource(
    env: &JNIEnv,
    home: &Home,
    owner: &Credential,
    id: &JByteArray,
    revision: i64,
) -> Bridge<()> {
    let raw = env.convert_byte_array(id).map_err(|_| Code::Invalid)?;
    let id = String::from_utf8(raw).map_err(|_| Code::Invalid)?;
    struct Inert;
    impl ResourceHost for Inert {}
    Resources::new(home, owner, &Inert)
        .delete(&id, revision)
        .map_err(Code::from)
}

/// Discover models from an upstream connection over the injected streaming `HttpChannel` (A1/K5).
pub(super) fn discover_models(
    env: &JNIEnv,
    connection_bytes: &JByteArray,
    http_channel: &JObject,
    network: Option<Arc<super::network::Network>>,
) -> Bridge<Vec<u8>> {
    if !(1..=CONNECTION).contains(&length(env, connection_bytes)?) {
        return Err(Code::Invalid);
    }
    let raw = env
        .convert_byte_array(connection_bytes)
        .map_err(|_| Code::Invalid)?;
    let connection: Connection = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let http = transport(env, http_channel, network)?;
    let models = dalapp_resident::discover_models(
        &connection,
        &*http,
        Arc::new(std::sync::atomic::AtomicBool::new(false)),
    )
    .map_err(Code::from)?;
    serde_json::to_vec(&models).map_err(|_| Code::Storage)
}
