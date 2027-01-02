//! User files come from the device outbox. Assistant exports come from a reviewed
//! operation, never become user input, and disappear with their turn.
use super::Message;
use crate::{Credential, Error, Grant, Home, Result, Target, digest};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
pub(crate) mod reader;

pub(crate) use crate::resources::MAX_INPUT_BYTES as MAX_BYTES;

// Check the exact private copy that is hashed and handed to the draft.
// A content provider can return different bytes on each open.
fn sensitive(bytes: &[u8]) -> bool {
    if crate::portable::private_archive(bytes) || bytes.starts_with(b"openssh-key-v1\0") {
        return true;
    }
    let head = String::from_utf8_lossy(&bytes[..bytes.len().min(8192)]);
    head.trim_start_matches('\u{feff}').lines().any(|line| {
        let marker = line.trim();
        (marker.starts_with("-----BEGIN ") && marker.ends_with("PRIVATE KEY-----"))
            || marker == "---- BEGIN SSH2 ENCRYPTED PRIVATE KEY ----"
            || marker.starts_with("PuTTY-User-Key-File-")
    })
}

fn classify(name: &str, mime: &str) -> &'static str {
    let media = mime
        .split(';')
        .next()
        .unwrap_or_default()
        .trim()
        .to_ascii_lowercase();
    if media.starts_with("image/") {
        return "IMAGE";
    }
    let ext = name
        .rsplit_once('.')
        .map(|(_, s)| s.to_ascii_lowercase())
        .unwrap_or_default();
    if media.starts_with("text/")
        || matches!(media.as_str(), "application/json" | "application/xml")
        || media.ends_with("+json")
        || media.ends_with("+xml")
        || matches!(
            ext.as_str(),
            "txt"
                | "md"
                | "markdown"
                | "json"
                | "jsonl"
                | "csv"
                | "tsv"
                | "xml"
                | "yaml"
                | "yml"
                | "toml"
                | "ini"
                | "log"
                | "kt"
                | "kts"
                | "java"
                | "py"
                | "js"
                | "ts"
                | "tsx"
                | "jsx"
                | "c"
                | "h"
                | "cpp"
                | "hpp"
                | "cs"
                | "go"
                | "rs"
                | "rb"
                | "php"
                | "swift"
                | "sh"
                | "bat"
                | "ps1"
                | "sql"
                | "html"
                | "css"
                | "gradle"
                | "properties"
        )
    {
        return "TEXT_DOCUMENT";
    }
    "BINARY"
}

#[derive(Debug, Clone, Deserialize, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct Attachment {
    pub id: String,
    name: String,
    mime_type: String,
    kind: String,
    size_bytes: usize,
    #[serde(default)]
    pub sha256: String,
}

fn attachment_id() -> Result<String> {
    let mut id = crate::unique()?;
    for i in [20, 16, 12, 8] {
        id.insert(i, '-');
    }
    Ok(id)
}

// Provider labels are displayed as one line, never interpreted as paths.
fn valid_metadata(name: &str, mime: &str) -> bool {
    !name.trim().is_empty()
        && name.len() <= 1024
        && crate::resources::review_text::label(name)
        && !mime.is_empty()
        && mime.len() <= 256
        && !mime.chars().any(char::is_control)
}

/// An ephemeral copy destination, not proof that the file was inspected.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct AttachmentInput {
    pub id: String,
    name: String,
    mime: String,
}

impl Home {
    pub fn prepare_attachment(
        &self,
        owner: &Credential,
        name: Option<String>,
        mime: Option<String>,
    ) -> Result<AttachmentInput> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let name = name.ok_or(Error::Invalid)?;
        let mime = mime.unwrap_or_else(|| "application/octet-stream".into());
        if !valid_metadata(&name, &mime) {
            return Err(Error::Invalid);
        }
        let id = attachment_id()?;
        crate::device::reserve(self, state.device(self)?, &id)?;
        Ok(AttachmentInput { id, name, mime })
    }
}

pub(crate) fn valid_id(id: &str) -> bool {
    id.len() == 36
        && id.bytes().enumerate().all(|(i, c)| {
            if matches!(i, 8 | 13 | 18 | 23) {
                c == b'-'
            } else {
                c.is_ascii_hexdigit()
            }
        })
}

impl Attachment {
    pub(crate) fn is_image(&self) -> bool {
        self.kind == "IMAGE"
    }
    pub(crate) fn valid(&self) -> bool {
        valid_id(&self.id)
            && self.size_bytes <= MAX_BYTES
            && valid_metadata(&self.name, &self.mime_type)
            && matches!(self.kind.as_str(), "IMAGE" | "TEXT_DOCUMENT" | "BINARY")
    }

