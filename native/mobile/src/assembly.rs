//! Ordinary mobile assembly: system zone database and the owner's saved
//! service connections, the same `Ports::install` path the desktop host uses.
pub(super) mod channels;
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
    let value: Value = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    if value["home"].as_str() != Some(home.identity(owner).map_err(Code::from)?) {
        return Err(Code::Denied);
    }
    struct Inert;
    impl ResourceHost for Inert {}
    save_tool(
        env,
        &Resources::new(home, owner, &Inert),
        None,
        &value,
        vault,
    )
    .map_err(Code::from)
}

#[derive(serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum ToolStatus {
    Multiple,
    Disabled,
    Incomplete,
    Missing,
    Paused,
    Offline,
    DeviceMissing,
    Installed,
    Unassigned,
    Authorized,
}

impl ToolStatus {
    pub(super) fn access(grants: &[String]) -> Self {
        if grants.is_empty() {
            Self::Unassigned
        } else {
            Self::Authorized
        }
    }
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
    let mut provider = |kind: Kind| -> Result<Value> {
        let request = json!({"action":"channels","kind":kind});
        let state = channels::settings(env, resources, host, &request, vault)?;
        Ok(state["current"]["provider"].clone())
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
    Ok(
        json!({"web":provider(Kind::Web)?, "image":provider(Kind::Image)?,
        "mcp":mcp, "skills":skills}),
    )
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
    let value: Value = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    let home = value["home"].as_str().ok_or(Code::Invalid)?;
    if value["action"] == "backup" {
        let result = super::backup::request(env, handle, home, vault, &value)?;
        return super::output(env, &result);
    }
    if value["action"] == "dsh" {
        let response = super::devices::dsh::request(env, handle, home, vault, &value)?;
        return super::output(env, response.to_string().as_bytes());
    }
    if value["action"] == "device_mcp" {
        let response = super::devices::request(env, handle, home, vault, &value)?;
        return super::output(env, response.to_string().as_bytes());
    }
    let slot = super::slot()?;
    slot.resident(handle)?.tool_settings(home, |resources, host| {
        match value["action"].as_str() {
            Some("summary") => {
                let summary = settings_summary(env, resources, host, vault)?;
                super::output(env, summary.to_string().as_bytes()).map_err(|_| Error::Storage)
            }
            Some("channels" | "select_channel") => {
                let options=channels::settings(env,resources,host,&value,vault)?;
                super::output(env,options.to_string().as_bytes()).map_err(|_|Error::Storage)
            }
            Some("drawing_fields") => {
                let profile: dalapp_resident::ImageProfile=serde_json::from_value(value["profile"].clone()).map_err(|_|Error::Invalid)?;
                let endpoint=value["endpoint"].as_str().ok_or(Error::Invalid)?.trim();
                let choices=profile.controls(endpoint)?;
                super::output(env,choices.to_string().as_bytes()).map_err(|_|Error::Storage)
            }
            Some("mcp_sources") => {
                let rows=dalapp_resident::mcp_sources(value["input"].as_str().ok_or(Error::Invalid)?)?;
                super::output(env,json!(rows).to_string().as_bytes()).map_err(|_|Error::Storage)
            }
            Some("save") if value["kind"]=="mcp" => save_tool(env, resources, Some(host), &value, vault),
            Some("toggle_mcp") => toggle_mcp(env, resources, host, &value, vault),
            Some("list") => {
                let mut rows = Vec::new();
                for item in resources.service_items()? {
                    if super::devices::managed(&item) { continue; }
                    if !matches!(item.kind, Kind::Web | Kind::Mcp | Kind::Image) { continue; }
                    if value.get("kind").is_some_and(|kind|json!(item.kind)!=*kind){continue;}
                    let mut config = json!(saved_tool(env, vault, &item)?);
                    if let Some(fields) = config.as_object_mut() {
                        fields.remove("proxy");
                    }
                    let protected = config.as_object_mut().and_then(|c| c.remove("credential"))
                        .is_some_and(|v| v.as_str().is_some_and(|s| !s.is_empty()));
                    let header_names = config.as_object_mut().and_then(|c| c.remove("headers"))
                        .and_then(|h| h.as_object().map(|m| m.keys().cloned().collect::<Vec<_>>())).unwrap_or_default();
                    let grants = resources.service_grants(&item.id)?;
                    let available = host.available(&item);
                    let status = if config.is_null() { ToolStatus::Missing }
                        else if !enabled(&item) { ToolStatus::Paused }
                        else if !available { ToolStatus::Offline }
                        else { ToolStatus::access(&grants) };
                    rows.push(json!({"item": item, "config": config, "has_key":protected, "header_names":header_names,
                        "enabled":enabled(&item),"available":available,"grant":grants,"status":status,"authorized":grants.len()}));
                }
                let reply = serde_json::to_vec(&rows).map_err(|_| Error::Storage)?;
                super::output(env, &reply).map_err(|_| Error::Storage)
            }
            Some("remove") => {
                let id = value["id"].as_str().ok_or(Error::Invalid)?;
                let item = resources.item(id)?;
                if super::devices::managed(&item) { return Err(Error::Denied); }
                if !matches!(item.kind, Kind::Web | Kind::Mcp | Kind::Image) { return Err(Error::Denied); }
                let out = super::output(env, b"{}").map_err(|_| Error::Storage)?;
                resources.delete(id, value["revision"].as_i64().ok_or(Error::Invalid)?)?;
                host.unbind(id);
                Ok(out)
            }
            _ => Err(Error::Invalid),
        }
    }).map_err(Code::from)
}

fn checked_grants(res: &Resources<'_>, id: &str, value: &Value) -> Result<Vec<String>> {
    let current = res.service_grants(id)?;
    if value["seen"] != json!(current) {
        return Err(Error::Stale);
    }
    Ok(current)
}

fn toggle_mcp(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: &ToolHost,
    value: &Value,
    vault: &JObject,
) -> Result<jni::sys::jbyteArray> {
    let id = value["id"].as_str().ok_or(Error::Invalid)?;
    let item = res.item(id)?;
    if item.kind != Kind::Mcp || super::devices::managed(&item) {
        return Err(Error::Denied);
    }
    let active = value["enabled"].as_bool().ok_or(Error::Invalid)?;
    if value["revision"].as_i64() != Some(item.revision) || enabled(&item) == active {
        return Err(Error::Stale);
    }
    let home = value["home"].as_str().ok_or(Error::Invalid)?;
    let grants: Vec<_> = checked_grants(res, id, value)?
        .into_iter()
        .map(|assistant| Target {
            home: home.to_owned(),
            assistant,
        })
        .collect();
    let config = saved_tool(env, vault, &item)?.ok_or(Error::Missing)?;
    let edit = ServiceEdit {
        previous: Some((id, item.revision)),
        kind: item.kind,
        private: None,
        name: &item.name,
        body: body_label(&config, active),
        grants: &grants,
    };
    store_tool(env, res, Some(host), vault, edit, config)
}

fn draft_tool(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    value: &Value,
    vault: &JObject,
    previous: Option<(&str, i64)>,
    check: bool,
) -> Result<(ToolConfig, bool)> {
    let mut original = None;
    let mut input = if value["kind"] == "mcp" && value.get("header_rows").is_some() {
        json!({"type":"mcp","endpoint":value["endpoint"],"credential":value["token"]})
    } else {
        value["config"].clone()
    };
    if let Some(rows) = value.get("header_rows") {
        if input["type"] != "mcp" || input.get("headers").is_some() {
            return Err(Error::Invalid);
        }
        let mut headers = serde_json::Map::new();
        for row in rows.as_array().ok_or(Error::Invalid)? {
            let key = row["name"].as_str().ok_or(Error::Invalid)?;
            let val = row["value"].as_str().ok_or(Error::Invalid)?;
            if key.is_empty() && val.is_empty() {
                continue;
            }
            if headers.insert(key.to_owned(), json!(val)).is_some() {
                return Err(Error::Invalid);
            }
        }
        input["headers"] = Value::Object(headers);
    }
    if let Some((id, revision)) = previous {
        let item = res.item(id)?;
        if item.revision != revision {
            return Err(Error::Stale);
        }
        if check {
            checked_grants(res, id, value)?;
        }
        let retained = value
            .get("retain_headers")
            .map(|v| v.as_array().ok_or(Error::Invalid))
            .transpose()?;
        let keep = value["keep_key"] == true || retained.is_some_and(|h| !h.is_empty());
        if keep || (check && item.kind == Kind::Mcp) {
            original = saved_tool(env, vault, &item)?;
        }
        let saved = json!(original);
        if check
            && saved["type"] == "mcp"
            && saved["endpoint"] == input["endpoint"]
            && input["type"] == "mcp"
        {
            input["proxy"] = saved["proxy"].clone();
        }
        if keep {
            if original.is_none() {
                return Err(Error::Missing);
            }
            if saved["endpoint"] != input["endpoint"] || saved["type"] != input["type"] {
                return Err(Error::Denied);
            }
            if value["keep_key"] == true {
                input["credential"] = saved["credential"].clone();
            }
            for key in retained.into_iter().flatten() {
                let field = key.as_str().ok_or(Error::Invalid)?;
                if input["type"] != "mcp" || input["headers"].get(field).is_some() {
                    return Err(Error::Invalid);
                }
                let old = saved["headers"].get(field).ok_or(Error::Stale)?;
                input["headers"][field] = old.clone();
            }
        }
    }
    if input["type"] == "mcp" && input["credential"] == "" {
        input["credential"] = Value::Null;
    }
    let config = serde_json::from_value(input).map_err(|_| Error::Invalid)?;
    let unchanged = original.as_ref() == Some(&config);
    Ok((config, unchanged))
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

fn save_tool(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: Option<&ToolHost>,
    value: &Value,
    vault: &JObject,
) -> Result<jni::sys::jbyteArray> {
    let map = value.as_object().ok_or(Error::Invalid)?;
    let kind: Kind = serde_json::from_value(map.get("kind").cloned().ok_or(Error::Invalid)?)
        .map_err(|_| Error::Invalid)?;
    if !matches!(
        kind,
        Kind::Web | Kind::Mcp | Kind::Retrieval | Kind::Image | Kind::Audio | Kind::Video
    ) {
        return Err(Error::Invalid);
    }
    let name = map
        .get("name")
        .and_then(Value::as_str)
        .ok_or(Error::Invalid)?;
    let previous = match (map.get("id"), map.get("revision")) {
        (None, None) => None,
        (Some(id), Some(rev)) => Some((
            id.as_str().ok_or(Error::Invalid)?,
            rev.as_i64().ok_or(Error::Invalid)?,
        )),
        _ => return Err(Error::Invalid),
    };
    if let Some((id, _)) = previous
        && super::devices::managed(&res.item(id)?)
    {
        return Err(Error::Denied);
    }
    let item_owner: Option<Target> = match map.get("owner") {
        None | Some(Value::Null) => None,
        Some(v) => Some(serde_json::from_value(v.clone()).map_err(|_| Error::Invalid)?),
    };
    let grant: Vec<Target> = match map.get("grant") {
        None | Some(Value::Null) => Vec::new(),
        Some(v) => serde_json::from_value(v.clone()).map_err(|_| Error::Invalid)?,
    };
    let (config, unchanged) = draft_tool(env, res, value, vault, previous, host.is_some())?;
    let active = if host.is_some() && kind == Kind::Mcp {
        if map.contains_key("enabled") {
            return Err(Error::Invalid);
        }
        match previous {
            Some((id, _)) if unchanged => enabled(&res.item(id)?),
            _ => false,
        }
    } else {
        match value.get("enabled") {
            Some(v) => v.as_bool().ok_or(Error::Invalid)?,
            None => match previous {
                Some((id, _)) => enabled(&res.item(id)?),
                None => true,
            },
        }
    };
    let edit = ServiceEdit {
        previous,
        kind,
        private: item_owner.as_ref(),
        name,
        body: body_label(&config, active),
        grants: &grant,
    };
    store_tool(env, res, host, vault, edit, config)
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
    let req: Value = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let home = req["home"].as_str().ok_or(Code::Invalid)?;
    let ((config, spec, references), http, browser) = {
        let slot = super::slot()?;
        let resident = slot.resident(handle)?;
        let previous = req["id"].as_str().zip(req["revision"].as_i64());
        let config = resident
            .tool_settings(home, |r, host| {
                if req.get("friend").is_some() {
                    return channels::trial(env, r, host, &req, vault);
                }
                let config = if req.get("edit").is_some() {
                    channels::preview(env, r, &req, vault)
                } else {
                    draft_tool(env, r, &req, vault, previous, true).map(|(config, _)| config)
                }?;
                Ok((config, json!({"prompt":req["prompt"]}), vec![]))
            })
            .map_err(Code::from)?;
        (
            config,
            transport(env, channel, slot.network.clone())?,
            slot.browser.clone(),
        )
    };
    if req["models"] == true {
        let result = config.image_catalog(&*http).map_err(Code::from)?;
        return super::output(env, json!(result).to_string().as_bytes());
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
            .map(|t| json!({"name":t.name,"description":t.description}))
            .collect::<Vec<_>>();
        serde_json::to_vec(&names).map_err(|_| Code::Storage)?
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
            let mut image = dalapp_kernel::resources::image_delivery(
                &options,
                &info,
                if index == 0 { unavailable } else { 0 },
            );
            image["size"] = json!(bytes.len());
            metadata.push(image);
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

// No remote or general-purpose import API. The only caller is the package
// upgrade gate before starting the first resident in this Android account.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_upgrade37(
    env: JNIEnv,
    _class: jni::objects::JClass,
    root: JByteArray,
    owner: JByteArray,
    databases: JByteArray,
    files: JByteArray,
    vault: JObject,
    writer: JObject,
) -> jni::sys::jbyteArray {
    use dalapp_kernel::resources::upgrade37::{self, Source};
    super::call(env, std::ptr::null_mut(), |env| {
        let slot = super::slot()?;
        slot.require_stopped()?;
        let root = super::path(env, &root)?;
        let owner = super::credential(env, &owner)?;
        let databases = super::path(env, &databases)?;
        let files = super::path(env, &files)?;
        let mut seal = |id: &str, bytes: &[u8], models: Vec<dalapp_kernel::chat::Preset>| {
            let key = slot_key(id, 1);
            stage(env, &writer, &key, bytes)?;
            let Saved::Found(connection) = load(env, &vault, &key)? else {
                return Err(Error::Storage);
            };
            let setting = Setting {
                home: String::new(),
                models,
                service: connection.service,
                revision: connection.revision,
                protocol: connection.protocol,
                address: connection.address,
                credential: connection.credential,
                proxy: connection.proxy,
                auth: connection.auth,
            };
            setting.prepare().map(|v| v.0)
        };
        let report = upgrade37::migrate(
            Source::Android {
                databases: &databases,
                files: &files,
                stage: &mut seal,
            },
            &root,
            &owner,
        )
        .map_err(Code::from)?;
        super::output(
            env,
            &serde_json::to_vec(&report).map_err(|_| Code::Storage)?,
        )
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_repair37(
    env: JNIEnv,
    _class: jni::objects::JClass,
    root: JByteArray,
    owner: JByteArray,
    databases: JByteArray,
    files: JByteArray,
    vault: JObject,
    unlock: JObject,
) -> jni::sys::jbyteArray {
    super::call(env, std::ptr::null_mut(), |env| {
        let slot = super::slot()?;
        slot.require_stopped()?;
        let pending = dalapp_kernel::resources::upgrade37::repair_phone(
            &super::path(env, &root)?,
            &super::credential(env, &owner)?,
            &super::path(env, &databases)?,
            &super::path(env, &files)?,
            |home, owner, rows, services| {
                super::devices::upgrade37::restore(
                    env, &vault, &unlock, home, owner, rows, services,
                )
            },
        )
        .map_err(Code::from)?;
        super::output(
            env,
            &serde_json::to_vec(&pending).map_err(|_| Code::Storage)?,
        )
    })
}
