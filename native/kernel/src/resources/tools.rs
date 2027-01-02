use super::{
    Audience, File, FileVersion, Kind, Part, Resources, Review,
    access::{self, Permit},
    catalog::{self, Remote},
    delivery,
    files::{self, Destination, Replace},
    shell,
};
use crate::chat::attachments::reader;
use crate::{
    Error, Result, Target,
    chat::{ToolCall, ToolResult, ToolSpec, Tools},
    digest,
};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::{Value, json};

/// A reviewed resource with the stable identity and owner-visible label.
#[derive(Serialize)]
pub struct ReviewSummaryResource {
    pub id: String,
    pub revision: i64,
    pub name: String,
    pub kind: Kind,
    pub shared: bool,
}

/// Rust has already validated the approval preview; clients only render it.
#[derive(Serialize)]
pub struct ReviewSummary {
    pub tool: String,
    pub change: Option<super::proposals::ReviewedChange>,
    pub resources: Vec<ReviewSummaryResource>,
    pub detail: ReviewDetail,
}

#[derive(Serialize, Deserialize)]
pub struct ReviewedProject {
    pub id: String,
    pub name: String,
    pub shared: bool,
}

#[derive(Serialize, Deserialize)]
pub struct ReviewedDevice {
    pub account: String,
    pub package: String,
    pub version: String,
    pub entry: String,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ReviewedPart {
    Text { bytes: usize },
    File { version: FileVersion },
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReviewedTransfer {
    Upload,
    Download,
    WriteDownload,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ReviewDetail {
    Import {
        project: String,
        path: String,
        file: reader::ReviewedAttachment,
    },
    Write {
        project: ReviewedProject,
        path: String,
        previous: Option<FileVersion>,
        proposed_bytes: Option<usize>,
        inline_preview: bool,
        omitted_reason: Option<String>,
    },
    Delete {
        project: ReviewedProject,
        path: String,
        target: FileVersion,
    },
    Delivery {
        audience: Audience,
        parts: Vec<ReviewedPart>,
        total_bytes: usize,
        inline_preview: bool,
    },
    Office {
        project: String,
        path: String,
        service: String,
        format: String,
        preview: bool,
        previous: Option<FileVersion>,
        source: Option<FileVersion>,
    },
    Speech {
        path: String,
        text: String,
        options: Vec<String>,
    },
    Generate {
        project: String,
        path: String,
        scene: Option<super::portraits::ReviewedScene>,
        references: Vec<super::references::ReviewedReference>,
        service: String,
        preview: bool,
        previous: Option<FileVersion>,
        prompt: Option<String>,
        options: Option<String>,
    },
    Shell {
        review: shell::ShellReview,
    },
    Command {
        project: String,
        service: String,
        has_input: bool,
        source: Option<FileVersion>,
        arguments_count: usize,
    },
    Mcp {
        remote: String,
        device: Option<ReviewedDevice>,
    },
    Browser {
        page: Option<String>,
        url: Option<String>,
        interactive: bool,
        incognito: bool,
        private_network: bool,
        transfer: Option<ReviewedTransfer>,
        path: Option<String>,
        source: Option<String>,
        options: Option<String>,
    },
    Fetch {
        urls: Vec<String>,
    },
    Query {
        service: String,
        query: String,
        max_results: Option<usize>,
    },
    Other {
        previous: Option<FileVersion>,
        source: Option<FileVersion>,
    },
}

impl ReviewDetail {
    fn labels_visible(&self) -> bool {
        use super::review_text::{command, label};
        match self {
            Self::Shell { review } => match review {
                shell::ShellReview::Launch { account, command: line, .. } => label(account) && command(line),
                shell::ShellReview::Stop { account, command_id } => label(account) && label(command_id),
            },
            Self::Write { project, path, .. } | Self::Delete { project, path, .. } => label(&project.name) && label(path),
            Self::Import { path, .. } | Self::Speech { path, .. } | Self::Office { path, .. } => label(path),
            Self::Browser { path, .. } => path.as_deref().is_none_or(label),
            Self::Mcp { remote, device } => label(remote) && device.as_ref().is_none_or(|d| {
                [&d.account, &d.package, &d.version, &d.entry].into_iter().all(|s| label(s))
            }),
            Self::Generate { path, references, scene, .. } => label(path)
                && references.iter().all(|r| label(&r.name))
                && scene.as_ref().is_none_or(|s| s.people.iter().all(|p| label(&p.name))),
            Self::Delivery { parts, .. } => parts.iter().all(|p| match p {
                ReviewedPart::File { version } => label(&version.path),
                ReviewedPart::Text { .. } => true,
            }),
            Self::Command { .. } | Self::Fetch { .. } | Self::Query { .. } | Self::Other { .. } => true,
        }
    }
}

fn remaining_options(input: &Value, shown: &[&str]) -> Result<Option<String>> {
    let mut options = input.as_object().ok_or(Error::Invalid)?.clone();
    for key in shown {
        options.remove(*key);
    }
    Ok((!options.is_empty()).then(|| Value::Object(options).to_string()))
}

fn preview_text(value: &Value) -> Result<String> {
    match value {
        Value::String(text) => Ok(text.clone()),
        Value::Number(_) | Value::Bool(_) | Value::Null => Ok(value.to_string()),
        _ => Err(Error::Invalid),
    }
}

/// The stored text a small write would replace.
#[derive(Serialize)]
pub struct TextVersion {
    revision: i64,
    text: String,
}

/// A small text write the owner can read in full before allowing it.
#[derive(Serialize)]
pub struct WritePreview {
    project: String,
    shared: bool,
    path: String,
    before: Option<TextVersion>,
    after: String,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub enum LargeReason {
    TooLarge,
    NonText,
}

/// The sealed version a large write would replace, fetched by digest.
#[derive(Serialize)]
pub struct PreviousFile {
    pub id: String,
    revision: i64,
    size: usize,
    kind: String,
    sha256: String,
}

/// A write too large or binary for inline text; both sides are read by digest.
#[derive(Serialize)]
pub struct LargeWrite {
    project: String,
    shared: bool,
    path: String,
    pub previous: Option<PreviousFile>,
    after_bytes: usize,
    pub after_sha256: String,
    reason: LargeReason,
}

/// Where a reply file part is stored.
#[derive(Serialize, Deserialize)]
pub struct PartFile {
    pub id: String,
    pub project: String,
    pub path: String,
    pub revision: i64,
}

/// One reply part, identified by its position and digest.
#[derive(Serialize, Deserialize)]
pub struct MediaPart {
    pub position: usize,
    pub kind: String,
    pub bytes: usize,
    pub sha256: String,
    pub file: Option<PartFile>,
}

/// A reply that cannot be shown inline; approval binds to `parts_sha256`.
#[derive(Serialize)]
pub struct MediaPreview {
    parts: Vec<MediaPart>,
    total_bytes: usize,
    pub parts_sha256: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Import {
    pub id: String,
    pub destination: Destination,
}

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
    after: Option<crate::chat::Cursor>,
    #[serde(default)]
    limit: Option<usize>,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct RecordRead {
    seq: i64,
    #[serde(default)]
    offset: usize,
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
    pub max_results: Option<usize>,
}
#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Release {
    parts: Vec<Part>,
}

pub(super) enum BrowserOutput {
    Page,
    Chat,
    Project(Destination),
}

pub(super) enum Work {
    Proposal,
    CreateMemory(Create),
    SaveMemory(Save),
    RemoveMemory(Remove),
    /// `text` is the base with `edits` applied, computed once at reservation.
    Edit {
        destination: Destination,
        edits: Vec<Replace>,
        text: String,
    },
    Delete(Destination),
    Import(Import),
    Write(Write),
    Office(Office),
    Generate(Kind, Generate),
    Speech(Destination),
    Command(Command),
    Shell(shell::Action),
    Query(Kind, Query),
    Fetch(super::web::Fetch),
    Mcp(Remote),
    Browser(BrowserOutput),
    Release(Vec<Part>),
}

impl Work {
    // Denial applies also to forged calls omitted from the catalog. Explicit
    // consent only covers generating new routine media; publication, replacing
    // files, previews, and sending photos or group portraits remain separate.
    pub(super) fn media_consent(&self, db: &Connection, view: &Review) -> Result<bool> {
        let who = &view.target.assistant;
        let automatic = match self {
            Work::Speech(_) => crate::chat::media::current(db, who)?
                .1
                .speech
                .automatic(db, who)?,
            Work::Generate(Kind::Image, _) => crate::chat::media::current(db, who)?
                .1
                .image
                .automatic(db, who)?,
            _ => return Ok(false),
        };
        Ok(automatic
            && matches!(
                view.audience,
                Some(Audience::Private | Audience::Work(_) | Audience::Group(_))
            )
            && view.previous.is_none()
            && view.scene.is_none()
            && view.references.is_empty()
            && !matches!(self, Work::Generate(_, g) if g.preview))
    }

    pub fn external(&self) -> bool {
        matches!(
            self,
            Self::Generate(..)
                | Self::Speech(_)
                | Self::Command(_)
                | Self::Shell(_)
                | Self::Fetch(_)
                | Self::Query(..)
                | Self::Mcp(_)
                | Self::Browser(_)
        )
    }
    pub fn destination(&self) -> Option<&Destination> {
        match self {
            Self::Write(w) => Some(&w.destination),
            Self::Import(i) => Some(&i.destination),
            Self::Office(o) => Some(&o.destination),
            Self::Generate(_, g) => Some(&g.destination),
            Self::Speech(destination) => Some(destination),
            Self::Browser(BrowserOutput::Project(destination)) => Some(destination),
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
            Self::Shell(c) => Some((Kind::Command, &c.service)),
            Self::Generate(k, g) => Some((*k, &g.service)),
            Self::Query(k, q) => Some((*k, &q.service)),
            Self::Mcp(m) => Some((Kind::Mcp, &m.grant.item.id)),
            _ => None,
        }
    }
}

pub(super) struct Plan {
    pub automatic_media: bool,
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
        if let Some(change) = &review.proposal {
            change.recheck(db, &review.target)?;
        }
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
        for source in &review.references {
            source.recheck(db, review.audience.ok_or(Error::Denied)?)?;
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

pub(super) const FILE_WRITE: &str = "file_write";
pub(super) const FILE_EDIT: &str = "file_edit";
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
pub(super) const RELEASE_REPLY: &str = "release_reply";
pub(crate) fn vision_evidence(call: &ToolCall) -> bool {
    call.name == "file_inspect" && call.arguments["format"] == "image"
}
const MAX_PREVIEW: usize = 64 * 1024;

#[derive(serde::Serialize, Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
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
    pub fn inspect_write(&self, view: &Review) -> Result<Option<WritePreview>> {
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
            Some(TextVersion {
                revision: old.revision,
                text: original,
            })
        } else {
            None
        };
        Ok(Some(WritePreview {
            project: grant.item.name,
            shared: grant.item.owner.is_none(),
            path: destination.path,
            before,
            after: text,
        }))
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
    pub fn inspect_large_write(&self, view: &Review) -> Result<Option<LargeWrite>> {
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
        let reason = if too_large {
            LargeReason::TooLarge
        } else {
            LargeReason::NonText
        };
        let previous = view.previous.as_ref().map(|old| PreviousFile {
            id: old.id.clone(),
            revision: old.revision,
            size: old.size,
            kind: old.kind.clone(),
            sha256: old.digest.clone(),
        });
        Ok(Some(LargeWrite {
            project: grant.item.name,
            shared: grant.item.owner.is_none(),
            path: write.destination.path,
            previous,
            after_bytes: write.text.len(),
            after_sha256: digest(write.text.as_bytes()),
            reason,
        }))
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

    /// Structured preview of every scoped delivery and private media. Small
    /// private text replies use the inline projection instead.
    pub fn inspect_media(&self, view: &Review) -> Result<Option<MediaPreview>> {
        if view.call.name != RELEASE_REPLY {
            return Ok(None);
        }
        let parts = parse::<Release>(&view.call)?.parts;
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        let audience = delivery::check(db, &view.target, view.run, &parts)?;
        if Some(audience) != view.audience {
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
                    items.push(MediaPart {
                        position,
                        kind: "text".to_owned(),
                        bytes: text.len(),
                        sha256: hash,
                        file: None,
                    });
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
                    items.push(MediaPart {
                        position,
                        kind: v.kind.clone(),
                        bytes: v.size,
                        sha256: v.digest.clone(),
                        file: Some(PartFile {
                            id: v.id.clone(),
                            project: v.project.clone(),
                            path: v.path.clone(),
                            revision: v.revision,
                        }),
                    });
                }
            }
        }
        if audience == Audience::Private && text_only && total_bytes <= MAX_PREVIEW {
            return Ok(None);
        }
        Ok(Some(MediaPreview {
            parts: items,
            total_bytes,
            parts_sha256: digest(commit_input.as_bytes()),
        }))
    }

    /// Read a verified chunk (`<= 64 KiB`) of any part of a pending reply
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
        if view.call.name != RELEASE_REPLY {
            return Err(Error::Stale);
        }
        let parts = parse::<Release>(&view.call)?.parts;
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        if Some(delivery::check(db, &view.target, view.run, &parts)?) != view.audience {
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

    /// Validate whole documents, not independent chunks: a CRLF or a UTF-8
    /// sequence can straddle their boundary. Only read authorized versions.
    pub fn reviewable(&self, view: &Review, summary: &ReviewSummary, forwarded: Option<&str>) -> Result<bool> {
        use super::review_text::{body, json, label};
        if !forwarded.is_none_or(body) || !label(&summary.tool)
            || !summary.resources.iter().all(|item| label(&item.name))
            || !summary.detail.labels_visible()
            || !json(&view.call.arguments)
            || !json(&serde_json::to_value(summary).map_err(|_| Error::Content)?) {
            return Ok(false);
        }
        if !view.needs_content() {
            return Ok(true);
        }
        let state = self.home.state()?;
        let db = &state.db;
        self.waiting(db, view)?;
        let visible = |version: &FileVersion| -> Result<bool> {
            if version.kind != "text" {
                return Ok(true);
            }
            let file = files::load(db, &version.project, &version.id, None)?;
            Ok(std::str::from_utf8(&file.bytes).is_ok_and(body))
        };
        if view.delivery() {
            let parts = parse::<Release>(&view.call)?.parts;
            if Some(delivery::check(db, &view.target, view.run, &parts)?) != view.audience {
                return Err(Error::Stale);
            }
            for part in parts {
                if let Part::File(version) = part && !visible(&version)? {
                    return Ok(false);
                }
            }
        } else if let Some((_, write)) = self.resolve_write(db, view)? {
            if !body(&write.text) {
                return Ok(false);
            }
            if let Some(old) = &view.previous {
                let file = files::load(db, &old.project, &old.id, None)?;
                return Ok(match std::str::from_utf8(&file.bytes) {
                    Ok(text) => body(text),
                    Err(_) => old.kind != "text",
                });
            }
        }
        Ok(true)
    }

    /// Verified structured summary for any waiting operation, including large or
    /// non-text writes, deletes, binary/large replies, office renders, commands,
    /// and external service calls. Never fabricates or truncates a text diff.
    pub fn inspect_summary(&self, view: &Review) -> Result<ReviewSummary> {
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
            .map(|r| ReviewSummaryResource {
                id: r.id.clone(),
                revision: r.revision,
                name: r.name.clone(),
                kind: r.kind,
                shared: r.owner.is_none(),
            })
            .collect();
        let args = &view.call.arguments;
        let project = |item: &super::Item| ReviewedProject {
            id: item.id.clone(),
            name: item.name.clone(),
            shared: item.owner.is_none(),
        };
        let detail = match view.call.name.as_str() {
            reader::IMPORT => {
                let copy: Import = parse(&view.call)?;
                ReviewDetail::Import {
                    project: copy.destination.project,
                    path: copy.destination.path,
                    file: reader::metadata(db, view.run, &copy.id)?,
                }
            }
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
                ReviewDetail::Write {
                    project: project(&grant.item),
                    path: dest.path,
                    previous: view.previous.clone(),
                    proposed_bytes,
                    inline_preview: omitted_reason.is_none(),
                    omitted_reason: omitted_reason.map(str::to_owned),
                }
            }
            "file_delete" => {
                let e: Erase = parse(&view.call)?;
                let base = view.previous.as_ref().ok_or(Error::Stale)?;
                if base.id != e.base || files::head(db, &e.project, &e.path)? != view.previous {
                    return Err(Error::Stale);
                }
                let grant =
                    access::permit(db, &view.target, view.run, &e.project, Kind::Project, true)?;
                ReviewDetail::Delete {
                    project: project(&grant.item),
                    path: e.path,
                    target: base.clone(),
                }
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
                            ReviewedPart::Text { bytes: t.len() }
                        }
                        Part::File(v) => {
                            total_bytes = total_bytes.saturating_add(v.size);
                            if v.kind != "text" {
                                text_only = false;
                            }
                            ReviewedPart::File { version: v.clone() }
                        }
                    })
                    .collect();
                let inline_preview = view.private
                    && audience == Audience::Private
                    && text_only
                    && total_bytes <= MAX_PREVIEW;
                ReviewDetail::Delivery {
                    audience,
                    parts: items,
                    total_bytes,
                    inline_preview,
                }
            }
            "render_office" => {
                let o: Office = parse(&view.call)?;
                ReviewDetail::Office {
                    project: o.destination.project,
                    path: o.destination.path,
                    service: o.service,
                    format: o.format,
                    preview: o.preview,
                    previous: view.previous.clone(),
                    source: view.source.clone(),
                }
            }
            "generate_speech" => ReviewDetail::Speech {
                path: args["destination"]["path"]
                    .as_str()
                    .ok_or(Error::Invalid)?
                    .to_owned(),
                text: args["text"].as_str().ok_or(Error::Invalid)?.to_owned(),
                options: ["speed", "instructions", "format"]
                    .into_iter()
                    .filter_map(|key| args.get(key))
                    .map(preview_text)
                    .collect::<Result<_>>()?,
            },
            "generate_image" | "generate_audio" | "generate_video" => {
                let g: Generate = parse(&view.call)?;
                let (prompt, options) = if view.call.name == "generate_image" {
                    (
                        Some(g.spec["prompt"].as_str().ok_or(Error::Invalid)?.to_owned()),
                        remaining_options(
                            &g.spec,
                            &[
                                "prompt",
                                "use_recent_images",
                                "reference_names",
                                "depicted",
                                "portrait_mode",
                            ],
                        )?,
                    )
                } else {
                    (None, None)
                };
                ReviewDetail::Generate {
                    project: g.destination.project,
                    path: g.destination.path,
                    scene: view.scene.as_ref().map(super::portraits::Scene::summary),
                    references: view
                        .references
                        .iter()
                        .map(super::references::Source::summary)
                        .collect(),
                    service: g.service,
                    preview: g.preview,
                    previous: view.previous.clone(),
                    prompt,
                    options,
                }
            }
            shell::START | shell::STOP => ReviewDetail::Shell {
                review: shell::Action::parse(&view.call)?.review(&view.resources)?,
            },
            "command" => {
                let c: Command = parse(&view.call)?;
                ReviewDetail::Command {
                    project: c.project,
                    service: c.service,
                    has_input: view.source.is_some(),
                    source: view.source.clone(),
                    arguments_count: c.arguments.len(),
                }
            }
            _ if view.remote_tool.is_some() => {
                let service = view
                    .resources
                    .iter()
                    .find(|v| v.kind == Kind::Mcp)
                    .ok_or(Error::Stale)?;
                ReviewDetail::Mcp {
                    remote: view.remote_tool.clone().ok_or(Error::Stale)?,
                    device: self.host.mcp_destination(service)?,
                }
            }
            "web_fetch" => {
                let fetch: super::web::Fetch = parse(&view.call)?;
                ReviewDetail::Fetch {
                    urls: fetch.review_urls(),
                }
            }
            "web_search" | "retrieve" => {
                let q: Query = parse(&view.call)?;
                ReviewDetail::Query {
                    service: q.service,
                    query: q.query,
                    max_results: q.max_results,
                }
            }
            name if name.starts_with("browser_") => {
                let transfer = if name == "browser_files" {
                    Some(match args["action"].as_str() {
                        Some("upload") => ReviewedTransfer::Upload,
                        Some("download") if args.get("destination").is_some() => {
                            ReviewedTransfer::WriteDownload
                        }
                        Some("download") => ReviewedTransfer::Download,
                        _ => return Err(Error::Invalid),
                    })
                } else {
                    None
                };
                ReviewDetail::Browser {
                    page: args.get("page").map(preview_text).transpose()?,
                    url: args.get("url").map(preview_text).transpose()?,
                    interactive: args["mode"] == "interactive",
                    incognito: args["mode"] == "incognito",
                    private_network: args["privateNetwork"] == true,
                    transfer,
                    path: args
                        .get("destination")
                        .and_then(Value::as_object)
                        .map(|d| {
                            d.get("path")
                                .and_then(Value::as_str)
                                .map(str::to_owned)
                                .ok_or(Error::Invalid)
                        })
                        .transpose()?,
                    source: args.get("source").map(preview_text).transpose()?,
                    options: remaining_options(
                        args,
                        &["page", "url", "privateNetwork", "source", "destination"],
                    )?,
                }
            }
            _ => ReviewDetail::Other {
                previous: view.previous.clone(),
                source: view.source.clone(),
            },
        };
        let change = if let Some(proposal) = &view.proposal {
            proposal.recheck(db, &view.target)?;
            Some(proposal.summary())
        } else {
            None
        };
        Ok(ReviewSummary {
            tool: view.call.name.clone(),
            change,
            resources,
            detail,
        })
    }

    fn work(&self, call: &ToolCall, run: i64) -> Result<Work> {
        Ok(match call.name.as_str() {
            "memory_create" => Work::CreateMemory(parse(call)?),
            "memory_save" => Work::SaveMemory(parse(call)?),
            "memory_delete" => Work::RemoveMemory(parse(call)?),
            "update_profile" | "skill_save" | "skill_delete" => Work::Proposal,
            FILE_WRITE => Work::Write(parse(call)?),
            reader::IMPORT => Work::Import(parse(call)?),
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
            "generate_speech" => Work::Speech(
                serde_json::from_value(call.arguments["destination"].clone())
                    .map_err(|_| Error::Invalid)?,
            ),
            "generate_video" => Work::Generate(Kind::Video, parse(call)?),
            "command" => Work::Command(parse(call)?),
            shell::START | shell::STOP => Work::Shell(shell::Action::parse(call)?),
            "web_fetch" => Work::Fetch(parse::<super::web::Fetch>(call)?.checked()?),
            "web_search" => Work::Query(Kind::Web, parse(call)?),
            "browser_open" | "browser_read" | "browser_act" | "browser_close"
            | "browser_evaluate" => Work::Browser(BrowserOutput::Page),
            "browser_files" if call.arguments["action"] == "upload" => {
                Work::Browser(BrowserOutput::Page)
            }
            "browser_files" if call.arguments["action"] != "download" => {
                return Err(Error::Invalid);
            }
            "browser_capture" | "browser_files" => {
                Work::Browser(match call.arguments.get("destination") {
                    Some(dest) => BrowserOutput::Project(
                        serde_json::from_value(dest.clone()).map_err(|_| Error::Invalid)?,
                    ),
                    None => BrowserOutput::Chat,
                })
            }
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
        let scope = catalog::scope(db, run)?;
        let readable = match call.name.as_str() {
            reader::READ => reader::available(db, run)?,
            "file_list" | "file_find" | "file_search" | "file_read" | "file_inspect" => {
                scope.workspace
            }
            "skill_read" => scope.personal || scope.propose,
            _ => scope.personal,
        };
        if !readable {
            return Err(Error::Denied);
        }
        let project = |id: &str| {
            files::unlocked(db, id, None)?;
            access::permit(db, target, run, id, Kind::Project, false)
        };
        match call.name.as_str() {
            reader::READ => {
                let input: reader::Selector = parse(call)?;
                let Some((id, offset)) = input.document()? else {
                    return reader::read(db, run, input);
                };
                {
                    let previous = self.document.lock().map_err(|_| Error::Poisoned)?;
                    if let Some((source, file, body)) = previous.as_ref()
                        && *source == run
                        && file == id
                    {
                        reader::metadata(db, run, id)?;
                        return reader::document_chunk(body, offset);
                    }
                }
                let bytes = reader::original(db, run, id)?;
                drop(state);
                if cancelled() {
                    return Err(Error::Stale);
                }
                let text = self.host.document_text(&bytes)?;
                if cancelled() {
                    return Err(Error::Stale);
                }
                let state = self.home.state()?;
                self.ready(&state.db, target, run, false)?;
                reader::metadata(&state.db, run, id)?;
                let page = reader::document_chunk(&text, offset)?;
                *self.document.lock().map_err(|_| Error::Poisoned)? =
                    Some((run, id.to_owned(), text));
                Ok(page)
            }
            "web_read_more"
                if scope.write && scope.outbound && self.host.public_reader().is_some() =>
            {
                self.more(run, parse(call)?)
            }
            catalog::READ_RECORD => {
                let RecordRead { seq, offset } = parse(call)?;
                if !scope.outbound {
                    return Err(Error::Denied);
                }
                if !scope.private {
                    let thread = crate::channels::work_thread(db, run)?.ok_or(Error::Denied)?;
                    if !db
                        .prepare_cached(
                            "SELECT 1 FROM messages q JOIN ch_work w ON w.run=q.run
                         WHERE q.seq=? AND q.reply=0 AND w.thread=?",
                        )?
                        .exists(params![seq, thread])?
                    {
                        return Err(Error::Denied);
                    }
                }
                let source = crate::chat::original(db, &self.home.root, &target.assistant, seq)?;
                if !source.is_char_boundary(offset) {
                    return Err(Error::Invalid);
                }
                let mut end = source
                    .len()
                    .min(offset.saturating_add(catalog::RECORD_BYTES));
                while !source.is_char_boundary(end) {
                    end -= 1;
                }
                Ok(
                    json!({"seq":seq,"text":&source[offset..end],"next":(end<source.len()).then_some(end)}),
                )
            }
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
                let page =
                    crate::chat::history_page(db, target, needle, req.after.as_ref(), limit)?;
                let mut next = page.next;
                let mut items = Vec::new();
                let mut budget = 64 * 1024usize;
                let mut last = None;
                for hit in page.records {
                    let item = json!({
                        "seq": hit.seq, "question": hit.question, "answer": hit.answer,
                        "additions": hit.additions.iter().map(|i|json!({"fragment":i.fragment,"text":i.text})).collect::<Vec<_>>(),
                        "pinned": hit.pinned,
                    });
                    let size = serde_json::to_vec(&item).map_err(|_| Error::Storage)?.len();
                    if size > budget
                        && let Some(seq) = last
                    {
                        next = Some(crate::chat::Cursor::before(
                            target,
                            page.revision,
                            seq,
                            needle,
                        ));
                        break;
                    }
                    last = Some(hit.seq);
                    if size > budget {
                        items.push(json!({"seq":hit.seq,"pinned":hit.pinned,"oversized":true}));
                        budget = 0;
                    } else {
                        items.push(item);
                        budget -= size;
                    }
                }
                let total = (req.after.is_none() && next.is_none()).then_some(items.len());
                Ok(json!({"items":items, "total":total, "next":next}))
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
                let item = super::skills::item_id(db, &id)?.unwrap_or(id);
                let skill = access::permit(db, target, run, &item, Kind::Skill, false)?.item;
                let metadata = db
                    .query_row(
                        "SELECT identifier,description FROM res_skills WHERE item=?",
                        [&item],
                        |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
                    )
                    .optional()?;
                if !scope.personal && metadata.is_none() {
                    return Err(Error::Denied);
                }
                let (identifier, description) = metadata.unwrap_or_else(|| (item, String::new()));
                Ok(
                    json!({"id":skill.id,"identifier":identifier,"description":description,"name":skill.name,
                    "instructions":skill.body,"revision":skill.revision}),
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
        approved: &[(usize, (Plan, i64))],
    ) -> Result<Plan> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        self.live(&tx, target, run, true)?;
        let fingerprint = digest(&serde_json::to_vec(call).map_err(|_| Error::Invalid)?);
        if let Some((old,old_state))=tx.query_row("SELECT fingerprint,state FROM res_actions WHERE operation=? OR (run=? AND call_id=?)",
            params![operation,run,call.id],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional()? {
            return Err(if old!=fingerprint {Error::Conflict} else if old_state=="unknown" {Error::Unconfirmed} else {Error::Stale});
        }
        if approved.is_empty() {
            self.ready(&tx, target, run, true)?;
        } else {
            // No call outside this exact reviewed prefix can pass the run fence.
            let mut pending=tx.prepare("SELECT operation,state FROM res_actions WHERE run=? AND state IN ('waiting','sent','stopping','unknown')")?;
            let mut rows = pending.query([run])?;
            let mut count = 0;
            while let Some(row) = rows.next()? {
                let id: String = row.get(0)?;
                if row.get::<_, String>(1)? != "waiting"
                    || !approved.iter().any(|(_, (p, _))| p.preview.operation == id)
                {
                    return Err(Error::Busy);
                }
                count += 1;
            }
            if count != approved.len() {
                return Err(Error::Stale);
            }
        }
        let scope = catalog::scope(&tx, run)?;
        let allowed = match work {
            Work::Import(_) => {
                scope.outbound
                    && (scope.personal
                        || matches!(delivery::route(&tx, run, false)?, Some(Audience::Group(_))))
            }
            Work::Mcp(ref remote) => self.mcp_allowed(
                &scope,
                delivery::route(&tx, run, false)?,
                &remote.grant.item,
            ),
            Work::Fetch(_) => scope.personal && scope.write && self.host.public_reader().is_some(),
            Work::Proposal => scope.propose,
            Work::Generate(..) | Work::Speech(_) | Work::Release(_) | Work::Browser(_) => true,
            Work::Write(_) | Work::Edit { .. } | Work::Delete(_) | Work::Office(_) => {
                scope.workspace
            }
            _ => scope.personal,
        };
        if !allowed || work.external() && !scope.outbound {
            return Err(Error::Denied);
        }
        let mut grants = Vec::new();
        let proposal = if matches!(work, Work::Proposal) {
            Some(Box::new(super::proposals::Proposal::prepare(
                &tx,
                target,
                run,
                call,
                &mut grants,
            )?))
        } else {
            None
        };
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
        let mut references = Vec::new();
        let mut scene = None;
        let mut voice = None;
        let mut source = None;
        let previous = match work.destination() {
            Some(dest) => {
                if !scope.workspace && dest.base.is_some() {
                    return Err(Error::Denied);
                }
                dest.check(&tx)?
            }
            None => None,
        };
        if let Work::Edit { edits, text, .. } = &mut work {
            *text = edited(&tx, previous.as_ref().ok_or(Error::Stale)?, edits)?;
        }
        if let Work::Shell(action) = &mut work {
            if !scope.write || self.host.shell(&grants[0].item).is_none() {
                return Err(Error::Denied);
            }
            action.prepare(&tx, run, &grants[0])?;
        }
        match &work {
            Work::CreateMemory(input) => access::validate(Kind::Memory, &input.name, &input.body)?,
            Work::Import(copy) => {
                if copy.destination.base.is_some() {
                    return Err(Error::Invalid);
                }
                reader::metadata(&tx, run, &copy.id)?;
            }
            Work::RemoveMemory(Remove { id, revision })
            | Work::SaveMemory(Save { id, revision, .. }) => {
                let grant = access::permit(&tx, target, run, id, Kind::Memory, true)?;
                if grant.item.revision != *revision {
                    return Err(Error::Stale);
                }
                grants.push(grant);
            }
            Work::Browser(output) => {
                if matches!(output, BrowserOutput::Project(d) if d.base.is_some()) {
                    return Err(Error::Invalid);
                }
                let route = delivery::route(&tx, run, false)?.ok_or(Error::Denied)?;
                if !matches!(
                    route,
                    Audience::Private | Audience::Work(_) | Audience::Group(_)
                ) || !scope.write
                    || (matches!(output, BrowserOutput::Chat) && !scope.chat_export(Some(route)))
                    || !self.host.browser_attached(target, route)
                {
                    return Err(Error::Denied);
                }
                audience = Some(route);
            }
            Work::Speech(destination) => {
                let format = call.arguments["format"].as_str().unwrap_or("mp3");
                if !matches!(format, "wav" | "mp3")
                    || !destination.path.ends_with(&format!(".{format}"))
                {
                    return Err(Error::Invalid);
                }
                let route = delivery::route(&tx, run, false)?.ok_or(Error::Denied)?;
                if !matches!(
                    route,
                    Audience::Private | Audience::Work(_) | Audience::Group(_)
                ) || !scope.write
                    || destination.base.is_some()
                {
                    return Err(Error::Denied);
                }
                let generator = self.host.voice_generator().ok_or(Error::Denied)?;
                if call.arguments.get("voice").is_some() {
                    return Err(Error::Denied);
                }
                voice = crate::chat::contact_voice(&tx, &target.assistant)?;
                let (revision, _) = generator.options(voice.as_ref())?.ok_or(Error::Denied)?;
                if call.arguments["revision"] != revision {
                    return Err(Error::Stale);
                }
                audience = Some(route);
            }
            Work::Generate(kind, g) => {
                let route = delivery::route(&tx, run, false)?.ok_or(Error::Denied)?;
                if matches!(route, Audience::Delegated(_)) && (*kind != Kind::Image || g.preview)
                    || !scope.personal && g.preview
                {
                    return Err(Error::Denied);
                }
                if !g.spec.is_object() {
                    return Err(Error::Invalid);
                }
                if *kind == Kind::Image {
                    let limit = if scope.personal || matches!(route, Audience::Group(_)) {
                        self.host.image_reference_limit(&grants[0].item)
                    } else {
                        0
                    };
                    references =
                        super::references::select(&tx, target, run, route, &g.spec, limit)?;
                    scene = super::portraits::Scene::select(
                        &tx,
                        target,
                        run,
                        route,
                        g,
                        self.host.portrait_policy(&grants[0].item),
                        references.len(),
                    )?;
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
                if self.host.shell(&grants[0].item).is_some() {
                    return Err(Error::Denied);
                }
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
            Work::Query(kind, q)
                if q.query.trim().is_empty()
                    || q.query.len() > 4096
                    || q.max_results.is_some_and(|n| {
                        *kind != Kind::Web || !(1..=super::MAX_WEB_RESULTS).contains(&n)
                    }) =>
            {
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
        let browser_stamp = if matches!(work, Work::Browser(_)) {
            self.host.browser_stamp(call.arguments["page"].as_str())?
        } else {
            None
        };
        let issued = tx.query_row("SELECT max(id) FROM grants", [], |r| r.get(0))?;
        tx.execute("INSERT INTO res_actions(operation,run,call_id,tool,fingerprint,project,state) VALUES (?,?,?,?,?,?,'waiting')",
            params![operation,run,call.id,call.name,fingerprint,work.project()])?;
        let preview = Review {
            voice,
            browser_stamp,
            scene,
            references,
            proposal,
            operation: operation.into(),
            target: target.clone(),
            run,
            private: scope.private,
            personal: scope.personal,
            call: call.clone(),
            remote_tool: match &work {
                Work::Mcp(remote) => Some(remote.name.clone()),
                _ => None,
            },
            audience,
            previous,
            resources: grants.iter().map(|p| p.item.clone()).collect(),
            source: source.as_ref().map(|f| f.version.clone()),
        };
        let automatic_media = work.media_consent(&tx, &preview)?;
        tx.commit()?;
        Ok(Plan {
            automatic_media,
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
pub(crate) fn encode_image(bytes: &[u8]) -> String {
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

impl crate::chat::ReviewedBatch for Resources<'_> {
    fn width(&self, target: &Target, calls: &[ToolCall]) -> usize {
        let mut pages = std::collections::HashSet::new();
        let mut captures: Vec<(&str, &str)> = Vec::new();
        let mut width = 0;
        for call in calls.iter().take(super::MAX_BROWSER_PAGES) {
            let args = &call.arguments;
            if !matches!(
                call.name.as_str(),
                "browser_open" | "browser_read" | "browser_evaluate" | "browser_capture"
            ) || args["privateNetwork"] == true
                || !args.is_object()
            {
                break;
            }
            if let Some(page) = args.get("page") {
                if call.name == "browser_open" || !page.as_str().is_some_and(|p| pages.insert(p)) {
                    break;
                }
            } else if call.name == "browser_evaluate"
                || !(args["source"].is_string() || self.host.anonymous_page(target, args))
            {
                break;
            }
            if call.name == "browser_capture"
                && let Some(dest) = args.get("destination")
            {
                let (Some(project), Some(path)) = (dest["project"].as_str(), dest["path"].as_str())
                else {
                    break;
                };
                let overlaps = |file: &str, other: &str| {
                    other
                        .strip_prefix(file)
                        .is_some_and(|rest| rest.is_empty() || rest.starts_with('/'))
                };
                if !files::path_ok(path)
                    || captures.iter().any(|&(p, old)| {
                        p == project && (overlaps(old, path) || overlaps(path, old))
                    })
                {
                    break;
                }
                captures.push((project, path));
            }
            width += 1;
        }
        width
    }

    fn execute_reviewed(
        &self,
        target: &Target,
        run: i64,
        calls: &[ToolCall],
        ops: &[String],
        cancelled: &(dyn Fn() -> bool + Sync),
    ) -> Vec<Result<ToolResult>> {
        if calls.len() != ops.len() || self.width(target, calls) != calls.len() {
            return calls.iter().map(|_| Err(Error::Invalid)).collect();
        }
        let mut approved = Vec::new();
        let mut results: Vec<_> = calls.iter().map(|_| Err(Error::Stale)).collect();
        for (i, (call, op)) in calls.iter().zip(ops).enumerate() {
            if cancelled() {
                break;
            }
            let review = (|| {
                let plan = self.reserve(op, target, run, call, self.work(call, run)?, &approved)?;
                self.review_page(plan, cancelled)
            })();
            match review {
                Ok(pair) => approved.push((i, pair)),
                Err(e) => results[i] = Err(e),
            }
        }
        self.run_pages(approved, cancelled, &mut results);
        results
    }
}

impl Tools for Resources<'_> {
    fn reviewed_batch(&self) -> Option<&dyn crate::chat::ReviewedBatch> {
        Some(self)
    }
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
        if !vision_evidence(call) {
            return Ok(None);
        }
        let request: Inspect = parse(call)?;
        let (asset, service) = {
            let state = self.home.state()?;
            let db = &state.db;
            self.live(db, target, run, false)?;
            super::settled(db, run)?;
            if !catalog::scope(db, run)?.workspace {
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
            shell::OUTPUT => self.shell_output(target, run, call, operation, cancelled),
            reader::READ
            | "web_read_more"
            | "history_search"
            | catalog::READ_RECORD
            | "memory_search"
            | "skill_search"
            | "skill_read"
            | "file_list"
            | "file_find"
            | "file_search"
            | "file_read"
            | "file_inspect" => {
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
                let plan =
                    self.reserve(operation, target, run, call, self.work(call, run)?, &[])?;
                self.execute_plan(&plan, cancelled)
            }
        }
    }

    /// The remote output reader rechecks the exact launch grant on reconnect.
    fn concurrent(&self, call: &ToolCall) -> Option<&(dyn Tools + Sync)> {
        matches!(
            call.name.as_str(),
            shell::OUTPUT
                | reader::READ
                | "web_read_more"
                | "history_search"
                | catalog::READ_RECORD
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
