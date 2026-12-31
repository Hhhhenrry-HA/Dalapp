//! Never replay an unconfirmed message. Keep only its id in the login's
//! encrypted Android vault slot, until a receipt or explicit dismissal.
use super::*;

#[derive(Serialize, Deserialize)]
struct Login {
    address: Address,
    assistant: String,
    secret: String,
    pending: Option<String>,
    joined: bool,
}

type Guests = BTreeMap<String, Login>;

fn list(book: &Guests) -> Value {
    let rows: Vec<_> = book
        .iter()
        .map(|(id, item)| {
            json!({"id":id,"home":item.address.home,
        "assistant":item.assistant,"pending":item.pending.is_some(),"joined":item.joined})
        })
        .collect();
    json!({"status":"ok","clients":rows})
}

pub(super) fn command(
    env: &mut JNIEnv,
    vault: &JObject,
    home: &str,
    method: &str,
    req: &Value,
) -> Result<Value> {
    let key = format!("phone-guest:{home}");
    let mut book: Guests = read(env, vault, &key)?;
    if method == "clients" {
        return Ok(list(&book));
    }
    let mut input = json!({});
    let joining = method == "join";
    let id = if joining {
        let letter = field(req, "letter")?;
        if letter.len() > 4096 {
            return Err(Error::Invalid);
        }
        input = serde_json::from_str(letter).map_err(|_| Error::Invalid)?;
        let address: Address =
            serde_json::from_value(input["address"].clone()).map_err(|_| Error::Invalid)?;
        let assistant = field(&input, "assistant")?;
        let code = field(&input, "code")?;
        if !address.valid() || address.home == home || !hex(assistant, 32) || !hex(code, 64) {
            return Err(Error::Invalid);
        }
        let id = crate::fingerprint(&format!("{}:{home}:{code}:{}", address.home, address.pin))
            [..32]
            .to_owned();
        if !book.contains_key(&id) {
            if book.len() >= 32 {
                return Err(Error::Budget);
            }
            book.insert(
                id.clone(),
                Login {
                    address,
                    assistant: assistant.into(),
                    secret: random()?,
                    pending: None,
                    joined: false,
                },
            );
            save(env, vault, &key, &book)?;
        }
        id
    } else {
        field(req, "id")?.to_owned()
    };
    if method == "forget_visit" {
        book.remove(&id).ok_or(Error::Missing)?;
        save(env, vault, &key, &book)?;
        return Ok(list(&book));
    }
    let access = book.get_mut(&id).ok_or(Error::Missing)?;
    if method == "dismiss" {
        access.pending = None;
        save(env, vault, &key, &book)?;
        return Ok(list(&book));
    }
    if method == "send" {
        if access.pending.is_some() {
            return Err(Error::Unconfirmed);
        }
        let nonce = random()?[..32].to_owned();
        let text = field(req, "text")?;
        if text.trim().is_empty() || text.len() > 64 * 1024 {
            return Err(Error::Invalid);
        }
        input = json!({"op":"send","request":nonce,"selection":req["selection"],"history":req["history"],
            "policy":req["policy"],"text":text});
        access.pending = Some(nonce);
        save(env, vault, &key, &book)?;
    } else if method == "visit" {
        input = json!({"op":"dialog","after":req["after"]});
    } else if method == "receipt" {
        input = json!({"op":"lookup","request":access.pending.as_ref().ok_or(Error::Missing)?});
    } else if !joining {
        return Err(Error::Invalid);
    }
    let access = book.get_mut(&id).ok_or(Error::Missing)?;
    input["assistant"] = json!(access.assistant);
    let remote = access.address.home.clone();
    let frame = json!({"home":remote,"phone":home,"secret":access.secret,"visitor":id,
        "method":if joining{"join"}else{"visit"},"data":input});
    let result = wire::client::exchange(&mut access.address, &remote, &frame, &|| false);
    let reply = match result {
        Ok(v) => v,
        Err(_) if method == "send" => return Err(Error::Unconfirmed),
        Err(e) => return Err(e),
    };
    let status = match reply["status"].as_str() {
        Some("ok") if reply["visitor"] == id => {
            if matches!(method, "send" | "receipt") {
                access.pending = None;
            }
            access.joined = true;
            "ok"
        }
        _ => match reply["code"].as_str() {
            Some("PC_OFFLINE") => "offline",
            Some("busy") => "busy",
            Some("stale") => "stale",
            Some("denied" | "AUTH") => "denied",
            _ if method == "send" => return Err(Error::Unconfirmed),
            _ => "missing",
        },
    };
    if method == "send" && status != "ok" {
        access.pending = None;
    }
    if joining && status == "denied" && !access.joined {
        book.remove(&id);
    }
    save(env, vault, &key, &book)?;
    if status != "ok" {
        return Ok(json!({"status":status}));
    }
    let mut value = list(&book);
    if method == "visit" {
        value["page"] = reply["value"].clone();
    }
    Ok(value)
}
