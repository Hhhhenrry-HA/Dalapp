//! Translate individual browser use cases. No browser-provided envelope,
//! target home, approval kind, request namespace or owner action is trusted.
use super::*;
use dalapp_kernel::{
    channels::{GroupInput, WorkSubmission},
    inbox::Draft,
    resources::{Audience, WorkspaceFile},
};
use dalapp_resident::{
    Code,
    generated::web::{self as wire, Request},
};
mod files;
mod reviews;

enum Endpoint<'a> {
    Browser,
    Owner { root: &'a std::path::Path, phone: bool },
}

struct Client<'a> {
    host: &'a Resident,
    rights: &'a Rights,
    endpoint: Endpoint<'a>,
}
fn require(allowed: bool) -> Result<()> {
    if allowed { Ok(()) } else { Err(Error::Denied) }
}
fn rows(v: &Value) -> Result<&Vec<Value>> {
    v.as_array().ok_or(Error::Content)
}
fn products(reply: &Value) -> Result<Value> {
    let mut out = Vec::new();
    for (position, p) in rows(&reply["parts"])?.iter().enumerate() {
        let f = &p["file"];
        if f.is_object() {
            out.push(json!({"position":position,"file":{"path":f["path"],"size":f["size"],"digest":f["digest"]}}));
        }
    }
    Ok(Value::Array(out))
}
fn decode<T: serde::de::DeserializeOwned>(value: Value) -> Result<T> {
    serde_json::from_value(value).map_err(|_| Error::Format)
}
fn offset(value: u64) -> Result<usize> {
    value.try_into().map_err(|_| Error::Invalid)
}
fn request_key(grant: &Grant, id: &str) -> Result<String> {
    Ok(format!("web:{}:{}", grant.id, token(id)?))
}
fn token(id: &str) -> Result<&str> {
    if id.len() != 32 || !id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Invalid);
    }
    Ok(id)
}
impl Client<'_> {
    fn call(&self, intent: Intent) -> Result<Value> {
        self.call_checked(intent, || Ok(()))
    }
    fn call_checked<G>(&self, intent: Intent, authorize: impl FnOnce() -> Result<G>) -> Result<Value> {
        let envelope = Envelope {
            protocol: PROTOCOL,
            home: Some(self.host.identity().into()),
            intent,
        };
        match self.host.accept_checked(envelope, authorize) {
            Response::Ok(v) => Ok(v),
            Response::Error(code) => Err(match code {
                Code::Denied => Error::Denied,
                Code::Stale => Error::Stale,
                Code::Busy => Error::Busy,
                Code::Invalid => Error::Invalid,
                Code::Missing => Error::Missing,
                Code::Conflict => Error::Conflict,
                Code::Content => Error::Content,
                Code::Budget => Error::Budget,
                Code::Unconfirmed => Error::Unconfirmed,
                Code::Retryable => Error::Retryable,
                Code::Locked => Error::Locked,
                _ => Error::Storage,
            }),
        }
    }
    fn permits(&self, id: &str) -> bool {
        matches!(self.endpoint, Endpoint::Owner { .. }) || self.rights.assistants.iter().any(|a| a == id)
    }
    fn permitted(&self, a: &Value) -> bool {
        a.as_str().is_some_and(|id| self.permits(id))
    }
    fn target(&self, assistant: &str) -> Result<Target> {
        require(self.permits(assistant))?;
        Ok(Target {
            home: self.host.identity().to_owned(),
            assistant: assistant.to_owned(),
        })
    }
    fn group_allowed(&self, g: &Value) -> bool {
        self.rights.groups
            && g["members"].as_array().is_some_and(|members| {
                !members.is_empty() && members.iter().all(|a| self.permitted(a))
            })
    }
    fn group(&self, id: i64) -> Result<Value> {
        let g = self.call(Intent::Group { room: id })?;
        require(self.group_allowed(&g))?;
        Ok(g)
    }
    fn visible_group(g: &Value) -> Value {
        json!({"id":g["id"],"revision":g["revision"],"members":g["members"],"title":g["title"],"announcement":g["announcement"]})
    }

    fn list(&self, groups: bool) -> Result<Value> {
        let mut after = Value::Null;
        let mut items = Vec::new();
        loop {
            let data = self.call(if groups {
                Intent::Groups {
                    after: decode(after.clone())?,
                    limit: 40,
                }
            } else {
                Intent::Contacts {
                    after: decode(after.clone())?,
                    limit: 40,
                }
            })?;
            let page = rows(&data)?;
            for row in page {
                if groups {
                    if self.group_allowed(row) {
                        items.push(Self::visible_group(row));
                    }
                    after = row["id"].clone();
                } else {
                    let a = &row["target"]["assistant"];
                    if self.permitted(a) {
                        items.push(json!({"id":a,"name":row["name"],"last":row["last_private"]}));
                    }
                    after = a.clone();
                }
            }
            if page.len() < 40 {
                break;
            }
        }
        Ok(Value::Array(items))
    }
    fn directory(&self) -> Result<Value> {
        let rooms = if self.rights.groups {
            self.list(true)?
        } else {
            json!([])
        };
        Ok(json!({"people":self.list(false)?,"rooms":rooms}))
    }

    // Keep only public dialogue. Internal reasoning, tool calls, and raw receipts
    // never leave the host. The kernel supplies the precise delivery audience.
    fn delivery(&self, target: &Target, run: &Value, audience: Audience) -> Result<Value> {
        match self.call(Intent::Released {
            target: target.clone(),
            run: decode(run.clone())?,
            audience,
        }) {
            Ok(reply) => products(&reply),
            Err(Error::Stale | Error::Missing | Error::Denied) => Ok(Value::Array(Vec::new())),
            Err(e) => Err(e),
        }
    }
    fn turns(&self, page: &Value, target: &Target) -> Result<Value> {
        let mut records = Vec::new();
        for turn in rows(&page["turns"])? {
            let mut lines = Vec::new();
            for line in rows(&turn["lines"])? {
                let m = &line["message"];
                if let Some(s) = m["User"].as_str() {
                    let mut item = json!({"user":true,"text":s});
                    if self.rights.files {
                        item["attachments"] = line["attachments"].clone();
                    }
                    lines.push(item);
                } else if let Some(text) = m["Assistant"]["text"].as_str().filter(|s| !s.is_empty())
                    && m["Assistant"]["calls"]
                        .as_array()
                        .is_some_and(Vec::is_empty)
                {
                    lines.push(json!({"text":text}));
                }
            }
            let mut record = json!({"seq":turn["seq"],"run":turn["version"],"phase":turn["phase"],"lines":lines});
            if self.rights.files {
                record["exports"] = turn["exports"].clone();
                if !turn["audience"].is_null() {
                    record["products"] =
                        self.delivery(target, &turn["version"], decode(turn["audience"].clone())?)?;
                }
            }
            records.push(record);
        }
        Ok(Value::Array(records))
    }

    fn attached(
        &self,
        target: &Target,
        file: Option<wire::FileRef>,
    ) -> Result<Option<WorkspaceFile>> {
        let Some(file) = file else { return Ok(None) };
        require(self.rights.files && file.assistant == target.assistant)?;
        decode(
            json!({"space":{"target":target,"project":file.project,"epoch":file.epoch,
            "revision":file.revision},"entry":file.entry}),
        )
        .map(Some)
    }

    fn send<G>(&self, grant: &Grant, d: wire::SendInput, authorize: impl FnOnce() -> Result<G>) -> Result<i64> {
        require(self.rights.send)?;
        let target = self.target(&d.assistant)?;
        let file = self.attached(&target, d.file)?;
        let receipt = self.call_checked(Intent::Send {
            target,
            request: request_key(grant, &d.request)?,
            text: d.text,
            base: None,
            file,
            selection: d.selection,
            policy: d.policy,
            history: d.history,
            compaction: None,
        }, authorize)?;
        match serde_json::from_value(receipt) {
            Ok(dalapp_kernel::Receipt::Admitted { run }) => Ok(run),
            _ => Err(Error::Unconfirmed),
        }
    }
    fn lookup(&self, grant: &Grant, assistant: &str, request: &str) -> Result<Value> {
        self.call(Intent::Lookup {
            target: self.target(assistant)?,
            request: request_key(grant, request)?,
            origin: None,
        })
    }
    fn dialog(&self, d: wire::DialogInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        let history = self.call(Intent::Timeline {
            target: target.clone(),
            search: None,
            after: decode(json!(d.after))?,
            limit: 8,
        })?;
        let mut page = json!({"records":self.turns(&history,&target)?,"next":history["next"],"history":history["revision"],
            "selection":history["selection"],"policy":history["policy"]});
        let m = self.call(Intent::Models { target })?;
        if page["history"] != m["history_epoch"]
            || page["selection"] != m["revision"]
            || page["policy"] != m["policy"]
        {
            return Err(Error::Stale);
        }
        let mut choices = Vec::new();
        if self.rights.send {
            for service in rows(&m["available"])? {
                for model in rows(&service["models"])? {
                    choices.push(json!({"service":service["id"],"revision":service["revision"],"name":model["name"]}));
                }
            }
        }
        page["ready"] = Value::Bool(m["selected"].is_object());
        page["model"] = m["selected"]["model"]["name"].clone();
        page["service"] = m["selected"]["service"].clone();
        page["choices"] = Value::Array(choices);
        page["mode"] = m["mode"].clone();
        page["writable"] = m["writable"].clone();

        Ok(page)
    }
    fn room(&self, d: wire::RoomInput) -> Result<Value> {
        let room = d.room;
        let group = self.group(room)?;
        let posts = self.call(Intent::Posts {
            room,
            search: None,
            before: d.before,
            limit: Some(24),
            with_cursor: None,
        })?;
        let mut visible = Vec::new();
        for post in rows(&posts)? {
            if post["profile"] == true
                || (!post["author"].is_null() && !self.permitted(&post["author"]))
            {
                continue;
            }
            let mut entry = json!({"id":post["id"],"name":post["author_name"],"author":post["author"],"body":post["body"],
                "mentions":rows(&post["mentions"])?.iter().filter(|a|self.permitted(a)).collect::<Vec<_>>()});
            if self.rights.files {
                entry["attachments"] = post["files"].clone();
                if post["has_parts"] == true && self.permitted(&post["author"]) {
                    let target = self.target(field(post, "author")?)?;
                    entry["run"] = post["delivery_run"].clone();
                    entry["products"] =
                        self.delivery(&target, &entry["run"], Audience::Group(room))?;
                }
            }
            visible.push(entry);
        }
        let activity = self.call(Intent::GroupActivity { room })?;
        if self.group(room)? != group {
            return Err(Error::Stale);
        }
        let posts = rows(&posts)?;
        let before = if posts.len() == 24 {
            posts[0]["id"].clone()
        } else {
            Value::Null
        };
        Ok(
            json!({"group":Self::visible_group(&group),"posts":visible,"before":before,"running":activity["running"]}),
        )
    }

    fn send_group(&self, d: wire::SendGroupInput, request: String) -> Result<Value> {
        let group = self.group(d.room)?;
        if group["revision"] != d.revision {
            return Err(Error::Stale);
        }
        let mut mentions = Vec::with_capacity(d.mentions.len());
        for id in d.mentions {
            require(
                rows(&group["members"])?
                    .iter()
                    .any(|a| a.as_str() == Some(id.as_str())),
            )?;
            mentions.push(self.target(&id)?);
        }
        self.call(Intent::SendGroup {
            room: d.room,
            revision: d.revision,
            input: GroupInput {
                body: d.text,
                mentions,
                request,
                files: vec![],
            },
        })
    }
    fn tasks(&self, d: wire::TasksInput) -> Result<Value> {
        require(self.rights.tasks)?;
        // An untouched lane in a two-lane cursor is i64::MAX. Never round it
        // through a JavaScript number between pages.
        let before = d
            .before
            .as_deref()
            .map(serde_json::from_str)
            .transpose()
            .map_err(|_| Error::Invalid)?;
        let page = self.call(Intent::TaskEntries {
            active: d.active,
            before,
            limit: 32,
        })?;
        let mut items = Vec::new();
        for row in rows(&page["entries"])? {
            if self.permitted(&row["assistant"]) {
                items.push(json!({"run":row["run"],"assistant":row["assistant"],"title":row["title"],
                    "instruction":row["instruction"],"answer":row["answer"],"active":row["active"],"status":row["status"]}));
            }
        }
        let more = (!page["more"].is_null()).then(|| page["more"].to_string());
        Ok(json!({"items":items,"more":more}))
    }

    fn works(&self, d: wire::WorksInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        let page = self.call(Intent::WorkList {
            target,
            before: d.before,
            limit: 32,
        })?;
        let entries = rows(&page["items"])?;
        let items: Vec<_> = entries
            .iter()
            .filter(|row| row["assistant"] == d.assistant)
            .collect();
        let more = &page["more"];
        Ok(json!({"items":items,"more":more}))
    }
    fn work(&self, target: &Target, id: i64, before: Option<i64>) -> Result<Value> {
        require(self.rights.tasks)?;
        let mut page = self.call(Intent::WorkPage {
            target: target.clone(),
            id,
            before,
            limit: 12,
        })?;
        require(page["work"]["assistant"] == target.assistant)?;
        page["turns"] = self.turns(&page, target)?;
        page.as_object_mut()
            .ok_or(Error::Content)?
            .remove("checkpoint");
        Ok(page)
    }
    fn stop(&self, d: wire::StopInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        if let Some(id) = d.id {
            let page = self.work(&target, id, None)?;
            require(page["work"]["run"] == d.run && page["work"]["active"] == true)?;
        } else {
            let latest = self.call(Intent::LatestPrivate {
                target: target.clone(),
            })?;
            require(latest == d.run)?;
        }
        self.call(Intent::Stop { target, run: d.run })
    }
    fn usage(&self, d: wire::UsageInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        require(d.id.is_none() || self.rights.tasks)?;
        let m = self.call(Intent::Models {
            target: target.clone(),
        })?;
        let reading = self.call(Intent::ContextReading {
            target,
            thread: d.id,
            base: None,
            draft: Draft {
                text: d.text,
                files: vec![],
                group: None,
            },
        })?;
        if !reading.is_null() && reading["selection"] != m["revision"] {
            return Err(Error::Stale);
        }
        Ok(
            json!({"units":reading["units"],"limit":m["input_limit"],"tokens":m["selected"]["model"]["token_budget"]}),
        )
    }
}

