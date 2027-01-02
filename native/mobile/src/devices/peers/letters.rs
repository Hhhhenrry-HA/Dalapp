//! A paired assistant owns one mailbox. Only the VPS owns the transcript.
//! Keep the last screen and unsent text in Android's encrypted store, never
//! in the shared SSH record or an Android saved-instance bundle.
use super::*;
use crate::devices::{Accounts, load_bytes, save};
use dalapp_kernel::{Phase, Target, chat, inbox};
use dalapp_resident::dialog::{DialogPage, DialogTurn};
use jni::{
    JNIEnv,
    objects::{JObject, JValue},
};
use std::time::{SystemTime, UNIX_EPOCH};

#[derive(Deserialize)]
#[serde(tag = "method", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum MailOperation {
    List { failures: BTreeMap<String, String> },
    Open { address: String },
    Edit { address: String, change: MailChange },
}

#[derive(Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum MailChange {
    Enqueue {
        text: String,
        seen: Option<chat::Seen>,
    },
    Retry {
        request: String,
        seen: chat::Seen,
    },
    Discard {
        request: String,
        release: bool,
    },
    Display {
        change: inbox::Change,
    },
}

#[derive(Clone, Serialize, Deserialize)]
struct MailHost {
    id: String,
    pin: String,
    server: String,
    name: String,
}

#[derive(Serialize, Deserialize)]
struct MailRoute {
    key: String,
    host: MailHost,
    target: Option<Target>,
}

#[derive(Clone, PartialEq, Serialize, Deserialize)]
pub(super) struct Friend {
    target: Target,
    name: String,
    last_private: Option<i64>,
}

#[derive(Serialize)]
struct MailDirectory {
    rows: Vec<MailRow>,
    routes: Vec<MailRoute>,
    failed: bool,
}

#[derive(Serialize)]
struct MailRow {
    address: String,
    name: String,
    target: Target,
    host: MailHost,
    run: Option<i64>,
    phase: Option<Phase>,
    active: bool,
    attention: bool,
    muted: bool,
    pinned: bool,
    hidden: bool,
    unread: bool,
    stamp: i64,
    at: i64,
    excerpt: String,
    pending: bool,
    initial: bool,
}

fn retryable(code: &str) -> bool {
    matches!(
        code,
        "connection" | "busy" | "BUSY" | "stale" | "CHANGED" | "INACTIVE" | "UNCONFIRMED"
    )
}

#[derive(Default, Serialize, Deserialize)]
struct Mail {
    page: Option<DialogPage>,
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
    seen: Option<[i64; 3]>,
    checking: bool,
    problem: Option<String>,
}

#[derive(Clone, Copy, PartialEq, Serialize)]
enum MailRecovery {
    Wait,
    Release,
    Discard,
    RetryOrDiscard,
}

impl Letter {
    fn recovery(&self, first: bool, ready: bool) -> MailRecovery {
        if !first {
            MailRecovery::Wait
        } else if self.checking {
            MailRecovery::Release
        } else if self.problem.is_none() {
            MailRecovery::Wait
        } else if ready {
            MailRecovery::RetryOrDiscard
        } else {
            MailRecovery::Discard
        }
    }
}

#[derive(Serialize)]
struct MailItem {
    request: String,
    text: String,
    recovery: MailRecovery,
    problem: Option<String>,
}

#[derive(Serialize)]
struct MailView {
    page: Option<DialogPage>,
    queue: Vec<MailItem>,
    active: bool,
}

fn revisions(page: &DialogPage) -> [i64; 3] {
    [page.selection, page.policy, page.history]
}

fn shown(seen: &chat::Seen) -> [i64; 3] {
    [seen.selection, seen.policy, seen.history]
}

fn address(target: &Target) -> String {
    format!("host:{}:{}", target.home, target.assistant)
}

