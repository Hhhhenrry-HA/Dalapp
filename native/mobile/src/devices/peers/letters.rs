//! A paired assistant owns one mailbox. Only the VPS owns the transcript.
//! Keep the last screen and unsent text in Android's encrypted store, never
//! in the shared SSH record or an Android saved-instance bundle.
use super::*;
use crate::devices::{Accounts, load_bytes, save};
use jni::{
    JNIEnv,
    objects::{JObject, JValue},
};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Default, Serialize, Deserialize)]
struct Mail {
    page: Value,
    queue: Vec<Letter>,
    stamp: i64,
    read: i64,
    hidden: Option<i64>,
    pinned: bool,
    muted: bool,
    at: i64,
}

#[derive(Serialize, Deserialize)]
struct Letter {
    request: String,
    at: i64,
    text: String,
    seen: Value,
    checking: bool,
    problem: Option<String>,
}

fn revisions(page: &Value) -> Value {
    json!([page["selection"], page["policy"], page["history"]])
}

fn address(target: &Value) -> Result<String> {
    Ok(format!(
        "host:{}:{}",
        field(target, "home")?,
        field(target, "assistant")?
    ))
}

fn slot(grant: &vps::Grant, target: &Value) -> Result<String> {
    if target["home"] != grant.home {
        return Err(Error::Denied);
    }
    Ok(format!(
        "letters:{}",
        crate::fingerprint(&format!("{}:{}", grant.secret, address(target)?))
    ))
}

fn load(env: &mut JNIEnv, vault: &JObject, key: &str) -> Result<Mail> {
    match load_bytes(env, vault, key)? {
        Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Error::Storage),
        None => Ok(Mail::default()),
    }
}

fn now() -> Result<i64> {
    Ok(SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::Storage)?
        .as_millis() as i64)
}

fn running(page: &Value) -> bool {
    matches!(
        page["records"][0]["phase"].as_str(),
        Some("Accepted" | "Requesting" | "Writing" | "Stopping" | "AwaitingApproval")
    )
}

impl Mail {
    fn view(&self) -> Value {
        json!({"page":self.page,"queue":self.queue,"active":running(&self.page)})
    }
    fn summary(&self, contact: &Value) -> Result<Value> {
        let last = &self.page["records"][0];
        let preview = self
            .queue
            .last()
            .map(|l| l.text.as_str())
            .or_else(|| last["answer"].as_str().filter(|s| !s.is_empty()))
            .or_else(|| last["question"].as_str())
            .unwrap_or_default();
        let needs_model = self.page["ready"] == false;
        let active = running(&self.page);
        let attention = last["phase"] == "AwaitingApproval"
            || self
                .queue
                .first()
                .is_some_and(|l| l.problem.is_some() || needs_model);
        let pending = self
            .queue
            .first()
            .is_some_and(|l| l.problem.is_none() && (!needs_model || l.checking));
        let visible = !self.queue.is_empty()
            || (!last.is_null() || contact["last_private"].is_number())
                && self.hidden != Some(self.stamp);
        Ok(
            json!({"address":address(&contact["target"])?,"name":contact["name"],
            "room":null,"members":0,"run":last["run"],"phase":last["phase"],
            "active":active,"attention":attention,"automatic":false,"muted":self.muted,
            "pinned":self.pinned,"hidden":!visible,"unread":self.read!=self.stamp,"stamp":self.stamp,
            "at":self.queue.last().map_or(self.at, |l|l.at),"excerpt":preview.chars().take(160).collect::<String>(),"draft":null,
            "target":contact["target"],"pending":pending || active && !attention,
            "initial":self.page.is_null()}),
        )
    }
    fn edit(&mut self, req: &Value) -> Result<()> {
        match field(req, "method")? {
            "enqueue" => {
                let text = field(req, "text")?;
                if text.trim().is_empty() {
                    return Err(Error::Invalid);
                }
                self.queue.push(Letter {
                    request: id()?,
                    at: now()?,
                    text: text.into(),
                    seen: revisions(&req["seen"]),
                    checking: false,
                    problem: None,
                });
                if serde_json::to_vec(&self.queue)
                    .map_err(|_| Error::Storage)?
                    .len()
                    > 480 * 1024
                {
                    return Err(Error::Budget);
                }
                self.hidden = None;
            }
            "retry" | "discard" => {
                let head = self
                    .queue
                    .first_mut()
                    .filter(|l| req["request"] == l.request)
                    .ok_or(Error::Stale)?;
                if req["method"] == "discard" {
                    self.queue.remove(0);
                } else {
                    if head.checking
                        || self.page["ready"] != true
                        || revisions(&self.page) != revisions(&req["seen"])
                    {
                        return Err(Error::Denied);
                    }
                    head.problem = None;
                    head.seen = revisions(&self.page);
                }
            }
            "display" => {
                let change = &req["change"];
                match field(change, "kind")? {
                    "pin" => self.pinned = change["value"].as_bool().ok_or(Error::Invalid)?,
                    "mute" => self.muted = change["value"].as_bool().ok_or(Error::Invalid)?,
                    "read" | "viewed" => {
                        self.read = change["stamp"].as_i64().ok_or(Error::Invalid)?
                    }
                    "hide" if change["stamp"] == self.stamp => self.hidden = Some(self.stamp),
                    _ => return Err(Error::Stale),
                }
            }
            _ => return Err(Error::Invalid),
        }
        Ok(())
    }
}

