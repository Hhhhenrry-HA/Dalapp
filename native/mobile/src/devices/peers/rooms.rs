//! Bind two real group rosters, never copy their members' identities.
//! Mirroring is silent; only an explicit mention on the recipient's home
//! can start work. Revision changes stop both directions.
use super::*;

fn channel(group: &Value) -> Value {
    json!({"home":group["home"],"room":group["id"],"revision":group["revision"],"after":0})
}

fn verify(link: &mut Link<'_, '_, '_, '_>, remote: bool, end: &Value) -> Flow {
    let group = link.call(remote, json!({"action":"group","room":end["room"]}))?;
    if group["home"] != end["home"] || group["revision"] != end["revision"] {
        return Err(issue("ROSTER"));
    }
    Ok(group)
}

// Read the same confirmed bindings as the composer, once for the whole
// directory. No network calls, SSH account details or mirrored roster table.
pub(super) fn local_counts(settings: &Settings<'_, '_, '_>) -> Result<Value> {
    let mut counts = serde_json::Map::new();
    for pair in settings
        .accounts
        .values()
        .filter_map(|account| account.management.as_ref())
        .flat_map(|grant| &grant.book.rooms)
        .filter(|pair| pair["direct"] == true && pair["phone"]["home"] == settings.home)
    {
        let room = pair["phone"]["room"].as_i64().ok_or(Error::Content)?;
        let members = pair["members"].as_array().ok_or(Error::Content)?;
        counts.insert(room.to_string(), json!(members.len()));
    }
    Ok(Value::Object(counts))
}

// Opening a local conversation does not require a live SSH session. Only
// return this room's owner binding; invited guests have no such account.
pub(super) fn local_link(settings: &mut Settings<'_, '_, '_>, data: &Value) -> Flow {
    let room = data["room"].as_i64().ok_or(Error::Invalid)?;
    let binding = settings.accounts.values().find_map(|account| {
        let grant = account.management.as_ref()?;
        let index = grant.book.rooms.iter().position(|pair| {
            pair["phone"]["home"] == settings.home && pair["phone"]["room"] == room
        })?;
        Some((account, index))
    });
    if let Some((account, index)) = binding {
        let grant = account.management.as_ref().ok_or(Error::Missing)?;
        let pair = &grant.book.rooms[index];
        if let Some(forget) = data.get("forget") {
            if *forget != pair["id"] {
                return Err(Error::Stale.into());
            }
            let mut saved = account.clone();
            saved
                .management
                .as_mut()
                .ok_or(Error::Missing)?
                .book
                .rooms
                .remove(index);
            vps::persist(settings, &saved)?;
            return Ok(Value::Null);
        }
        let mut host = account.public();
        host["server"] = json!(grant.home);
        return Ok(
            json!({"host":host, "id":pair["id"], "revision":pair["phone"]["revision"],
            "direct":pair["direct"]==true, "members":pair["members"], "pending":pair["dispatch"].is_object()}),
        );
    }
    Ok(Value::Null)
}

