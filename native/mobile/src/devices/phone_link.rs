//! Owner-started LAN sharing. Each invitation exposes one private conversation
//! (visible text only). An invited device cannot issue a resident envelope.
mod guest;
mod listener;
use super::{field, load_bytes, save};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::{
    Envelope, PROTOCOL, Resident, Response,
    desktop_link::{self as wire, Address, hex},
};
use jni::{JNIEnv, objects::JObject};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

fn random() -> Result<String> {
    Ok(Credential::issue()?
        .key_bytes()
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect())
}

fn read<T: serde::de::DeserializeOwned + Default>(
    env: &mut JNIEnv,
    vault: &JObject,
    key: &str,
) -> Result<T> {
    match load_bytes(env, vault, key)? {
        Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Error::Storage),
        None => Ok(T::default()),
    }
}

#[derive(Default, Serialize, Deserialize)]
struct Book {
    cert: Vec<u8>,
    key: Vec<u8>,
    port: u16,
    visitors: BTreeMap<String, Visitor>,
}

#[derive(Serialize, Deserialize)]
struct Visitor {
    assistant: String,
    verifier: String,
    peer: String,
    forward: Option<(i64, [u8; 32])>,
    // Non-secret origin of the last attempt, for reconciliation after the
    // owner disables and re-enables sending. No old grant key is retained.
    receipt_origin: Option<i64>,
}
impl Visitor {
    fn summary(&self, id: &str) -> Value {
        json!({"id":id,"assistant":self.assistant,"peer":self.peer,"send":self.forward.is_some()})
    }
}

struct Offer {
    assistant: String,
    code: String,
    until: Instant,
}

#[derive(Default)]
struct State {
    live: Option<Arc<AtomicBool>>,
    ip: Option<std::net::Ipv4Addr>,
    offer: Option<Offer>,
    generation: u64,
}

impl State {
    fn stop(&mut self) {
        self.offer = None;
        self.ip = None;
        if let Some(run) = self.live.take() {
            run.store(false, Ordering::Release);
        }
    }
    fn active(&self) -> bool {
        self.live
            .as_ref()
            .is_some_and(|run| run.load(Ordering::Acquire))
    }
}

#[derive(Default)]
pub(super) struct Links {
    host: Arc<Mutex<State>>,
    client: Mutex<()>,
}

impl Drop for Links {
    fn drop(&mut self) {
        if let Ok(mut state) = self.host.try_lock() {
            state.stop();
        }
    }
}

fn resident(handle: i64) -> Result<Arc<Resident>> {
    let slot = crate::slot().map_err(|_| Error::Storage)?;
    slot.resident(handle).map_err(|_| Error::Stale)?;
    slot.active.clone().ok_or(Error::Stale)
}

fn run(host: &Resident, body: Value) -> Result<Value> {
    let intent = serde_json::from_value(body).map_err(|_| Error::Invalid)?;
    match host.accept(Envelope {
        home: Some(host.identity().to_owned()),
        protocol: PROTOCOL,
        intent,
    }) {
        Response::Ok(v) => Ok(v),
        Response::Error(dalapp_resident::Code::Stale) => Err(Error::Stale),
        Response::Error(dalapp_resident::Code::Busy) => Err(Error::Busy),
        Response::Error(dalapp_resident::Code::Missing) => Err(Error::Missing),
        Response::Error(dalapp_resident::Code::Unconfirmed) => Err(Error::Unconfirmed),
        Response::Error(_) => Err(Error::Denied),
    }
}

fn key(home: &str) -> String {
    format!("phone-host:{home}")
}

