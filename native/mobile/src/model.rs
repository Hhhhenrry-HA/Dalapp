//! Trusted, bounded mobile transport assembly. No endpoint/credential comes from an intent.
use super::{Bridge, length};
use dalapp_kernel::{
    Credential, Error, Home, Result,
    chat::{Preset, Service},
};
use dalapp_resident::{Code, Ports, Protocol, Upload};
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JByteArray, JObject, JValue},
};
use serde_json::Value;
use std::{
    io::Cursor,
    sync::atomic::{AtomicBool, Ordering},
    time::{Duration, Instant},
};

const METADATA: usize = 4 << 10;
const DEFINITION: usize = 256 << 10;
const BODY: usize = 8 << 20;
const DEADLINE: Duration = Duration::from_secs(10);
const WAIT: Duration = Duration::from_millis(25);

fn read(env: &JNIEnv, bytes: &JByteArray, max: usize) -> Bridge<Vec<u8>> {
    if !(1..=max).contains(&length(env, bytes)?) {
        return Err(Code::Invalid);
    }
    env.convert_byte_array(bytes).map_err(|_| Code::Invalid)
}

fn text(env: &JNIEnv, bytes: &JByteArray, max: usize) -> Bridge<String> {
    String::from_utf8(read(env, bytes, max)?).map_err(|_| Code::Invalid)
}

fn field<'a>(env: &mut JNIEnv<'a>, object: &JObject, name: &str) -> Bridge<JByteArray<'a>> {
    env.get_field(object, name, "[B")
        .and_then(|value| value.l())
        .map(JByteArray::from)
        .map_err(|_| Code::Invalid)
}

pub(super) fn provision(
    env: &JNIEnv,
    home: &Home,
    owner: &Credential,
    expected: &JByteArray,
    definition: &JByteArray,
) -> Bridge<()> {
    if text(env, expected, 32)? != home.identity(owner).map_err(Code::from)? {
        return Err(Code::Denied);
    }
    let data = read(env, definition, DEFINITION)?;
    let value: Value = serde_json::from_slice(&data).map_err(|_| Code::Invalid)?;
    let map = value.as_object().ok_or(Code::Invalid)?;
    if map.len() != 3 {
        return Err(Code::Invalid);
    }
    let id = map.get("id").and_then(Value::as_str).ok_or(Code::Invalid)?;
    let revision = map
        .get("revision")
        .and_then(Value::as_i64)
        .ok_or(Code::Invalid)?;
    let raw = map
        .get("models")
        .and_then(Value::as_array)
        .ok_or(Code::Invalid)?;
    if !(1..=1024).contains(&raw.len()) {
        return Err(Code::Invalid);
    }
    let mut models = Vec::with_capacity(raw.len());
    for preset in raw {
        // The shared `Preset` type uses `deny_unknown_fields` and Home checks all domain constraints.
        if !preset.is_object() {
            return Err(Code::Invalid);
        }
        models.push(serde_json::from_value::<Preset>(preset.clone()).map_err(|_| Code::Invalid)?);
    }
    home.register_service(
        owner,
        &Service {
            id: id.into(),
            revision,
            models,
        },
    )
    .map_err(Code::from)
}