pub(in crate::devices) fn local(
    env: &mut JNIEnv,
    vault: &JObject,
    accounts: &Accounts,
    req: &Value,
) -> Result<Value> {
    let mut rows = vec![];
    let mut missing = vec![];
    let mut failed = false;
    let mut homes = std::collections::BTreeSet::new();
    for account in accounts.values() {
        let Some(grant) = &account.management else {
            continue;
        };
        if grant.home.is_empty() || !account.verified(&account.id()) || !homes.insert(&grant.home) {
            continue;
        }
        let host =
            json!({"id":account.id(),"pin":account.pin,"server":grant.home,"name":account.name});
        if grant.book.refresh_friends || grant.book.friends.is_none() {
            missing.push(host.clone());
        }
        let Some(roster) = &grant.book.friends else {
            continue;
        };
        for contact in roster {
            let target = &contact["target"];
            let key = slot(grant, target)?;
            if req["method"] == "list" {
                let mail = match load(env, vault, &key) {
                    Ok(mail) => mail,
                    // The roster is still valid. Do not overwrite a damaged
                    // mailbox or hide all the other contacts behind it.
                    Err(Error::Storage) => {
                        failed = true;
                        Mail::default()
                    }
                    Err(e) => return Err(e),
                };
                let mut row = mail.summary(contact)?;
                row["host"] = host.clone();
                rows.push(row);
            } else if req["address"] == address(target)? {
                let mut mail = load(env, vault, &key)?;
                if req["method"] != "open" {
                    mail.edit(req)?;
                    save(env, vault, &key, &mail)?;
                }
                return Ok(mail.view());
            }
        }
    }
    if req["method"] != "list" {
        return Err(Error::Missing);
    }
    Ok(json!({"rows":rows,"missing":missing,"failed":failed}))
}

pub(in crate::devices) fn retire(
    s: &mut Settings<'_, '_, '_>,
    old: &Account,
    next: Option<&vps::Grant>,
) -> Result<()> {
    let Some(old) = &old.management else {
        return Ok(());
    };
    let retained = next
        .filter(|g| g.secret == old.secret)
        .and_then(|g| g.book.friends.as_ref());
    let _guard = s.devices.0.letters.lock().map_err(|_| Error::Poisoned)?;
    for contact in old.book.friends.iter().flatten() {
        if retained.is_some_and(|rows| rows.iter().any(|r| r["target"] == contact["target"])) {
            continue;
        }
        let key = slot(old, &contact["target"])?;
        let result = s.env.with_local_frame(2, |env| -> jni::errors::Result<()> {
            let id = env.new_string(key)?;
            env.call_method(
                s.vault,
                "forgetBoth",
                "(Ljava/lang/String;)V",
                &[JValue::Object(&id)],
            )?;
            Ok(())
        });
        if s.env.exception_check().unwrap_or(true) {
            let _ = s.env.exception_clear();
            return Err(Error::Storage);
        }
        result.map_err(|_| Error::Storage)?;
    }
    Ok(())
}

pub(super) fn refresh(link: &mut Link<'_, '_, '_, '_>) -> Flow {
    if !matches!(&link.destination, Destination::Ssh(_)) {
        return Err(Error::Denied.into());
    }
    let mut after = String::new();
    let mut roster = vec![];
    loop {
        let page = link.call(true, json!({"action":"contacts","after":after,"limit":40}))?;
        let rows = page.as_array().ok_or(Error::Content)?;
        for row in rows {
            let target = &row["target"];
            let assistant = field(target, "assistant")?;
            if target["home"] != link.grant().home || assistant <= after.as_str() {
                return Err(issue("ROSTER"));
            }
            after = assistant.to_owned();
            roster.push(json!({"target":target,"name":field(row,"name")?,"last_private":row["last_private"]}));
        }
        if rows.len() < 40 {
            break;
        }
    }
    if link.book().refresh_friends || link.book().friends.as_ref() != Some(&roster) {
        link.book().refresh_friends = false;
        link.book().friends = Some(roster);
        link.save()?;
    }
    Ok(Value::Null)
}

