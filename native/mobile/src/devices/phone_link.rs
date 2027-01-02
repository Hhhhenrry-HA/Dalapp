//! Owner-started LAN sharing. Each invitation exposes one private conversation
//! (visible text only). An invited device cannot issue a resident envelope.
mod guest;
mod listener;
mod reply;
use super::{load_bytes, protocol::PhoneAction, save};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::{
    Envelope, Intent, PROTOCOL, Resident, Response,
    desktop_link::{self as wire, Address, hex},
};
use jni::{JNIEnv, objects::JObject};
use reply::{PhoneProblem, PhoneReply, VisitorRow};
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
    fn summary(&self, id: &str) -> VisitorRow {
        VisitorRow {
            id: id.to_owned(),
            assistant: self.assistant.clone(),
            peer: self.peer.clone(),
            send: self.forward.is_some(),
        }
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

fn run(host: &Resident, intent: Intent) -> Result<Value> {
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
        Response::Error(dalapp_resident::Code::Denied) => Err(Error::Denied),
        Response::Error(dalapp_resident::Code::Invalid) => Err(Error::Invalid),
        Response::Error(_) => Err(Error::Storage),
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
        method: PhoneAction,
        lan: bool,
    ) -> Value {
        let reply = self.execute(env, handle, home, vault, &method, lan).unwrap_or_else(|error| {
            let problem = match error {
                Error::Busy => PhoneProblem::Busy,
                Error::Stale | Error::Missing => PhoneProblem::Stale,
                Error::Denied => PhoneProblem::Denied,
                Error::Invalid if matches!(method, PhoneAction::Join { .. }) => PhoneProblem::InvalidInvite,
                _ if matches!(method, PhoneAction::Send { .. }) => PhoneProblem::NotSent,
                _ => PhoneProblem::Other,
            };
            PhoneReply::failed(problem)
        });
        json!(reply)
    }

    fn execute(
        &self,
        env: &mut JNIEnv,
        handle: i64,
        home: &str,
        vault: &JObject,
        method: &PhoneAction,
        lan: bool,
    ) -> Result<PhoneReply> {
        use PhoneAction::*;
        if matches!(
            method,
            Open { .. } | Invite { .. } | Join { .. } | Visit { .. } | Send { .. } | Receipt { .. }
        ) && !lan
        {
            return Ok(PhoneReply::Permission {
                host: "Dalapp".into()
            });
        }
        if matches!(
            method,
            Clients
                | Join { .. }
                | Visit { .. }
                | Send { .. }
                | Receipt { .. }
                | Dismiss { .. }
                | ForgetVisit { .. }
        ) {
            let _client = self.client.try_lock().map_err(|_| Error::Busy)?;
            let host = resident(handle)?;
            let vm = env.get_java_vm().map_err(|_| Error::Storage)?;
            return guest::command(env, vault, home, method, &|| {
                host.stopping().load(Ordering::Acquire) || super::interrupted(&vm, vault)
            });
        }
        let private_ip = match method {
            Open { ip } | Invite { ip, .. } | Status { ip } => listener::private_ip(ip.as_deref()),
            _ => None,
        };
        let mut state = self.host.lock().map_err(|_| Error::Poisoned)?;
        if matches!(method, Close) {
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
        let mut lan_changed = false;
        let mut letter = None;
        if matches!(method, Status { .. } | Invite { .. })
            && state.active()
            && state.ip != private_ip
        {
            state.stop();
            lan_changed = true;
        }
        match method {
            Open { .. } if !state.active() => {
                let Some(ip) = private_ip else {
                    return Ok(PhoneReply::failed(PhoneProblem::Offline));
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
            Open { .. } | Status { .. } | Close => {}
            Invite { .. } if lan_changed => {}
            CancelInvite => state.offer = None,
            Invite { assistant, .. } if state.active() => {
                let assistant = assistant.clone();
                if !hex(&assistant, 32) {
                    return Err(Error::Invalid);
                }
                run(
                    resident(handle)?.as_ref(),
                    Intent::Models {
                        target: dalapp_kernel::Target {
                            home: home.into(),
                            assistant: assistant.clone(),
                        },
                    },
                )?;
                let Some(ip) = private_ip else {
                    return Ok(PhoneReply::failed(PhoneProblem::Offline));
                };
                let address = Address {
                    home: home.into(),
                    addresses: vec![ip],
                    port: book.port,
                    pin: listener::pin(&book),
                };
                let code = random()?;
                letter = Some(json!(wire::GuestInvite {
                    assistant: assistant.clone(), address, code: code.clone(),
                }).to_string());
                state.offer = Some(Offer {
                    assistant,
                    code,
                    until: Instant::now() + Duration::from_secs(120),
                });
            }
            Rights { id, .. } | Revoke { id } => {
                let host = resident(handle)?;
                let visitor = book.visitors.get_mut(id).ok_or(Error::Stale)?;
                let target = dalapp_kernel::Target {
                    home: home.into(),
                    assistant: visitor.assistant.clone(),
                };
                let revoke = |origin: i64| {
                    run(
                        &host,
                        Intent::RevokeForwarder {
                            target: target.clone(),
                            origin,
                        },
                    )
                };
                let remove = matches!(method, Revoke { .. });
                let mut issued = None;
                if remove || matches!(method, Rights { send: false, .. }) {
                    if let Some((origin, _)) = visitor.forward.take() {
                        revoke(origin)?;
                    }
                    if remove {
                        book.visitors.remove(id);
                    }
                } else if visitor.forward.is_none() {
                    let grant = host.issue_forwarder(&target)?;
                    visitor.forward = Some((grant.id, *grant.credential.key_bytes()));
                    issued = Some(grant.id);
                } else {
                    return Err(Error::Stale);
                }
                if save(env, vault, &slot, &book).is_err() {
                    // Never continue serving stale permissions from the vault.
                    state.stop();
                    if let Some(origin) = issued {
                        revoke(origin)?;
                    }
                    return Ok(PhoneReply::failed(PhoneProblem::SaveAccess));
                }
                state.generation = state.generation.wrapping_add(1);
            }
            _ => return Err(Error::Invalid),
        }
        Ok(PhoneReply::Hosting {
            active: state.active(),
            offered: state.offer.is_some(),
            lan_changed,
            letter,
            visitors: book.visitors.iter().map(|(id, v)| v.summary(id)).collect(),
        })
    }
}
