//! A short-lived invitation can be claimed by one Windows installation.
//! After that only its separately generated secret can read or send text.
use super::*;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Visitor {
    target: String,
    send: bool,
    peer: String,
    verifier: String,
}
pub(super) struct Offer {
    token: String,
    target: String,
    expires: Instant,
}
#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Access {
    address: protocol::Address,
    secret: String,
    target: String,
}
type Book = BTreeMap<String, Access>;
const GUESTS: Vault = Vault {
    directory: "guest-connections",
    limit: 64 << 10,
};

fn summary(id: &str, v: &Visitor) -> Value {
    json!({"id":id,"assistant":v.target,"send":v.send,"peer":v.peer})
}

fn limited(id: &str, entry: &Visitor) -> Grant {
    Grant {
        id: format!("visitor:{id}"),
        label: entry.peer.clone(),
        expires: 0,
        rights: Rights {
            local: false,
            assistants: BTreeSet::from([entry.target.clone()]),
            send: entry.send,
            stop: false,
            files: false,
            write: false,
            review: false,
            groups: false,
            tasks: false,
        },
    }
}

impl Link {
    // Restricted branch: never project a visitor into a management request.
    pub(super) fn visit(
        &self,
        host: &Resident,
        mut s: std::sync::MutexGuard<'_, State>,
        req: &Value,
        peer: &str,
        verifier: String,
    ) -> Result<Value> {
        let data = &req["data"];
        let id = field(req, "visitor")?;
        if !hex(id, 32) {
            return Err(Error::Denied);
        }
        let mut record = s.record.clone().ok_or(Error::Denied)?;
        if req["method"] == "join" && !record.visitors.contains_key(id) {
            let offer = s
                .offer
                .as_ref()
                .filter(|o| {
                    o.expires > Instant::now()
                        && o.token == data["code"]
                        && data["assistant"] == o.target
                })
                .ok_or(Error::Denied)?;
            if record.visitors.len() >= 32 {
                return Err(Error::Budget);
            }
            record.visitors.insert(
                id.into(),
                Visitor {
                    target: offer.target.clone(),
                    send: false,
                    peer: peer.into(),
                    verifier: verifier.clone(),
                },
            );
            self.save(&mut s, record.clone())?;
            s.offer = None;
        }
        let current = record
            .visitors
            .get(id)
            .filter(|entry| entry.peer == peer && entry.verifier == verifier)
            .ok_or(Error::Denied)?;
        let grant = limited(id, current);
        let mut reply = match field(req, "method")? {
            "join" => ok(summary(id, current)),
            "visit" => {
                if data["assistant"] != current.target
                    || !matches!(field(data, "op")?, "dialog" | "send" | "lookup")
                    || !data["room"].is_null()
                    || !data["file"].is_null()
                    || !data["attachment"].is_null()
                {
                    return Err(Error::Denied);
                }
                drop(s);
                let mut value = web::actions::use_case(host, &grant, data)?;
                if data["op"] == "dialog" {
                    let page = value.as_object_mut().ok_or(Error::Content)?;
                    page.retain(|name, _| {
                        matches!(
                            name.as_str(),
                            "records"
                                | "next"
                                | "history"
                                | "selection"
                                | "policy"
                                | "ready"
                                | "writable"
                        )
                    });
                    value["send"] = json!(current.send);
                } else {
                    value = Value::Bool(true);
                }
                ok(value)
            }
            _ => return Err(Error::Denied),
        };
        reply["generation"] = json!(record.generation);
        reply["visitor"] = json!(id);
        Ok(reply)
    }