impl Links {
    pub(super) fn command(
        &self,
        env: &mut JNIEnv,
        handle: i64,
        home: &str,
        vault: &JObject,
        req: &Value,
    ) -> Result<Value> {
        let method = field(req, "method")?;
        if matches!(
            method,
            "open" | "invite" | "join" | "visit" | "send" | "receipt"
        ) && req["lan"] != true
        {
            return Ok(json!({"status":"permission","host":"Dalapp"}));
        }
        if matches!(
            method,
            "clients" | "join" | "visit" | "send" | "receipt" | "dismiss" | "forget_visit"
        ) {
            let _client = self.client.try_lock().map_err(|_| Error::Busy)?;
            return guest::command(env, vault, home, method, req);
        }
        let mut state = self.host.lock().map_err(|_| Error::Poisoned)?;
        if method == "close" {
            state.stop();
        }
        let slot = key(home);
        let mut book: Book = read(env, vault, &slot)?;
        if state
            .offer
            .as_ref()
            .is_some_and(|o| o.until <= Instant::now())
        {
            state.offer = None;
        }
        let mut result = json!({"status":"ok"});
        if matches!(method, "status" | "invite")
            && state.active()
            && state.ip != listener::private_ip(req)
        {
            state.stop();
            result["lan_changed"] = json!(true);
        }
        match method {
            "open" if !state.active() => {
                let Some(ip) = listener::private_ip(req) else {
                    return Ok(json!({"status":"no_lan"}));
                };
                state.offer = None;
                state.live = Some(listener::open(
                    env,
                    vault,
                    &mut book,
                    home,
                    ip,
                    handle,
                    Arc::downgrade(&self.host),
                )?);
                state.ip = Some(ip);
            }
            "open" | "status" | "close" => {}
            "invite" if result["lan_changed"] == true => {}
            "cancel_invite" => state.offer = None,
            "invite" if state.active() => {
                let assistant = field(req, "assistant")?.to_owned();
                if !hex(&assistant, 32) {
                    return Err(Error::Invalid);
                }
                run(
                    resident(handle)?.as_ref(),
                    json!({"action":"models","target":{"home":home,"assistant":assistant}}),
                )?;
                let Some(ip) = listener::private_ip(req) else {
                    return Ok(json!({"status":"no_lan"}));
                };
                let address = Address {
                    home: home.into(),
                    addresses: vec![ip],
                    port: book.port,
                    pin: listener::pin(&book),
                };
                let code = random()?;
                result["letter"] =
                    json!(json!({"assistant":assistant,"address":address,"code":code}).to_string());
                state.offer = Some(Offer {
                    assistant,
                    code,
                    until: Instant::now() + Duration::from_secs(120),
                });
            }
            "rights" => {
                let id = field(req, "id")?;
                let host = resident(handle)?;
                let visitor = book.visitors.get_mut(id).ok_or(Error::Stale)?;
                let target = dalapp_kernel::Target {
                    home: home.into(),
                    assistant: visitor.assistant.clone(),
                };
                let revoke = |origin: i64| {
                    run(
                        &host,
                        json!({"action":"revoke_forwarder","target":target,"origin":origin}),
                    )
                };
                let remove = req["revoke"] == true;
                let mut issued = None;
                if remove || req["send"] == false {
                    if let Some((origin, _)) = visitor.forward.take() {
                        revoke(origin)?;
                    }
                    if remove {
                        book.visitors.remove(id);
                    }
                } else if req["send"] == true && visitor.forward.is_none() {
                    let grant = host.issue_forwarder(&target)?;
                    visitor.forward = Some((grant.id, *grant.credential.key_bytes()));
                    issued = Some(grant.id);
                } else {
                    return Err(Error::Stale);
                }
                if let Err(e) = save(env, vault, &slot, &book) {
                    if let Some(origin) = issued {
                        revoke(origin)?;
                    }
                    return Err(e);
                }
                state.generation = state.generation.wrapping_add(1);
            }
            _ => return Err(Error::Invalid),
        }
        result["active"] = json!(state.active());
        result["offered"] = json!(state.offer.is_some());
        result["visitors"] =
            Value::Array(book.visitors.iter().map(|(id, v)| v.summary(id)).collect());
        Ok(result)
    }
}
