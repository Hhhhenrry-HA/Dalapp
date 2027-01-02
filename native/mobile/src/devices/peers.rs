//! Android is the coordinator, never an alternative history store.
//! Only confirmed pairings can run owner actions. An invited login has
//! no entry in the SSH account list, MCP or terminal.
mod bindings;
pub(super) mod contract;
mod family;
pub(in crate::devices) mod letters;
mod pending;
mod rooms;
mod sync;
mod transfer;

use super::{
    Account, DeviceCommand, Editor, Pipe, Settings, field, local_permission, owner, pc, ssh, vps,
};
use contract::{PeerAddress, PeerDispatch, PeerDraft, PeerOperation};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::{
    Code, Envelope, Intent, PROTOCOL, Response,
    management::{Method, Snapshot},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{collections::BTreeMap, sync::Arc, time::Instant};

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Book {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    friends: Option<Vec<letters::Friend>>,
    #[serde(default)]
    pub(super) refresh_friends: bool,
    rooms: Vec<Value>,
    pending: pending::Requests,
    sync: sync::Ledger,
}

pub(super) struct Invite {
    expires: Instant,
    challenge: Value,
}

struct Fault {
    reply: Value,
    unsent: bool,
    binding: Option<owner::BindingProblem>,
}

impl Fault {
    fn reply(reply: Value) -> Self {
        Self {
            reply,
            unsent: false,
            binding: None,
        }
    }
}

fn delivered(delivery: ssh::Delivery, read: bool) -> Flow {
    let unsent = matches!(&delivery, ssh::Delivery::Before(_));
    match delivery.finish(read) {
        Ok(mut reply) if !unsent && reply["status"] == "ok" => {
            reply.get_mut("value").map(Value::take).ok_or_else(|| {
                if read {
                    Error::Content.into()
                } else {
                    issue("UNCONFIRMED")
                }
            })
        }
        Ok(reply) => Err(Fault {
            unsent,
            ..Fault::reply(reply)
        }),
        Err(Error::Io(_) | Error::Unconfirmed) => Err(issue("connection")),
        Err(error) => {
            let mut fault = Fault::from(error);
            fault.unsent = unsent;
            Err(fault)
        }
    }
}

fn exchange(
    read: bool,
    cancel: &dyn Fn() -> bool,
    mut send: impl FnMut() -> ssh::Delivery,
) -> Flow {
    let mut waits = ssh::BACKOFF.into_iter();
    loop {
        let result = delivered(send(), read);
        if read
            && let Err(e) = &result
            && (e.reply["status"] == "connection"
                || e.reply["code"] == "connection"
                || e.reply["code"] == "BUSY")
            && let Some(delay) = waits.next()
        {
            ssh::pause(delay, cancel)?;
            continue;
        }
        return result;
    }
}
impl From<Error> for Fault {
    fn from(error: Error) -> Self {
        Self::reply(json!({"status":"error","code":Code::from(error)}))
    }
}
type Flow<T = Value> = std::result::Result<T, Fault>;

fn dispatch_value(dispatch: PeerDispatch) -> Flow {
    serde_json::to_value(dispatch).map_err(|_| Error::Content.into())
}

fn decode<T: serde::de::DeserializeOwned>(value: &Value) -> Result<T> {
    serde_json::from_value(value.clone()).map_err(|_| Error::Content)
}

fn forward<T: serde::de::DeserializeOwned>(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
    intent: Intent,
) -> Flow<T> {
    let read = intent.phone_read().ok_or(Error::Denied)?;
    serde_json::from_value(link.forward(remote, intent)?).map_err(|_| {
        if read {
            Fault::from(Error::Content)
        } else {
            issue("UNCONFIRMED")
        }
    })
}

fn issue(code: &str) -> Fault {
    Fault::reply(json!({"status":"error","code":code}))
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
    seen: &'a Snapshot,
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
    fn route(&mut self, method: Method, data: Value, read: bool) -> Flow {
        let mut request = self
            .seen
            .request(method, Some(self.grant().secret.clone()), data);
        request.more = Some(method == Method::Request);
        let frame = serde_json::to_value(request).map_err(|_| Fault {
            unsent: true,
            ..Fault::from(Error::Invalid)
        })?;
        let cancel = self.cancel;
        exchange(read, cancel, || {
            let attempt = match &mut self.destination {
                Destination::Desktop(pc) => {
                    use dalapp_resident::desktop_link::client::Delivery;
                    match pc.deliver(self.settings, &frame, cancel, method == Method::Binding) {
                        Ok(Delivery::Attempted(result)) => ssh::Delivery::Attempted(result),
                        Ok(Delivery::Before(status)) => ssh::Delivery::Before(Ok(status)),
                        Err(error) => ssh::Delivery::Before(Err(error)),
                    }
                }
                Destination::Ssh(account) => ssh::deliver(
                    &mut self.pipe,
                    || Pipe::manager(self.settings, account, cancel),
                    &frame,
                    dalapp_resident::management::owner_frame_limit(),
                    cancel,
                ),
            };
            if method != Method::Request
                || !matches!(&attempt, ssh::Delivery::Attempted(Ok(v)) if v["status"] == "ok")
            {
                self.pipe = None;
            }
            attempt
        })
    }

    fn forward(&mut self, remote: bool, intent: Intent) -> Flow {
        let read = intent.phone_read().ok_or(Error::Denied)?;
        if remote {
            let data = serde_json::to_value(intent).map_err(|_| Error::Invalid)?;
            return self.route(Method::Request, data, read);
        }
        if (self.cancel)() {
            return Err(Error::Stale.into());
        }
        local_intent(self.settings, intent)
    }

    fn act(&mut self, editor: &mut Editor, op: PeerOperation) -> Flow {
        use PeerOperation::*;
        match op {
            Friends => letters::refresh(self),
            People { remote } => Ok(serde_json::to_value(letters::contacts(self, remote)?)
                .map_err(|_| Error::Content)?),
            Conversation { target, viewed } => letters::sync(self, &target, viewed),
            Read { remote, input } if input.phone_read() == Some(true) => {
                let show_actions = matches!(
                    input,
                    Intent::PeerDialog {
                        owner_notes: true,
                        ..
                    }
                );
                let result = self.forward(remote, input)?;
                if show_actions {
                    let page: dalapp_resident::dialog::DialogPage =
                        serde_json::from_value(result).map_err(|_| Error::Content)?;
                    return Ok(serde_json::to_value(page.owner_view()).map_err(|_| Error::Content)?);
                }
                Ok(result)
            }
            Translate {
                remote,
                input: input @ Intent::TranslateMessage { .. },
            } => self.forward(remote, input),
            Submit { remote, input } => {
                match self.submit(remote, input.address(), Some(input), None)? {
                    PeerDispatch::Sent => Ok(Value::Null),
                    // Settling a previous request never submits the new draft.
                    _ => Err(issue("RECEIPT")),
                }
            }
            Receipt { remote, input } => dispatch_value(self.submit(remote, input, None, None)?),
            Dismiss {
                remote,
                input,
                request,
            } => {
                self.submit(remote, input, None, Some(request))?;
                Ok(Value::Null)
            }
            RoomRoster { .. }
            | Rooms
            | PairRoom { .. }
            | UnpairRoom { .. }
            | Room { .. }
            | CreateRoom { .. }
            | InviteRoom { .. }
            | RoomPost { .. } => rooms::manage(self, op),
            Transfer {
                remote,
                source,
                space,
                directory,
                name,
            } => transfer::copy(self, remote, source, space, directory, name),
            Invite { .. } | Members | Accept { .. } | Remove { .. } | InspectReply { .. } => {
                family::manage(self, editor, op)
            }
            Sync | Settings | Scope { .. } | Resolve { .. } => sync::manage(self, op),
            ModelChoices { target } => bindings::model_choices(self, target),
            Sources | Publish { .. } | Withdraw { .. } => bindings::manage(self, op),
            Guest { .. }
            | RoomCounts
            | RoomPlan { .. }
            | RoomLink { .. }
            | Read { .. }
            | Translate { .. } => Err(Error::Denied.into()),
        }
    }

    fn submit(
        &mut self,
        remote: bool,
        destination: PeerAddress,
        draft: Option<PeerDraft>,
        dismiss: Option<String>,
    ) -> Flow<PeerDispatch> {
        let existing = self
            .book()
            .pending
            .get(remote, &destination)
            .map(str::to_owned);
        if let Some(request) = dismiss {
            if existing.as_ref() != Some(&request) {
                return Err(Error::Stale.into());
            }
            self.book().pending.remove(remote, &destination);
            self.save()?;
            return Ok(PeerDispatch::None);
        }
        if let Some(request) = existing {
            match forward::<i64>(self, remote, destination.clone().receipt(request.clone())) {
                Ok(_) => {
                    self.book().pending.remove(remote, &destination);
                    self.save()?;
                    return Ok(PeerDispatch::Found);
                }
                Err(e) if e.reply["code"] == "missing" => {
                    return Ok(PeerDispatch::Pending { request });
                }
                Err(e) => return Err(e),
            }
        }

        let Some(draft) = draft else {
            return Ok(PeerDispatch::None);
        };
        let request = id()?;
        let input = draft.finish(self, remote, request.clone())?;
        self.book()
            .pending
            .insert(remote, destination.clone(), request);
        self.save()?;
        let result = match &destination {
            PeerAddress::Send { .. } => {
                forward::<dalapp_kernel::Receipt>(self, remote, input).map(drop)
            }
            PeerAddress::Commission { .. }
            | PeerAddress::ContinueWork { .. }
            | PeerAddress::SendGroup { .. } => forward::<i64>(self, remote, input).map(drop),
        };
        if let Err(e) = &result
            && !e.refused()
        {
            return Err(issue("RECEIPT"));
        }
        self.book().pending.remove(remote, &destination);
        self.save()?;
        result.map(|()| PeerDispatch::Sent)
    }
}

impl Fault {
    /// The failure the owner sees; a permission request reports `permission`.
    fn code(&self) -> &str {
        self.reply["code"]
            .as_str()
            .or(self.reply["status"].as_str())
            .unwrap_or("error")
    }
    fn into_failure(self) -> owner::HostFailure {
        owner::failure(self.code().to_owned(), self.binding)
    }
    fn refused(&self) -> bool {
        self.unsent
            || matches!(
                self.reply["code"].as_str(),
                Some(
                    "busy"
                        | "BUSY"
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
    command: DeviceCommand,
    lan: bool,
) -> Result<Value> {
    let context = match &command {
        DeviceCommand::Host { input, .. } => input.reply_context(),
        DeviceCommand::Collaborate {
            data:
                PeerOperation::Room { .. }
                | PeerOperation::RoomRoster { .. }
                | PeerOperation::RoomLink { forget: None, .. },
            ..
        } => owner::ReplyContext::RoomSync,
        _ => owner::ReplyContext::General,
    };
    match request_inner(s, editor, command, lan) {
        Ok(reply) => owner::response(Ok(reply), None, context),
        Err(fault) => owner::response(Ok(fault.reply), fault.binding, context),
    }
}

fn local_intent(s: &Settings<'_, '_, '_>, intent: Intent) -> Flow {
    let slot = crate::slot().map_err(|_| Error::Storage)?;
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
        Response::Error(code) => Err(Fault::reply(json!({"status":"error","code":code}))),
    }
}

// A draft projection reads a snapshot only. It cannot acquire a route or commit a write.
pub(super) fn preview(s: &mut Settings<'_, '_, '_>, op: PeerOperation) -> Result<Value> {
    let PeerOperation::RoomPlan {
        room,
        revision,
        mentions,
        everyone,
        text,
        files,
        visible,
        seen_revision,
        candidates,
    } = op
    else {
        return Err(Error::Invalid);
    };
    let result = rooms::plan(
        s,
        room,
        revision,
        mentions,
        everyone,
        text,
        files,
        visible,
        seen_revision,
        candidates,
    );
    let reply = match result {
        Ok(value) => ok(value),
        Err(fault) => fault.reply,
    };
    owner::response(Ok(reply), None, owner::ReplyContext::General)
}

fn request_inner(
    s: &mut Settings<'_, '_, '_>,
    editor: &mut Editor,
    command: DeviceCommand,
    lan: bool,
) -> Flow {
    let network = s.devices.0.network.clone();
    let epoch = network.route_epoch().map_err(|_| Error::Denied)?;
    let vm = s.env.get_java_vm().map_err(|_| Error::Storage)?;
    let vault = s.vault;
    let cancel = || network.route_epoch().ok() != Some(epoch) || super::interrupted(&vm, vault);
    let (route, op) = match command {
        DeviceCommand::Collaborate { route, data } => (route, data),
        DeviceCommand::Computer { route, input } => {
            return Ok(pc::request(
                s,
                route,
                lan,
                pc::Operation::Control(input),
                &cancel,
            )?);
        }
        DeviceCommand::Host { route, input } if route.windows => {
            let home = route.seen.as_ref().map_or("", |view| view.home.as_str());
            let call = input.prepare(home)?;
            return Ok(pc::request(
                s,
                route,
                lan,
                pc::Operation::Host(call),
                &cancel,
            )?);
        }
        _ => return Err(Error::Invalid.into()),
    };
    let result = if let PeerOperation::Guest { input } = op {
        family::guest(s, input, lan, &cancel)
    } else if let PeerOperation::RoomCounts = op {
        return Ok(ok(json!(rooms::local_counts(s)?)));
    } else if let PeerOperation::RoomLink { room, forget } = op {
        rooms::local_link(s, room, forget.as_deref())
    } else {
        let destination = if route.windows {
            let device = pc::selected(s, &route)?;
            if let Some(permission) = device.permission(lan) {
                return Ok(permission);
            }
            Destination::Desktop(device)
        } else {
            let account = s
                .account(&route.account, route.pin.as_deref().ok_or(Error::Stale)?)?
                .clone();
            if !lan && let Some(permission) = local_permission(&account.host) {
                return Ok(permission);
            }
            if account.management.is_none() {
                return Err(Error::Denied.into());
            }
            Destination::Ssh(account)
        };
        let seen = route.seen.as_ref().ok_or(Error::Denied)?;
        let grant = destination.grant();
        if grant.home.is_empty()
            || seen.home != grant.home
            || !seen.authorized
            || grant.home == s.home
        {
            return Err(Error::Denied.into());
        }
        let mut link = Link {
            settings: s,
            destination,
            seen,
            pipe: None,
            cancel: &cancel,
        };
        link.act(editor, op)
    };
    result.map(ok)
}
