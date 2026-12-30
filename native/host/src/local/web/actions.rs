//! Translate individual browser use cases. No browser-provided envelope,
//! target home, approval kind, request namespace or owner action is trusted.
use super::access::{Grant, Rights};
use super::*;
use dalapp_resident::Code;

struct Client<'a> {
    host: &'a Resident,
    rights: &'a Rights,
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
fn token(v: &Value) -> Result<&str> {
    let id = field(v, "request")?;
    if id.len() != 32 || !id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err(Error::Invalid);
    }
    Ok(id)
}
impl Client<'_> {
    fn call(&self, body: Value) -> Result<Value> {
        let intent: Intent = serde_json::from_value(body).map_err(|_| Error::Invalid)?;
        let envelope = Envelope {
            protocol: PROTOCOL,
            home: Some(self.host.identity().into()),
            intent,
        };
        match self.host.accept(envelope) {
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
    fn permitted(&self, a: &Value) -> bool {
        a.as_str()
            .is_some_and(|id| self.rights.assistants.contains(id))
    }
    fn target(&self, d: &Value) -> Result<Value> {
        require(self.permitted(&d["assistant"]))?;
        Ok(json!({"home":self.host.identity(),"assistant":d["assistant"]}))
    }
    fn group_allowed(&self, g: &Value) -> bool {
        self.rights.groups
            && g["members"].as_array().is_some_and(|members| {
                !members.is_empty() && members.iter().all(|a| self.permitted(a))
            })
    }
    fn group(&self, id: i64) -> Result<Value> {
        let g = self.call(json!({"action":"group","room":id}))?;
        require(self.group_allowed(&g))?;
        Ok(g)
    }

    fn list(&self, groups: bool) -> Result<Value> {
        let mut after = Value::Null;
        let mut items = Vec::new();
        loop {
            let data = self.call(
                json!({"action":if groups{"groups"}else{"contacts"},"after":after,"limit":40}),
            )?;
            let page = rows(&data)?;
            for row in page {
                if groups {
                    if self.group_allowed(row) {
                        items.push(row.clone());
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
    fn delivery(&self, target: &Value, run: &Value, audience: &Value) -> Result<Value> {
        match self.call(json!({"action":"released","target":target,"run":run,"audience":audience}))
        {
            Ok(reply) => products(&reply),
            Err(Error::Stale | Error::Missing | Error::Denied) => Ok(Value::Array(Vec::new())),
            Err(e) => Err(e),
        }
    }
    fn turns(&self, page: &Value, target: &Value) -> Result<Value> {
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
                        self.delivery(target, &turn["version"], &turn["audience"])?;
                }
            }
            records.push(record);
        }
        Ok(Value::Array(records))
    }

    fn attached(&self, d: &Value) -> Result<Value> {
        let a = &d["file"];
        if a.is_null() {
            return Ok(Value::Null);
        }
        require(self.rights.files)?;
        Ok(
            json!({"space":{"target":self.target(d)?,"project":a["project"],"epoch":a["epoch"],
            "revision":a["revision"]},"entry":a["entry"]}),
        )
    }

    fn dialog(&self, d: &Value) -> Result<Value> {
        let target = self.target(d)?;
        let history =
            self.call(json!({"action":"timeline","target":target,"after":d["after"],"limit":8}))?;
        let mut page = json!({"records":self.turns(&history,&target)?,"next":history["next"],"history":history["revision"],
            "selection":history["selection"],"policy":history["policy"]});
        let m = self.call(json!({"action":"models","target":target}))?;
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
    fn room(&self, d: &Value) -> Result<Value> {
        let room = number(d, "room")?;
        let group = self.group(room)?;
        let posts =
            self.call(json!({"action":"posts","room":room,"limit":24,"before":d["before"]}))?;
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
                    let target = self.target(&json!({"assistant":post["author"]}))?;
                    entry["run"] = post["delivery_run"].clone();
                    entry["products"] =
                        self.delivery(&target, &entry["run"], &json!({"group":room}))?;
                }
            }
            visible.push(entry);
        }
        let activity = self.call(json!({"action":"group_activity","room":room}))?;
        if self.group(room)? != group {
            return Err(Error::Stale);
        }
        let posts = rows(&posts)?;
        let before = if posts.len() == 24 {
            posts[0]["id"].clone()
        } else {
            Value::Null
        };
        Ok(json!({"group":group,"posts":visible,"before":before,"running":activity["running"]}))
    }
    fn send(&self, d: &Value, request: &str, lookup: bool) -> Result<Value> {
        require(self.rights.send)?;
        if let Some(room) = d["room"].as_i64() {
            let group = self.group(room)?;
            if lookup {
                return self.call(json!({"action":"post_receipt","room":room,"request":request}));
            }
            if group["revision"] != d["revision"] {
                return Err(Error::Stale);
            }
            let mut mentions = Vec::new();
            for id in rows(&d["mentions"])? {
                require(self.permitted(id) && rows(&group["members"])?.contains(id))?;
                mentions.push(json!({"home":self.host.identity(),"assistant":id}));
            }
            return self.call(
                json!({"action":"send_group","room":room,"revision":group["revision"],
                "input":{"body":d["text"],"mentions":mentions,"request":request,"files":[]}}),
            );
        }
        let target = self.target(d)?;
        if lookup {
            return self.call(json!({"action":"lookup","target":target,"request":request}));
        }
        self.call(json!({"action":"send","target":target,"request":request,"text":d["text"],
            "selection":d["selection"],"policy":d["policy"],"history":d["history"],"file":self.attached(d)?}))
    }

    fn tasks(&self, d: &Value) -> Result<Value> {
        require(self.rights.tasks)?;
        // An untouched lane in a two-lane cursor is i64::MAX. Never round it
        // through a JavaScript number between pages.
        let before = d["before"]
            .as_str()
            .map(serde_json::from_str::<Value>)
            .transpose()
            .map_err(|_| Error::Invalid)?;
        let page = self.call(
            json!({"action":"task_entries","active":d["active"],"before":before,"limit":32}),
        )?;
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

    fn approvals(&self) -> Result<Vec<Value>> {
        require(self.rights.review)?;
        let pending = self.call(json!({"action":"approvals"}))?;
        let mut items = Vec::new();
        for row in rows(&pending["channels"])? {
            if !self.permitted(&row["assistant"]) {
                continue;
            }
            let action = &row["action"];
            if let Some(room) = action["Publish"]["room"].as_i64() {
                if !self.rights.groups
                    || !self.group_allowed(&self.call(json!({"action":"group","room":room}))?)
                    || (!self.rights.files && !rows(&action["Publish"]["parts"])?.is_empty())
                {
                    continue;
                }
            } else if action.get("Delegate").is_some() {
                if !self.rights.tasks || !self.permitted(&action["Delegate"]["target"]) {
                    continue;
                }
            } else if action.get("Execute").is_none() || !self.rights.tasks {
                continue;
            }
            items.push(json!({"assistant":row["assistant"],"run":row["ticket"]["run"],"ticket":row["ticket"],
                "detail":action,"kind":"channel"}));
        }
        for row in rows(&pending["tools"])? {
            let a = &row["target"]["assistant"];
            if !self.permitted(a) {
                continue;
            }
            let audience = &row["recipient"];
            if let Some(room) = audience["group"].as_i64() {
                if !self.rights.groups
                    || !self.group_allowed(&self.call(json!({"action":"group","room":room}))?)
                {
                    continue;
                }
            } else if *audience != "private" && !self.rights.tasks {
                continue;
            }
            let check=match self.call(json!({"action":"inspect_review","target":row["target"],"operation":row["operation"],"run":row["run"]})){
                Ok(v)=>v,
                Err(Error::Stale|Error::Missing)=>continue,
                Err(e)=>return Err(e),
            };
            let kind = check["approval"]["action"].as_str();
            match kind {
                Some("approve_write" | "approve_large_write") if self.rights.write => {}
                Some(
                    "approve_private_reply" | "approve_private_media" | "approve_scoped_parts",
                ) if self.rights.files => {}
                Some("review") => {
                    if !self.rights.files
                        && (row["previous"].is_object()
                            || row["source"].is_object()
                            || rows(&row["resources"])?
                                .iter()
                                .any(|r| r["kind"] == "project"))
                    {
                        continue;
                    }
                }
                _ => continue,
            }
            let mut detail = json!({"recipient":audience});
            match kind {
                Some("approve_write") => detail["file"] = check["file"].clone(),
                Some("approve_large_write") => detail["large"] = check["large_write"].clone(),
                Some("approve_private_reply") => detail["reply"] = check["reply"].clone(),
                Some("approve_private_media") => {
                    detail["parts"] = check["private_media"]["parts"].clone()
                }
                Some("approve_scoped_parts") => {
                    detail["parts"] = check["scoped_parts"]["parts"].clone()
                }
                _ => {
                    detail["call"] = check["call"].clone();
                    detail["resources"] = row["resources"].clone();
                }
            }
            items.push(
                json!({"assistant":a,"run":row["run"],"operation":row["operation"],"kind":kind,
                "proof":check["approval"],"detail":detail}),
            );
        }
        Ok(items)
    }

    fn current(&self, d: &Value) -> Result<Value> {
        self.approvals()?
            .into_iter()
            .find(|r| {
                r["assistant"] == d["assistant"]
                    && r["run"] == d["run"]
                    && r["proof"] == d["proof"]
                    && r["ticket"] == d["ticket"]
                    && r["operation"] == d["operation"]
                    && r["kind"] == d["kind"]
            })
            .ok_or(Error::Stale)
    }
    fn review_bytes(&self, d: &Value) -> Result<Value> {
        require(self.rights.files)?;
        let target = self.target(d)?;
        let row = self.current(d)?;
        let mut read = json!({"target":target,"run":row["run"],"operation":row["operation"],"offset":d["offset"],"limit":65536});
        match field(&row, "kind")? {
            "approve_large_write" => {
                read["action"] = json!("read_review_write");
                read["side"] = d["side"].clone();
            }
            "approve_private_reply" | "approve_private_media" | "approve_scoped_parts" => {
                read["action"] = json!("read_review_reply");
                read["position"] = d["position"].clone();
            }
            _ => return Err(Error::Denied),
        }
        self.call(read)
    }
    fn decide(&self, d: &Value) -> Result<Value> {
        let target = self.target(d)?;
        let permit = d["allow"].as_bool().ok_or(Error::Invalid)?;
        let row = self.current(d)?;
        if row["kind"] == "channel" {
            return self.call(
                json!({"action":"decide","target":target,"ticket":row["ticket"],"approve":permit}),
            );
        }
        let mut action = if permit {
            row["proof"].clone()
        } else {
            json!({"action":"review","approve":false})
        };
        action["target"] = target;
        action["run"] = row["run"].clone();
        action["operation"] = row["operation"].clone();
        self.call(action)
    }

    fn files(&self, d: &Value, grant: &Grant, op: &str) -> Result<Value> {
        require(self.rights.files)?;
        let target = self.target(d)?;
        let space = json!({"target":target,"project":d["project"],"revision":d["revision"],"epoch":d["epoch"]});
        let browse = |operation: Value| {
            self.call(json!({"action":"workspace","space":space,"operation":operation}))
        };
        match op {
            "projects" => {
                let projects =
                    self.call(json!({"action":"project_permissions","target":target}))?;
                Ok(
                    json!({"items":projects,"max_input":dalapp_kernel::resources::MAX_INPUT_BYTES,
                    "max_preview":dalapp_kernel::resources::PREVIEW_BYTES}),
                )
            }
            "list" => browse(
                json!({"op":"list","path":d["path"],"query":d["query"],"offset":d["offset"]}),
            ),
            "preview" | "quote" => browse(json!({"op":op,"entry":d["entry"]})),
            "export" => browse(json!({"op":"export","entry":d["entry"],"offset":d["offset"]})),
            "folder" if self.rights.write => {
                browse(json!({"op":"folder","directory":d["directory"],"name":d["name"]}))
            }
            "upload" if self.rights.write => {
                let choice = browse(
                    json!({"op":"new","directory":d["directory"],"name":d["name"],"import":false}),
                )?;
                let id = format!("{}:{}", grant.id, token(d)?);
                self.call(
                    json!({"action":"receive","block":{"offset":d["offset"],"bytes":d["bytes"],
                    "transfer":{"id":id,"choice":choice,"digest":d["digest"],"size":d["size"]}}}),
                )
            }
            "save" if self.rights.write => {
                let choice = browse(json!({"op":"edit","entry":d["entry"]}))?;
                self.call(json!({"action":"upload_text","choice":choice,"text":d["text"]}))
            }
            "attachment" => {
                if !d["id"].is_null() {
                    require(self.rights.tasks)?;
                }
                self.call(
                    json!({"action":"attachment","target":target,"thread":d["id"],
                    "id":d["attachment"],"offset":d["offset"]}),
                )
            }
            "download" => {
                let audience = if let Some(room) = d["room"].as_i64() {
                    let group = self.group(room)?;
                    require(rows(&group["members"])?.contains(&d["assistant"]))?;
                    json!({"group":room})
                } else if let Some(id) = d["id"].as_i64() {
                    require(self.rights.tasks)?;
                    json!({"work":id})
                } else {
                    json!("private")
                };
                let reply = self.call(
                    json!({"action":"released","target":target,"run":d["run"],"audience":audience}),
                )?;
                let pos = usize::try_from(number(d, "position")?).map_err(|_| Error::Invalid)?;
                if !reply["parts"][pos]["file"].is_object()
                    || reply["parts"][pos]["file"]["digest"] != d["digest"]
                {
                    return Err(Error::Stale);
                }
                self.call(json!({"action":"download","target":target,"reply":reply,"position":pos,"offset":d["offset"]}))
            }
            _ => Err(Error::Denied),
        }
    }
}

impl Client<'_> {
    fn work(&self, op: &str, d: &Value, grant: &Grant) -> Result<Value> {
        require(self.rights.tasks)?;
        let target = self.target(d)?;
        let id = &d["id"];
        match op {
            "works" => {
                let page = self.call(
                    json!({"action":"work_list","target":target,"before":d["before"],"limit":32}),
                )?;
                let entries = rows(&page)?;
                let items: Vec<_> = entries
                    .iter()
                    .filter(|row| row["assistant"] == d["assistant"])
                    .collect();
                let more = if entries.len() == 32 {
                    entries.last().map(|row| &row["run"])
                } else {
                    None
                };
                Ok(json!({"items":items,"more":more}))
            }
            "work" => {
                let mut page=self.call(json!({"action":"work_page","target":target,"id":id,"before":d["before"],"limit":12}))?;
                require(page["work"]["assistant"] == d["assistant"])?;
                page["turns"] = self.turns(&page, &target)?;
                page.as_object_mut()
                    .ok_or(Error::Content)?
                    .remove("checkpoint");
                Ok(page)
            }
            _ => {
                require(self.rights.send)?;
                let request = request_id(d, grant)?;
                match op{
                    "commission"=>self.call(json!({"action":"commission","target":target,"title":d["title"],"text":d["text"],
                        "request":request,"selection":d["selection"],"policy":d["policy"]})),
                    "commission_receipt"=>self.call(json!({"action":"commission_receipt","target":target,"request":request})),
                    "continue_work"=>self.call(json!({"action":"continue_work","target":target,"file":self.attached(d)?,
                        "input":{"id":id,"request":request,"expected":d["expected"],"text":d["text"],"selection":d["selection"],
                            "policy":d["policy"],"compaction":self.call(json!({"action":"compression_preference"}))?}})),
                    "lookup_work"=>self.call(json!({"action":"lookup_work","target":target,"id":id,"request":request})),
                    _=>Err(Error::Denied)
                }
            }
        }
    }
}

fn request_id(d: &Value, grant: &Grant) -> Result<String> {
    Ok(format!("web:{}:{}", grant.id, token(d)?))
}

pub(super) fn use_case(host: &Resident, grant: &Grant, d: &Value) -> Result<Value> {
    let rights = &grant.rights;
    let c = Client { host, rights };
    let op = field(d, "op")?;
    match op {
        "directory" => c.directory(),
        "dialog" => c.dialog(d),
        "room" if rights.groups => c.room(d),
        "create_group" if rights.groups && rights.send => {
            let members = rows(&d["members"])?
                .iter()
                .map(|a| c.target(&json!({"assistant":a})))
                .collect::<Result<Vec<_>>>()?;
            c.call(json!({"action":"create_group","title":d["title"],"members":members,"moderated":true}))
        }
        "send" | "lookup" => c.send(d, &request_id(d, grant)?, op == "lookup"),
        "stop" if rights.stop => {
            let target = c.target(d)?;
            if d["id"].is_i64() {
                let page = c.work("work", d, grant)?;
                require(page["work"]["run"] == d["run"] && page["work"]["active"] == true)?;
            } else {
                let latest = c.call(json!({"action":"latest_private","target":target}))?;
                require(latest.is_i64() && latest == d["run"])?;
            }
            c.call(json!({"action":"stop","target":target,"run":d["run"]}))
        }
        "stop_group" if rights.stop && rights.groups => {
            let group = c.group(number(d, "room")?)?;
            if group["revision"] != d["revision"] {
                return Err(Error::Stale);
            }
            c.call(json!({"action":"stop_group","room":d["room"],"revision":group["revision"]}))
        }
        "choose" if rights.send => {
            c.call(
                json!({"action":"choose_preset","target":c.target(d)?,"expected":d["selection"],
                "service":d["service"],"service_revision":d["revision"],"model":d["name"]}),
            )?;
            Ok(Value::Null)
        }
        "usage" => {
            let target = c.target(d)?;
            if !d["id"].is_null() {
                require(rights.tasks)?;
            }
            let m = c.call(json!({"action":"models","target":target}))?;
            let read = c.call(
                json!({"action":"context_reading","target":target,"thread":d["id"],
                "draft":{"text":d["text"],"files":[]}}),
            )?;
            if !read.is_null() && read["selection"] != m["revision"] {
                return Err(Error::Stale);
            }
            Ok(
                json!({"units":read["units"],"limit":m["input_limit"],"tokens":m["selected"]["model"]["token_budget"]}),
            )
        }
        "group_attachment" if rights.files && rights.groups => {
            let room = number(d, "room")?;
            let group = c.group(room)?;
            let block=c.call(json!({"action":"group_attachment","room":room,"post":d["post"],"id":d["attachment"],"offset":d["offset"]}))?;
            if c.group(room)? != group {
                return Err(Error::Stale);
            }
            Ok(block)
        }
        "tasks" => c.tasks(d),
        "works" | "work" | "commission" | "commission_receipt" | "continue_work"
        | "lookup_work" => c.work(op, d, grant),
        "approvals" => Ok(Value::Array(c.approvals()?)),
        "decide" => c.decide(d),
        "review_bytes" => c.review_bytes(d),
        "projects" | "list" | "preview" | "quote" | "export" | "folder" | "upload" | "save"
        | "attachment" | "download" => c.files(d, grant, op),
        _ => Err(Error::Denied),
    }
}
