//! Paired computers live in the phone vault, never in the SSH directory.
//! The collaboration book follows the home, not an IP or a display name.
mod jobs;
mod relay;
mod transport;
use super::{
    Settings, field, load_bytes, local,
    owner::{HostCall, HostPanel},
    protocol::{DeviceRoute, PcAction, PcJob, PcRelay},
    save, vps,
};
use dalapp_kernel::{Error, Result};
use dalapp_resident::{
    desktop_link::{self as protocol, Address, client::Delivery, hex},
    generated::web,
    management::Method,
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::BTreeMap;

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Device {
    address: Address,
    relay: Option<relay::Route>,
    pub(super) grant: vps::Grant,
}
type Devices = BTreeMap<String, Device>;
fn key(s: &Settings<'_, '_, '_>) -> String {
    format!("pc:{}", s.home)
}
fn load(s: &mut Settings<'_, '_, '_>) -> Result<Devices> {
    let slot = key(s);
    match load_bytes(s.env, s.vault, &slot)? {
        None => Ok(Devices::new()),
        Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Error::Storage),
    }
}
fn store(s: &mut Settings<'_, '_, '_>, devices: &Devices) -> Result<()> {
    let slot = key(s);
    local(s.handle, s.home, |_| save(s.env, s.vault, &slot, devices))
}
impl Device {
    fn public(&self) -> super::reply::ComputerRow {
        super::reply::ComputerRow {
            id: self.grant.home.clone(),
            pin: self.address.pin.clone(),
            windows: true,
        }
    }
    pub(super) fn permission(&self, lan: bool) -> Option<Value> {
        if lan {
            return None;
        }
        Some(json!({"status":"permission","host":self.address.addresses.first()?}))
    }
    pub(super) fn persist(&self, s: &mut Settings<'_, '_, '_>) -> Result<()> {
        let mut devices = load(s)?;
        devices.insert(self.grant.home.clone(), self.clone());
        store(s, &devices)
    }
    pub(super) fn route(
        &mut self,
        s: &mut Settings<'_, '_, '_>,
        frame: &Value,
        cancel: &dyn Fn() -> bool,
    ) -> Result<Value> {
        self.deliver(s, frame, cancel, false)?.response()
    }
    pub(super) fn deliver(
        &mut self,
        s: &mut Settings<'_, '_, '_>,
        frame: &Value,
        cancel: &dyn Fn() -> bool,
        persist_with_receipt: bool,
    ) -> Result<Delivery> {
        let old = self.address.addresses.clone();
        let mut body = frame.clone();
        body["phone"] = json!(s.home);
        let mut delivery = transport::deliver(self, &body, cancel)?;
        if matches!(&delivery, Delivery::Before(v) if v["code"] == "PC_OFFLINE") && self.relay.is_some() {
            delivery = relay::through(s, self, &body, cancel)?;
        }
        if let Delivery::Attempted(Ok(reply)) = &delivery {
            // Binding saves this same device together with its matched ledger
            // entry. An IP cache update must not discard the received result.
            if !persist_with_receipt && reply["status"] == "ok" && old != self.address.addresses && self.persist(s).is_err() {
                return Ok(Delivery::Attempted(Err(Error::Unconfirmed)));
            }
        }
        Ok(delivery)
    }
}
pub(super) fn list(s: &mut Settings<'_, '_, '_>) -> Result<Vec<super::reply::ComputerRow>> {
    Ok(load(s)?.values().map(Device::public).collect())
}
pub(super) fn selected(s: &mut Settings<'_, '_, '_>, route: &DeviceRoute) -> Result<Device> {
    load(s)?
        .remove(&route.account)
        .filter(|pc| {
            route.pin.as_ref() == Some(&pc.address.pin)
                && route.account == pc.grant.home
                && pc.grant.home == pc.address.home
                && pc.address.valid()
        })
        .ok_or(Error::Stale)
}
fn ok(value: Value) -> Value {
    json!({"status":"ok","value":value})
}
fn fail(code: &str) -> Value {
    json!({"status":"error","code":code})
}
#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum PcMethod {
    Inspect,
    Pair,
    Review,
    RelayKey,
    RelaySet,
    RelayOff,
}

