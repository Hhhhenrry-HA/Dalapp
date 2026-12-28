//! Ordinary mobile assembly: system zone database and the owner's saved
//! service connections, the same `Ports::install` path the desktop host uses.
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
use serde_json::Value;
use std::sync::Arc;

const CONNECTION: usize = 64 << 10;
const RESOURCE_BINDING: usize = 1 << 20;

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

fn stage(env: &mut JNIEnv, vault: &JObject, key: &str, bytes: &[u8]) -> Result<()> {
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

fn slot_key(id: &str, revision: i64) -> String {
    // At most two slots: even when interrupted, a stage never overwrites
    // the slot selected by the committed revision.
    if revision % 2 == 0 {
        format!("{id}\0even")
    } else {
        id.to_owned()
    }
}

fn load_tool(env: &mut JNIEnv, vault: &JObject, id: &str) -> Result<SavedTool> {
    if vault.is_null() {
        return Ok(SavedTool::Absent);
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
    Ok(match bytes.map_err(|_| Error::Storage)? {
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

fn transport(env: &JNIEnv, http_channel: &JObject) -> Bridge<Arc<dyn Http>> {
    Ok(if http_channel.is_null() {
        Arc::new(NoNetwork)
    } else {
        Arc::new(JavaHttp::new(env, http_channel)?)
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
    assemble_with(env, home, owner, vault, &none, &none)
}

/// Product/test assembly with optional resource vault (S2) and streaming HTTP channel (A1).
pub(super) fn assemble_with(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    vault: &JObject,
    resources_vault: &JObject,
    http_channel: &JObject,
) -> Bridge<Ports> {
    let mut ports = platform(env)?;
    let services = home.services(owner).map_err(Code::from)?;
    let http = transport(env, http_channel)?;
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
        let mut host = ToolHost::new(Arc::clone(&http));
        for item in &items {
            if matches!(item.kind, Kind::Office | Kind::Vision | Kind::Command) {
                continue;
            }
            if let SavedTool::Found(binding) =
                load_tool(env, resources_vault, &slot_key(&item.id, item.revision))
                    .map_err(Code::from)?
            {
                let _ = host.bind(item, binding);
            }
        }
        ports = ports.with_resources(host);
    }
    Ok(ports)
}

pub(super) fn edit_service(
    env: &mut JNIEnv,
    resident: &dalapp_resident::Resident,
    setting: &JByteArray,
    vault: &JObject,
    channel: &JObject,
) -> Bridge<()> {
    if !(1..=CONNECTION).contains(&length(env, setting)?) {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(setting).map_err(|_| Code::Invalid)?;
    let setting: Setting = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
    resident
        .save_service(setting, transport(env, channel)?, |connection| {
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
    let map = value.as_object().ok_or(Code::Invalid)?;
    let expected_home = map
        .get("home")
        .and_then(Value::as_str)
        .ok_or(Code::Invalid)?;
    if expected_home != home.identity(owner).map_err(Code::from)? {
        return Err(Code::Denied);
    }
    let kind: Kind = serde_json::from_value(map.get("kind").cloned().ok_or(Code::Invalid)?)
        .map_err(|_| Code::Invalid)?;
    if !matches!(
        kind,
        Kind::Web | Kind::Mcp | Kind::Retrieval | Kind::Image | Kind::Audio | Kind::Video
    ) {
        return Err(Code::Invalid);
    }
    let name = map
        .get("name")
        .and_then(Value::as_str)
        .ok_or(Code::Invalid)?;
    let previous = match (map.get("id"), map.get("revision")) {
        (None, None) => None,
        (Some(id), Some(rev)) => Some((
            id.as_str().ok_or(Code::Invalid)?,
            rev.as_i64().ok_or(Code::Invalid)?,
        )),
        _ => return Err(Code::Invalid),
    };
    let item_owner: Option<Target> = match map.get("owner") {
        None | Some(Value::Null) => None,
        Some(v) => Some(serde_json::from_value(v.clone()).map_err(|_| Code::Invalid)?),
    };
    let grant: Vec<Target> = match map.get("grant") {
        None | Some(Value::Null) => Vec::new(),
        Some(v) => serde_json::from_value(v.clone()).map_err(|_| Code::Invalid)?,
    };
    let config: ToolConfig =
        serde_json::from_value(map.get("config").cloned().ok_or(Code::Invalid)?)
            .map_err(|_| Code::Invalid)?;
    let body_label = match &config {
        ToolConfig::WebSearch { .. } => "mobile_web_search",
        ToolConfig::WebFetch { .. } => "mobile_web_fetch",
        ToolConfig::Mcp { .. } => "mobile_mcp",
        ToolConfig::Retrieval { .. } => "mobile_retrieval",
        ToolConfig::MediaGen { .. } => "mobile_media_gen",
    };

    struct Inert;
    impl ResourceHost for Inert {}
    let res = Resources::new(home, owner, &Inert);
    let edit = ServiceEdit {
        previous,
        kind,
        private: item_owner.as_ref(),
        name,
        body: body_label,
        grants: &grant,
    };
    res.configure_service(edit, |item| {
        let binding = ToolBinding {
            id: item.id.clone(),
            revision: item.revision,
            kind,
            config,
        };
        binding.check()?;
        let reply = serde_json::to_vec(item).map_err(|_| Error::Storage)?;
        let out = super::output(env, &reply).map_err(|_| Error::Storage)?;
        let bytes = serde_json::to_vec(&binding).map_err(|_| Error::Storage)?;
        if bytes.len() > RESOURCE_BINDING {
            return Err(Error::Budget);
        }
        let key = slot_key(&item.id, item.revision);
        stage(env, vault, &key, &bytes)?;
        Ok(out)
    })
    .map_err(Code::from)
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
) -> Bridge<Vec<u8>> {
    if !(1..=CONNECTION).contains(&length(env, connection_bytes)?) {
        return Err(Code::Invalid);
    }
    let raw = env
        .convert_byte_array(connection_bytes)
        .map_err(|_| Code::Invalid)?;
    let connection: Connection = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let http = transport(env, http_channel)?;
    let models = dalapp_resident::discover_models(
        &connection,
        &*http,
        Arc::new(std::sync::atomic::AtomicBool::new(false)),
    )
    .map_err(Code::from)?;
    serde_json::to_vec(&models).map_err(|_| Code::Storage)
}
