//! Android is the coordinator, never an alternative history store.
//! Only confirmed pairings can run owner actions. An invited login has
//! no entry in the SSH account list, MCP or terminal.
mod bindings;
mod family;
pub(in crate::devices) mod letters;
mod rooms;
mod sync;
mod transfer;

use super::{
    Account, Editor, Pipe, Settings, field, installed_account, local_permission, pc, ssh, vps,
};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::{Code, Envelope, Intent, PROTOCOL, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{collections::BTreeMap, sync::Arc, time::Instant};

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Book {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    friends: Option<Vec<Value>>,
    #[serde(default)]
    pub(super) refresh_friends: bool,
    rooms: Vec<Value>,
    pending: BTreeMap<String, Value>,
    sync: sync::Ledger,
}

pub(super) struct Invite {
    expires: Instant,
    challenge: Value,
}

struct Fault(Value);
impl From<Error> for Fault {
    fn from(error: Error) -> Self {
        Self(json!({"status":"error","code":Code::from(error)}))
    }
}
type Flow<T = Value> = std::result::Result<T, Fault>;
fn issue(code: &str) -> Fault {
    Fault(json!({"status":"error","code":code}))
}
fn ok(value: Value) -> Value {
    json!({"status":"ok","value":value})
}
pub(super) fn id() -> Result<String> {
    Ok(Credential::issue()?.key_bytes()[..16]
        .iter()
        .map(|b| format!("{b:02x}"))
        .collect())
}

enum Destination {
    Ssh(Account),
    Desktop(pc::Device),
}
impl Destination {
    fn grant(&self) -> &vps::Grant {
        match self {
            Self::Ssh(a) => a.management.as_ref().expect("paired account"),
            Self::Desktop(pc) => &pc.grant,
        }
    }
}

struct Link<'a, 'b, 'j, 'v> {
    settings: &'a mut Settings<'b, 'j, 'v>,
    destination: Destination,
    seen: &'a Value,
    pipe: Option<Pipe>,
    cancel: &'a dyn Fn() -> bool,
}

impl Link<'_, '_, '_, '_> {
    fn grant(&self) -> &vps::Grant {
        self.destination.grant()
    }
    fn book(&mut self) -> &mut Book {
        match &mut self.destination {
            Destination::Ssh(a) => &mut a.management.as_mut().expect("paired account").book,
            Destination::Desktop(pc) => &mut pc.grant.book,
        }
    }
    fn save(&mut self) -> Flow<()> {
        Ok(match &self.destination {
            Destination::Ssh(a) => vps::persist(self.settings, a)?,
            Destination::Desktop(pc) => pc.persist(self.settings)?,
        })
    }
    fn route(&mut self, method: &str, data: &Value, read: bool) -> Flow {
        let frame = json!({"method":method,"secret":self.grant().secret,"home":self.grant().home,
            "slot":self.seen["slot"],"generation":self.seen["generation"],"switch":self.seen["switch"],
            "data":data,"more":true});
        let mut waits = ssh::BACKOFF.into_iter();
        loop {
            if (self.cancel)() {
                return Err(Error::Stale.into());
            }
            let result = (|| -> Result<Value> {
                let account = match &mut self.destination {
                    Destination::Desktop(pc) => {
                        return pc.route(self.settings, &frame, self.cancel);
                    }
                    Destination::Ssh(account) => account,
                };
                if self.pipe.is_none() {
                    let (pipe, status) =
                        Pipe::manager(&self.settings.devices.0.network, account, self.cancel)?;
                    if status["status"] != "connected" {
                        return Ok(status);
                    }
                    self.pipe = Some(pipe);
                }
                self.pipe.as_mut().ok_or(Error::Stale)?.request_bounded(
                    &frame,
                    self.cancel,
                    16 << 20,
                )
            })();
            if let Ok(reply) = &result
                && reply["status"] == "ok"
            {
                if method != "request" {
                    self.pipe = None;
                }
                return Ok(reply["value"].clone());
            }
            self.pipe = None;
            if read && matches!(&result, Err(Error::Io(_) | Error::Unconfirmed))
                || read
                    && result
                        .as_ref()
                        .is_ok_and(|v| v["status"] == "connection" || v["code"] == "BUSY")
            {
                if let Some(delay) = waits.next() {
                    ssh::pause(delay, self.cancel)?;
                    continue;
                }
            }
            return Err(match result {
                Ok(reply) => Fault(reply),
                Err(Error::Io(_) | Error::Unconfirmed) if read => issue("connection"),
                Err(e) if read => e.into(),
                Err(_) => issue("UNCONFIRMED"),
            });
        }
    }

    fn call(&mut self, remote: bool, data: Value) -> Flow {
        let intent: Intent = serde_json::from_value(data.clone()).map_err(|_| Error::Invalid)?;
        let read = intent.phone_read().ok_or(Error::Denied)?;
        if remote {
            return self.route("request", &data, read);
        }
        if (self.cancel)() {
            return Err(Error::Stale.into());
        }
        let slot = crate::slot().map_err(|_| Error::Storage)?;
        let s = &self.settings;
        if slot
            .resident(s.handle)
            .map_err(|_| Error::Stale)?
            .identity()
            != s.home
        {
            return Err(Error::Stale.into());
        }
        let _admission = crate::ADMISSIONS.read().map_err(|_| Error::Storage)?;
        let resident = Arc::clone(slot.active.as_ref().ok_or(Error::Stale)?);
        drop(slot);
        match resident.accept(Envelope {
            protocol: PROTOCOL,
            home: Some(s.home.into()),
            intent,
        }) {
            Response::Ok(v) => Ok(v),
            Response::Error(code) => Err(Fault(json!({"status":"error","code":code}))),
        }
    }

    fn act(&mut self, editor: &mut Editor, data: &Value) -> Flow {
        let remote = data["remote"] == true;
        match field(data, "op")? {
            "friends" => letters::refresh(self),
            "conversation" => letters::sync(self, data),
            "read" => {
                let input = &data["input"];
                let intent: Intent =
                    serde_json::from_value(input.clone()).map_err(|_| Error::Invalid)?;
                if intent.phone_read() != Some(true) {
                    return Err(Error::Denied.into());
                }
                self.call(remote, input.clone())
            }
            "translate" => {
                let input = &data["input"];
                let intent: Intent =
                    serde_json::from_value(input.clone()).map_err(|_| Error::Invalid)?;
                if !matches!(intent, Intent::TranslateMessage { .. }) {
                    return Err(Error::Denied.into());
                }
                self.call(remote, input.clone())
            }
            "rooms" | "pair_room" | "unpair_room" | "room" | "create_room" | "invite_room"
            | "room_post" => rooms::manage(self, data),
            "transfer" => transfer::copy(self, data),
            "invite" | "members" | "accept" | "remove" | "inspect_reply" => {
                family::manage(self, editor, data)
            }
            "sync" | "settings" | "scope" | "resolve" => sync::manage(self, data),
            "sources" | "publish" | "withdraw" => bindings::manage(self, data),
            "submit" | "receipt" | "dismiss" => self.submit(remote, data),
            _ => Err(Error::Invalid.into()),
        }
    }

    fn submit(&mut self, remote: bool, data: &Value) -> Flow {
        let mut input = data["input"].clone();
        let action = field(&input, "action")?.to_owned();
        let mut lookup = match action.as_str() {
            "send" => json!({"action":"lookup","target":input["target"]}),
            "commission" => json!({"action":"commission_receipt","target":input["target"]}),
            "send_group" => json!({"action":"post_receipt","room":input["room"]}),
            "continue_work" => {
                json!({"action":"lookup_work","target":input["target"],"id":input["input"]["id"]})
            }
            _ => return Err(Error::Denied.into()),
        };
        let address = format!("{remote}:{lookup}");
        let existing = self.book().pending.get(&address).cloned();
        if data["op"] == "dismiss" {
            if existing.as_ref() != Some(&data["request"]) {
                return Err(Error::Stale.into());
            }
            self.book().pending.remove(&address);
            self.save()?;
            return Ok(Value::Null);
        }
        if let Some(request) = existing {
            lookup["request"] = request.clone();
            match self.call(remote, lookup) {
                Ok(value) => {
                    self.book().pending.remove(&address);
                    self.save()?;
                    return Ok(json!({"found":value}));
                }
                Err(e) if e.0["code"] == "missing" => return Ok(json!({"pending":request})),
                Err(e) => return Err(e),
            }
        }

        if data["op"] == "receipt" {
            return Ok(Value::Null);
        }
        let request = json!(id()?);
        if matches!(action.as_str(), "continue_work" | "send_group") {
            input["input"]["request"] = request.clone();
        } else {
            input["request"] = request.clone();
        }
        if action == "continue_work" {
            input["input"]["compaction"] =
                self.call(remote, json!({"action":"compression_preference"}))?;
        }
        self.book().pending.insert(address.clone(), request);
        self.save()?;
        let result = self.call(remote, input);
        if let Err(e) = &result
            && !e.refused()
        {
            return Err(issue("RECEIPT"));
        }
        self.book().pending.remove(&address);
        self.save()?;
        result
    }
}

impl Fault {
    fn refused(&self) -> bool {
        matches!(
            self.0["code"].as_str(),
            Some(
                "busy"
                    | "denied"
                    | "stale"
                    | "invalid"
                    | "missing"
                    | "conflict"
                    | "budget"
                    | "AUTH"
                    | "CHANGED"
                    | "PC_IDENTITY"
                    | "PC_OFFLINE"
                    | "INACTIVE"
            )
        )
    }
}

pub(super) fn request(
    s: &mut Settings<'_, '_, '_>,
    editor: &mut Editor,
    req: &Value,
) -> Result<Value> {
    let data = &req["data"];
    if data["op"] == "room_counts" {
        return Ok(ok(rooms::local_counts(s)?));
    }
    if data["op"] == "room_link" {
        return Ok(match rooms::local_link(s, data) {
            Ok(value) => ok(value),
            Err(Fault(reply)) => reply,
        });
    }
    let network = s.devices.0.network.clone();
    let epoch = network.route_epoch().map_err(|_| Error::Denied)?;
    let vm = s.env.get_java_vm().map_err(|_| Error::Storage)?;
    let vault = s.vault;
    let cancel = || {
        network.route_epoch().ok() != Some(epoch)
            || vm
                .attach_current_thread()
                .ok()
                .and_then(|mut env| {
                    env.call_method(vault, "cancelled", "()Z", &[])
                        .and_then(|v| v.z())
                        .ok()
                })
                .unwrap_or(true)
    };
    if req["windows"] == true && req["method"] != "collaborate" {
        return pc::request(s, req, &cancel);
    }
    let result = if data["op"] == "guest" {
        family::guest(s, req, &cancel)
    } else {
        let destination = if req["windows"] == true {
            let device = pc::selected(s, req)?;
            if let Some(permission) = device.permission(req) {
                return Ok(permission);
            }
            Destination::Desktop(device)
        } else {
            let account = installed_account(&s.accounts, req)
                .filter(|a| a.verified(req["account"].as_str().unwrap_or_default()))
                .cloned()
                .ok_or(Error::Stale)?;
            if req["lan"] != true
                && let Some(permission) = local_permission(&account.host)
            {
                return Ok(permission);
            }
            if account.management.is_none() {
                return Err(Error::Denied);
            }
            Destination::Ssh(account)
        };
        let seen = &req["seen"];
        let grant = destination.grant();
        if grant.home.is_empty()
            || seen["home"] != grant.home
            || seen["authorized"] != true
            || grant.home == s.home
        {
            return Err(Error::Denied);
        }
        let mut link = Link {
            settings: s,
            destination,
            seen,
            pipe: None,
            cancel: &cancel,
        };
        link.act(editor, data)
    };
    Ok(match result {
        Ok(value) => ok(value),
        Err(Fault(reply)) => reply,
    })
}