#[derive(Serialize)]
struct PcFrame<'a, M, T> {
    method: M,
    home: &'a str,
    secret: &'a str,
    #[serde(skip_serializing_if = "Option::is_none")]
    phone: Option<&'a str>,
    #[serde(skip_serializing_if = "Option::is_none")]
    generation: Option<Option<&'a str>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    data: Option<T>,
}

fn frame<T: Serialize>(
    device: &Device,
    method: impl Serialize,
    phone: Option<&str>,
    generation: Option<Option<&str>>,
    data: Option<T>,
) -> Result<Value> {
    serde_json::to_value(PcFrame {
        method,
        home: &device.grant.home,
        secret: &device.grant.secret,
        phone,
        generation,
        data,
    })
    .map_err(|_| Error::Content)
}

fn scan(qr: &str) -> Result<(Address, String)> {
    let text = qr
        .strip_prefix(protocol::QR)
        .filter(|s| s.len() <= 1024)
        .ok_or(Error::Invalid)?;
    let protocol::PairInvitation { address, code } =
        serde_json::from_str(text).map_err(|_| Error::Invalid)?;
    if !address.valid() || !hex(&code, 64) {
        return Err(Error::Invalid);
    }
    Ok((address, code))
}

fn pair(
    s: &mut Settings<'_, '_, '_>,
    qr: &str,
    preview: bool,
    lan: bool,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let Ok((address, code)) = scan(qr) else {
        return Ok(fail("PC_QR"));
    };
    if address.home == s.home {
        return Ok(fail("PC_IDENTITY"));
    }
    let existing = load(s)?.remove(&address.home);
    if existing
        .as_ref()
        .is_some_and(|d| d.address.pin != address.pin)
    {
        return Ok(fail("PC_IDENTITY"));
    }
    if preview {
        return Ok(ok(json!(super::reply::PairingCheck {
            check: code[..8].into(),
            home: address.home,
        })));
    }
    let saved = existing.is_some();
    let mut device = Device {
        relay: existing.as_ref().and_then(|d| d.relay.clone()),
        grant: match existing {
            Some(d) => d.grant,
            None => vps::Grant::issue(&address.home)?,
        },
        address,
    };
    if let Some(permission) = device.permission(lan) {
        return Ok(permission);
    }
    if !saved {
        device.persist(s)?;
    }
    if saved {
        let request = frame(&device, PcMethod::Inspect, None, None, None::<()>)?;
        let check = device.route(s, &request, cancel)?;
        if check["status"] == "ok" {
            return Ok(ok(json!(device.public())));
        }
        if check["code"] != "AUTH" {
            return Ok(check);
        }
    }
    let request = frame(
        &device,
        PcMethod::Pair,
        None,
        None,
        Some(protocol::PairCode { code }),
    )?;
    let result = match device.route(s, &request, cancel) {
        Err(Error::Unconfirmed) => {
            let request = frame(&device, PcMethod::Inspect, None, None, Some(()))?;
            // Once a registration might have reached the host, a network
            // failure during inspection is not proof that it was refused.
            return match device.route(s, &request, cancel) {
                Ok(check) if check["status"] == "ok" => Ok(ok(json!(device.public()))),
                Ok(check) if check["code"] == "AUTH" => Ok(fail("PC_EXPIRED")),
                Ok(check) => Ok(check),
                Err(Error::Unconfirmed) => Ok(fail("PC_OFFLINE")),
                Err(e) => Err(e),
            };
        }
        other => other?,
    };
    if result["status"] == "ok" {
        return Ok(ok(json!(device.public())));
    }
    // A definite refusal did not install the key. Keep an uncertain entry
    // visible so reopening it inspects the same key rather than re-enrolling.
    if !saved
        && matches!(
            result["code"].as_str(),
            Some("EXPIRED" | "PC_IDENTITY" | "PC_OFFLINE")
        )
    {
        forget(s, &device)?;
    }
    if result["code"] == "EXPIRED" {
        return Ok(fail("PC_EXPIRED"));
    }
    Ok(result)
}
fn forget(s: &mut Settings<'_, '_, '_>, device: &Device) -> Result<()> {
    let mut devices = load(s)?;
    devices.remove(&device.grant.home).ok_or(Error::Stale)?;
    store(s, &devices)
}
pub(super) enum Operation {
    Control(PcAction),
    Host(HostCall),
}

