//! Paired computers live in the phone vault, never in the SSH directory.
//! The collaboration book follows the home, not an IP or a display name.
mod jobs;
mod relay;
mod transport;
use super::{Settings, field, load_bytes, local, save, vps};
use dalapp_kernel::{Error, Result};
use dalapp_resident::{
    Intent,
    desktop_link::{self as protocol, Address, hex},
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
    fn public(&self) -> Value {
        json!({"windows":true,"id":self.grant.home,"pin":self.address.pin})
    }
    pub(super) fn permission(&self, req: &Value) -> Option<Value> {
        if req["lan"] == true {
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
        let old = self.address.addresses.clone();
        let mut body = frame.clone();
        body["phone"] = json!(s.home);
        let mut response = transport::exchange(self, &body, cancel)?;
        // PC_OFFLINE is returned only before any request byte is written.
        if response["code"] == "PC_OFFLINE" && self.relay.is_some() {
            response = relay::through(s, self, &body, cancel)?;
        }
        if frame["method"] == "inspect" && response["status"] == "ok" {
            response["value"]["relay_saved"] = json!(self.relay.is_some());
        }
        if response["status"] == "ok" && old != self.address.addresses {
            self.persist(s).map_err(|_| Error::Unconfirmed)?;
        }
        Ok(response)
    }
}
pub(super) fn list(s: &mut Settings<'_, '_, '_>) -> Result<Vec<Value>> {
    Ok(load(s)?.values().map(Device::public).collect())
}
pub(super) fn selected(s: &mut Settings<'_, '_, '_>, req: &Value) -> Result<Device> {
    load(s)?
        .remove(field(req, "account")?)
        .filter(|pc| {
            req["pin"] == pc.address.pin
                && req["account"] == pc.grant.home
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
fn scan(data: &Value) -> Result<(Address, String)> {
    let text = field(data, "qr")?
        .strip_prefix(protocol::QR)
        .filter(|s| s.len() <= 1024)
        .ok_or(Error::Invalid)?;
    let mut input: Value = serde_json::from_str(text).map_err(|_| Error::Invalid)?;
    let address: Address =
        serde_json::from_value(input["address"].take()).map_err(|_| Error::Invalid)?;
    let code = field(&input, "code")?;
    if !address.valid() || !hex(code, 64) {
        return Err(Error::Invalid);
    }
    Ok((address, code.into()))
}

fn pair(s: &mut Settings<'_, '_, '_>, req: &Value, cancel: &dyn Fn() -> bool) -> Result<Value> {
    let Ok((address, code)) = scan(&req["data"]) else {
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
    if req["method"] == "pc_preview" {
        return Ok(ok(json!({"check":&code[..8],"home":address.home})));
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
    if let Some(permission) = device.permission(req) {
        return Ok(permission);
    }
    if !saved {
        device.persist(s)?;
    }
    let mut frame =
        json!({"method":"inspect","home":device.grant.home,"secret":device.grant.secret});
    if saved {
        let check = device.route(s, &frame, cancel)?;
        if check["status"] == "ok" {
            return Ok(ok(device.public()));
        }
        if check["code"] != "AUTH" {
            return Ok(check);
        }
    }
    frame["method"] = json!("pair");
    frame["data"] = json!({"code":code});
    let result = match device.route(s, &frame, cancel) {
        Err(Error::Unconfirmed) => {
            frame["method"] = json!("inspect");
            frame["data"] = Value::Null;
            // Once a registration might have reached the host, a network
            // failure during inspection is not proof that it was refused.
            return match device.route(s, &frame, cancel) {
                Ok(check) if check["status"] == "ok" => Ok(ok(device.public())),
                Ok(check) if check["code"] == "AUTH" => Ok(fail("PC_EXPIRED")),
                Ok(check) => Ok(check),
                Err(Error::Unconfirmed) => Ok(fail("PC_OFFLINE")),
                Err(e) => Err(e),
            };
        }
        other => other?,
    };
    if result["status"] == "ok" {
        return Ok(ok(device.public()));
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
pub(super) fn request(
    s: &mut Settings<'_, '_, '_>,
    req: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let method = field(req, "method")?;
    if matches!(method, "pc_preview" | "pc_pair") {
        return pair(s, req, cancel);
    }
    let mut device = selected(s, req)?;
    if matches!(method, "pc_forget" | "revoke") && device.relay.is_some() {
        return Ok(fail("RELAY_IN_USE"));
    }
    if method == "pc_forget" {
        forget(s, &device)?;
        return Ok(ok(Value::Null));
    }
    if let Some(permission) = device.permission(req) {
        return Ok(permission);
    }
    let seen = &req["seen"];
    if method != "inspect"
        && (seen["home"] != device.grant.home
            || seen["authorized"] != true
            || !seen["generation"].is_string())
    {
        return Ok(fail("AUTH"));
    }
    if method == "pc_relay" {
        return relay::change(s, &mut device, req, cancel);
    }
    if method == "pc_jobs" {
        return jobs::manage(s, &mut device, req, cancel);
    }
    if method == "pc_check" {
        let frame = json!({"method":"inspect","home":device.grant.home,"secret":device.grant.secret,"phone":s.home});
        return relay::through(s, &device, &frame, cancel);
    }
    let read = match method {
        "inspect" => true,
        "request" => serde_json::from_value::<Intent>(req["data"].clone())
            .map_err(|_| Error::Invalid)?
            .phone_read()
            .ok_or(Error::Denied)?,
        "review" => matches!(
            req["data"]["op"].as_str(),
            Some("approvals" | "review_bytes")
        ),
        "configure-service" | "remove-service" | "configure-resource" | "remove-resource"
        | "revoke" => false,
        _ => return Err(Error::Denied),
    };
    let frame = json!({"method":method,"home":device.grant.home,"secret":device.grant.secret,"generation":seen["generation"],"data":req["data"]});
    let reply = match device.route(s, &frame, cancel) {
        Err(Error::Unconfirmed) if read => match device.route(s, &frame, cancel) {
            Err(Error::Unconfirmed) => return Ok(fail("PC_OFFLINE")),
            other => other?,
        },
        Err(Error::Unconfirmed) => return Ok(fail("UNCONFIRMED")),
        other => other?,
    };
    if reply["status"] == "ok" && method == "revoke" {
        forget(s, &device)?
    }
    Ok(reply)
}