fn page(link: &mut Link<'_, '_, '_, '_>, target: &Value) -> Flow {
    let page = link.call(
        true,
        json!({"action":"peer_dialog","owner_notes":true,"target":target}),
    )?;
    if !page["records"].is_array()
        || !page["ready"].is_boolean()
        || !["selection", "policy", "history"]
            .iter()
            .all(|k| page[*k].is_i64())
    {
        return Err(Error::Content.into());
    }
    Ok(page)
}

fn update<T>(
    link: &mut Link<'_, '_, '_, '_>,
    key: &str,
    edit: impl FnOnce(&mut Mail) -> Result<T>,
) -> Result<T> {
    let s = &mut link.settings;
    let _guard = s.devices.0.letters.lock().map_err(|_| Error::Poisoned)?;
    let mut mail = load(s.env, s.vault, key)?;
    let before = serde_json::to_vec(&mail).map_err(|_| Error::Storage)?;
    let result = edit(&mut mail)?;
    if serde_json::to_vec(&mail).map_err(|_| Error::Storage)? != before {
        save(s.env, s.vault, key, &mail)?;
    }
    Ok(result)
}

impl Mail {
    fn next(&mut self, latest: &Value, viewed: bool, target: &Value) -> Result<Option<Value>> {
        self.receive(latest, viewed)?;
        let Some(head) = self.queue.first_mut() else {
            return Ok(None);
        };
        if head.checking {
            return Ok(Some(
                json!({"action":"lookup","target":target,"request":head.request}),
            ));
        }
        if head.problem.is_some() || running(latest) || latest["ready"] != true {
            return Ok(None);
        }
        if head.seen != revisions(latest) {
            head.problem = Some("stale".into());
            return Ok(None);
        }
        head.checking = true;
        Ok(Some(
            json!({"action":"send","target":target,"request":head.request,"text":head.text,
            "selection":latest["selection"],"policy":latest["policy"],"history":latest["history"]}),
        ))
    }

    fn receive(&mut self, page: &Value, viewed: bool) -> Result<()> {
        let new = &page["records"][0];
        let old = &self.page["records"][0];
        if new["seq"] != old["seq"]
            || new["run"] != old["run"]
            || new["answered"] != old["answered"]
        {
            self.stamp += 1;
        }
        if let Some(at) = new["notes"]["at"].as_i64() {
            self.at = at;
        }
        if viewed || self.page.is_null() {
            self.read = self.stamp;
        }
        self.page = page.clone();
        // Retain newest whole turns. Never use the original page cursor
        // across a gap: refresh the live page before requesting older turns.
        while serde_json::to_vec(&self.page)
            .map_err(|_| Error::Storage)?
            .len()
            > 512 * 1024
        {
            let records = self.page["records"].as_array_mut().ok_or(Error::Content)?;
            if records.len() > 1 {
                records.pop();
            } else {
                let head = records.first_mut().ok_or(Error::Content)?;
                if head["partial"] == true {
                    return Err(Error::Budget);
                }
                *head = json!({"seq":head["seq"],"run":head["run"],"answered":head["answered"],
                    "phase":head["phase"],"partial":true,"additions":[],
                    "question":field(head,"question")?.chars().take(160).collect::<String>()});
            }
            self.page["next"] = Value::Null;
            self.page["partial"] = json!(true);
        }
        Ok(())
    }
}

