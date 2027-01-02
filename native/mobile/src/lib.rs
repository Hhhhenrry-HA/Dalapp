//! Process-local JNI binding for the embedded resident.
mod assembly;
mod backup;
mod browser;
mod devices;
mod http;
mod images;
mod model;
mod network;
mod providers;
mod speech;
mod updates;

use dalapp_kernel::{Credential, Home, Result, Target};
use dalapp_resident::{Code, Envelope, FORWARD_LIMIT, Intent, PROTOCOL, Ports, Resident, Response};
use jni::{
    JNIEnv,
    objects::{GlobalRef, JByteArray, JClass, JObject},
    sys::{JNI_TRUE, jboolean, jbyteArray, jlong},
};
use std::{
    collections::BTreeMap,
    panic::{AssertUnwindSafe, catch_unwind},
    path::PathBuf,
    ptr,
    sync::{Arc, Mutex, MutexGuard, RwLock},
};

fn fingerprint(text: &str) -> String {
    use sha2::{Digest, Sha256};
    use std::fmt::Write;
    let mut out = String::with_capacity(64);
    for byte in Sha256::digest(text.as_bytes()) {
        write!(out, "{byte:02x}").expect("writing into String");
    }
    out
}

struct Forwarder {
    token: GlobalRef,
    credential: Credential,
    target: Target,
}

impl Forwarder {
    fn revoke(&self, resident: &Resident, origin: i64) -> Bridge<()> {
        let response = resident.accept(Envelope {
            protocol: PROTOCOL,
            home: Some(self.target.home.clone()),
            intent: Intent::RevokeForwarder {
                target: self.target.clone(),
                origin,
            },
        });
        match response {
            Response::Ok(_) => Ok(()),
            Response::Error(code) => Err(code),
        }
    }
}

struct Slot {
    last: jlong,
    audio: speech::Audio,
    network: Option<Arc<network::Network>>,
    browser: Option<browser::Browser>,
    devices: Option<devices::Devices>,
    active: Option<Arc<Resident>>,
    directory: Option<PathBuf>,
    closing: bool,
    forwarders: BTreeMap<i64, Forwarder>,
}

impl Slot {
    fn resident(&self, handle: jlong) -> Bridge<&Resident> {
        if handle != self.last {
            return Err(Code::Stale);
        }
        self.active.as_deref().ok_or(Code::Stale)
    }

    fn forwarder(
        &self,
        env: &JNIEnv,
        origin: jlong,
        token: &JObject,
    ) -> Bridge<Option<&Forwarder>> {
        let Some(binding) = self.forwarders.get(&origin) else {
            return Ok(None);
        };
        env.is_same_object(binding.token.as_obj(), token)
            .map(|same| same.then_some(binding))
            .map_err(|_| Code::Storage)
    }

    fn exchange(env: &mut JNIEnv, handle: jlong, bytes: &[u8]) -> Bridge<Response> {
        let mut slot = slot()?;
        let resident = slot.resident(handle)?;
        let request = match Envelope::decode(bytes) {
            Ok(request) => request,
            Err(code) => return Ok(Response::Error(code)),
        };
        // An idle summary can delay admission for *this assistant*. Keep the
        // resident alive for that wait, without holding up other JNI calls.
        if request.intent.admission_target().is_some()
            || matches!(&request.intent, Intent::TranslateMessage { .. })
        {
            let _admission = ADMISSIONS.read().map_err(|_| Code::Storage)?;
            let resident = Arc::clone(slot.active.as_ref().ok_or(Code::Stale)?);
            drop(slot);
            return Ok(resident.accept(request));
        }
        let shutdown = matches!(&request.intent, Intent::Shutdown {})
            && request.protocol == PROTOCOL
            && request.home.as_deref() == Some(resident.identity());
        let revoked = match &request.intent {
            Intent::RevokeForwarder { origin, .. } => Some(*origin),
            _ => None,
        };
        let deleted = match &request.intent {
            Intent::DeleteContact { target, .. } => Some(target.assistant.clone()),
            _ => None,
        };
        // The resident stops accepting revocations once the shutdown gate closes.
        let cleanup = if shutdown {
            slot.retire_forwarders()
        } else {
            Ok(())
        };
        let response = slot.resident(handle)?.accept(request);
        if matches!(&response, Response::Ok(_)) {
            if shutdown {
                slot.forwarders.clear();
                if let Err(code) = cleanup {
                    return Ok(Response::Error(code));
                }
            } else if let Some(origin) = revoked {
                slot.forwarders.remove(&origin);
            } else if let Some(who) = deleted {
                slot.forwarders
                    .retain(|_, entry| entry.target.assistant != who);
                if let Some(browser) = &slot.browser {
                    browser.retire(env, &who)?;
                }
            }
        }
        Ok(response)
    }