pub(super) fn bind(
    env: &mut JNIEnv,
    home: &Home,
    owner: &Credential,
    binding: JObject,
) -> Bridge<Ports> {
    let expected = field(env, &binding, "home")?;
    if text(env, &expected, 32)? != home.identity(owner).map_err(Code::from)? {
        return Err(Code::Denied);
    }
    let service = field(env, &binding, "service")?;
    let service = text(env, &service, 256)?;
    let revision = env
        .get_field(&binding, "revision", "J")
        .and_then(|value| value.j())
        .map_err(|_| Code::Invalid)?;
    let protocol = field(env, &binding, "protocol")?;
    let protocol = read(env, &protocol, 32)?;
    let mut encoded = Vec::with_capacity(protocol.len() + 2);
    encoded.push(b'"');
    encoded.extend_from_slice(&protocol);
    encoded.push(b'"');
    let protocol: Protocol = serde_json::from_slice(&encoded).map_err(|_| Code::Invalid)?;
    if !home
        .services(owner)
        .map_err(Code::from)?
        .iter()
        .any(|entry| entry.id == service && entry.revision == revision)
    {
        return Err(Code::Stale);
    }
    let vm = env.get_java_vm().map_err(|_| Code::Storage)?;
    let callback = env.new_global_ref(binding).map_err(|_| Code::Storage)?;
    let mut ports = super::assembly::platform(env)?;
    ports
        .cancellable_stream(
            &service,
            revision,
            protocol,
            None,
            move |upload, cancelled| invoke(&vm, &callback, upload, &cancelled),
        )
        .map_err(Code::from)?;
    Ok(ports)
}

fn await_reply(
    env: &mut JNIEnv,
    call: &JObject,
    cancelled: &AtomicBool,
    deadline: Instant,
) -> jni::errors::Result<Option<Vec<u8>>> {
    loop {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if cancelled.load(Ordering::Acquire) || remaining.is_zero() {
            return Ok(None);
        }
        let wait = remaining.min(WAIT).as_millis().max(1) as i64;
        if env
            .call_method(call, "ready", "(J)Z", &[JValue::Long(wait)])?
            .z()?
        {
            if cancelled.load(Ordering::Acquire) || Instant::now() >= deadline {
                return Ok(None);
            }
            let reply = env
                .call_method(call, "get", "()Ljava/lang/Object;", &[])?
                .l()?;
            let reply = JByteArray::from(reply);
            if reply.is_null() || !(1..=BODY as i32).contains(&env.get_array_length(&reply)?) {
                return Ok(None);
            }
            return Ok(Some(env.convert_byte_array(reply)?));
        }
    }
}

fn invoke(
    vm: &JavaVM,
    callback: &GlobalRef,
    upload: Upload<'_>,
    cancelled: &AtomicBool,
) -> Result<Cursor<Vec<u8>>> {
    if upload.operation.is_empty()
        || upload.operation.len() > METADATA
        || upload.model.is_some_and(|model| model.len() > METADATA)
        || upload.body.is_empty()
        || upload.body.len() > BODY
    {
        return Err(Error::Invalid);
    }
    let deadline = Instant::now() + DEADLINE;
    if cancelled.load(Ordering::Acquire) {
        return Err(Error::Unconfirmed);
    }
    let mut env = vm.attach_current_thread().map_err(|_| Error::Unconfirmed)?;
    let result = env.with_local_frame(8, |env| -> jni::errors::Result<Option<Vec<u8>>> {
        let operation = env.byte_array_from_slice(upload.operation.as_bytes())?;
        let model = match upload.model {
            Some(value) => env.byte_array_from_slice(value.as_bytes())?,
            None => JByteArray::default(),
        };
        let body = env.byte_array_from_slice(upload.body)?;
        if cancelled.load(Ordering::Acquire) || Instant::now() >= deadline {
            return Ok(None);
        }
        let call = env
            .call_method(
                callback.as_obj(),
                "begin",
                "([B[B[B)Lcom/henry/dalapp/mobile/ModelBinding$Call;",
                &[
                    JValue::Object(&operation),
                    JValue::Object(&model),
                    JValue::Object(&body),
                ],
            )?
            .l()?;
        let response = await_reply(env, &call, cancelled, deadline);
        if env.exception_check()? {
            env.exception_clear()?;
        }
        env.call_method(&call, "release", "()V", &[])?;
        response
    });
    // A callback can already have performed effects. No exception, timeout, oversize
    // or missing reply is proof of non-dispatch. Don't leak Java diagnostics to Rust.
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Unconfirmed);
    }
    result
        .ok()
        .flatten()
        .map(Cursor::new)
        .ok_or(Error::Unconfirmed)
}
