use super::{
    Audience, Kind, Resources,
    access::{self, Permit},
    delivery, files,
};
use crate::{Error, Result, Target, chat::ToolSpec, digest};
use rusqlite::Connection;
use serde_json::{Value, json};
use std::collections::HashSet;

#[derive(Clone)]
pub(super) struct Remote {
    pub grant: Permit,
    pub name: String,
    pub spec: ToolSpec,
}

#[derive(Clone, Copy)]
pub(super) struct Scope {
    pub private: bool,
    pub outbound: bool,
    pub write: bool,
}

pub(super) fn scope(db: &Connection, run: i64) -> Result<Scope> {
    let mut scope=db.query_row("SELECT r.scope=0,g.scope='owner',a.writable=1 AND a.policy=r.policy
        FROM runs r JOIN grants g ON g.id=r.origin JOIN assistants a ON a.id=r.assistant WHERE r.id=?",[run],
        |r|Ok(Scope{private:r.get(0)?,outbound:r.get(1)?,write:r.get(2)?}))?;
    if !scope.private && scope.write {
        scope.write = crate::channels::may_write(db, run)?;
    }
    Ok(scope)
}

fn schema(fields: Value, required: &[&str]) -> Value {
    json!({"type":"object","properties":fields,"required":required,"additionalProperties":false})
}
fn spec(name: &str, description: &str, properties: Value, required: &[&str]) -> ToolSpec {
    ToolSpec {
        name: name.into(),
        description: description.into(),
        parameters: schema(properties, required),
    }
}

fn descriptors(grant: &Permit, tools: Vec<super::McpTool>) -> Result<Vec<Remote>> {
    let mut names = HashSet::new();
    let mut bytes = 2;
    let mut out = Vec::new();
    for tool in tools {
        if tool.name.is_empty()
            || tool.name.len() > 128
            || !tool
                .name
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
            || !names.insert(tool.name.clone())
            || tool.input_schema["type"] != "object"
        {
            return Err(Error::Invalid);
        }
        let key = digest(
            format!(
                "{}:{}:{}:{}",
                grant.item.id, grant.epoch, grant.item.revision, tool.name
            )
            .as_bytes(),
        );
        let spec = ToolSpec {
            name: format!("mcp_{}", &key[..32]),
            description: format!("{} / {}: {}", grant.item.name, tool.name, tool.description),
            parameters: tool.input_schema,
        };
        bytes += serde_json::to_vec(&spec).map_err(|_| Error::Content)?.len()
            + usize::from(!out.is_empty());
        if bytes > 2 * 1024 * 1024 || out.len() >= crate::chat::MAX_TOOLS {
            return Err(Error::Budget);
        }
        out.push(Remote {
            grant: grant.clone(),
            name: tool.name,
            spec,
        });
    }
    Ok(out)
}