    pub(in crate::local::desktop) fn guests(&self, host: &Resident, data: &Value) -> Result<Value> {
        let home = host.identity();
        let mut state = self.state(home)?;
        let op = field(data, "op")?;
        let root = &self.settings.root;
        let book: Book = GUESTS.load(root, home, 1)?.unwrap_or_default();
        if op == "visits" {
            let invited = state
                .record
                .as_ref()
                .map(|r| {
                    r.visitors
                        .iter()
                        .map(|(id, v)| summary(id, v))
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default();
            let clients = book
                .iter()
                .map(|(id, a)| json!({"id":id,"home":a.address.home,"assistant":a.target}))
                .collect::<Vec<_>>();
            return Ok(json!({"invited":invited,"clients":clients}));
        }
        if op == "invite_visitor" {
            let record = state.record.as_ref().ok_or(Error::Denied)?;
            let mut addresses = if_addrs::get_if_addrs()?
                .into_iter()
                .filter_map(|i| match i.ip() {
                    IpAddr::V4(ip) if ip.is_private() => Some(ip),
                    _ => None,
                })
                .take(protocol::ADDRESSES)
                .collect::<Vec<_>>();
            addresses.sort();
            let address = protocol::Address {
                home: home.into(),
                pin: digest(&record.identity.cert),
                port: record.identity.port,
                addresses,
            };
            if !address.valid() {
                return Err(Error::Missing);
            }
            let target = field(data, "assistant")?;
            if !hex(target, 32) {
                return Err(Error::Invalid);
            }
            let token = random()?;
            state.offer = Some(Offer {
                token: token.clone(),
                target: target.into(),
                expires: Instant::now() + VALID,
            });
            return Ok(json!({"address":address,"assistant":target,"code":token}));
        }
        if op == "visitor_rights" {
            let id = field(data, "id")?;
            let mut record = state.record.clone().ok_or(Error::Denied)?;
            let entry = record.visitors.get_mut(id).ok_or(Error::Missing)?;
            if data["revoke"] == true {
                record.visitors.remove(id);
            } else {
                entry.send = data["send"].as_bool().ok_or(Error::Invalid)?;
            }
            self.save(&mut state, record)?;
            return Ok(Value::Null);
        }
        self.visit_client(host, data, book, state)
    }
}

impl Link {
    fn visit_client(
        &self,
        host: &Resident,
        data: &Value,
        mut book: Book,
        guard: std::sync::MutexGuard<'_, State>,
    ) -> Result<Value> {
        let home = host.identity();
        let op = field(data, "op")?;
        let root = &self.settings.root;
        let joining = op == "join_visitor";
        let id = if joining {
            let invite = &data["invite"];
            let address: protocol::Address =
                serde_json::from_value(invite["address"].clone()).map_err(|_| Error::Invalid)?;
            let target = field(invite, "assistant")?;
            let code = field(invite, "code")?;
            if !address.valid() || address.home == home || !hex(target, 32) || !hex(code, 64) {
                return Err(Error::Invalid);
            }
            let id = digest(format!("{}:{home}:{code}:{}", address.home, address.pin).as_bytes())
                [..32]
                .to_owned();
            if !book.contains_key(&id) {
                if book.len() >= 32 {
                    return Err(Error::Budget);
                }
                book.insert(
                    id.clone(),
                    Access {
                        address,
                        secret: random()?,
                        target: target.into(),
                    },
                );
                GUESTS.stage(root, home, 1, &book)?;
            }
            id
        } else {
            field(data, "id")?.to_owned()
        };
        if op == "forget_visit" {
            book.remove(&id).ok_or(Error::Missing)?;
            GUESTS.stage(root, home, 1, &book)?;
            return Ok(Value::Null);
        }
        let mut access = book.remove(&id).ok_or(Error::Missing)?;
        drop(guard);
        let remote = access.address.home.clone();
        let mut input = if joining {
            data["invite"].clone()
        } else {
            data["request"].clone()
        };
        if !input.is_object() {
            return Err(Error::Invalid);
        }
        input["assistant"] = json!(access.target);
        let frame = json!({"method":if joining{"join"}else{"visit"},"phone":home,"home":remote,
            "visitor":id,"secret":access.secret,"data":input});
        let reply = protocol::client::exchange(&mut access.address, &remote, &frame, &|| {
            host.stopping().load(std::sync::atomic::Ordering::Acquire)
        })?;
        match reply["status"].as_str() {
            Some("ok") if reply["visitor"] == id => Ok(reply["value"].clone()),
            _ if reply["code"] == "PC_OFFLINE" => Err(Error::Missing),
            _ if reply["code"] == "stale" => Err(Error::Stale),
            _ => Err(Error::Denied),
        }
    }
}
