//! Invitation letter and signed-in member are different things. Only the
//! owner's explicit confirmation may install the public key on the host.
use super::*;
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use std::time::Duration;

fn encode(value: &Value) -> String {
    URL_SAFE_NO_PAD.encode(value.to_string())
}
fn parse(value: &Value) -> Result<Value> {
    let text = value.as_str().ok_or(Error::Invalid)?.trim();
    if text.len() > 8192 {
        return Err(Error::Invalid);
    }
    serde_json::from_slice(&URL_SAFE_NO_PAD.decode(text).map_err(|_| Error::Invalid)?)
        .map_err(|_| Error::Invalid)
}

fn code(data: &Value) -> String {
    crate::fingerprint(&data.to_string())[..16]
        .as_bytes()
        .chunks(4)
        .map(|p| String::from_utf8_lossy(p).to_uppercase())
        .collect::<Vec<_>>()
        .join(" ")
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, editor: &mut Editor, data: &Value) -> Flow {
    let Destination::Ssh(account) = &link.destination else {
        return Err(Error::Denied.into());
    };
    // Only a transport endpoint belongs in an invitation. Never share a
    // local account label, workspace path or credential availability.
    let mut public = Account::new("", &account.host, account.port, &account.user)?.public();
    public["pin"] = json!(account.pin);
    match field(data, "op")? {
        "members" => link.route("family", &json!({"op":"list"}), true),
        "remove" => link.route("family", &json!({"op":"remove","id":data["id"]}), false),
        "invite" => {
            let challenge = json!({"id":id()?,"home":link.grant().home,"account":public,
                "generation":link.seen["generation"],"target":data["target"],"name":field(data,"name")?,
                "send":data["send"]==true});
            if challenge["target"]["home"] != link.grant().home {
                return Err(Error::Stale.into());
            }
            editor.invite = Some(Invite {
                expires: Instant::now() + Duration::from_secs(120),
                challenge: challenge.clone(),
            });
            Ok(json!(encode(&challenge)))
        }
        "accept" | "inspect_reply" => {
            let reply = parse(&data["reply"])?;
            let pending = editor.invite.as_ref().ok_or_else(|| issue("EXPIRED"))?;
            let mut request = pending.challenge.clone();
            if pending.expires <= Instant::now()
                || reply["challenge"] != request
                || request["home"] != link.grant().home
                || request["account"] != public
                || request["generation"] != link.seen["generation"]
            {
                return Err(issue("EXPIRED"));
            }
            let hash = crate::fingerprint(&reply.to_string());
            if data["op"] == "inspect_reply" {
                return Ok(json!({"code":code(&reply),"hash":hash,"name":reply["name"]}));
            }
            if data["hash"] != hash {
                return Err(Error::Stale.into());
            }
            request["op"] = json!("accept");
            request["name"] = reply["name"].clone();
            request["key"] = reply["key"].clone();
            editor.invite = None;
            link.route("family", &request, false)
        }
        _ => Err(Error::Invalid.into()),
    }
}

#[derive(Serialize, Deserialize)]
struct Guest {
    account: Account,
    reply: Value,
    pending: Option<String>,
}
type Guests = BTreeMap<String, Guest>;

fn keypair(s: &mut Settings<'_, '_, '_>) -> Result<Value> {
    let result = s.env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let value = env.call_method(s.vault, "memberKey", "()[B", &[])?.l()?;
        env.convert_byte_array(jni::objects::JByteArray::from(value))
    });
    if s.env.exception_check().unwrap_or(true) {
        let _ = s.env.exception_clear();
        return Err(Error::Storage);
    }
    serde_json::from_slice(&result.map_err(|_| Error::Storage)?).map_err(|_| Error::Storage)
}

fn profile(guest: &Guest) -> Value {
    let reply = &guest.reply;
    json!({"invite":reply["challenge"],"reply":encode(reply),"code":code(reply),
        "name":reply["name"],"pending":guest.pending})
}

fn store(s: &mut Settings<'_, '_, '_>, key: &str, entries: &Guests) -> Result<()> {
    super::super::local(s.handle, s.home, |_| {
        super::super::save(s.env, s.vault, key, entries)
    })
}