    pub(crate) fn path(&self, home: &Home) -> Result<std::path::PathBuf> {
        if !self.valid() {
            return Err(Error::Invalid);
        }
        Ok(home.root.join(format!("incoming-{}", self.id)))
    }
}

pub(crate) enum InputFiles<'a> {
    Device(&'a [Attachment]),
    Workspace(&'a crate::resources::WorkspaceFile),
}

impl InputFiles<'_> {
    pub(crate) fn is_empty(&self) -> bool {
        matches!(self, Self::Device(items) if items.is_empty())
    }

    pub(crate) fn commit(
        &self,
        home: &Home,
        db: &Connection,
        target: &Target,
        run: i64,
    ) -> Result<()> {
        let input = match self {
            Self::Device(items) => return store(home, db, run, None, items),
            Self::Workspace(input) => input,
        };
        let file = input.snapshot(db, target)?;
        if sensitive(&file.bytes) {
            return Err(Error::Denied);
        }
        let name = file.version.path.rsplit('/').next().ok_or(Error::Invalid)?;
        let mime = match name
            .rsplit('.')
            .next()
            .unwrap_or("")
            .to_ascii_lowercase()
            .as_str()
        {
            "png" => "image/png",
            "jpg" | "jpeg" => "image/jpeg",
            "gif" => "image/gif",
            "webp" => "image/webp",
            _ => "application/octet-stream",
        };
        let item = describe(name.into(), mime.into(), &file.bytes)?;
        if item.is_image()
            && !super::selection(db, &target.assistant)?
                .ok_or(Error::Missing)?
                .model
                .vision
        {
            return Err(Error::Denied);
        }
        insert(
            db,
            &item,
            Some(question(db, run)?),
            None,
            None,
            0,
            &file.bytes,
        )
    }
}

fn question(db: &Connection, run: i64) -> Result<i64> {
    Ok(db.query_row(
        "SELECT seq FROM messages WHERE run=? AND reply=0",
        [run],
        |r| r.get(0),
    )?)
}

pub(crate) fn store(
    home: &Home,
    db: &Connection,
    run: i64,
    addition: Option<&str>,
    items: &[Attachment],
) -> Result<()> {
    if items.is_empty() {
        return Ok(());
    }
    store_at(home, db, Some(question(db, run)?), addition, None, items)
}

pub(crate) fn store_at(
    home: &Home,
    db: &Connection,
    question: Option<i64>,
    addition: Option<&str>,
    post: Option<i64>,
    items: &[Attachment],
) -> Result<()> {
    for (ordinal, item) in items.iter().enumerate() {
        let path = item.path(home)?;
        crate::archive::require(&path, false)?;
        if path.metadata()?.len() != item.size_bytes as u64 {
            return Err(Error::Content);
        }
        let bytes = std::fs::read(&path)?;
        let hash = digest(&bytes);
        if bytes.len() != item.size_bytes || hash != item.sha256 {
            return Err(Error::Content);
        }
        if crate::portable::private_archive(&bytes) {
            return Err(Error::Denied);
        }
        if classify(&item.name, &item.mime_type) != item.kind {
            return Err(Error::Invalid);
        }
        insert(db, item, question, addition, post, ordinal, &bytes)?;
    }
    Ok(())
}

