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

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    match field(data, "op")? {
        "rooms" => return Ok(json!(link.book().rooms)),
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
                link.call(!remote,json!({"action":"post","room":pair[dst]["room"],"revision":pair[dst]["revision"],
                    "request":format!("bridge:{stamp}"),"body":body,"mentions":[]}))?;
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