fn invite(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    let phone = link.call(false, json!({"action":"group","room":data["room"]}))?;
    if phone["revision"] != data["revision"] {
        return Err(issue("ROSTER"));
    }
    let home = link.grant().home.clone();
    let members = data["members"].as_array().ok_or(Error::Invalid)?;
    if members.is_empty() || members.iter().any(|target| target["home"] != home) {
        return Err(Error::Invalid.into());
    }
    let existing = link
        .book()
        .rooms
        .iter()
        .position(|r| r["phone"]["room"] == phone["id"]);
    if existing.is_none()
        && link
            .settings
            .accounts
            .values()
            .filter_map(|a| a.management.as_ref())
            .any(|g| {
                g.book
                    .rooms
                    .iter()
                    .any(|r| r["phone"]["room"] == phone["id"])
            })
    {
        return Err(issue("PAIRED"));
    }
    let mut pair = if let Some(pos) = existing {
        let current = link.book().rooms[pos].clone();
        if current["direct"] != true || current["id"] != data["id"] {
            return Err(issue("PAIRED"));
        }
        if current["dispatch"].is_object() {
            return Err(issue("ROOM_PENDING"));
        }
        current
    } else {
        if !data["id"].is_null() {
            return Err(Error::Stale.into());
        }
        json!({"direct":true})
    };
    let mut command =
        json!({"title":phone["title"],"announcement":phone["announcement"],"members":members});
    let server = if existing.is_some() {
        let current = link.call(
            true,
            json!({"action":"group","room":pair["server"]["room"]}),
        )?;
        if current["home"] != home {
            return Err(issue("ROSTER"));
        }
        if current["revision"] != pair["server"]["revision"] {
            // An earlier edit may have committed just before losing the response.
            let mut ids = members
                .iter()
                .map(|m| field(m, "assistant"))
                .collect::<Result<Vec<_>>>()?;
            ids.sort_unstable();
            if current["revision"].as_i64()
                != pair["server"]["revision"]
                    .as_i64()
                    .and_then(|v| v.checked_add(1))
                || current["members"] != json!(ids)
                || current["title"] != phone["title"]
                || current["announcement"] != phone["announcement"]
                || current["moderated"] != false
            {
                return Err(issue("ROSTER"));
            }
            current
        } else {
            command["action"] = json!("update_group");
            command["room"] = current["id"].clone();
            command["revision"] = current["revision"].clone();
            command["moderated"] = json!(false);
            link.call(true, command)?
        }
    } else {
        // A failed association can resume without another group on the VPS.
        let key = crate::fingerprint(
            &json!([phone["home"], phone["id"], phone["revision"], home, command]).to_string(),
        );
        command["action"] = json!("paired_group");
        command["request"] = json!(key);
        link.call(true, command)?
    };
    if server["home"] != home {
        return Err(issue("ROSTER"));
    }
    if existing.is_some()
        && pair["phone"]["revision"] == phone["revision"]
        && pair["server"]["revision"] == server["revision"]
    {
        return Ok(Value::Null);
    }
    let mut a = channel(&phone);
    let mut b = channel(&server);
    if existing.is_some() {
        a["after"] = pair["phone"]["after"].clone();
        b["after"] = pair["server"]["after"].clone();
    }
    pair["phone"] = a;
    pair["server"] = b;
    pair["local"] = phone["title"].clone();
    pair["remote"] = server["title"].clone();
    pair["members"] = server["members"].clone();
    // Rotate the pairing address on a roster edit. A draft for a removed
    // member must never silently become an instruction for a replacement.
    pair["id"] = json!(id()?);
    match existing {
        Some(pos) => link.book().rooms[pos] = pair,
        None => link.book().rooms.push(pair),
    }
    link.save()?;
    Ok(Value::Null)
}

fn pending_post(link: &mut Link<'_, '_, '_, '_>, pair: &Value) -> Flow<Option<i64>> {
    let Some(pending) = pair.get("dispatch") else {
        return Ok(None);
    };
    match link.call(
        false,
        json!({"action":"post_receipt","room":pair["phone"]["room"],"request":pending["request"]}),
    ) {
        Ok(result) => Ok(Some(result.as_i64().ok_or(Error::Content)?)),
        Err(e) if e.0["code"] == "missing" => Ok(None),
        Err(e) => Err(e),
    }
}