pub(super) fn request(
    s: &mut Settings<'_, '_, '_>,
    route: DeviceRoute,
    lan: bool,
    op: Operation,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    use Operation::*;
    use PcAction::*;
    match &op {
        Control(Preview { qr }) => return pair(s, qr, true, lan, cancel),
        Control(Pair { qr }) => return pair(s, qr, false, lan, cancel),
        _ => {}
    }
    let mut device = selected(s, &route)?;
    let revoke = matches!(
        op,
        Host(HostCall {
            method: Method::Revoke,
            ..
        })
    );
    if (matches!(op, Control(Forget)) || revoke) && device.relay.is_some() {
        return Ok(fail("RELAY_IN_USE"));
    }
    if matches!(op, Control(Forget)) {
        forget(s, &device)?;
        return Ok(ok(Value::Null));
    }
    if let Some(permission) = device.permission(lan) {
        return Ok(permission);
    }
    let seen = route.seen.unwrap_or_default();
    let inspect = matches!(
        op,
        Host(HostCall {
            method: Method::Inspect,
            ..
        })
    );
    if !inspect && (seen.home != device.grant.home || !seen.authorized || seen.generation.is_none())
    {
        return Ok(fail("AUTH"));
    }
    let generation = &seen.generation;
    let (method, data, read, tools) = match op {
        Control(Relay { input }) => {
            if seen.relayed != Some(false) {
                return Ok(fail("RELAYED"));
            }
            return relay::change(
                s,
                &mut device,
                generation.as_deref().ok_or(Error::Denied)?,
                input,
                cancel,
            );
        }
        Control(Jobs { input }) => {
            return jobs::manage(
                s,
                &mut device,
                generation.as_deref().ok_or(Error::Denied)?,
                input,
                cancel,
            );
        }
        Control(Check) => {
            let request = frame(&device, PcMethod::Inspect, Some(s.home), None, None::<()>)?;
            return relay::through(s, &device, &request, cancel)?.response();
        }
        Control(input) => {
            let request = match input {
                Approvals => web::Request::Approvals(web::Empty {}),
                Decide { input } => web::Request::Decide(input),
                Stop { input } => web::Request::Stop(input),
                _ => return Err(Error::Invalid),
            };
            let read = matches!(request, web::Request::Approvals(_));
            (
                serde_json::to_value(PcMethod::Review).map_err(|_| Error::Content)?,
                json!(request),
                read,
                None,
            )
        }
        Host(HostCall {
            method,
            data,
            read,
            tools,
            ..
        }) => {
            if !matches!(method, Method::Inspect | Method::Request | Method::Revoke)
                && method.setting().is_none()
            {
                return Err(Error::Denied);
            }
            (json!(method), data, read, tools)
        }
    };
    let frame = frame(
        &device,
        method,
        None,
        Some(generation.as_deref()),
        Some(data),
    )?;
    let mut reply = match device.route(s, &frame, cancel) {
        Err(Error::Unconfirmed) if read => match device.route(s, &frame, cancel) {
            Err(Error::Unconfirmed) => return Ok(fail("PC_OFFLINE")),
            other => other?,
        },
        Err(Error::Unconfirmed) => return Ok(fail("UNCONFIRMED")),
        other => other?,
    };
    if reply["status"] == "ok" {
        if revoke {
            forget(s, &device)?;
        } else if inspect {
            let details =
                serde_json::from_value(reply["value"].take()).map_err(|_| Error::Content)?;
            let panel = HostPanel::desktop(details, &device.grant.home, device.relay.is_some())?;
            reply["value"] = json!(panel);
        } else if let Some(list) = tools {
            list.project(&mut reply["value"])?;
        }
    }
    Ok(reply)
}
