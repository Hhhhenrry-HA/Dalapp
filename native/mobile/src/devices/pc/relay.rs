//! The phone already holds an SSH account and an independent VPS owner
//! grant. Keep only their locators in the PC entry. Never forward either.
use super::super::{Account, ssh::Pipe};
use super::*;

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

pub(super) fn manager(
    s: &Settings<'_, '_, '_>,
    a: &Account,
    method: &str,
    data: Value,
    cancel: &dyn Fn() -> bool,
) -> Result<(Value, String)> {
    let g = a.management.as_ref().ok_or(Error::Denied)?;
    let send = |body: Value| -> Result<(Value, String)> {
        let (mut pipe, reply) = Pipe::manager(&s.devices.0.network, a, cancel)?;
        if reply["status"] != "connected" {
            return Ok((reply, String::new()));
        }
        let public = field(&reply, "serverKey")?.to_owned();
        Ok((pipe.request(&body, cancel)?, public))
    };
    let (reply, _) = send(json!({"method":"inspect","secret":g.secret}))?;
    if reply["status"] != "ok" {
        return Ok((reply, String::new()));
    }
    let v = &reply["value"];
    if v["authorized"] != true || v["home"] != g.home || v["pending"] != false {
        return Err(Error::Denied);
    }
    send(
        json!({"method":method,"secret":g.secret,"home":g.home,"data":data,
        "slot":v["slot"],"generation":v["generation"],"switch":v["switch"]}),
    )
}

pub(super) fn through(
    s: &Settings<'_, '_, '_>,
    device: &Device,
    frame: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let r = device.relay.as_ref().ok_or(Error::Missing)?;
    let a = account(s, r)?;
    let (pipe, status) = Pipe::tunnel(&s.devices.0.network, &a, r.port, cancel)?;
    if status["status"] != "connected" {
        return Ok(status);
    }
    match transport::through(pipe, &device.address, frame, cancel) {
        Err(Error::Io(_)) => Ok(fail("PC_OFFLINE")),
        other => other,
    }
}

fn direct(
    s: &Settings<'_, '_, '_>,
    device: &mut Device,
    generation: &Value,
    method: &str,
    data: Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let frame = json!({"method":method,"phone":s.home,"secret":device.grant.secret,"home":device.grant.home,"generation":generation,"data":data});
    let reply = transport::exchange(device, &frame, cancel)?;
    if reply["code"] == "PC_OFFLINE" {
        return Ok(fail("RELAYED"));
    }
    Ok(reply)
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
            "relay",
            json!({"op":"remove","desktop":device.grant.home}),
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
    req: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let generation = &req["seen"]["generation"];
    let data = &req["data"];
    if req["seen"]["relayed"] != false {
        return Ok(fail("RELAYED"));
    }
    if data["op"] == "off" {
        let response = direct(s, device, generation, "relay_off", Value::Null, cancel)?;
        if response["status"] != "ok" {
            return Ok(response);
        }
        return remove(s, device, cancel);
    }
    if data["op"] != "on" || device.relay.is_some() {
        return Err(Error::Conflict);
    }
    let proof = direct(s, device, generation, "relay_key", Value::Null, cancel)?;
    if proof["status"] != "ok" {
        return Ok(proof);
    }
    let key = field(&proof["value"], "key")?;
    let id = field(data, "account")?;
    let a = s
        .accounts
        .get(id)
        .filter(|a| a.verified(id) && data["pin"] == a.pin)
        .cloned()
        .ok_or(Error::Denied)?;
    let server = &a.management.as_ref().ok_or(Error::Denied)?.home;
    if !hex(server, 32) {
        return Err(Error::Denied);
    }
    let seed = dalapp_kernel::Credential::issue()?;
    let raw = [seed.key_bytes()[0], seed.key_bytes()[1]];
    let port = 49152 + (u16::from_le_bytes(raw) % 16384);
    device.relay = Some(Route {
        account: id.into(),
        pin: a.pin.clone(),
        home: server.clone(),
        port,
    });
    // Persist first, so a lost SSH reply can be cleaned up on the direct route.
    device.persist(s)?;
    let (reply, host_key) = manager(
        s,
        &a,
        "relay",
        json!({"op":"add","desktop":device.grant.home,"port":port,"key":key}),
        cancel,
    )?;
    if reply["status"] != "ok" {
        return Ok(reply);
    }
    let setup = json!({"host":a.host.trim_matches(['[',']']),"port":a.port,"user":a.user,"key":host_key,"listen":port,"server":server});
    let result = direct(s, device, generation, "relay_set", setup, cancel)?;
    if result["status"] != "ok" {
        let cleaned = remove(s, device, cancel)?;
        if cleaned["status"] != "ok" {
            return Ok(cleaned);
        }
    }
    Ok(result)
}