pub(super) fn sync(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    let target = &data["target"];
    if !matches!(&link.destination, Destination::Ssh(_))
        || !link
            .grant()
            .book
            .friends
            .iter()
            .flatten()
            .any(|r| r["target"] == *target)
    {
        return Err(Error::Denied.into());
    }
    let key = slot(link.grant(), target)?;
    let viewed = data["viewed"] == true;
    let mut latest = page(link, target)?;
    // Record the exact id before the first byte can leave the phone. No
    // network operation can hold the mailbox lock or overwrite a later post.
    let attempt = update(link, &key, |mail| mail.next(&latest, viewed, target))?;
    if let Some(input) = attempt {
        let lookup = input["action"] == "lookup";
        let result = link.call(true, input.clone());
        let accepted = match &result {
            Ok(receipt) if lookup => receipt.is_i64(),
            Ok(receipt) => receipt["Admitted"]["run"].is_i64(),
            Err(e) if lookup && e.0["code"] == "missing" => false,
            Err(e) if !lookup && e.refused() => {
                update(link, &key, |mail| {
                    if let Some(head) = mail
                        .queue
                        .first_mut()
                        .filter(|l| input["request"] == l.request)
                    {
                        head.checking = false;
                        if !matches!(
                            e.0["code"].as_str(),
                            Some("busy" | "INACTIVE" | "CHANGED" | "AUTH")
                        ) {
                            head.problem = Some(field(&e.0, "code")?.into());
                        }
                    }
                    Ok(())
                })?;
                false
            }
            Err(_) => return result,
        };
        if accepted {
            latest = page(link, target)?;
            update(link, &key, |mail| {
                mail.receive(&latest, viewed)?;
                if mail
                    .queue
                    .first()
                    .is_some_and(|l| input["request"] == l.request)
                {
                    let sent = mail.queue.remove(0);
                    if !latest["records"][0]["notes"]["at"].is_number() {
                        mail.at = sent.at;
                    }
                }
                Ok(())
            })?;
        }
    }
    let s = &mut link.settings;
    let _guard = s.devices.0.letters.lock().map_err(|_| Error::Poisoned)?;
    let mut view = load(s.env, s.vault, &key)?.view();
    view["active"] = json!(running(&latest));
    view["page"] = latest;
    Ok(view)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reopen(mail: &Mail) -> Mail {
        serde_json::from_slice(&serde_json::to_vec(mail).unwrap()).unwrap()
    }

    // 丢回执、重开或再次点发送，原信只能查同一收据，不能重复付费。
    #[test]
    fn lost_ack_only_looks_up_the_original_letter() {
        let target = json!({"home":"home","assistant":"one"});
        let page = json!({"records":[{"seq":7,"question":"old","answer":"kept"}],"selection":1,"history":2,"policy":3,"ready":true});
        let mut mail = Mail::default();
        mail.receive(&page, true).unwrap();
        for text in ["one", "two"] {
            mail.edit(&json!({"method":"enqueue","text":text,"seen":page}))
                .unwrap();
        }
        let mut mail = reopen(&mail);
        assert_eq!(mail.page["records"][0]["answer"], "kept");
        let send = mail.next(&page, true, &target).unwrap().unwrap();
        assert_eq!(send["text"], "one");
        let intent: Intent = serde_json::from_value(send.clone()).unwrap();
        assert_eq!(intent.phone_read(), Some(false));
        for _ in 0..2 {
            mail = reopen(&mail);
            assert_eq!(
                mail.next(&page, false, &target).unwrap().unwrap(),
                json!({"action":"lookup","target":target,"request":send["request"]})
            );
            assert!(
                mail.edit(&json!({"method":"retry","request":send["request"],"seen":page}))
                    .is_err()
            );
            assert_eq!(mail.queue[1].text, "two");
        }
    }

    // 同名好友、改选模型、换授权都不能继承上一份发送意图（泄露、重复计费）。
    #[test]
    fn a_changed_destination_or_selection_never_inherits_a_post() {
        let target = json!({"home":"home","assistant":"one"});
        let grant = vps::Grant::issue("home").unwrap();
        let key = slot(&grant, &target).unwrap();
        assert_ne!(
            key,
            slot(&grant, &json!({"home":"home","assistant":"two"})).unwrap()
        );
        assert_ne!(
            key,
            slot(&vps::Grant::issue("home").unwrap(), &target).unwrap()
        );
        assert!(slot(&grant, &json!({"home":"other","assistant":"one"})).is_err());
        let mut page = json!({"records":[],"selection":1,"history":2,"policy":3,"ready":true});
        let mut mail = Mail::default();
        mail.edit(&json!({"method":"enqueue","text":"private","seen":page}))
            .unwrap();
        page["selection"] = json!(4);
        assert!(mail.next(&page, false, &target).unwrap().is_none());
        let mut mail = reopen(&mail);
        assert!(mail.next(&page, true, &target).unwrap().is_none());
        let request = mail.queue[0].request.clone();
        mail.edit(&json!({"method":"retry","request":request,"seen":page}))
            .unwrap();
        let first = mail.next(&page, true, &target).unwrap().unwrap();
        assert_eq!(first["request"], request);
        assert_eq!(first["selection"], 4);
    }
}