/// A visitor can read visible text and verify its own submissions even after
/// send permission is withdrawn. No run id or owner-only response is returned.
#[cfg(windows)]
pub(in crate::local) fn visit<G>(host: &Resident, grant: &Grant, input: dalapp_resident::desktop_link::GuestRequest, authorize_send: impl FnOnce() -> Result<G>) -> Result<Value> {
    use dalapp_resident::desktop_link::GuestRequest;
    let c = Client { host, rights: &grant.rights, endpoint: Endpoint::Browser };
    match input {
        GuestRequest::Dialog { assistant, after } => {
            let page = host.visitor_dialog(c.target(&assistant)?, after, grant.rights.send)?;
            Ok(json!(page))
        }
        GuestRequest::Send { assistant, request, text, selection, policy, history } => {
            c.send(grant, wire::SendInput { assistant, request, text, selection, policy, history, file: None }, authorize_send)?;
            Ok(Value::Bool(true))
        }
        GuestRequest::Lookup { assistant, request } => {
            let _: i64 = decode(c.lookup(grant, &assistant, &request)?)?;
            Ok(Value::Bool(true))
        }
    }
}

/// All identity, permissions and approval evidence come from the resident.
/// Requests select only operations in the generated web contract.
#[cfg(target_os = "linux")]
pub(in crate::local) fn use_case(host: &Resident, grant: &Grant, data: Request) -> Result<Value> {
    dispatch(host, grant, data, Endpoint::Browser)
}

