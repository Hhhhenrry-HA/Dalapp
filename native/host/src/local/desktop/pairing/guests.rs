//! A short-lived invitation can be claimed by one Windows installation.
//! After that only its separately generated secret can read or send text.
use super::*;
use dalapp_resident::generated::web as api;
use protocol::{GuestCall, GuestFrame, GuestInvite, GuestRequest, client::{GuestFailure, GuestResult}};
use std::collections::BTreeMap;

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
    /// Browser nonce only. Neither message text nor an action to replay is stored.
    pending: Option<String>,
}
type Book = BTreeMap<String, Access>;
const GUESTS: Vault = Vault {
    directory: "guest-connections",
    limit: 64 << 10,
};

fn summary(id: &str, v: &Visitor) -> api::Visitor {
    api::Visitor { id: id.to_owned(), assistant: v.target.clone(), send: v.send, peer: v.peer.clone() }
}

fn limited(id: &str, entry: &Visitor) -> Grant {
    Grant {
        id: format!("visitor:{id}"),
        label: entry.peer.clone(),
        expires: 0,
        rights: Rights {
            assistants: vec![entry.target.clone()],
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
        let frame: GuestFrame = serde_json::from_value(req.clone()).map_err(|_| Error::Invalid)?;
        let id = frame.visitor.as_str();
        if !hex(id, 32) {
            return Err(Error::Denied);
        }
        let mut record = s.record.clone().ok_or(Error::Denied)?;
        if let GuestCall::Join(invite) = &frame.call && !record.visitors.contains_key(id) {
            let offer = s
                .offer
                .as_ref()
                .filter(|o| {
                    o.expires > Instant::now()
                        && o.token == invite.code
                        && invite.assistant == o.target
                        && invite.address.home == record.home
                        && invite.address.pin == digest(&record.identity.cert)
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
            .filter(|entry| entry.peer == peer && entry.verifier == verifier && entry.target == frame.call.assistant())
            .ok_or(Error::Denied)?;
        let grant = limited(id, current);
        let value = match frame.call {
            GuestCall::Join(_) => json!(summary(id, current)),
            GuestCall::Visit(input) => {
                drop(s);
                web::actions::visit(host, &grant, input, || {
                    let live = self.state(host.identity())?;
                    let allowed = live.record.as_ref()
                        .filter(|r| r.generation == record.generation)
                        .and_then(|r| r.visitors.get(id))
                        .is_some_and(|v| v.send && v.peer == peer && v.verifier == verifier && v.target == current.target);
                    if !allowed { return Err(Error::Denied); }
                    Ok(live)
                })?
            }
        };
        let mut reply = json!(protocol::GuestReply::Ok { visitor: id.into(), value });
        reply["generation"] = json!(record.generation);
        Ok(reply)
    }

    pub(in crate::local::desktop) fn guests(
        &self,
        host: &Resident,
        data: WebRequest,
    ) -> Result<Value> {
        let home = host.identity();
        let mut state = self.state(home)?;
        if matches!(&data, WebRequest::Visits(_)) {
            let book: Book = GUESTS.load(&self.settings.root, home, 1)?.unwrap_or_default();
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
                .map(|(id, a)| api::VisitorClient {
                    id: id.clone(), home: a.address.home.clone(), assistant: a.target.clone(),
                })
                .collect();
            return Ok(json!(api::Visits { invited, clients }));
        }
        if let WebRequest::InviteVisitor(d) = &data {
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
            let target = d.assistant.as_str();
            if !hex(target, 32) {
                return Err(Error::Invalid);
            }
            let token = random()?;
            state.offer = Some(Offer {
                token: token.clone(),
                target: target.into(),
                expires: Instant::now() + VALID,
            });
            return Ok(json!(protocol::GuestInvite { address, assistant: target.into(), code: token }));
        }
        if let WebRequest::VisitorRights(d) = &data {
            let id = d.id.as_str();
            let mut record = state.record.clone().ok_or(Error::Denied)?;
            let entry = record.visitors.get_mut(id).ok_or(Error::Missing)?;
            if d.revoke {
                record.visitors.remove(id);
            } else {
                entry.send = d.send;
            }
            self.save(&mut state, record)?;
            return Ok(Value::Null);
        }
        drop(state);
        self.visit_client(host, data)
    }

    fn visit_client(&self, host: &Resident, data: WebRequest) -> Result<Value> {
        let _client = self.visiting.try_lock().map_err(|_| Error::Busy)?;
        let home = host.identity();
        let root = &self.settings.root;
        let mut book: Book = GUESTS.load(root, home, 1)?.unwrap_or_default();
        let (id, call) = match data {
            WebRequest::JoinVisitor(d) => {
                let invite: GuestInvite = serde_json::from_value(json!(d.invite)).map_err(|_| Error::Invalid)?;
                if !invite.valid_for(home) {
                    return Err(Error::Invalid);
                }
                let address = &invite.address;
                let code = &invite.code;
                let id =
                    digest(format!("{}:{home}:{code}:{}", address.home, address.pin).as_bytes())
                        [..32]
                        .to_owned();
                if !book.contains_key(&id) {
                    if book.len() >= 32 {
                        return Err(Error::Budget);
                    }
                    book.insert(
                        id.clone(),
                        Access {
                            address: address.clone(),
                            secret: random()?,
                            target: invite.assistant.clone(),
                            pending: None,
                        },
                    );
                    GUESTS.stage(root, home, 1, &book)?;
                }
                (id, GuestCall::Join(invite))
            }
            WebRequest::ForgetVisit(d) => {
                book.remove(&d.id).ok_or(Error::Missing)?;
                GUESTS.stage(root, home, 1, &book)?;
                return Ok(Value::Null);
            }
            WebRequest::VisitDialog(d) => {
                let access = book.get_mut(&d.id).ok_or(Error::Missing)?;
                let assistant = access.target.clone();
                let after: Option<dalapp_kernel::chat::Cursor> = serde_json::from_value(json!(d.request.after)).map_err(|_| Error::Invalid)?;
                // Opening the latest page, including after a host restart, only
                // looks up the original nonce. A miss never re-enables Send.
                if after.is_none() && let Some(request) = access.pending.clone() {
                    let lookup = GuestRequest::Lookup { assistant: assistant.clone(), request };
                    match access.visit(host, &d.id, GuestCall::Visit(lookup)) {
                        Ok(GuestResult::Confirmed) => {
                            access.pending = None;
                            GUESTS.stage(root, home, 1, &book)?;
                        }
                        Err(GuestFailure::Before(error) | GuestFailure::Rejected(error)) => return Err(error),
                        Err(GuestFailure::Unknown) => {} // History is still readable.
                        _ => return Err(Error::Content),
                    }
                }
                (d.id, GuestCall::Visit(GuestRequest::Dialog { assistant, after }))
            }
            WebRequest::VisitSend(d) => {
                let access = book.get_mut(&d.id).ok_or(Error::Missing)?;
                if access.pending.is_some() { return Err(Error::Unconfirmed); }
                let assistant = access.target.clone();
                let input = d.request;
                if !hex(&input.request, 32) || !GuestRequest::valid_text(&input.text) {
                    return Err(Error::Invalid);
                }
                access.pending = Some(input.request.clone());
                GUESTS.stage(root, home, 1, &book)?;
                (d.id, GuestCall::Visit(GuestRequest::Send { assistant, request: input.request,
                    selection: input.selection, policy: input.policy, history: input.history, text: input.text }))
            }
            _ => return Err(Error::Denied),
        };
        let access = book.get_mut(&id).ok_or(Error::Missing)?;
        let sending = matches!(call, GuestCall::Visit(GuestRequest::Send { .. }));
        let latest = matches!(call, GuestCall::Visit(GuestRequest::Dialog { after: None, .. }));
        let result = access.visit(host, &id, call);
        if sending && matches!(result, Ok(GuestResult::Confirmed) | Err(GuestFailure::Before(_) | GuestFailure::Rejected(_))) {
            access.pending = None;
            GUESTS.stage(root, home, 1, &book).map_err(|_| Error::Unconfirmed)?;
        }
        match result {
            Ok(GuestResult::Joined(row)) => Ok(json!(row)),
            Ok(GuestResult::Dialog(mut page)) => {
                page.send &= latest && book[&id].pending.is_none() && page.ready;
                Ok(json!(page))
            }
            Ok(GuestResult::Confirmed) => Ok(Value::Bool(true)),
            Err(GuestFailure::Before(error) | GuestFailure::Rejected(error)) => Err(error),
            Err(GuestFailure::Unknown) => Err(Error::Unconfirmed),
        }
    }
}

impl Access {
    fn visit(&mut self, host: &Resident, id: &str, call: GuestCall) -> std::result::Result<GuestResult, GuestFailure> {
        if call.assistant() != self.target { return Err(GuestFailure::Before(Error::Denied)); }
        let frame = GuestFrame {
            home: self.address.home.clone(), phone: host.identity().into(), visitor: id.into(),
            secret: self.secret.clone(), call,
        };
        protocol::client::visit(&mut self.address, frame, &|| {
            host.stopping().load(std::sync::atomic::Ordering::Acquire)
        })
    }
}