fn insert(
    db: &Connection,
    item: &Attachment,
    question: Option<i64>,
    addition: Option<&str>,
    post: Option<i64>,
    ordinal: usize,
    bytes: &[u8],
) -> Result<()> {
    db.execute("INSERT INTO chat_attachments(id,question,addition,post,ordinal,name,mime,kind,sha256,bytes)
        VALUES(?,?,?,?,?,?,?,?,?,?)",params![item.id,question,addition,post,ordinal as i64,item.name,item.mime_type,item.kind,item.sha256,bytes])?;
    Ok(())
}

pub(crate) fn export(
    db: &Connection,
    run: i64,
    operation: &str,
    name: String,
    mime_type: String,
    bytes: &[u8],
) -> Result<Attachment> {
    // Reservations are serialized in model call order, completion is parallel.
    let ordinal: i64 = db.query_row(
        "SELECT rowid FROM res_actions WHERE run=? AND operation=? AND state='sent'",
        params![run, operation],
        |r| r.get(0),
    )?;
    let item = describe(name, mime_type, bytes)?;
    db.execute(
        "INSERT INTO chat_attachments(id,export_run,ordinal,name,mime,kind,sha256,bytes)
        VALUES(?,?,?,?,?,?,?,?)",
        params![
            item.id,
            run,
            ordinal,
            item.name,
            item.mime_type,
            item.kind,
            item.sha256,
            bytes
        ],
    )?;
    Ok(item)
}

pub(crate) fn describe(name: String, mime_type: String, bytes: &[u8]) -> Result<Attachment> {
    let item = Attachment {
        id: attachment_id()?,
        kind: classify(&name, &mime_type).into(),
        name,
        mime_type,
        size_bytes: bytes.len(),
        sha256: digest(bytes),
    };
    if !item.valid()
        || bytes.is_empty()
        || item.name.contains(['/', '\\'])
        || matches!(item.name.as_str(), "." | "..")
    {
        return Err(Error::Content);
    }
    Ok(item)
}

pub(super) fn exports(db: &Connection, run: i64) -> Result<Vec<Attachment>> {
    load(db, "export_run=?", &[&run])
}

pub(super) fn list(db: &Connection, seq: i64, addition: Option<&str>) -> Result<Vec<Attachment>> {
    list_at(db, Some(seq), addition, None)
}

pub(crate) fn list_at(
    db: &Connection,
    seq: Option<i64>,
    addition: Option<&str>,
    post: Option<i64>,
) -> Result<Vec<Attachment>> {
    let (filter, bindings): (&str, &[&dyn rusqlite::ToSql]) = match (seq, post) {
        (Some(_), None) => (
            "question=? AND coalesce(addition,'')=coalesce(?,'')",
            &[&seq, &addition],
        ),
        (None, Some(_)) => ("post=?", &[&post]),
        _ => return Err(Error::Invalid),
    };
    load(db, filter, bindings)
}

fn load(
    db: &Connection,
    filter: &str,
    bindings: &[&dyn rusqlite::ToSql],
) -> Result<Vec<Attachment>> {
    let mut stmt = db.prepare_cached(&format!(
        "SELECT id,name,mime,kind,length(bytes),sha256 FROM chat_attachments
        WHERE {filter} ORDER BY ordinal"
    ))?;
    Ok(stmt
        .query_map(bindings, |r| {
            Ok(Attachment {
                id: r.get(0)?,
                name: r.get(1)?,
                mime_type: r.get(2)?,
                kind: r.get(3)?,
                size_bytes: r.get::<_, u32>(4)? as usize,
                sha256: r.get(5)?,
            })
        })?
        .collect::<rusqlite::Result<_>>()?)
}

/// Build the model view separately from the unmodified USER text. Earlier
/// turns carry the reference, not another copy of their private file bodies.
pub(super) fn append(
    db: &Connection,
    seq: i64,
    addition: Option<&str>,
    text: String,
    active: Option<&super::Preset>,
    messages: &mut Vec<Message>,
) -> Result<()> {
    append_items(db, list(db, seq, addition)?, text, active, messages)
}

impl Attachment {
    fn describe(&self, text: &mut String) -> Result<()> {
        let name = serde_json::to_string(&self.name).map_err(|_| Error::Content)?;
        text.push_str(&format!(
            "\n[Attachment {name}; id={}; type={}; bytes={}]",
            self.id, self.mime_type, self.size_bytes
        ));
        Ok(())
    }
    fn inline(&self, model: &super::Preset) -> bool {
        self.is_image()
            || self.kind == "TEXT_DOCUMENT"
                && (!model.tools || self.size_bytes <= reader::INLINE_LIMIT)
    }
}

fn append_text(text: &mut String, bytes: &[u8]) {
    if let Ok(body) = std::str::from_utf8(bytes)
        && !body.contains('\0')
    {
        text.push('\n');
        text.push_str(body.trim_start_matches('\u{feff}'));
    }
}

pub(super) fn draft_bytes(
    home: &Home,
    model: &super::Preset,
    draft: crate::inbox::Draft,
) -> Result<usize> {
    if draft.files.is_empty() && draft.text.is_empty() {
        return Ok(0);
    }
    draft_items(home, model, draft.text, &draft.files)
}

pub(crate) fn draft_items(
    home: &Home,
    model: &super::Preset,
    mut text: String,
    items: &[Attachment],
) -> Result<usize> {
    let mut payload = 0usize;
    for item in items {
        if !item.valid() {
            return Err(Error::Invalid);
        }
        item.describe(&mut text)?;
        if item.is_image() {
            if !model.vision {
                return Err(Error::Denied);
            }
            let frame = super::measure(&Message::Image {
                mime: item.mime_type.clone(),
                data: String::new(),
            })?;
            payload = payload
                .checked_add(frame + 1 + item.size_bytes.div_ceil(3) * 4)
                .ok_or(Error::Budget)?;
        } else if item.inline(model) {
            let path = item.path(home)?;
            crate::archive::require(&path, false)?;
            if path.metadata()?.len() != item.size_bytes as u64 {
                return Err(Error::Content);
            }
            let bytes = std::fs::read(path)?;
            if digest(&bytes) != item.sha256 {
                return Err(Error::Content);
            }
            append_text(&mut text, &bytes);
        }
    }
    Ok(super::measure(&Message::User(text))?
        .saturating_add(payload)
        .saturating_add(1))
}

pub(crate) fn append_items(
    db: &Connection,
    items: Vec<Attachment>,
    mut text: String,
    active: Option<&super::Preset>,
    messages: &mut Vec<Message>,
) -> Result<()> {
    let mut images = Vec::new();
    for item in items {
        item.describe(&mut text)?;
        let Some(model) = active else {
            continue;
        };
        if item.is_image() && !model.vision {
            return Err(Error::Denied);
        }
        if item.inline(model) {
            let bytes: Vec<u8> = db.query_row(
                "SELECT bytes FROM chat_attachments WHERE id=?",
                [&item.id],
                |r| r.get(0),
            )?;
            if digest(&bytes) != item.sha256 {
                return Err(Error::Content);
            }
            if item.is_image() {
                images.push(Message::Image {
                    mime: item.mime_type,
                    data: crate::resources::encode_image(&bytes),
                });
            } else {
                append_text(&mut text, &bytes);
            }
        }
    }
    messages.push(Message::User(text));
    messages.extend(images);
    Ok(())
}

impl Home {
    /// Resolve only a random staging id; the Android display label is not a path.
    pub fn inspect_input(
        &self,
        owner: &Credential,
        input: AttachmentInput,
        shared: bool,
    ) -> Result<Attachment> {
        {
            let mut state = self.state()?;
            Grant::owner(&state.db, owner)?;
            if !crate::device::reserved(state.device(self)?, &input.id)? {
                return Err(Error::Missing);
            }
        }
        let AttachmentInput {
            id,
            name,
            mime: mime_type,
        } = input;
        let kind = classify(&name, &mime_type).to_owned();
        let mut item = Attachment {
            id,
            name,
            mime_type,
            kind,
            size_bytes: 0,
            sha256: String::new(),
        };
        let path = item.path(self)?;
        crate::archive::require(&path, false)?;
        let mut file = std::fs::File::open(path)?;
        item.size_bytes = usize::try_from(file.metadata()?.len()).map_err(|_| Error::Budget)?;
        if item.size_bytes > MAX_BYTES {
            return Err(Error::Budget);
        }
        use sha2::{Digest, Sha256};
        use std::io::Read;
        let mut hash = Sha256::new();
        let mut buf = [0u8; 32 * 1024];
        let mut remaining = item.size_bytes;
        let first = remaining.min(buf.len());
        file.read_exact(&mut buf[..first])?;
        let prefix = &buf[..first];
        if shared || crate::portable::manifest_first(prefix) {
            let mut bytes = Vec::with_capacity(remaining);
            bytes.extend_from_slice(prefix);
            file.take((remaining - first + 1) as u64)
                .read_to_end(&mut bytes)?;
            if bytes.len() != remaining {
                return Err(Error::Content);
            }
            if sensitive(&bytes) {
                return Err(Error::Denied);
            }
            item.sha256 = digest(&bytes);
            return Ok(item);
        }
        if crate::portable::private_archive(prefix) {
            return Err(Error::Denied);
        }
        hash.update(prefix);
        remaining -= first;
        loop {
            let count = file.read(&mut buf)?;
            if count == 0 {
                break;
            }
            remaining = remaining.checked_sub(count).ok_or(Error::Content)?;
            hash.update(&buf[..count]);
        }
        if remaining != 0 {
            return Err(Error::Content);
        }
        item.sha256 = crate::hex_digest(&hash.finalize());
        Ok(item)
    }

    /// The same owner, assistant and thread that displayed the exact row.
    pub fn attachment(
        &self,
        owner: &Credential,
        target: &Target,
        thread: Option<i64>,
        id: &str,
        offset: usize,
    ) -> Result<Vec<u8>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let start = i64::try_from(offset)
            .ok()
            .and_then(|value| value.checked_add(1))
            .ok_or(Error::Invalid)?;
        let db = &state.db;
        let run: i64 = db
            .prepare_cached(
                "SELECT r.id FROM chat_attachments f LEFT JOIN messages q ON q.seq=f.question
             JOIN runs r ON r.id=coalesce(f.export_run,q.run)
             WHERE f.id=?1 AND r.assistant=?2 AND r.scope=(?3 IS NOT NULL)
             AND length(f.bytes)>=?4-1",
            )?
            .query_row(params![id, target.assistant, thread, start], |r| r.get(0))
            .optional()?
            .ok_or(Error::Missing)?;
        if thread.is_some() && crate::channels::work_thread(db, run)? != thread {
            return Err(Error::Missing);
        }
        Ok(db
            .prepare_cached("SELECT substr(bytes,?,65536) FROM chat_attachments WHERE id=?")?
            .query_row(params![start, id], |r| r.get(0))?)
    }
}