// The owner's encrypted pairing book retains only an outstanding request
// address and explicit mentions. Text remains in the original journal.
fn send(link: &mut Link<'_, '_, '_, '_>, pos: usize, mut pair: Value, data: &Value) -> Flow {
    if pair["direct"] != true
        || data["revision"] != pair["phone"]["revision"]
        || data["room"] != pair["phone"]["room"]
    {
        return Err(issue("ROSTER"));
    }
    let input = &data["input"];
    let request = field(input, "request")?;
    let mentions = data["mentions"].as_array().ok_or(Error::Invalid)?;
    let members = pair["members"].as_array().ok_or(Error::Content)?;
    if mentions.is_empty()
        || field(input, "body")?.trim().is_empty()
        || !input["files"].as_array().is_some_and(Vec::is_empty)
        || mentions.iter().any(|target| {
            target["home"] != pair["server"]["home"] || !members.contains(&target["assistant"])
        })
    {
        return Err(Error::Invalid.into());
    }
    if let Some(post) = pending_post(link, &pair)? {
        if pair["dispatch"]["request"] == request
            && pair["dispatch"]["mentions"] == data["mentions"]
        {
            return Ok(json!(post));
        }
        return Err(issue("ROOM_PENDING"));
    }
    pair["dispatch"] = json!({"request":request, "mentions":mentions});
    // A UI callback may arrive after the receiving home confirmed this post.
    // Nothing may get parked behind the already consumed feed cursor.
    if let Some(post) = pending_post(link, &pair)?
        && post <= pair["phone"]["after"].as_i64().ok_or(Error::Content)?
    {
        return Err(Error::Stale.into());
    }
    link.book().rooms[pos] = pair;
    link.save()?;
    link.call(false,json!({"action":"send_group","room":data["room"],"revision":data["revision"],"input":input}))
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    match field(data, "op")? {
        "rooms" => return Ok(json!(link.book().rooms)),
        "invite_room" => return invite(link, data),
        "create_room" => {
            return link.call(
                data["remote"] == true,
                json!({"action":"create_group",
            "title":data["title"],"members":data["members"],"moderated":false}),
            );
        }
        "pair_room" => {
            let phone = channel(&data["phone"]);
            let server = channel(&data["server"]);
            let a = verify(link, false, &phone)?;
            let b = verify(link, true, &server)?;
            if link
                .settings
                .accounts
                .values()
                .filter_map(|a| a.management.as_ref())
                .flat_map(|g| &g.book.rooms)
                .any(|r| {
                    r["phone"]["room"] == phone["room"]
                        || (r["server"]["home"] == server["home"]
                            && r["server"]["room"] == server["room"])
                })
            {
                return Err(issue("PAIRED"));
            }
            let pair = json!({"id":id()?,"phone":phone,"server":server,"local":a["title"],"remote":b["title"]});
            link.book().rooms.push(pair);
            link.save()?;
            return Ok(Value::Null);
        }
        _ => {}
    }
    let pos = link
        .book()
        .rooms
        .iter()
        .position(|r| r["id"] == data["id"])
        .ok_or(Error::Missing)?;
    if data["op"] == "unpair_room" {
        link.book().rooms.remove(pos);
        link.save()?;
        return Ok(Value::Null);
    }
    let mut pair = link.book().rooms[pos].clone();
    let a = verify(link, false, &pair["phone"])?;
    let b = verify(link, true, &pair["server"])?;
    if data["op"] == "room_post" {
        return send(link, pos, pair, data);
    }
    let pending = pending_post(link, &pair)?;
    if pending.is_none() && pair.get("dispatch").is_some() {
        pair.as_object_mut()
            .ok_or(Error::Content)?
            .remove("dispatch");
        link.book().rooms[pos] = pair.clone();
        link.save()?;
    }
    for (remote, src, dst) in [(false, "phone", "server"), (true, "server", "phone")] {
        loop {
            let batch = link.call(
                remote,
                json!({"action":"public_feed","room":pair[src]["room"],
                "revision":pair[src]["revision"],"after":pair[src]["after"]}),
            )?;
            let rows = batch.as_array().ok_or(Error::Content)?;
            if rows.is_empty() {
                break;
            }
            for row in rows {
                let who = row["name"].as_str().unwrap_or("");
                let text = field(row, "body")?;
                let body = if who.is_empty() {
                    text.to_owned()
                } else {
                    format!("【{who}】{text}")
                };
                let stamp = crate::fingerprint(
                    &json!([pair[src]["home"], pair[src]["room"], row["id"]]).to_string(),
                );
                let request = format!("bridge:{stamp}");
                if !remote && pending.is_some() && pending == row["id"].as_i64() {
                    let check = json!({"action":"post_receipt","room":b["id"],"request":request});
                    match link.call(true, check) {
                        Ok(_) => {}
                        Err(e) if e.0["code"] == "missing" => {
                            link.call(true,json!({"action":"send_group","room":b["id"],"revision":b["revision"],
                                "input":{"request":request,"body":body,"mentions":pair["dispatch"]["mentions"],"files":[]}}))
                                .map_err(|e| if e.0["code"] == "missing" { issue("ROOM_MODEL") } else { e })?;
                        }
                        Err(e) => return Err(e),
                    }
                    pair.as_object_mut()
                        .ok_or(Error::Content)?
                        .remove("dispatch");
                } else {
                    link.call(!remote,json!({"action":"post","room":pair[dst]["room"],"revision":pair[dst]["revision"],
                        "request":request,"body":body,"mentions":[]}))?;
                }
                pair[src]["after"] = row["id"].clone();
            }
            link.book().rooms[pos] = pair.clone();
            link.save()?;
        }
    }
    let posts = link.call(
        false,
        json!({"action":"posts","room":a["id"],"before":data["before"],"limit":16}),
    )?;
    Ok(json!({"phone":a,"server":b,"posts":posts}))
}