pub(super) fn guest(s: &mut Settings<'_, '_, '_>, req: &Value, cancel: &dyn Fn() -> bool) -> Flow {
    let data = &req["data"];
    let slot = format!("members:{}", s.home);
    let mut entries: Guests = match super::super::load_bytes(s.env, s.vault, &slot)? {
        Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?,
        None => Guests::new(),
    };
    let op = field(data, "method")?;
    match op {
        "list" => {
            return Ok(
                json!({"guests":entries.values().map(profile).collect::<Vec<_>>(),
            "computers":pc::list(s)?, "hosts":s.accounts.values().filter_map(|a|{
                let mut value=a.public();
                value["server"]=json!(a.management.as_ref()?.home);
                Some(value)
            }).collect::<Vec<_>>()}),
            );
        }
        "preview" | "join" => {
            let invitation = parse(&data["token"])?;
            let endpoint = &invitation["account"];
            let token = field(&invitation, "id")?;
            let home = field(&invitation, "home")?;
            if field(&invitation, "name")?.trim().is_empty()
                || !invitation["send"].is_boolean()
                || home.len() != 32
                || !home.bytes().all(|b| b.is_ascii_hexdigit())
                || field(&invitation["target"], "assistant")?.trim().is_empty()
            {
                return Err(Error::Invalid.into());
            }
            let mut account = Account {
                profile: None,
                name: String::new(),
                root: String::new(),
                host: field(endpoint, "host")?.to_owned(),
                user: field(endpoint, "user")?.to_owned(),
                pin: field(endpoint, "pin")?.to_owned(),
                port: serde_json::from_value(endpoint["port"].clone())
                    .map_err(|_| Error::Invalid)?,
                password: String::new(),
                key: String::new(),
                management: None,
            };

            if token.len() != 32
                || !token.bytes().all(|c| c.is_ascii_hexdigit())
                || account.port == 0
                || account.public() != *endpoint
                || invitation["home"] != invitation["target"]["home"]
                || url::Host::parse(&account.host)
                    .map_or(true, |parsed| parsed.to_string() != account.host)
                || account.user.len() > 128
                || account.user.is_empty()
                || account
                    .user
                    .chars()
                    .any(|c| c.is_control() || c.is_whitespace() || c == '@')
            {
                return Err(Error::Invalid.into());
            }
            if op == "preview" {
                return Ok(invitation);
            }
            if entries.contains_key(token) {
                return Err(Error::Conflict.into());
            }
            let keys = keypair(s)?;
            account.key = field(&keys, "private")?.to_owned();
            if !account.verified(field(endpoint, "id")?) {
                return Err(Error::Invalid.into());
            }
            let reply = json!({"challenge":invitation,"key":field(&keys,"public")?,"name":field(data,"name")?});
            let entry = Guest {
                account,
                reply,
                pending: None,
            };
            let value = profile(&entry);
            entries.insert(token.to_owned(), entry);
            store(s, &slot, &entries)?;
            return Ok(value);
        }
        _ => {}
    }
    let token = field(data, "id")?;
    if op == "forget" {
        entries.remove(token).ok_or(Error::Missing)?;
        store(s, &slot, &entries)?;
        return Ok(Value::Null);
    }
    let member = entries.get_mut(token).ok_or(Error::Missing)?;
    if op == "dismiss" {
        if member.pending.as_deref() != Some(field(data, "request")?) {
            return Err(Error::Stale.into());
        }
        member.pending = None;
        store(s, &slot, &entries)?;
        return Ok(Value::Null);
    }
    let account = member.account.clone();
    if req["lan"] != true
        && let Some(permission) = local_permission(&account.host)
    {
        return Err(Fault(permission));
    }
    let mut frame = data["input"].clone();
    frame["home"] = member.reply["challenge"]["home"].clone();
    let write = match op {
        "read" => {
            frame["action"] = json!("peer_dialog");
            false
        }
        "receipt" => {
            let Some(request) = &member.pending else {
                return Ok(Value::Null);
            };
            frame = json!({"home":frame["home"],"action":"lookup","request":request});
            false
        }
        "send" => {
            if member.pending.is_some() {
                return Err(issue("RECEIPT"));
            }
            frame["action"] = json!("send");
            let request = id()?;
            frame["request"] = json!(request);
            member.pending = Some(request);
            store(s, &slot, &entries)?;
            true
        }
        _ => return Err(Error::Invalid.into()),
    };

    let mut waits = ssh::BACKOFF.into_iter();
    let reply = loop {
        let attempt = (|| -> Result<Value> {
            let (mut pipe, status) =
                Pipe::connect(&s.devices.0.network, &account, Some("pass"), cancel)?;
            if status["status"] != "connected" {
                return Ok(status);
            }
            pipe.request_bounded(&frame, cancel, 16 << 20)
        })();
        if !write
            && (matches!(&attempt, Err(Error::Io(_) | Error::Unconfirmed))
                || attempt
                    .as_ref()
                    .is_ok_and(|v| v["status"] == "connection" || v["code"] == "BUSY"))
            && let Some(delay) = waits.next()
        {
            ssh::pause(delay, cancel)?;
            continue;
        }
        break attempt?;
    };
    if reply["status"] != "ok" {
        if op == "receipt" && reply["code"] == "missing" {
            return Ok(json!({"pending":entries[token].pending}));
        }
        if write
            && (matches!(
                reply["code"].as_str(),
                Some("denied" | "invalid" | "missing" | "stale" | "busy" | "AUTH")
            ) || matches!(reply["status"].as_str(), Some("login" | "key" | "changed")))
        {
            entries.get_mut(token).ok_or(Error::Missing)?.pending = None;
            store(s, &slot, &entries)?;
        }
        return Err(Fault(reply));
    }
    if write || op == "receipt" {
        entries.get_mut(token).ok_or(Error::Missing)?.pending = None;
        store(s, &slot, &entries)?;
    }
    Ok(reply["value"].clone())
}
