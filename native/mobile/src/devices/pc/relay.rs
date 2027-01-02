//! The phone already holds an SSH account and an independent VPS owner
//! grant. Keep only their locators in the PC entry. Never forward either.
use super::super::{Account, ssh::{self, Pipe}};
use super::*;
use dalapp_resident::{
    desktop_link::{RelayKey, RelaySetup, SshEndpoint},
    management::RelayEdit,
};

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Route {
    account: String,
    pin: String,
    home: String,
    port: u16,
}

fn account(s: &Settings<'_, '_, '_>, route: &Route) -> Result<Account> {
    s.accounts
        .get(&route.account)
        .filter(|a| {
            a.verified(&route.account)
                && a.pin == route.pin
                && a.management.as_ref().is_some_and(|g| g.home == route.home)
        })
        .cloned()
        .ok_or(Error::Denied)
}

#[derive(Serialize)]
struct ManagerInspect<'a> {
    method: Method,
    secret: &'a str,
}

#[derive(Serialize)]
struct ManagerRequest<'a> {
    method: Method,
    secret: &'a str,
    home: &'a str,
    data: Value,
    slot: Option<String>,
    generation: Option<String>,
    switch: Option<String>,
}

#[derive(Deserialize)]
struct ManagerView {
    authorized: bool,
    home: String,
    pending: bool,
    slot: Option<String>,
    generation: Option<String>,
    switch: Option<String>,
}

pub(super) fn manager(
    s: &mut Settings<'_, '_, '_>,
    a: &Account,
    method: Method,
    data: Value,
    cancel: &dyn Fn() -> bool,
) -> Result<(Value, String)> {
    let g = a.management.as_ref().ok_or(Error::Denied)?;
    let mut send = |body: Value, read: bool| -> Result<(Value, String)> {
        let mut public = String::new();
        let delivery = ssh::deliver(
            &mut None,
            || {
                let (pipe, status) = Pipe::manager(s, a, cancel)?;
                if status["status"] == "connected" {
                    public = field(&status, "server_key")?.to_owned();
                }
                Ok((pipe, status))
            },
            &body,
            dalapp_resident::management::owner_frame_limit(),
            cancel,
        );
        Ok((delivery.finish(read)?, public))
    };
    let (mut reply, _) = send(
        serde_json::to_value(ManagerInspect {
            method: Method::Inspect,
            secret: &g.secret,
        })
        .map_err(|_| Error::Content)?,
        true,
    )?;
    if reply["status"] != "ok" {
        return Ok((reply, String::new()));
    }
    let v: ManagerView =
        serde_json::from_value(reply["value"].take()).map_err(|_| Error::Denied)?;
    if !v.authorized || v.home != g.home || v.pending {
        return Err(Error::Denied);
    }
    send(
        serde_json::to_value(ManagerRequest {
            method,
            secret: &g.secret,
            home: &g.home,
            data,
            slot: v.slot,
            generation: v.generation,
            switch: v.switch,
        })
        .map_err(|_| Error::Content)?,
        method == Method::Request,
    )
}

pub(super) fn through(
    s: &Settings<'_, '_, '_>,
    device: &Device,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Delivery> {
    let r = device.relay.as_ref().ok_or(Error::Missing)?;
    let a = account(s, r)?;
    let (pipe, status) = match Pipe::tunnel(&s.devices.0.network, &a, r.port, cancel) {
        Err(Error::Io(_) | Error::Unconfirmed) => return Ok(Delivery::Before(fail("PC_OFFLINE"))),
        result => result?,
    };
    if status["status"] != "connected" {
        return Ok(Delivery::Before(status));
    }
    match transport::through(pipe, &device.address, frame, cancel) {
        Err(Error::Io(_)) => Ok(Delivery::Before(fail("PC_OFFLINE"))),
        other => other,
    }
}

fn direct(
    s: &Settings<'_, '_, '_>,
    device: &mut Device,
    generation: &str,
    method: PcMethod,
    data: impl Serialize,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let frame = frame(
        device,
        method,
        Some(s.home),
        Some(Some(generation)),
        Some(data),
    )?;
    match transport::deliver(device, &frame, cancel)? {
        Delivery::Before(reply) if reply["code"] == "PC_OFFLINE" => Ok(fail("RELAYED")),
        delivery => delivery.response(),
    }
}

fn remove(
    s: &mut Settings<'_, '_, '_>,
    device: &mut Device,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    if let Some(r) = &device.relay {
        let a = account(s, r)?;
        let (reply, _) = manager(
            s,
            &a,
            Method::Relay,
            serde_json::to_value(RelayEdit::Remove {
                desktop: &device.grant.home,
            })
            .map_err(|_| Error::Content)?,
            cancel,
        )?;
        if reply["status"] != "ok" {
            return Ok(reply);
        }
        device.relay = None;
        device.persist(s)?;
    }
    Ok(ok(Value::Null))
}

pub(super) fn change(
    s: &mut Settings<'_, '_, '_>,
    device: &mut Device,
    generation: &str,
    input: PcRelay,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let PcRelay::On { account: id, pin } = input else {
        let response = direct(s, device, generation, PcMethod::RelayOff, (), cancel)?;
        if response["status"] != "ok" {
            return Ok(response);
        }
        return remove(s, device, cancel);
    };
    if device.relay.is_some() {
        return Err(Error::Conflict);
    }
    let a = s.account(&id, &pin)?.clone();
    let server = &a.management.as_ref().ok_or(Error::Denied)?.home;
    if !hex(server, 32) {
        return Err(Error::Denied);
    }
    if !a.member_login() {
        return Ok(fail("MEMBER_LOGIN_REQUIRED"));
    }
    let mut proof = direct(s, device, generation, PcMethod::RelayKey, (), cancel)?;
    if proof["status"] != "ok" {
        return Ok(proof);
    }
    let RelayKey { key } =
        serde_json::from_value(proof["value"].take()).map_err(|_| Error::Content)?;
    let seed = dalapp_kernel::Credential::issue()?;
    let raw = [seed.key_bytes()[0], seed.key_bytes()[1]];
    let port = 49152 + (u16::from_le_bytes(raw) % 16384);
    device.relay = Some(Route {
        account: id,
        pin: a.pin.clone(),
        home: server.clone(),
        port,
    });
    // Persist first, so a lost SSH reply can be cleaned up on the direct route.
    device.persist(s)?;
    let (reply, host_key) = manager(
        s,
        &a,
        Method::Relay,
        serde_json::to_value(RelayEdit::Add {
            desktop: &device.grant.home,
            port,
            key: &key,
        })
        .map_err(|_| Error::Content)?,
        cancel,
    )?;
    if reply["status"] != "ok" {
        return Ok(reply);
    }
    let setup = RelaySetup {
        listen: port,
        endpoint: SshEndpoint {
            host: a.host.trim_matches(['[', ']']).into(),
            port: a.port,
            user: a.user.clone(),
            key: host_key,
            server: server.clone(),
        },
    };
    let result = direct(s, device, generation, PcMethod::RelaySet, setup, cancel)?;
    if result["status"] != "ok" {
        let cleaned = remove(s, device, cancel)?;
        if cleaned["status"] != "ok" {
            return Ok(cleaned);
        }
    }
    Ok(result)
}
