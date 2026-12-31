use super::super::peers;
use super::*;

pub(super) fn manage(
    s: &mut Settings<'_, '_, '_>,
    device: &mut Device,
    req: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let generation = &req["seen"]["generation"];
    let data = &req["data"];
    let call = |s: &mut Settings<'_, '_, '_>, device: &mut Device, method: &str, data: Value| {
        let frame = json!({"method":method,"home":device.grant.home,"secret":device.grant.secret,"generation":generation,"data":data});
        device.route(s, &frame, cancel)
    };
    let op = field(data, "op")?;
    if op == "list" {
        return call(s, device, "job_links", Value::Null);
    }
    let id = if op == "remove" {
        let id = field(data, "id")?;
        if !hex(id, 32) {
            return Err(Error::Invalid);
        }
        id.to_owned()
    } else {
        peers::id()?
    };
    let account = s
        .accounts
        .get(field(data, "account")?)
        .filter(|v| v.verified(&v.id()) && data["pin"] == v.pin)
        .cloned()
        .ok_or(Error::Denied)?;
    let home = &account.management.as_ref().ok_or(Error::Denied)?.home;
    if !hex(home, 32) {
        return Err(Error::Denied);
    }
    let manager = |s: &Settings<'_, '_, '_>, method: &str, body: Value| {
        relay::manager(s, &account, method, body, cancel)
    };
    if op == "contacts" {
        let mut people = Vec::new();
        let mut after = String::new();
        loop {
            let (reply, _) = manager(
                s,
                "request",
                json!({"action":"contacts","after":after,"limit":40}),
            )?;
            if reply["status"] != "ok" {
                return Ok(reply);
            }
            let batch = reply["value"].as_array().ok_or(Error::Content)?;
            people.extend(batch.iter().cloned());
            if batch.len() < 40 {
                break;
            }
            after = field(&batch[39]["target"], "assistant")?.into();
        }
        return Ok(ok(Value::Array(people)));
    }
    if op == "remove" {
        if data["server"] != *home {
            return Err(Error::Stale);
        }
        let (reply, _) = manager(s, "family", json!({"op":"remove","id":id}))?;
        if reply["status"] != "ok" {
            return Ok(reply);
        }
        return call(s, device, "job_remove", json!({"id":id}));
    }
    if op != "link" || data["target"]["home"] != *home {
        return Err(Error::Invalid);
    }
    let proof = call(s, device, "job_key", json!({"id":id}))?;
    if proof["status"] != "ok" {
        return Ok(proof);
    }
    let guest = json!({"op":"link","target":data["target"],"name":data["name"],"key":proof["value"]["key"],"send":false,"id":id});
    let (reply, server_key) = manager(s, "family", guest)?;
    if reply["status"] != "ok" {
        return Ok(reply);
    }
    let endpoint = json!({"host":account.host.trim_matches(['[',']']),"port":account.port,"user":account.user,
        "server":home,"key":server_key});
    let input = json!({"id":id,"sender":data["sender"],"title":data["title"],"endpoint":endpoint});
    let result = call(s, device, "job_add", input)?;
    if result["status"] != "ok" {
        let (undo, _) = manager(s, "family", json!({"op":"remove","id":id}))?;
        if undo["status"] != "ok" {
            return Ok(undo);
        }
    }
    Ok(result)
}