    fn retire_forwarders(&mut self) -> Bridge<()> {
        let resident = self.active.as_ref().ok_or(Code::Stale)?;
        let mut result = Ok(());
        self.forwarders
            .retain(|&origin, binding| match binding.revoke(resident, origin) {
                Ok(()) => false,
                Err(code) => {
                    result = result.and(Err(code));
                    true
                }
            });
        result
    }

    fn require_stopped(&self) -> Bridge<()> {
        if self.active.is_some() || self.closing {
            Err(Code::Locked)
        } else {
            Ok(())
        }
    }

    fn start(&mut self, home: Home, owner: Credential, ports: Ports) -> Bridge<jlong> {
        let handle = self.last.checked_add(1).ok_or(Code::Storage)?;
        self.active = Some(Arc::new(
            Resident::start(home, owner, ports).map_err(Code::from)?,
        ));
        self.last = handle;
        Ok(handle)
    }
}

static SLOT: Mutex<Slot> = Mutex::new(Slot {
    last: 0,
    audio: speech::Audio::new(),
    network: None,
    browser: None,
    devices: None,
    active: None,
    directory: None,
    closing: false,
    forwarders: BTreeMap::new(),
});

// Read during a detached admission. The only writer is close, after it has
// withdrawn the handle and woken waiters, outside SLOT.
static ADMISSIONS: RwLock<()> = RwLock::new(());

struct Closing;
impl Drop for Closing {
    fn drop(&mut self) {
        if let Ok(mut slot) = SLOT.lock() {
            slot.closing = false;
        }
    }
}

type Bridge<T> = std::result::Result<T, Code>;

fn slot() -> Bridge<MutexGuard<'static, Slot>> {
    SLOT.lock().map_err(|_| Code::Storage)
}

fn resident<T>(handle: jlong, op: impl FnOnce(&Resident) -> Result<T>) -> Bridge<T> {
    op(slot()?.resident(handle)?).map_err(Code::from)
}

// Preserve any pending JVM exception rather than masking it.
fn call<T>(mut env: JNIEnv, fallback: T, op: impl FnOnce(&mut JNIEnv) -> Bridge<T>) -> T {
    let code = match catch_unwind(AssertUnwindSafe(|| op(&mut env))) {
        Ok(Ok(value)) => return value,
        Ok(Err(code)) => code,
        Err(_) => Code::Storage,
    };
    if let Ok(false) = env.exception_check() {
        if let Code::WebHttp(status) = code {
            let _ = env.throw_new(
                "com/henry/dalapp/mobile/NativeBinding$Failure",
                format!("web_http:{status}"),
            );
            return fallback;
        }
        let code = serde_json::to_value(code).unwrap_or_default();
        let code = code.as_str().unwrap_or("storage");
        let _ = env.throw_new("com/henry/dalapp/mobile/NativeBinding$Failure", code);
    }
    fallback
}

fn length(env: &JNIEnv, bytes: &JByteArray) -> Bridge<usize> {
    env.get_array_length(bytes)
        .map(|n| n as usize)
        .map_err(|_| Code::Invalid)
}

fn path(env: &JNIEnv, bytes: &JByteArray) -> Bridge<PathBuf> {
    let size = length(env, bytes)?;
    if !(1..=65_536).contains(&size) {
        return Err(Code::Invalid);
    }
    let bytes = env.convert_byte_array(bytes).map_err(|_| Code::Invalid)?;
    let value = String::from_utf8(bytes).map_err(|_| Code::Invalid)?;
    if value.contains('\0') {
        return Err(Code::Invalid);
    }
    let path = PathBuf::from(value);
    path.is_absolute().then_some(path).ok_or(Code::Invalid)
}

fn output(env: &JNIEnv, bytes: &[u8]) -> Bridge<jbyteArray> {
    env.byte_array_from_slice(bytes)
        .map(|a| a.into_raw())
        .map_err(|_| Code::Storage)
}

fn credential(env: &JNIEnv, owner: &JByteArray) -> Bridge<Credential> {
    if length(env, owner)? != 32 {
        return Err(Code::Invalid);
    }
    let mut raw = [0i8; 32];
    env.get_byte_array_region(owner, 0, &mut raw)
        .map_err(|_| Code::Invalid)?;
    let owner = Credential::restore(raw.map(|v| v as u8));
    raw.fill(0);
    Ok(owner)
}