impl Resources<'_> {
    fn discover(
        &self,
        target: &Target,
        run: i64,
        grant: &Permit,
        remaining: usize,
    ) -> Result<Vec<ToolSpec>> {
        let cancelled = || {
            let Ok(state) = self.home.state() else {
                return true;
            };
            self.live(&state.db, target, run, true).is_err()
                || access::permit(&state.db, target, run, &grant.item.id, Kind::Mcp, true)
                    .as_ref()
                    .ok()
                    != Some(grant)
        };
        if cancelled() {
            return Err(Error::Stale);
        }
        let cached: Vec<_> = self
            .mcp
            .lock()
            .map_err(|_| Error::Poisoned)?
            .iter()
            .filter(|((r, _), v)| *r == run && v.grant == *grant)
            .map(|(_, v)| v.spec.clone())
            .collect();
        if !cached.is_empty() {
            return Ok(cached);
        }
        // Isolate a failed or over-budget service. Never cache a partial directory.
        let remote = self
            .host
            .discover(&grant.item, &cancelled)
            .and_then(|tools| descriptors(grant, tools));
        if cancelled() {
            return Err(Error::Stale);
        }
        let Ok(remote) = remote else {
            return Ok(Vec::new());
        };
        if remote.len() > remaining {
            return Ok(Vec::new());
        }
        let mut cache = self.mcp.lock().map_err(|_| Error::Poisoned)?;
        let mut specs = Vec::new();
        for v in remote {
            specs.push(v.spec.clone());
            cache.insert((run, v.spec.name.clone()), v);
        }
        Ok(specs)
    }

    pub(super) fn specs(&self, target: &Target, run: i64) -> Result<Vec<ToolSpec>> {
        let (scope, audience, (kinds, items)) = {
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, false)?;
            if db
                .prepare("SELECT 1 FROM res_parts WHERE run=?")?
                .exists([run])?
            {
                return Ok(Vec::new());
            }
            let scope = scope(db, run)?;
            let audience = delivery::route(db, run, false)?;
            if !scope.private && audience.is_none() {
                return Ok(Vec::new());
            }
            (scope, audience, access::inventory(db, target, run)?)
        };
        let mut tools = Vec::new();
        let string = json!({"type":"string"});
        let object = json!({"type":"object"});
        let available: Vec<_> = items
            .iter()
            .filter(|p| {
                !p.item.kind.service()
                    || (scope.write
                        && (scope.private
                            || matches!(p.item.kind, Kind::Image | Kind::Audio | Kind::Video))
                        && self.host.available(&p.item))
            })
            .collect();
        let has = |kind| available.iter().any(|p| p.item.kind == kind && p.write);
        let ids = |kind, write| json!({"oneOf":available.iter().filter(|p|p.item.kind==kind && (!write || p.write)).map(|p|json!({"const":p.item.id,"title":p.item.name})).collect::<Vec<_>>()});
        if scope.private {
            tools.push(spec(
                "history_search",
                "Search earlier turns of this assistant's private conversation history (including turns before compaction) for a literal query. Returns matching seq, question, answer and pinned flag.",
                json!({"query":string,"limit":{"type":"integer","minimum":1,"maximum":20}}),
                &["query"],
            ));
            for kind in [Kind::Memory, Kind::Skill] {
                let k = kind.as_str();
                if kinds.contains(&kind) {
                    tools.push(spec(&format!("{k}_search"),"Find authorized entries by literal name or body text. Returns items with id, owner (null for shared), name, body and revision.",json!({"query":string}),&["query"]));
                }
                if kind == Kind::Skill && kinds.contains(&kind) {
                    tools.push(spec("skill_read","Load one authorized skill by id to follow it in this run. Returns id, name, instructions and revision.",json!({"id":string}),&["id"]));
                }
                if scope.write {
                    tools.push(spec(
                        &format!("{k}_create"),
                        "Propose a new private entry for review. Returns id and revision.",
                        json!({"name":string,"body":string}),
                        &["name", "body"],
                    ));
                }
                if scope.write && has(kind) {
                    tools.push(spec(&format!("{k}_save"),"Propose a revision of an existing entry. Returns the saved id and revision.",json!({"id":string,"revision":{"type":"integer"},"name":string,"body":string}),&["id","revision","name","body"]));
                    tools.push(spec(&format!("{k}_delete"),"Propose deleting an entry at its current revision. Returns id and deleted.",json!({"id":string,"revision":{"type":"integer"}}),&["id","revision"]));
                }
            }
            if kinds.contains(&Kind::Project) {
                let project = ids(Kind::Project, false);
                let paging = |mut fields: Value| {
                    fields["offset"] = json!({"type":"integer","minimum":0});
                    fields["limit"] =
                        json!({"type":"integer","minimum":1,"maximum":files::PAGE_MAX});
                    fields
                };
                tools.push(spec(
                    "file_list",
                    "List current files whose path contains a literal fragment, by path. Default limit 100. Returns files and total.",
                    paging(json!({"project":project,"query":string})),
                    &["project", "query"],
                ));
                tools.push(spec(
                    "file_find",
                    "Find current files by case-insensitive glob. * and ? stay within a path segment, ** spans segments; a pattern without / matches file names. Default limit 100. Returns files and total.",
                    paging(json!({"project":project,"pattern":string})),
                    &["project", "pattern"],
                ));
                tools.push(spec(
                    "file_search",
                    "Search current UTF-8 files under an optional path prefix for literal text, case-insensitively, line by line. Default limit 100. Returns matches with path, version, line and text, total, and skipped paths not searched.",
                    paging(json!({"project":project,"text":string,"prefix":string})),
                    &["project", "text"],
                ));
                tools.push(spec(
                    "file_read",
                    "Read a UTF-8 file by version id. Returns version and text.",
                    json!({"project":project,"version":string}),
                    &["project", "version"],
                ));
                if has(Kind::Vision) || has(Kind::Office) {
                    let services: Vec<_> = available
                        .iter()
                        .filter(|p| matches!(p.item.kind, Kind::Vision | Kind::Office))
                        .map(|p| json!({"const":p.item.id,"title":p.item.name}))
                        .collect();
                    tools.push(spec("file_inspect","Inspect an exact document or media version. Returns verified format metadata.",json!({"project":project,"service":{"oneOf":services},"version":string,"format":{"enum":["docx","xlsx","pptx","image","video","audio"]}}),&["project","version","service","format"]));
                }
            }
        }
        if !scope.write {
            return Ok(tools);
        }
        if scope.private && scope.outbound {
            for (kind, name) in [(Kind::Retrieval, "retrieve"), (Kind::Web, "web_search")] {
                if has(kind) {
                    tools.push(spec(name,"Submit the query to the selected service after review. Returns service data.",json!({"service":ids(kind,true),"query":string}),&["service","query"]));
                }
            }
            if has(Kind::Project) && has(Kind::Command) {
                tools.push(spec("command","Run a registered isolated operation on an optional input version. Returns code, stdout and stderr.",json!({"service":ids(Kind::Command,true),"project":ids(Kind::Project,true),"input":string,"arguments":{"type":"array","items":string}}),&["service","project","arguments"]));
            }
        }
        if has(Kind::Project) {
            let destination = schema(
                json!({"project":ids(Kind::Project,true),"path":string,"base":{"type":["string","null"]}}),
                &["project", "path"],
            );
            if scope.private {
                tools.push(spec("file_write","Propose UTF-8 content. Supply the current base version id for an existing path. Returns version.",json!({"destination":destination,"text":string}),&["destination","text"]));
                let base = json!({"project":ids(Kind::Project,true),"path":string,"base":string});
                let mut edit = base.clone();
                edit["edits"] = json!({"type":"array","minItems":1,"items":schema(json!({"old":string,"new":string}),&["old","new"])});
                tools.push(spec("file_edit","Propose replacements in the current UTF-8 version base. Each old text must occur exactly once in base; replacements must not overlap. Returns version.",edit,&["project","path","base","edits"]));
                tools.push(spec("file_delete","Propose removing the current version base of a path. Earlier versions stay readable. Returns the removal version.",base,&["project","path","base"]));
                if has(Kind::Office) {
                    tools.push(spec("render_office","Create or edit an Office copy from an optional source version id. Returns version. A preview is private.",json!({"destination":destination,"service":ids(Kind::Office,true),"format":{"enum":["docx","xlsx","pptx"]},"spec":object,"source":string,"preview":{"type":"boolean"}}),&["destination","service","format","spec"]));
                }
            }
            if let Some(route) = audience
                && scope.outbound
            {
                for kind in [Kind::Image, Kind::Audio, Kind::Video] {
                    if has(kind)
                        && (!matches!(route, Audience::Delegated(_)) || kind == Kind::Image)
                    {
                        tools.push(spec(&format!("generate_{}",kind.as_str()),"Request one generated product after review. Returns version. Previews cannot be delivered.",json!({"destination":destination,"service":ids(kind,true),"spec":object,"preview":{"type":"boolean"}}),&["destination","service","spec"]));
                    }
                }
            }
        }
        if audience.is_some() {
            tools.push(spec("release_reply","Propose ordered text and product parts for this run. Each file is the exact version returned by its tool. Returns part count.",json!({"parts":{"type":"array","items":{"oneOf":[schema(json!({"text":string}),&["text"]),schema(json!({"file":object}),&["file"])]}}}),&["parts"]));
        }
        tools.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(tools)
    }

    pub(super) fn mcp_specs(
        &self,
        target: &Target,
        run: i64,
        slots: usize,
    ) -> Result<Vec<ToolSpec>> {
        let servers = {
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, false)?;
            let scope = scope(db, run)?;
            if !scope.private
                || !scope.write
                || !scope.outbound
                || db
                    .prepare("SELECT 1 FROM res_parts WHERE run=?")?
                    .exists([run])?
            {
                return Ok(Vec::new());
            }
            access::mcp_servers(db, target, run)?
        };
        let mut tools = Vec::new();
        {
            for grant in servers.iter().filter(|s| self.host.available(&s.item)) {
                let remaining = slots.saturating_sub(tools.len());
                if remaining == 0 {
                    break;
                }
                let batch = self.discover(target, run, grant, remaining)?;
                if batch.len() <= remaining {
                    tools.extend(batch);
                }
            }
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, false)?;
            let mut stmt = db.prepare("SELECT id FROM runs WHERE phase IN (?,?)")?;
            let active = stmt
                .query_map(
                    rusqlite::params![crate::Phase::Accepted, crate::Phase::Requesting],
                    |r| r.get::<_, i64>(0),
                )?
                .collect::<rusqlite::Result<HashSet<_>>>()?;
            self.mcp
                .lock()
                .map_err(|_| Error::Poisoned)?
                .retain(|(r, name), _| {
                    if *r == run {
                        tools.iter().any(|spec| spec.name == *name)
                    } else {
                        active.contains(r)
                    }
                });
        }
        tools.sort_by(|a, b| a.name.cmp(&b.name));
        Ok(tools)
    }
}