fn slot(grant: &vps::Grant, target: &Target) -> Result<String> {
    if target.home != grant.home {
        return Err(Error::Denied);
    }
    Ok(format!(
        "letters:{}",
        crate::fingerprint(&format!("{}:{}", grant.secret, address(target)))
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

impl Mail {
    fn view(self) -> Value {
        let active = self.page.as_ref().is_some_and(DialogPage::running);
        let ready = self.page.as_ref().is_some_and(|page| page.ready);
        let queue = self
            .queue
            .into_iter()
            .enumerate()
            .map(|(index, l)| MailItem {
                recovery: l.recovery(index == 0, ready),
                request: l.request,
                text: l.text,
                problem: l.problem,
            })
            .collect();
        json!(MailView {
            page: self.page.map(DialogPage::owner_view),
            queue,
            active
        })
    }

    fn summary(&self, contact: &Friend, host: &MailHost) -> MailRow {
        let last = self.page.as_ref().and_then(|page| page.records.first());
        let preview = self
            .queue
            .last()
            .map(|l| l.text.as_str())
            .or_else(|| last?.answer.as_deref().filter(|s| !s.is_empty()))
            .or_else(|| last.map(|r| r.question.as_str()))
            .unwrap_or_default();
        let needs_model = self.page.as_ref().is_some_and(|p| !p.ready);
        let active = self.page.as_ref().is_some_and(DialogPage::running);
        let phase = last.and_then(|r| r.phase);
        let attention = phase == Some(Phase::AwaitingApproval)
            || self
                .queue
                .first()
                .is_some_and(|l| l.problem.is_some() || needs_model);
        let pending = self
            .queue
            .first()
            .is_some_and(|l| l.problem.is_none() && (!needs_model || l.checking));
        let visible = !self.queue.is_empty()
            || (last.is_some() || contact.last_private.is_some())
                && self.hidden != Some(self.stamp);
        MailRow {
            address: address(&contact.target),
            name: contact.name.clone(),
            host: host.clone(),
            target: contact.target.clone(),
            run: last.and_then(|r| r.run),
            phase,
            active,
            attention,
            muted: self.muted,
            pinned: self.pinned,
            hidden: !visible,
            unread: self.read != self.stamp,
            stamp: self.stamp,
            at: self.queue.last().map_or(self.at, |l| l.at),
            excerpt: preview.chars().take(160).collect(),
            pending: pending || active && !attention,
            initial: self.page.is_none(),
        }
    }
    fn edit(&mut self, change: MailChange) -> Result<()> {
        use MailChange::*;
        match change {
            Enqueue { text, seen } => {
                if text.trim().is_empty() {
                    return Err(Error::Invalid);
                }
                self.queue.push(Letter {
                    request: id()?,
                    at: now()?,
                    text,
                    seen: seen.as_ref().map(shown),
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
            Retry { request, seen } => {
                let head = self
                    .queue
                    .first_mut()
                    .filter(|l| l.request == request)
                    .ok_or(Error::Stale)?;
                if head.recovery(true, true) != MailRecovery::RetryOrDiscard
                    || !self
                        .page
                        .as_ref()
                        .is_some_and(|p| p.ready && revisions(p) == shown(&seen))
                {
                    return Err(Error::Denied);
                }
                head.problem = None;
                head.seen = Some(shown(&seen));
            }
            Discard { request, release } => {
                let head = self.queue.first().ok_or(Error::Stale)?;
                let action = head.recovery(true, false);
                if head.request != request
                    || action == MailRecovery::Wait
                    || release != (action == MailRecovery::Release)
                {
                    return Err(Error::Stale);
                }
                self.queue.remove(0);
            }
            Display { change } => match change {
                inbox::Change::Pin { value } => self.pinned = value,
                inbox::Change::Mute { value } => self.muted = value,
                inbox::Change::Read { stamp } | inbox::Change::Viewed { stamp } => {
                    self.read = stamp
                }
                inbox::Change::Hide { stamp: Some(stamp) } if stamp == self.stamp => {
                    self.hidden = Some(self.stamp)
                }
                _ => return Err(Error::Stale),
            },
        }
        Ok(())
    }
}

pub(in crate::devices) fn local(
    env: &mut JNIEnv,
    vault: &JObject,
    accounts: &Accounts,
    op: MailOperation,
) -> Result<Value> {
    let mut rows = vec![];
    let mut routes = vec![];
    let mut initial = vec![];
    let mut failed = false;
    let mut homes = std::collections::BTreeSet::new();
    for account in accounts.values() {
        let Some(grant) = &account.management else {
            continue;
        };
        if grant.home.is_empty() || !account.verified(&account.id()) || !homes.insert(&grant.home) {
            continue;
        }
        let host = MailHost {
            id: account.id(),
            pin: account.pin.clone(),
            server: grant.home.clone(),
            name: account.name.clone(),
        };
        if grant.book.refresh_friends || grant.book.friends.is_none() {
            routes.push(MailRoute {
                key: grant.home.clone(),
                host: host.clone(),
                target: None,
            });
        }
        for contact in grant.book.friends.iter().flatten() {
            let target = &contact.target;
            let key = slot(grant, target)?;
            if let MailOperation::Open { address: wanted }
            | MailOperation::Edit {
                address: wanted, ..
            } = &op
            {
                if *wanted != address(target) {
                    continue;
                }
                let mut mail = load(env, vault, &key)?;
                if let MailOperation::Edit { change, .. } = op {
                    mail.edit(change)?;
                    save(env, vault, &key, &mail)?;
                }
                return Ok(mail.view());
            }
            let mail = match load(env, vault, &key) {
                Ok(mail) => Some(mail),
                // A damaged mailbox must not be overwritten or obscure other contacts.
                Err(Error::Storage) => {
                    failed = true;
                    None
                }
                Err(e) => return Err(e),
            };
            let row = mail
                .as_ref()
                .unwrap_or(&Mail::default())
                .summary(contact, &host);
            if mail.is_some() && (row.pending || row.initial) {
                let route = MailRoute {
                    key: address(target),
                    host: host.clone(),
                    target: Some(target.clone()),
                };
                if row.pending {
                    routes.push(route)
                } else {
                    initial.push(route)
                }
            }
            rows.push(row);
        }
    }
    let MailOperation::List { failures } = op else {
        return Err(Error::Missing);
    };
    routes.extend(initial);
    routes.retain(|route| match failures.get(&route.key) {
        Some(code) if !retryable(code) => {
            failed = true;
            false
        }
        _ => true,
    });
    Ok(json!(MailDirectory {
        rows,
        routes,
        failed
    }))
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
        if retained.is_some_and(|rows| rows.iter().any(|r| r.target == contact.target)) {
            continue;
        }
        let key = slot(old, &contact.target)?;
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

pub(super) fn contacts(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
) -> Flow<Vec<dalapp_resident::ContactRow>> {
    let home = if remote {
        link.grant().home.clone()
    } else {
        link.settings.home.to_owned()
    };
    let mut after = String::new();
    let mut roster = vec![];
    loop {
        let page = link.forward(
            remote,
            Intent::Contacts {
                after: Some(after.clone()),
                limit: 40,
            },
        )?;
        let rows: Vec<dalapp_resident::ContactRow> =
            serde_json::from_value(page).map_err(|_| Error::Content)?;
        let count = rows.len();
        for row in rows {
            if row.contact.target.home != home || row.contact.target.assistant <= after {
                return Err(issue("ROSTER"));
            }
            after.clone_from(&row.contact.target.assistant);
            roster.push(row);
        }
        if count < 40 {
            break;
        }
    }
    Ok(roster)
}

pub(super) fn refresh(link: &mut Link<'_, '_, '_, '_>) -> Flow {
    if !matches!(&link.destination, Destination::Ssh(_)) {
        return Err(Error::Denied.into());
    }
    let roster = contacts(link, true)?
        .into_iter()
        .map(|row| Friend {
            target: row.contact.target,
            name: row.contact.name,
            last_private: row.contact.last_private,
        })
        .collect::<Vec<_>>();
    if link.book().refresh_friends || link.book().friends.as_ref() != Some(&roster) {
        link.book().refresh_friends = false;
        link.book().friends = Some(roster);
        link.save()?;
    }
    Ok(Value::Null)
}

fn page(link: &mut Link<'_, '_, '_, '_>, target: &Target) -> Flow<DialogPage> {
    let page = link.forward(
        true,
        Intent::PeerDialog {
            target: target.clone(),
            owner_notes: true,
            after: None,
            focus: None,
        },
    )?;
    Ok(serde_json::from_value(page).map_err(|_| Error::Content)?)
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
    fn next(
        &mut self,
        latest: &DialogPage,
        viewed: bool,
        target: &Target,
    ) -> Result<Option<Intent>> {
        self.receive(latest, viewed)?;
        let Some(head) = self.queue.first_mut() else {
            return Ok(None);
        };
        if head.checking {
            return Ok(Some(Intent::Lookup {
                target: target.clone(),
                request: head.request.clone(),
                origin: None,
            }));
        }
        if head.problem.is_some() || latest.running() || !latest.ready {
            return Ok(None);
        }
        if head.seen != Some(revisions(latest)) {
            head.problem = Some("stale".into());
            return Ok(None);
        }
        let intent = Intent::Send {
            target: target.clone(),
            request: head.request.clone(),
            text: head.text.clone(),
            selection: latest.selection,
            policy: latest.policy,
            history: latest.history,
            base: None,
            file: None,
            compaction: None,
        };
        head.checking = true;
        Ok(Some(intent))
    }

    fn refused(&mut self, request: &str, fault: &Fault) -> Result<()> {
        if let Some(head) = self.queue.first_mut().filter(|l| request == l.request) {
            head.checking = false;
            if !fault.unsent
                && !matches!(
                    fault.reply["code"].as_str(),
                    Some("busy" | "BUSY" | "INACTIVE" | "CHANGED" | "AUTH")
                )
            {
                head.problem = Some(field(&fault.reply, "code")?.into());
            }
        }
        Ok(())
    }

    fn receive(&mut self, page: &DialogPage, viewed: bool) -> Result<()> {
        let stamp = |r: &DialogTurn| (r.seq, r.run, r.answered);
        let new = page.records.first();
        let old = self.page.as_ref().and_then(|p| p.records.first());
        if new.map(stamp) != old.map(stamp) {
            self.stamp += 1;
        }
        if let Some(notes) = new.and_then(|r| r.notes.as_ref()) {
            self.at = notes.at;
        }
        if viewed || self.page.is_none() {
            self.read = self.stamp;
        }
        // Keep a contiguous prefix; only a fresh live page can restore the
        // pagination cursor when a large turn had to be abbreviated.
        let mut stored = page.clone();
        while serde_json::to_vec(&stored)
            .map_err(|_| Error::Storage)?
            .len()
            > 512 * 1024
        {
            if stored.records.len() > 1 {
                stored.records.pop();
            } else {
                let head = stored.records.first_mut().ok_or(Error::Content)?;
                if head.partial {
                    return Err(Error::Budget);
                }
                head.partial = true;
                head.question = head.question.chars().take(160).collect();
                head.additions.clear();
                head.notes = None;
                head.files = false;
                head.answer = None;
            }
            stored.next = None;
            stored.partial = true;
        }
        self.page = Some(stored);
        Ok(())
    }
}

pub(super) fn sync(link: &mut Link<'_, '_, '_, '_>, target: &Target, viewed: bool) -> Flow {
    if !matches!(&link.destination, Destination::Ssh(_))
        || !link
            .grant()
            .book
            .friends
            .iter()
            .flatten()
            .any(|r| &r.target == target)
    {
        return Err(Error::Denied.into());
    }
    let key = slot(link.grant(), target)?;
    let mut latest = page(link, target)?;
    // Record the exact id before the first byte can leave the phone. No
    // network operation can hold the mailbox lock or overwrite a later post.
    let attempt = update(link, &key, |mail| mail.next(&latest, viewed, target))?;
    if let Some(input) = attempt {
        let (lookup, request) = match &input {
            Intent::Lookup { request, .. } => (true, request.clone()),
            Intent::Send { request, .. } => (false, request.clone()),
            _ => return Err(Error::Invalid.into()),
        };
        let result = link.forward(true, input);
        let accepted = match &result {
            Ok(receipt) if lookup => receipt.is_i64(),
            Ok(receipt) => receipt["Admitted"]["run"].is_i64(),
            Err(e) if lookup && e.reply["code"] == "missing" => false,
            Err(e) if !lookup && e.refused() => {
                update(link, &key, |mail| mail.refused(&request, e))?;
                if e.unsent
                    || matches!(
                        e.reply["code"].as_str(),
                        Some("AUTH" | "CHANGED" | "INACTIVE")
                    )
                {
                    return result;
                }
                false
            }
            Err(_) => return result,
        };
        if accepted {
            latest = page(link, target)?;
            update(link, &key, |mail| {
                mail.receive(&latest, viewed)?;
                if mail.queue.first().is_some_and(|l| request == l.request) {
                    let sent = mail.queue.remove(0);
                    if latest
                        .records
                        .first()
                        .and_then(|r| r.notes.as_ref())
                        .is_none()
                    {
                        mail.at = sent.at;
                    }
                }
                Ok(())
            })?;
        }
    }
    let s = &mut link.settings;
    let _guard = s.devices.0.letters.lock().map_err(|_| Error::Poisoned)?;
    let mut mail = load(s.env, s.vault, &key)?;
    mail.page = Some(latest);
    Ok(mail.view())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn seen(page: &DialogPage) -> chat::Seen {
        chat::Seen {
            selection: page.selection,
            policy: page.policy,
            history: page.history,
            compaction: None,
        }
    }

    fn reopen(mail: &Mail) -> Mail {
        serde_json::from_slice(&serde_json::to_vec(mail).unwrap()).unwrap()
    }

    // 丢回执、重开或再次点发送，原信只能查同一收据，不能重复付费。
    #[test]
    fn lost_ack_only_looks_up_the_original_letter() {
        let target = Target {
            home: "home".into(),
            assistant: "one".into(),
        };
        let page: DialogPage = serde_json::from_value(json!({"records":[{"seq":7,"question":"old","answer":"kept","answered":true,"additions":[]}],"selection":1,"history":2,"policy":3,"ready":true})).unwrap();
        let mut mail = Mail::default();
        mail.receive(&page, true).unwrap();
        for text in ["one", "two"] {
            mail.edit(MailChange::Enqueue {
                text: text.into(),
                seen: Some(seen(&page)),
            })
            .unwrap();
        }
        let mut mail = reopen(&mail);
        assert_eq!(
            mail.page.as_ref().unwrap().records[0].answer.as_deref(),
            Some("kept")
        );
        let send = mail.next(&page, true, &target).unwrap().unwrap();
        assert_eq!(send.phone_read(), Some(false));
        let Intent::Send {
            request,
            text,
            target: sent,
            ..
        } = send
        else {
            panic!()
        };
        assert_eq!(text, "one");
        assert_eq!(sent, target);
        // A connection lost while opening the channel never dispatched
        // anything. Keep the queue order and original id across a restart.
        for reason in [
            ssh::Delivery::Before(Err(Error::Unconfirmed)),
            ssh::Delivery::Before(Ok(json!({"status":"connection"}))),
            ssh::Delivery::Attempted(Ok(json!({"status":"error","code":"BUSY"}))),
        ] {
            let rejected = delivered(reason, false).unwrap_err();
            assert!(rejected.refused());
            mail.refused(&request, &rejected).unwrap();
            mail = reopen(&mail);
            assert!(matches!(
                mail.next(&page, true, &target).unwrap().unwrap(),
                Intent::Send { request: id, text, .. } if id == request && text == "one"
            ));
        }
        let lost = delivered(ssh::Delivery::Attempted(Err(Error::Unconfirmed)), false).unwrap_err();
        assert!(!lost.refused());
        for _ in 0..2 {
            mail = reopen(&mail);
            assert!(matches!(
                mail.next(&page, false, &target).unwrap().unwrap(),
                Intent::Lookup { target: dest, request: id, origin: None } if dest == target && id == request
            ));
            assert!(
                mail.edit(MailChange::Retry {
                    request: request.clone(),
                    seen: seen(&page)
                })
                .is_err()
            );
            assert_eq!(mail.queue[1].text, "two");
        }
    }

    // 同名好友、改选模型、换授权都不能继承上一份发送意图（泄露、重复计费）。
    #[test]
    fn a_changed_destination_or_selection_never_inherits_a_post() {
        let target = Target {
            home: "home".into(),
            assistant: "one".into(),
        };
        let grant = vps::Grant::issue("home").unwrap();
        let key = slot(&grant, &target).unwrap();
        assert_ne!(
            key,
            slot(
                &grant,
                &Target {
                    assistant: "two".into(),
                    ..target.clone()
                }
            )
            .unwrap()
        );
        assert_ne!(
            key,
            slot(&vps::Grant::issue("home").unwrap(), &target).unwrap()
        );
        assert!(
            slot(
                &grant,
                &Target {
                    home: "other".into(),
                    ..target.clone()
                }
            )
            .is_err()
        );
        let mut page: DialogPage = serde_json::from_value(
            json!({"records":[],"selection":1,"history":2,"policy":3,"ready":true}),
        )
        .unwrap();
        let mut mail = Mail::default();
        mail.edit(MailChange::Enqueue {
            text: "private".into(),
            seen: Some(seen(&page)),
        })
        .unwrap();
        page.selection = 4;
        assert!(mail.next(&page, false, &target).unwrap().is_none());
        let mut mail = reopen(&mail);
        assert!(mail.next(&page, true, &target).unwrap().is_none());
        let request = mail.queue[0].request.clone();
        mail.edit(MailChange::Retry {
            request: request.clone(),
            seen: seen(&page),
        })
        .unwrap();
        let first = mail.next(&page, true, &target).unwrap().unwrap();
        assert!(matches!(first, Intent::Send { request: id, selection: 4, .. } if id == request));
    }
}