fn open_home(root: &std::path::Path, owner: &Credential, create: jboolean) -> Bridge<Home> {
    if create == JNI_TRUE {
        Home::create_with_starters(root, owner)
    } else {
        Home::open(root, owner)
    }
    .map_err(Code::from)
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_start(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    create: jboolean,
    vault: JObject,
) -> jlong {
    call(env, 0, |env| {
        let mut slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = open_home(&root, &owner, create)?;
        let ports = assembly::assemble(env, &home, &owner, &vault)?;
        slot.start(home, owner, ports)
    })
}

/// Product/test start with saved resource bindings (S2) and streaming HTTP channel (A1).
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_startWith(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    create: jboolean,
    vault: JObject,
    resources_vault: JObject,
    http_channel: JObject,
) -> jlong {
    call(env, 0, |env| {
        let mut slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = open_home(&root, &owner, create)?;
        backup::clean_transfers(&root)?;
        let network = network::Network::restore(env, &resources_vault, &http_channel)?;
        let browser =
            browser::Browser::restore(env, &resources_vault, network.clone(), &home, &owner)?;
        let devices = devices::Devices::new(network.clone());
        let ports = assembly::assemble_with(
            env,
            &home,
            &owner,
            &vault,
            &resources_vault,
            &http_channel,
            Some((network.clone(), browser.clone(), devices.clone())),
        )?;
        let handle = slot.start(home, owner, ports)?;
        slot.directory = Some(root);
        slot.network = Some(network);
        slot.browser = Some(browser);
        slot.devices = Some(devices);
        Ok(handle)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_portraits(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    bytes: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if !(1..=4096).contains(&length(env, &request)?) {
            return Err(Code::Invalid);
        }
        let data = env
            .convert_byte_array(&request)
            .map_err(|_| Code::Invalid)?;
        let dalapp_kernel::resources::PortraitRequest { target, edit } =
            serde_json::from_slice(&data).map_err(|_| Code::Invalid)?;
        let raw = if bytes.is_null() {
            None
        } else {
            if length(env, &bytes)? > dalapp_kernel::resources::MAX_FILE_BYTES {
                return Err(Code::Invalid);
            }
            Some(env.convert_byte_array(&bytes).map_err(|_| Code::Invalid)?)
        };
        let result = slot()?
            .resident(handle)?
            .tool_settings(&target.home, |resources, _| {
                resources.portraits(&target, edit, raw.as_deref())
            })
            .map_err(Code::from)?;
        output(env, &result)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_toolSettings(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    vault: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        assembly::tool_settings(env, handle, &request, &vault)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_networkSettings(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    vault: JObject,
    channel: JObject,
    codec: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        network::request(env, handle, &request, &vault, &channel, &codec)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_previewTool(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    vault: JObject,
    channel: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        assembly::preview(env, handle, &request, &vault, &channel)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_speech(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    bytes: JByteArray,
    vault: JObject,
    channel: JObject,
    failure: jni::objects::JObjectArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        match speech::request(env, handle, &request, &bytes, &vault, &channel) {
            Ok(data) => Ok(data),
            Err(code) => {
                // Preserve pending JVM exceptions. Audio never passes through JSON.
                if env.exception_check().map_err(|_| Code::Storage)? {
                    return Err(code);
                }
                let bytes = serde_json::to_vec(&speech::SpeechFailure::from(code))
                    .map_err(|_| Code::Storage)?;
                let issue = env.byte_array_from_slice(&bytes).map_err(|_| Code::Storage)?;
                env.set_object_array_element(&failure, 0, issue).map_err(|_| Code::Storage)?;
                Ok(ptr::null_mut())
            }
        }
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_browser(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    request: JByteArray,
    bytes: JByteArray,
    vault: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if !(1..=1 << 20).contains(&length(env, &request)?) {
            return Err(Code::Invalid);
        }
        let req = env
            .convert_byte_array(&request)
            .map_err(|_| Code::Invalid)?;
        let data = if bytes.is_null() {
            None
        } else {
            if length(env, &bytes)? > dalapp_kernel::resources::MAX_INPUT_BYTES {
                return Err(Code::Budget);
            }
            Some(env.convert_byte_array(&bytes).map_err(|_| Code::Invalid)?)
        };
        let browser = {
            let current = slot()?;
            current.resident(handle)?;
            current.browser.clone().ok_or(Code::Denied)?
        };
        let answer = browser.exchange(env, &vault, &req, data)?;
        output(env, &answer)
    })
}

/// Configure or update an external/local resource while the home is stopped (S2).
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_configureResource(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    setting: JByteArray,
    vault: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        assembly::configure_resource(env, &home, &owner, &setting, &vault)
    })
}

/// Remove a configured resource while the home is stopped; caller erases its vault record after.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_removeResource(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    id: JByteArray,
    revision: jlong,
) {
    call(env, (), |env| {
        let slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        assembly::remove_resource(env, &home, &owner, &id, revision)
    })
}

/// Discover upstream model presets over the injected `HttpChannel` without starting a home.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_discoverModels(
    env: JNIEnv,
    _class: JClass,
    connection: JByteArray,
    http_channel: JObject,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let network = slot()?.network.clone();
        let reply = assembly::discover_models(env, &connection, &http_channel, network)?;
        output(env, &reply)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_editService(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    setting: JByteArray,
    vault: JObject,
    channel: JObject,
) {
    call(env, (), |env| {
        let slot = slot()?;
        assembly::edit_service(
            env,
            slot.resident(handle)?,
            &setting,
            &vault,
            &channel,
            slot.network.clone(),
        )
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_retireService(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    home: JByteArray,
    service: JByteArray,
    revision: jlong,
) {
    call(env, (), |env| {
        let decode = |a: &JByteArray| {
            env.convert_byte_array(a)
                .ok()
                .and_then(|v| String::from_utf8(v).ok())
                .ok_or(Code::Invalid)
        };
        slot()?
            .resident(handle)?
            .remove_service(&decode(&home)?, &decode(&service)?, revision)
            .map_err(Code::from)
    })
}

/// Register connection and metadata together while the home is stopped.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_configureService(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    setting: JByteArray,
    vault: JObject,
    writer: JObject,
) {
    call(env, (), |env| {
        let slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        assembly::configure(env, &home, &owner, &setting, &vault, &writer)
    })
}

/// Retire a service with the home stopped; the caller erases its connection after.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_removeService(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    service: JByteArray,
    revision: jlong,
) {
    call(env, (), |env| {
        let slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let service = env
            .convert_byte_array(&service)
            .ok()
            .and_then(|b| String::from_utf8(b).ok())
            .ok_or(Code::Invalid)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        home.retire_service(&owner, &service, revision)
            .map_err(Code::from)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_startBound(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    binding: JObject,
) -> jlong {
    call(env, 0, |env| {
        let mut slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        let ports = model::bind(env, &home, &owner, binding)?;
        slot.start(home, owner, ports)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_provisionService(
    env: JNIEnv,
    _class: JClass,
    root: JByteArray,
    owner: JByteArray,
    expected: JByteArray,
    definition: JByteArray,
) {
    call(env, (), |env| {
        let slot = slot()?;
        slot.require_stopped()?;
        let root = path(env, &root)?;
        let owner = credential(env, &owner)?;
        let home = Home::open(&root, &owner).map_err(Code::from)?;
        model::provision(env, &home, &owner, &expected, &definition)
    });
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_exchange(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    bytes: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let size = length(env, &bytes)?;
        if size > Envelope::MAX_WIRE {
            let response = resident(handle, |_| Ok(Response::Error(Code::Budget).encode()))?;
            return output(env, &response);
        }
        let bytes = env.convert_byte_array(bytes).map_err(|_| Code::Invalid)?;
        let response = Slot::exchange(env, handle, &bytes)?.encode();
        output(env, &response)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_issueForwarder(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    target: JByteArray,
    token: JObject,
) -> jlong {
    call(env, 0, |env| {
        if token.is_null() {
            return Err(Code::Invalid);
        }
        if length(env, &target)? > FORWARD_LIMIT {
            return Err(Code::Budget);
        }
        let bytes = env.convert_byte_array(target).map_err(|_| Code::Invalid)?;
        let target: Target = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
        let token = env.new_global_ref(token).map_err(|_| Code::Storage)?;
        let mut slot = slot()?;
        let grant = slot
            .resident(handle)?
            .issue_forwarder(&target)
            .map_err(Code::from)?;
        slot.forwarders.insert(
            grant.id,
            Forwarder {
                token,
                credential: grant.credential,
                target,
            },
        );
        Ok(grant.id)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_forward(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    origin: jlong,
    token: JObject,
    message: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let slot = slot()?;
        let response = match slot.resident(handle) {
            Err(code) => Response::Error(code).encode(),
            Ok(r) => match slot.forwarder(env, origin, &token)? {
                Some(binding) => {
                    if length(env, &message)? > FORWARD_LIMIT {
                        Response::Error(Code::Budget).encode()
                    } else {
                        let message = env.convert_byte_array(message).map_err(|_| Code::Invalid)?;
                        r.forward(&binding.credential, &message)
                    }
                }
                None => Response::Error(Code::Denied).encode(),
            },
        };
        drop(slot);
        output(env, &response)
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_destroyForwarder(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    origin: jlong,
    token: JObject,
) {
    call(env, (), |env| {
        let mut slot = slot()?;
        if let Ok(resident) = slot.resident(handle)
            && let Some(binding) = slot.forwarder(env, origin, &token)?
        {
            binding.revoke(resident, origin)?;
            slot.forwarders.remove(&origin);
        }
        Ok(())
    });
}

/// Byte-array lane for a selected document. Never accept filesystem paths or
/// a content URI from the envelope, and never call the provider while holding SLOT.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_importDocument(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    metadata: JByteArray,
    data: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if length(env, &metadata)? > 8192
            || length(env, &data)? > dalapp_kernel::resources::MAX_INPUT_BYTES
        {
            return Err(Code::Budget);
        }
        let input = env
            .convert_byte_array(&metadata)
            .map_err(|_| Code::Invalid)?;
        let choice = serde_json::from_slice(&input).map_err(|_| Code::Invalid)?;
        let data = env.convert_byte_array(&data).map_err(|_| Code::Invalid)?;
        let version = resident(handle, |r| r.import(&choice, &data))?;
        let result = serde_json::to_vec(&version).map_err(|_| Code::Storage)?;
        output(env, &result)
    })
}

/// Pure preview of the original phone or VPS snapshot. The destination still
/// checks the plan stamp, policies, workspace and service revision on save.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_taskEditor(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let bytes = env.convert_byte_array(&data).map_err(|_| Code::Invalid)?;
        let draft: dalapp_resident::TaskDraft = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
        let encoded = serde_json::to_vec(&draft.preview()).map_err(|_| Code::Storage)?;
        output(env, &encoded)
    })
}

/// Owner-only, offline rendering of bytes the UI has already read from a
/// specific version. No attachment ids, paths, resident lock or model requests.
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_documentPreview(
    env: JNIEnv,
    _class: JClass,
    data: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if length(env, &data)? > dalapp_kernel::resources::MAX_INPUT_BYTES {
            return Err(Code::Budget);
        }
        let bytes = env.convert_byte_array(&data).map_err(|_| Code::Invalid)?;
        let page = dalapp_resident::document_preview(&bytes)?;
        let encoded = serde_json::to_vec(&page).map_err(|_| Code::Storage)?;
        output(env, &encoded)
    })
}

/// The original workspace and the system's export dialog request the same
/// immutable version. Null without an exception means "open as binary".
#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_workspaceDocument(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    metadata: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        if length(env, &metadata)? > 8192 {
            return Err(Code::Budget);
        }
        let bytes = env
            .convert_byte_array(&metadata)
            .map_err(|_| Code::Invalid)?;
        let read = serde_json::from_slice(&bytes).map_err(|_| Code::Invalid)?;
        match resident(handle, |r| r.workspace_document(&read))? {
            Some(data) => output(env, &data),
            None => Ok(ptr::null_mut()),
        }
    })
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_close(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    call(env, (), |_| {
        let (closing, cleanup) = {
            let mut slot = slot()?;
            slot.resident(handle)?;
            let cleanup = slot.retire_forwarders();
            let active = slot.active.take().ok_or(Code::Stale)?;
            slot.audio.reset();
            slot.network = None;
            slot.browser = None;
            slot.devices = None;
            slot.directory = None;
            slot.forwarders.clear();
            slot.closing = true;
            (active, cleanup)
        };
        // Hold the reservation, not the mutex, while joining model workers.
        let _reservation = Closing;
        closing.request_shutdown().map_err(Code::from)?;
        let closing = {
            let _drained = ADMISSIONS.write().map_err(|_| Code::Storage)?;
            Arc::try_unwrap(closing).map_err(|_| Code::Storage)?
        };
        closing.close().map_err(Code::from).and(cleanup)
    });
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_wake(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    call(env, (), |_| resident(handle, Resident::wake));
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_readable(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    dir: JByteArray,
) {
    call(env, (), |env| {
        let dir = path(env, &dir)?;
        resident(handle, |r| r.readable(&dir))
    });
}

#[unsafe(no_mangle)]
extern "system" fn Java_com_henry_dalapp_mobile_NativeBinding_sample(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    dir: JByteArray,
) -> jbyteArray {
    call(env, ptr::null_mut(), |env| {
        let dir = path(env, &dir)?;
        let seal = resident(handle, |r| r.sample(&dir))?;
        let bytes = serde_json::to_vec(&seal).map_err(|_| Code::Storage)?;
        output(env, &bytes)
    })
}
