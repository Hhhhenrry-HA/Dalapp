use super::{
    Audience, File, FileVersion, Kind, Part, Resources, Review,
    access::{self, Permit},
    catalog::{self, Remote},
    delivery,
    files::{self, Destination, Replace},
};
use crate::{
    Error, Result, Target,
    chat::{ToolCall, ToolResult, ToolSpec, Tools},
    digest,
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Search {
    query: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Load {
    id: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct List {
    project: String,
    query: String,
    #[serde(default)]
    offset: usize,
    limit: Option<usize>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Find {
    project: String,
    pattern: String,
    #[serde(default)]
    offset: usize,
    limit: Option<usize>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Grep {
    project: String,
    text: String,
    #[serde(default)]
    prefix: String,
    #[serde(default)]
    offset: usize,
    limit: Option<usize>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Create {
    pub name: String,
    pub body: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Remove {
    pub id: String,
    pub revision: i64,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct HistorySearch {
    query: String,
    #[serde(default)]
    limit: Option<usize>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Edit {
    project: String,
    path: String,
    base: String,
    edits: Vec<Replace>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Erase {
    project: String,
    path: String,
    base: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Read {
    project: String,
    version: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Inspect {
    project: String,
    version: String,
    service: String,
    format: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Save {
    pub id: String,
    pub revision: i64,
    pub name: String,
    pub body: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Write {
    pub destination: Destination,
    pub text: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Office {
    pub destination: Destination,
    pub service: String,
    pub format: String,
    pub spec: Value,
    pub source: Option<String>,
    #[serde(default)]
    pub preview: bool,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Generate {
    pub destination: Destination,
    pub service: String,
    pub spec: Value,
    #[serde(default)]
    pub preview: bool,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Command {
    pub project: String,
    pub service: String,
    pub input: Option<String>,
    pub arguments: Vec<String>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Query {
    pub service: String,
    pub query: String,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Release {
    parts: Vec<Part>,
}

pub(super) enum Work {
    Create(Kind, Create),
    Save(Kind, Save),
    Remove(Kind, Remove),
    /// `text` is the base with `edits` applied, computed once at reservation.
    Edit {
        destination: Destination,
        edits: Vec<Replace>,
        text: String,
    },
    Delete(Destination),
    Write(Write),
    Office(Office),
    Generate(Kind, Generate),
    Command(Command),
    Query(Kind, Query),
    Mcp(Remote),
    Release(Vec<Part>),
}

impl Work {
    pub fn external(&self) -> bool {
        matches!(
            self,
            Self::Generate(..) | Self::Command(_) | Self::Query(..) | Self::Mcp(_)
        )
    }
    pub fn destination(&self) -> Option<&Destination> {
        match self {
            Self::Write(w) => Some(&w.destination),
            Self::Office(o) => Some(&o.destination),
            Self::Generate(_, g) => Some(&g.destination),
            Self::Edit { destination, .. } | Self::Delete(destination) => Some(destination),
            _ => None,
        }
    }
    fn project(&self) -> Option<&str> {
        if let Self::Command(c) = self {
            return Some(&c.project);
        }
        self.destination().map(|d| d.project.as_str())
    }
    fn service(&self) -> Option<(Kind, &str)> {
        match self {
            Self::Office(o) => Some((Kind::Office, &o.service)),
            Self::Command(c) => Some((Kind::Command, &c.service)),
            Self::Generate(k, g) => Some((*k, &g.service)),
            Self::Query(k, q) => Some((*k, &q.service)),
            Self::Mcp(m) => Some((Kind::Mcp, &m.grant.item.id)),
            _ => None,
        }
    }
}

pub(super) struct Plan {
    pub standalone: bool,
    pub work: Work,
    pub preview: Review,
    pub source: Option<File>,
    pub grants: Vec<Permit>,
    pub issued: i64,
}
impl Plan {
    pub fn service(&self) -> Option<&super::Item> {
        self.grants
            .iter()
            .find(|p| p.item.kind.service())
            .map(|p| &p.item)
    }

    pub fn recheck(&self, db: &Connection) -> Result<()> {
        let review = &self.preview;
        for p in &self.grants {
            if &access::permit(
                db,
                &review.target,
                review.run,
                &p.item.id,
                p.item.kind,
                true,
            )? != p
            {
                return Err(Error::Stale);
            }
        }
        if review.audience.is_some() && delivery::route(db, review.run, false)? != review.audience {
            return Err(Error::Stale);
        }
        if let Some(project) = self.work.project() {
            files::unlocked(db, project, Some(&review.operation))?;
        }
        if let Some(dest) = self.work.destination()
            && dest.check(db)? != review.previous
        {
            return Err(Error::Stale);
        }
        if let Some(source) = &self.source {
            let v = &source.version;
            if files::load(db, &v.project, &v.id, None)?.version != *v {
                return Err(Error::Stale);
            }
        }
        if let Work::Release(parts) = &self.work {
            delivery::check(db, &review.target, review.run, parts)?;
        }
        Ok(())
    }
}

fn parse<T: DeserializeOwned>(call: &ToolCall) -> Result<T> {
    serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)
}

fn office(format: &str) -> bool {
    matches!(format, "docx" | "xlsx" | "pptx")
}

const FILE_WRITE: &str = "file_write";
const FILE_EDIT: &str = "file_edit";
const PAGE_DEFAULT: usize = 100;

fn page(limit: Option<usize>) -> Result<usize> {
    files::page_limit(limit.unwrap_or(PAGE_DEFAULT))
}

fn destination(project: String, path: String, base: String) -> Destination {
    Destination {
        project,
        path,
        base: Some(base),
    }
}

/// The exact text an edit would save: the base version with each replacement applied.
fn edited(db: &Connection, base: &FileVersion, edits: &[Replace]) -> Result<String> {
    let file = files::load(db, &base.project, &base.id, None)?;
    let text = String::from_utf8(file.bytes).map_err(|_| Error::Invalid)?;
    files::apply(&text, edits)
}
const RELEASE_REPLY: &str = "release_reply";
const MAX_PREVIEW: usize = 64 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WriteSide {
    Before,
    After,
}

impl Resources<'_> {
    fn waiting(&self, db: &Connection, view: &Review) -> Result<()> {
        self.live(db, &view.target, view.run, true)?;
        let action = super::effects::status(db, &view.operation)?;
        if action.run != view.run || action.state != super::Effect::Waiting {
            return Err(Error::Stale);
        }
        Ok(())
    }

    /// A bounded, fully readable reply to this private conversation only. The
    /// panel reads the exact saved text for each file through written_chunk.
    pub fn inspect_private_reply(&self, view: &Review) -> Result<Option<Vec<Part>>> {
        if !view.private
            || view.call.name != RELEASE_REPLY
            || view.audience != Some(Audience::Private)
        {
            return Ok(None);
        }
        let parts = parse::<Release>(&view.call)?.parts;
        let mut remaining = MAX_PREVIEW;
        for part in &parts {
            let size = match part {
                Part::Text(text) => text.len(),
                Part::File(v) if v.kind == "text" => v.size,
                _ => return Ok(None),
            };
            let Some(left) = remaining.checked_sub(size) else {
                return Ok(None);
            };
            remaining = left;
        }
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        if delivery::check(db, &view.target, view.run, &parts)? != Audience::Private {
            return Err(Error::Stale);
        }
        Ok(Some(parts))
    }

    /// Owner projection for one pending local text write. Never replace a large or
    /// non-text base with an empty/partial preview that could be approved as new.
    pub fn inspect_write(&self, view: &Review) -> Result<Option<Value>> {
        if view.call.name != FILE_WRITE && view.call.name != FILE_EDIT {
            return Ok(None);
        }
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        let Write { destination, text } = if view.call.name == FILE_WRITE {
            parse(&view.call)?
        } else {
            let edit: Edit = parse(&view.call)?;
            let base = view.previous.as_ref().ok_or(Error::Stale)?;
            if base.id != edit.base {
                return Err(Error::Stale);
            }
            if base.size > MAX_PREVIEW {
                return Ok(None);
            }
            Write {
                text: edited(db, base, &edit.edits)?,
                destination: destination(edit.project, edit.path, edit.base),
            }
        };
        let grant = access::permit(
            db,
            &view.target,
            view.run,
            &destination.project,
            Kind::Project,
            true,
        )?;
        if view.resources.as_slice() != std::slice::from_ref(&grant.item)
            || files::head(db, &destination.project, &destination.path)? != view.previous
        {
            return Err(Error::Stale);
        }
        if text.len() > MAX_PREVIEW
            || !access::unambiguous_project(db, &view.target, &grant.item.name)?
        {
            return Ok(None);
        }
        let before = if let Some(old) = &view.previous {
            if old.size > MAX_PREVIEW {
                return Ok(None);
            }
            let file = files::load(db, &old.project, &old.id, None)?;
            let Ok(original) = String::from_utf8(file.bytes) else {
                return Ok(None);
            };
            Some(json!({"revision":old.revision,"text":original}))
        } else {
            None
        };
        Ok(Some(
            json!({"project":grant.item.name,"shared":grant.item.owner.is_none(),
            "path":destination.path,"before":before,"after":text}),
        ))
    }

    fn resolve_write(
        &self,
        db: &Connection,
        view: &Review,
    ) -> Result<Option<(access::Permit, Write)>> {
        if view.call.name != FILE_WRITE && view.call.name != FILE_EDIT {
            return Ok(None);
        }
        self.waiting(db, view)?;
        let write = if view.call.name == FILE_WRITE {
            parse(&view.call)?
        } else {
            let edit: Edit = parse(&view.call)?;
            let base = view.previous.as_ref().ok_or(Error::Stale)?;
            if base.id != edit.base {
                return Err(Error::Stale);
            }
            Write {
                text: edited(db, base, &edit.edits)?,
                destination: destination(edit.project, edit.path, edit.base),
            }
        };
        let grant = access::permit(
            db,
            &view.target,
            view.run,
            &write.destination.project,
            Kind::Project,
            true,
        )?;
        if view.resources.as_slice() != std::slice::from_ref(&grant.item)
            || files::head(db, &write.destination.project, &write.destination.path)?
                != view.previous
        {
            return Err(Error::Stale);
        }
        if !access::unambiguous_project(db, &view.target, &grant.item.name)? {
            return Ok(None);
        }
        Ok(Some((grant, write)))
    }

    /// Dedicated owner projection for a pending write/edit that cannot be shown
    /// inline as <=64 KiB plain text (either >64 KiB or replacing non-UTF-8 bytes).
    /// Returns exact destination metadata and content digests for chunked inspection
    /// and hash-pinned dedicated approval (`approve_large_write`).
    pub fn inspect_large_write(&self, view: &Review) -> Result<Option<Value>> {
        let state = self.home.state()?;
        let db = &state.db;
        let Some((grant, write)) = self.resolve_write(db, view)? else {
            return Ok(None);
        };
        let prev_non_text = if let Some(old) = &view.previous {
            let file = files::load(db, &old.project, &old.id, None)?;
            std::str::from_utf8(&file.bytes).is_err()
        } else {
            false
        };
        let too_large = write.text.len() > MAX_PREVIEW
            || view
                .previous
                .as_ref()
                .is_some_and(|old| old.size > MAX_PREVIEW);
        if !too_large && !prev_non_text {
            return Ok(None);
        }
        let reason = if too_large { "too_large" } else { "non_text" };
        let previous = view.previous.as_ref().map(|old| {
            json!({
                "id": old.id,
                "revision": old.revision,
                "size": old.size,
                "kind": old.kind,
                "sha256": old.digest,
            })
        });
        Ok(Some(json!({
            "project": grant.item.name,
            "shared": grant.item.owner.is_none(),
            "path": write.destination.path,
            "previous": previous,
            "after_bytes": write.text.len(),
            "after_sha256": digest(write.text.as_bytes()),
            "reason": reason,
        })))
    }

    /// Read a verified chunk (`<= 64 KiB`) of the original (`Before`) or proposed
    /// (`After`) bytes of a pending write/edit operation.
    pub fn inspect_write_chunk(
        &self,
        view: &Review,
        side: WriteSide,
        offset: usize,
        limit: usize,
    ) -> Result<Vec<u8>> {
        if limit == 0 || limit > MAX_PREVIEW {
            return Err(Error::Invalid);
        }
        let state = self.home.state()?;
        let db = &state.db;
        let Some((_, write)) = self.resolve_write(db, view)? else {
            return Err(Error::Stale);
        };
        let bytes: Vec<u8> = match side {
            WriteSide::Before => {
                let old = view.previous.as_ref().ok_or(Error::Missing)?;
                files::load(db, &old.project, &old.id, None)?.bytes
            }
            WriteSide::After => write.text.into_bytes(),
        };
        if offset > bytes.len() {
            return Err(Error::Invalid);
        }
        let end = offset.saturating_add(limit).min(bytes.len());
        Ok(bytes[offset..end].to_vec())
    }

    /// Dedicated owner projection for a private `release_reply` containing media/non-text
    /// parts or exceeding the 64 KiB inline preview budget. Pins every part's exact
    /// size and SHA-256 into `parts_sha256` for dedicated `approve_private_media`.
    pub fn inspect_private_media(&self, view: &Review) -> Result<Option<Value>> {
        if !view.private
            || view.call.name != RELEASE_REPLY
            || view.audience != Some(Audience::Private)
        {
            return Ok(None);
        }
        let parts = parse::<Release>(&view.call)?.parts;
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        if delivery::check(db, &view.target, view.run, &parts)? != Audience::Private {
            return Err(Error::Stale);
        }
        let mut total_bytes = 0usize;
        let mut text_only = true;
        let mut commit_input = String::new();
        let mut items = Vec::with_capacity(parts.len());
        for (position, part) in parts.iter().enumerate() {
            match part {
                Part::Text(text) => {
                    let hash = digest(text.as_bytes());
                    total_bytes = total_bytes.saturating_add(text.len());
                    commit_input.push_str(&format!("t:{position}:{}:{hash};", text.len()));
                    items.push(json!({
                        "position": position,
                        "kind": "text",
                        "bytes": text.len(),
                        "sha256": hash,
                    }));
                }
                Part::File(v) => {
                    total_bytes = total_bytes.saturating_add(v.size);
                    if v.kind != "text" {
                        text_only = false;
                    }
                    commit_input.push_str(&format!(
                        "f:{position}:{}:{}:{}:{};",
                        v.id, v.kind, v.size, v.digest
                    ));
                    items.push(json!({
                        "position": position,
                        "kind": v.kind,
                        "id": v.id,
                        "project": v.project,
                        "path": v.path,
                        "revision": v.revision,
                        "bytes": v.size,
                        "sha256": v.digest,
                    }));
                }
            }
        }
        if text_only && total_bytes <= MAX_PREVIEW {
            return Ok(None);
        }
        Ok(Some(json!({
            "parts": items,
            "total_bytes": total_bytes,
            "parts_sha256": digest(commit_input.as_bytes()),
        })))
    }

    /// Read a verified chunk (`<= 64 KiB`) of any part of a pending private reply
    /// directly from its original text or sealed file version before approval.
    pub fn inspect_reply_chunk(
        &self,
        view: &Review,
        position: usize,
        offset: usize,
        limit: usize,
    ) -> Result<Vec<u8>> {
        if limit == 0 || limit > MAX_PREVIEW {
            return Err(Error::Invalid);
        }
        if !view.private
            || view.call.name != RELEASE_REPLY
            || view.audience != Some(Audience::Private)
        {
            return Err(Error::Stale);
        }
        let parts = parse::<Release>(&view.call)?.parts;
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        if delivery::check(db, &view.target, view.run, &parts)? != Audience::Private {
            return Err(Error::Stale);
        }
        let part = parts.get(position).ok_or(Error::Invalid)?;
        let bytes: Vec<u8> = match part {
            Part::Text(text) => text.as_bytes().to_vec(),
            Part::File(v) => files::load(db, &v.project, &v.id, None)?.bytes,
        };
        if offset > bytes.len() {
            return Err(Error::Invalid);
        }
        let end = offset.saturating_add(limit).min(bytes.len());
        Ok(bytes[offset..end].to_vec())
    }

    /// Verified structured summary for any waiting operation, including large or
    /// non-text writes, deletes, binary/large replies, office renders, commands,
    /// and external service calls. Never fabricates or truncates a text diff.
    pub fn inspect_summary(&self, view: &Review) -> Result<Value> {
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        for item in &view.resources {
            let grant = access::permit(db, &view.target, view.run, &item.id, item.kind, true)?;
            if grant.item != *item {
                return Err(Error::Stale);
            }
        }
        let resources: Vec<_> = view
            .resources
            .iter()
            .map(|r| {
                json!({
                    "id": r.id,
                    "revision": r.revision,
                    "name": r.name,
                    "kind": r.kind,
                    "shared": r.owner.is_none(),
                })
            })
            .collect();
        let detail = match view.call.name.as_str() {
            FILE_WRITE | FILE_EDIT => {
                let (dest, proposed_bytes) = if view.call.name == FILE_WRITE {
                    let w: Write = parse(&view.call)?;
                    let bytes = w.text.len();
                    (w.destination, Some(bytes))
                } else {
                    let e: Edit = parse(&view.call)?;
                    let base = view.previous.as_ref().ok_or(Error::Stale)?;
                    if base.id != e.base {
                        return Err(Error::Stale);
                    }
                    let proposed = if base.size <= super::MAX_FILE_BYTES {
                        edited(db, base, &e.edits).ok().map(|s| s.len())
                    } else {
                        None
                    };
                    (destination(e.project, e.path, e.base), proposed)
                };
                if files::head(db, &dest.project, &dest.path)? != view.previous {
                    return Err(Error::Stale);
                }
                let grant = access::permit(
                    db,
                    &view.target,
                    view.run,
                    &dest.project,
                    Kind::Project,
                    true,
                )?;
                let previous_non_text = if let Some(old) = &view.previous {
                    if old.size <= MAX_PREVIEW {
                        let file = files::load(db, &old.project, &old.id, None)?;
                        std::str::from_utf8(&file.bytes).is_err()
                    } else {
                        false
                    }
                } else {
                    false
                };
                let omitted_reason =
                    if !access::unambiguous_project(db, &view.target, &grant.item.name)? {
                        Some("ambiguous_project_name")
                    } else if view.previous.as_ref().is_some_and(|p| p.size > MAX_PREVIEW)
                        || proposed_bytes.is_none_or(|n| n > MAX_PREVIEW)
                    {
                        Some("too_large")
                    } else if previous_non_text {
                        Some("non_text")
                    } else {
                        None
                    };
                json!({
                    "project": {"id": grant.item.id, "name": grant.item.name, "shared": grant.item.owner.is_none()},
                    "path": dest.path,
                    "previous": view.previous,
                    "proposed_bytes": proposed_bytes,
                    "inline_preview": omitted_reason.is_none(),
                    "omitted_reason": omitted_reason,
                })
            }
            "file_delete" => {
                let e: Erase = parse(&view.call)?;
                let base = view.previous.as_ref().ok_or(Error::Stale)?;
                if base.id != e.base || files::head(db, &e.project, &e.path)? != view.previous {
                    return Err(Error::Stale);
                }
                let grant =
                    access::permit(db, &view.target, view.run, &e.project, Kind::Project, true)?;
                json!({
                    "project": {"id": grant.item.id, "name": grant.item.name, "shared": grant.item.owner.is_none()},
                    "path": e.path,
                    "target": view.previous,
                })
            }
            RELEASE_REPLY => {
                let parts = parse::<Release>(&view.call)?.parts;
                let audience = delivery::check(db, &view.target, view.run, &parts)?;
                if view.audience != Some(audience) {
                    return Err(Error::Stale);
                }
                let mut total_bytes: usize = 0;
                let mut text_only = true;
                let items: Vec<_> = parts
                    .iter()
                    .map(|p| match p {
                        Part::Text(t) => {
                            total_bytes = total_bytes.saturating_add(t.len());
                            json!({"kind": "text", "bytes": t.len()})
                        }
                        Part::File(v) => {
                            total_bytes = total_bytes.saturating_add(v.size);
                            if v.kind != "text" {
                                text_only = false;
                            }
                            json!({"kind": "file", "version": v})
                        }
                    })
                    .collect();
                let inline_preview = view.private
                    && audience == Audience::Private
                    && text_only
                    && total_bytes <= MAX_PREVIEW;
                json!({
                    "audience": audience,
                    "parts": items,
                    "total_bytes": total_bytes,
                    "inline_preview": inline_preview,
                })
            }
            "render_office" => {
                let o: Office = parse(&view.call)?;
                json!({
                    "project": o.destination.project,
                    "path": o.destination.path,
                    "service": o.service,
                    "format": o.format,
                    "preview": o.preview,
                    "previous": view.previous,
                    "source": view.source,
                })
            }
            "generate_image" | "generate_audio" | "generate_video" => {
                let g: Generate = parse(&view.call)?;
                json!({
                    "project": g.destination.project,
                    "path": g.destination.path,
                    "service": g.service,
                    "preview": g.preview,
                    "previous": view.previous,
                })
            }
            "command" => {
                let c: Command = parse(&view.call)?;
                json!({
                    "project": c.project,
                    "service": c.service,
                    "has_input": view.source.is_some(),
                    "source": view.source,
                    "arguments_count": c.arguments.len(),
                })
            }
            "web_search" | "retrieve" => {
                let q: Query = parse(&view.call)?;
                json!({"service": q.service, "query": q.query})
            }
            _ => json!({
                "previous": view.previous,
                "source": view.source,
            }),
        };
        Ok(json!({
            "tool": view.call.name,
            "resources": resources,
            "detail": detail,
        }))
    }

    fn work(&self, call: &ToolCall, run: i64) -> Result<Work> {
        Ok(match call.name.as_str() {
            "memory_create" => Work::Create(Kind::Memory, parse(call)?),
            "skill_create" => Work::Create(Kind::Skill, parse(call)?),
            "memory_save" => Work::Save(Kind::Memory, parse(call)?),
            "skill_save" => Work::Save(Kind::Skill, parse(call)?),
            "memory_delete" => Work::Remove(Kind::Memory, parse(call)?),
            "skill_delete" => Work::Remove(Kind::Skill, parse(call)?),
            FILE_WRITE => Work::Write(parse(call)?),
            FILE_EDIT => {
                let e: Edit = parse(call)?;
                Work::Edit {
                    destination: destination(e.project, e.path, e.base),
                    edits: e.edits,
                    text: String::new(),
                }
            }
            "file_delete" => {
                let e: Erase = parse(call)?;
                Work::Delete(destination(e.project, e.path, e.base))
            }
            "render_office" => Work::Office(parse(call)?),
            "generate_image" => Work::Generate(Kind::Image, parse(call)?),
            "generate_audio" => Work::Generate(Kind::Audio, parse(call)?),
            "generate_video" => Work::Generate(Kind::Video, parse(call)?),
            "command" => Work::Command(parse(call)?),
            "web_search" => Work::Query(Kind::Web, parse(call)?),
            "retrieve" => Work::Query(Kind::Retrieval, parse(call)?),
            RELEASE_REPLY => Work::Release(parse::<Release>(call)?.parts),
            _ => Work::Mcp(
                self.mcp
                    .lock()
                    .map_err(|_| Error::Poisoned)?
                    .get(&(run, call.name.clone()))
                    .cloned()
                    .ok_or(Error::Denied)?,
            ),
        })
    }

    /// Read tools do not create an effects journal. Inspection releases the SQLite mutex
    /// while the bounded local codec runs, then checks both grants again.
    fn read(
        &self,
        target: &Target,
        run: i64,
        call: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<Value> {
        let state = self.home.state()?;
        let db = &state.db;
        self.ready(db, target, run, false)?;
        if !catalog::scope(db, run)?.private {
            return Err(Error::Denied);
        }
        let project = |id: &str| {
            files::unlocked(db, id, None)?;
            access::permit(db, target, run, id, Kind::Project, false)
        };
        match call.name.as_str() {
            "history_search" => {
                // Enforce private-chat scope at execution time (not only in tool catalog).
                let scope: i64 =
                    db.query_row("SELECT scope FROM runs WHERE id=?1", [run], |r| r.get(0))?;
                if scope != 0 {
                    return Err(Error::Denied);
                }
                let req = parse::<HistorySearch>(call)?;
                let needle = req.query.trim();
                if needle.is_empty() || needle.len() > 256 {
                    return Err(Error::Invalid);
                }
                let limit = req.limit.unwrap_or(10);
                if limit == 0 || limit > 20 {
                    return Err(Error::Invalid);
                }
                let lowered = needle.to_lowercase();
                let mut stmt = db.prepare(
                    "SELECT seq, question, answer, pinned FROM chat_history
                     WHERE assistant=?1 ORDER BY seq DESC",
                )?;
                let mut items = Vec::new();
                let mut total = 0usize;
                let mut budget = 64 * 1024usize;
                for row in stmt.query_map([&target.assistant], |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<String>>(2)?,
                        r.get::<_, bool>(3)?,
                    ))
                })? {
                    let (seq, question, answer, pinned) = row?;
                    let hit = question.to_lowercase().contains(&lowered)
                        || answer
                            .as_deref()
                            .is_some_and(|a| a.to_lowercase().contains(&lowered));
                    if !hit {
                        continue;
                    }
                    total += 1;
                    if items.len() < limit {
                        let cost = question.len() + answer.as_deref().map_or(0, str::len) + 64;
                        if cost <= budget {
                            budget -= cost;
                            items.push(json!({
                                "seq": seq,
                                "question": question,
                                "answer": answer,
                                "pinned": pinned,
                            }));
                        }
                    }
                }
                Ok(json!({"items": items, "total": total}))
            }
            "memory_search" | "skill_search" => {
                let kind = if call.name == "memory_search" {
                    Kind::Memory
                } else {
                    Kind::Skill
                };
                let query = parse::<Search>(call)?.query;
                Ok(json!({"items":access::search(db,target,Some(run),kind,&query)?}))
            }
            "skill_read" => {
                let id = parse::<Load>(call)?.id;
                let skill = access::permit(db, target, run, &id, Kind::Skill, false)?.item;
                Ok(
                    json!({"id":skill.id,"name":skill.name,"instructions":skill.body,"revision":skill.revision}),
                )
            }
            "file_list" => {
                let list = parse::<List>(call)?;
                project(&list.project)?;
                let (files, total) = files::page(
                    db,
                    &list.project,
                    &list.query,
                    list.offset,
                    page(list.limit)?,
                )?;
                Ok(json!({"files":files,"total":total}))
            }
            "file_find" => {
                let find = parse::<Find>(call)?;
                project(&find.project)?;
                let (files, total) = files::find(
                    db,
                    &find.project,
                    &find.pattern,
                    find.offset,
                    page(find.limit)?,
                )?;
                Ok(json!({"files":files,"total":total}))
            }
            "file_search" => {
                let grep = parse::<Grep>(call)?;
                project(&grep.project)?;
                Ok(json!(files::search(
                    db,
                    &grep.project,
                    &grep.text,
                    &grep.prefix,
                    grep.offset,
                    page(grep.limit)?
                )?))
            }
            "file_read" => {
                let input = parse::<Read>(call)?;
                project(&input.project)?;
                let file = files::load(db, &input.project, &input.version, None)?;
                if file.bytes.len() > 256 * 1024 {
                    return Err(Error::Budget);
                }
                let text = std::str::from_utf8(&file.bytes).map_err(|_| Error::Content)?;
                Ok(json!({"version":file.version,"text":text}))
            }
            "file_inspect" => {
                let input = parse::<Inspect>(call)?;
                let kind = if office(&input.format) {
                    Kind::Office
                } else if matches!(input.format.as_str(), "image" | "audio" | "video") {
                    Kind::Vision
                } else {
                    return Err(Error::Invalid);
                };
                let p = project(&input.project)?;
                let service = access::permit(db, target, run, &input.service, kind, true)?;
                let file = files::load(db, &input.project, &input.version, Some(run))?;
                drop(state);
                if !self.host.available(&service.item) || cancelled() {
                    return Err(Error::Denied);
                }
                let result = self.inspect(&input.format, &file.bytes)?;
                if cancelled() || !self.host.available(&service.item) {
                    return Err(Error::Stale);
                }
                let state = self.home.state()?;
                self.ready(&state.db, target, run, false)?;
                if access::permit(&state.db, target, run, &p.item.id, Kind::Project, false)? != p
                    || access::permit(&state.db, target, run, &input.service, kind, true)?
                        != service
                {
                    return Err(Error::Stale);
                }
                Ok(result)
            }
            _ => Err(Error::Invalid),
        }
    }

    fn ready(&self, db: &Connection, target: &Target, run: i64, write: bool) -> Result<()> {
        self.live(db, target, run, write)?;
        super::settled(db, run)?;
        if db
            .prepare("SELECT 1 FROM res_parts WHERE run=?")?
            .exists([run])?
        {
            return Err(Error::Stale);
        }
        Ok(())
    }

    fn reserve(
        &self,
        operation: &str,
        target: &Target,
        run: i64,
        call: &ToolCall,
        mut work: Work,
    ) -> Result<Plan> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        self.live(&tx, target, run, true)?;
        let fingerprint = digest(&serde_json::to_vec(call).map_err(|_| Error::Invalid)?);
        if let Some((old,old_state))=tx.query_row("SELECT fingerprint,state FROM res_actions WHERE operation=? OR (run=? AND call_id=?)",
            params![operation,run,call.id],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional()? {
            return Err(if old!=fingerprint {Error::Conflict} else if old_state=="unknown" {Error::Unconfirmed} else {Error::Stale});
        }
        self.ready(&tx, target, run, true)?;
        let scope = catalog::scope(&tx, run)?;
        if work.external() && !scope.outbound
            || !scope.private && !matches!(work, Work::Generate(..) | Work::Release(_))
        {
            return Err(Error::Denied);
        }
        let mut grants = Vec::new();
        if let Some((kind, id)) = work.service() {
            let grant = access::permit(&tx, target, run, id, kind, true)?;
            if let Work::Mcp(remote) = &work
                && remote.grant != grant
            {
                return Err(Error::Stale);
            }
            grants.push(grant);
        }
        if let Some(project) = work.project() {
            grants.push(access::permit(
                &tx,
                target,
                run,
                project,
                Kind::Project,
                true,
            )?);
            files::unlocked(&tx, project, None)?;
        }
        let mut audience = None;
        let mut source = None;
        let previous = match work.destination() {
            Some(dest) => {
                if !scope.private && dest.base.is_some() {
                    return Err(Error::Denied);
                }
                dest.check(&tx)?
            }
            None => None,
        };
        if let Work::Edit { edits, text, .. } = &mut work {
            *text = edited(&tx, previous.as_ref().ok_or(Error::Stale)?, edits)?;
        }
        match &work {
            Work::Create(kind, input) => access::validate(*kind, &input.name, &input.body)?,
            Work::Remove(kind, input) => {
                let grant = access::permit(&tx, target, run, &input.id, *kind, true)?;
                if grant.item.revision != input.revision {
                    return Err(Error::Stale);
                }
                grants.push(grant);
            }
            Work::Save(kind, input) => {
                let grant = access::permit(&tx, target, run, &input.id, *kind, true)?;
                if grant.item.revision != input.revision {
                    return Err(Error::Stale);
                }
                grants.push(grant);
            }
            Work::Generate(kind, g) => {
                let route = delivery::route(&tx, run, false)?.ok_or(Error::Denied)?;
                if matches!(route, Audience::Delegated(_)) && (*kind != Kind::Image || g.preview)
                    || !scope.private && g.preview
                {
                    return Err(Error::Denied);
                }
                if !g.spec.is_object() {
                    return Err(Error::Invalid);
                }
                audience = Some(route);
            }
            Work::Office(o) => {
                if !office(&o.format) || !o.spec.is_object() {
                    return Err(Error::Invalid);
                }
                if let Some(id) = &o.source {
                    source = Some(files::load(&tx, &o.destination.project, id, None)?);
                }
            }
            Work::Command(cmd) => {
                if cmd.arguments.len() > 32
                    || cmd
                        .arguments
                        .iter()
                        .any(|arg| arg.len() > 4096 || arg.contains('\0'))
                {
                    return Err(Error::Invalid);
                }
                if let Some(id) = &cmd.input {
                    source = Some(files::load(&tx, &cmd.project, id, None)?);
                }
            }
            Work::Query(_, q) if q.query.trim().is_empty() || q.query.len() > 4096 => {
                return Err(Error::Invalid);
            }
            Work::Release(parts) => audience = Some(delivery::check(&tx, target, run, parts)?),
            _ => (),
        }
        let standalone = crate::work::phase(&tx, run)? == crate::Phase::Accepted;
        // An admitted model turn must dispatch through its own effects journal.
        // Otherwise an out-of-band release could be presented as its answer.
        if standalone {
            if tx.prepare("SELECT 1 FROM chat_turns WHERE run=?")?.exists([run])? {
                return Err(Error::Denied);
            }
        } else if !tx.prepare("SELECT 1 FROM chat_operations WHERE id=? AND run=? AND call_id=? AND kind='tool' AND outcome='sent'")?.exists(params![operation,run,call.id])? {
            return Err(Error::Denied);
        }
        let issued = tx.query_row("SELECT max(id) FROM grants", [], |r| r.get(0))?;
        tx.execute("INSERT INTO res_actions(operation,run,call_id,tool,fingerprint,project,state) VALUES (?,?,?,?,?,?,'waiting')",
            params![operation,run,call.id,call.name,fingerprint,work.project()])?;
        tx.commit()?;
        let preview = Review {
            operation: operation.into(),
            target: target.clone(),
            run,
            private: scope.private,
            call: call.clone(),
            audience,
            previous,
            resources: grants.iter().map(|p| p.item.clone()).collect(),
            source: source.as_ref().map(|f| f.version.clone()),
        };
        Ok(Plan {
            standalone,
            work,
            preview,
            source,
            grants,
            issued,
        })
    }
}

// RFC 4648 standard alphabet; no line breaks or data-URL prefix.
fn encode_image(bytes: &[u8]) -> String {
    const ALPHABET: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(bytes.len().div_ceil(3) * 4);
    for part in bytes.chunks(3) {
        let word = u32::from_be_bytes([
            0,
            part[0],
            part.get(1).copied().unwrap_or(0),
            part.get(2).copied().unwrap_or(0),
        ]);
        for (i, shift) in [18, 12, 6, 0].into_iter().enumerate() {
            out.push(if i <= part.len() {
                ALPHABET[((word >> shift) & 63) as usize] as char
            } else {
                '='
            });
        }
    }
    out
}

impl Tools for Resources<'_> {
    fn fixed(&self, target: &Target, run: i64) -> Result<Vec<ToolSpec>> {
        self.specs(target, run)
    }

    fn extensions(&self, target: &Target, run: i64, slots: usize) -> Result<Vec<ToolSpec>> {
        self.mcp_specs(target, run, slots)
    }

    fn visual(
        &self,
        target: &Target,
        run: i64,
        call: &ToolCall,
    ) -> Result<Option<crate::chat::Message>> {
        if call.name != "file_inspect" || call.arguments["format"] != "image" {
            return Ok(None);
        }
        let request: Inspect = parse(call)?;
        let (asset, service) = {
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, false)?;
            super::settled(db, run)?;
            if !catalog::scope(db, run)?.private {
                return Err(Error::Denied);
            }
            let service = access::permit(db, target, run, &request.service, Kind::Vision, true)?;
            access::permit(db, target, run, &request.project, Kind::Project, false)?;
            files::unlocked(db, &request.project, None)?;
            let file = files::load(db, &request.project, &request.version, Some(run))?;
            if file.bytes.len() > 1024 * 1024 {
                return Err(Error::Budget);
            }
            (file, service)
        };
        if !self.host.available(&service.item) {
            return Err(Error::Denied);
        }
        let info = self.inspect("image", &asset.bytes)?;
        let mime = info["mime"]
            .as_str()
            .filter(|mime| matches!(*mime, "image/png" | "image/jpeg" | "image/webp"))
            .ok_or(Error::Content)?;
        let data = encode_image(&asset.bytes);
        let state = self.home.state()?;
        let db = &state.db;
        self.live(db, target, run, false)?;
        if access::permit(db, target, run, &request.service, Kind::Vision, true)? != service {
            return Err(Error::Stale);
        }
        access::permit(db, target, run, &request.project, Kind::Project, false)?;
        Ok(Some(crate::chat::Message::Image {
            mime: mime.into(),
            data,
        }))
    }

    fn execute(
        &self,
        operation: &str,
        target: &Target,
        run: i64,
        call: &ToolCall,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        if cancelled() {
            return Err(Error::Stale);
        }
        if operation.trim().is_empty()
            || operation.len() > 128
            || call.id.trim().is_empty()
            || call.id.len() > 256
            || !call.arguments.is_object()
            || serde_json::to_vec(&call.arguments)
                .map_err(|_| Error::Invalid)?
                .len()
                > 512 * 1024
        {
            return Err(Error::Invalid);
        }
        match call.name.as_str() {
            "history_search" | "memory_search" | "skill_search" | "skill_read" | "file_list"
            | "file_find" | "file_search" | "file_read" | "file_inspect" => {
                let value = self.read(target, run, call, cancelled)?;
                if cancelled() {
                    return Err(Error::Stale);
                }
                Ok(ToolResult {
                    receipt: operation.into(),
                    value,
                })
            }
            _ => {
                let plan = self.reserve(operation, target, run, call, self.work(call, run)?)?;
                self.execute_plan(&plan, cancelled)
            }
        }
    }

    /// Local reads change nothing and need no review. Only file_inspect releases
    /// the database while it decodes; the others hold it for their whole read.
    fn concurrent(&self, call: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        matches!(
            call.name.as_str(),
            "history_search"
                | "memory_search"
                | "skill_search"
                | "skill_read"
                | "file_list"
                | "file_find"
                | "file_search"
                | "file_read"
                | "file_inspect"
        )
        .then_some(self)
    }

    fn delivers(&self, call: &ToolCall) -> bool {
        call.name == RELEASE_REPLY
    }
}