// Only the Windows endpoint and its paired owner can enter here. A browser
// session or guest grant cannot encode or deserialize local owner authority.
#[cfg(windows)]
pub(in crate::local) fn owner_case(
    host: &Resident, grant: &Grant, data: Request, root: &std::path::Path, phone: bool,
) -> Result<Value> {
    dispatch(host, grant, data, Endpoint::Owner { root, phone })
}

fn dispatch(host: &Resident, grant: &Grant, data: Request, endpoint: Endpoint<'_>) -> Result<Value> {
    let rights = &grant.rights;
    let c = Client {
        host,
        rights,
        endpoint,
    };
    let op = data.operation();
    let request = |id: &str| request_key(grant, id);
    let result = match data {
        Request::Directory(_) => c.directory(),
        Request::Dialog(d) => c.dialog(d),
        Request::Room(d) if rights.groups => c.room(d),
        Request::CreateGroup(d) if rights.groups && rights.send => {
            let members = d
                .members
                .iter()
                .map(|a| c.target(a))
                .collect::<Result<Vec<_>>>()?;
            let group = c.call(Intent::CreateGroup {
                title: d.title,
                announcement: None,
                members,
                moderated: true,
            })?;
            Ok(Client::visible_group(&group))
        }
        Request::Send(d) => c.send(grant, d, || Ok(())).map(Value::from),
        Request::Lookup(d) if rights.send => c.lookup(grant, &d.assistant, &d.request),
        Request::SendGroup(d) if rights.send => {
            let id = request(&d.request)?;
            c.send_group(d, id)
        }
        Request::LookupGroup(d) if rights.send => {
            c.group(d.room)?;
            c.call(Intent::PostReceipt {
                room: d.room,
                request: request(&d.request)?,
            })
        }
        Request::Stop(d) if rights.stop => c.stop(d),
        Request::StopGroup(d) if rights.stop && rights.groups => {
            if c.group(d.room)?["revision"] != d.revision {
                return Err(Error::Stale);
            }
            c.call(Intent::StopGroup {
                room: d.room,
                revision: d.revision,
            })
        }
        Request::Choose(d) if rights.send => {
            c.call(Intent::ChoosePreset {
                target: c.target(&d.assistant)?,
                expected: d.selection,
                service: d.service,
                service_revision: d.revision,
                model: d.name,
            })?;
            Ok(Value::Null)
        }
        Request::Usage(d) => c.usage(d),
        Request::Tasks(d) => c.tasks(d),
        Request::Works(d) if rights.tasks => c.works(d),
        Request::Work(d) => c.work(&c.target(&d.assistant)?, d.id, d.before),
        Request::Commission(d) if rights.tasks && rights.send => c.call(Intent::Commission {
            target: c.target(&d.assistant)?,
            request: request(&d.request)?,
            title: d.title,
            text: d.text,
            selection: d.selection,
            policy: d.policy,
        }),
        Request::CommissionReceipt(d) if rights.tasks && rights.send => {
            c.call(Intent::CommissionReceipt {
                target: c.target(&d.assistant)?,
                request: request(&d.request)?,
            })
        }
        Request::ContinueWork(d) if rights.tasks && rights.send => {
            let target = c.target(&d.assistant)?;
            let file = c.attached(&target, d.file)?;
            c.call(Intent::ContinueWork {
                target,
                file,
                input: WorkSubmission {
                    id: d.id,
                    expected: d.expected,
                    text: d.text,
                    selection: d.selection,
                    policy: d.policy,
                    request: request(&d.request)?,
                    compaction: decode(c.call(Intent::CompressionPreference {})?)?,
                },
            })
        }
        Request::LookupWork(d) if rights.tasks && rights.send => c.call(Intent::LookupWork {
            target: c.target(&d.assistant)?,
            id: d.id,
            request: request(&d.request)?,
        }),
        Request::Approvals(_) => Ok(json!(c.approvals()?)),
        Request::Decide(d) => c.decide(d),
        Request::ReviewBytes(d) => c.review_bytes(d),
        file if rights.files => c.files(file, grant),
        _ => Err(Error::Denied),
    }?;
    op.check_output(&result).map_err(|_| Error::Format)?;
    Ok(result)
}
