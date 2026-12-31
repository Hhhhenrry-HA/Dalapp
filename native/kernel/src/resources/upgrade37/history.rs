//! Only private owner/assistant exchanges become model history. Historic tool
//! requests, approvals and receipts must never become new dispatches.
use super::{Connection, Error, Report, Result, parse};
use crate::{Phase, chat::attachments, resources::encode_image};
use rusqlite::params;
use serde::Deserialize;
use sha2::{Digest, Sha256};
use std::{fs, path::Path};

mod details;

pub(super) fn request(who: &str, id: &str) -> String {
    format!("v37:{who}:{id}")
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct FileRef {
    id: String,
    name: String,
    mime_type: String,
    local_path: String,
    kind: Option<String>,
    #[serde(default)]
    size_bytes: usize,
}
#[derive(Deserialize)]
struct Thought {
    text: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Message {
    id: String,
    role: String,
    created_at: i64,
    #[serde(default)]
    content: String,
    #[serde(default)]
    attachments: Vec<FileRef>,
    #[serde(default)]
    thoughts: Vec<Thought>,
    #[serde(default)]
    is_error: bool,
    #[serde(default)]
    requires_review: bool,
    #[serde(default = "no_calls")]
    tool_calls: serde_json::Value,
    tool_call_id: Option<String>,
    tool_name: Option<String>,
    tool_status: Option<String>,
    translation: Option<String>,
}

fn no_calls() -> serde_json::Value {
    serde_json::Value::Array(Vec::new())
}

enum Origin<'a> {
    Phone(&'a Path),
    Host(&'a Connection, &'a str),
}

impl Origin<'_> {
    fn bytes(&self, file: &FileRef) -> Result<Vec<u8>> {
        if file.size_bytes > attachments::MAX_BYTES || !attachments::valid_id(&file.id) {
            return Err(Error::Content);
        }
        let bytes = match self {
            Self::Phone(root) => {
                let (_, name) = file
                    .local_path
                    .rsplit_once("/attachments/")
                    .ok_or(Error::Denied)?;
                if !crate::resources::files::path_ok(name) {
                    return Err(Error::Denied);
                }
                let path = root.join("attachments").join(name);
                if fs::metadata(&path)?.len() > attachments::MAX_BYTES as u64 {
                    return Err(Error::Content);
                }
                fs::read(path)?
            }
            Self::Host(old, owner) => media(old, owner, file)?,
        };
        if file.size_bytes != 0 && file.size_bytes != bytes.len() {
            return Err(Error::Content);
        }
        Ok(bytes)
    }
}

fn media(old: &Connection, owner: &str, file: &FileRef) -> Result<Vec<u8>> {
    if !file.local_path.is_empty() {
        return Err(Error::Denied);
    }
    let (size, hash): (i64, String) = old.query_row(
        "SELECT size,digest FROM generated_media WHERE owner=? AND id=? AND receipt IS NOT NULL",
        params![owner, file.id],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    if size < 1 || size as usize != file.size_bytes {
        return Err(Error::Content);
    }
    let mut stmt = old.prepare(
        "SELECT start,data FROM generated_media_block WHERE owner=? AND media_id=? ORDER BY start",
    )?;
    let mut rows = stmt.query(params![owner, file.id])?;
    let mut bytes = Vec::with_capacity(file.size_bytes);
    while let Some(row) = rows.next()? {
        let block = row.get_ref(1)?.as_blob().map_err(|_| Error::Content)?;
        if row.get::<_, i64>(0)? != bytes.len() as i64
            || block.len() > file.size_bytes - bytes.len()
        {
            return Err(Error::Content);
        }
        bytes.extend_from_slice(block);
    }
    if bytes.len() != file.size_bytes || encode_image(&Sha256::digest(&bytes)) != hash {
        return Err(Error::Content);
    }
    Ok(bytes)
}

struct Journal<'a> {
    db: &'a Connection,
    source: Origin<'a>,
    id: &'a str,
    latest: Option<(i64, i64)>,
    report: &'a mut Report,
}

impl Journal<'_> {
    fn files(
        &mut self,
        files: &[FileRef],
        question: Option<i64>,
        answer: Option<i64>,
        post: Option<i64>,
    ) -> Result<()> {
        for file in files {
            let bytes = self.source.bytes(file)?;
            let kind = file.kind.as_deref().unwrap_or("BINARY");
            if !matches!(kind, "BINARY" | "TEXT_DOCUMENT" | "IMAGE")
                || file.name.trim().is_empty()
                || file.mime_type.is_empty()
            {
                return Err(Error::Content);
            }
            // An old file can occur in more than one turn. New rows belong
            // to exactly one receipt, even when their contents are identical.
            let mut key = file.id.clone();
            if self
                .db
                .prepare("SELECT 1 FROM chat_attachments WHERE id=?")?
                .exists([&key])?
            {
                key = crate::unique()?;
                for i in [20, 16, 12, 8] {
                    key.insert(i, '-')
                }
            }
            self.db.execute("INSERT INTO chat_attachments(id,question,export_run,post,ordinal,name,mime,kind,sha256,bytes)
                SELECT ?1,?2,?3,?4,count(*),?5,?6,?7,?8,?9 FROM chat_attachments WHERE question=?2 OR export_run=?3 OR post=?4",
                params![key,question,answer,post,file.name,file.mime_type,kind,crate::digest(&bytes),bytes])?;
            self.report.attachments += 1;
        }
        Ok(())
    }

    fn push(&mut self, msg: &Message) -> Result<()> {
        match msg.role.as_str() {
            "USER" => {
                self.db.execute(
                    "INSERT INTO runs(assistant,origin,request,policy,phase)
                    SELECT ?1,id,?2,1,?3 FROM grants WHERE scope='owner'",
                    params![self.id, request(self.id, &msg.id), Phase::Interrupted],
                )?;
                let run = self.db.last_insert_rowid();
                self.db.execute("INSERT INTO chat_turns(run,root,selection,service,model) VALUES(?1,?1,0,'','')",[run])?;
                self.db.execute(
                    "INSERT INTO messages(assistant,run,content,created_ms) VALUES(?,?,?,?)",
                    params![self.id, run, msg.content, msg.created_at],
                )?;
                let seq = self.db.last_insert_rowid();
                self.latest = Some((run, seq));
                self.report.questions += 1;
                self.files(&msg.attachments, Some(seq), None, None)?;
            }
            "ASSISTANT" if !msg.is_error && !msg.requires_review => {
                if msg.content.is_empty() && msg.attachments.is_empty() {
                    return Ok(());
                }
                let (run, _) = self.latest.ok_or(Error::Content)?;
                let thoughts = msg
                    .thoughts
                    .iter()
                    .map(|s| s.text.as_str())
                    .collect::<Vec<_>>()
                    .join("\n");
                if self.db.execute(
                    "UPDATE runs SET phase=? WHERE id=? AND phase=?",
                    params![Phase::Answered, run, Phase::Interrupted],
                )? == 1
                {
                    self.report.answers += 1
                }
                self.db.execute("INSERT INTO chat_answers(run,created_ms,text,reasoning) VALUES(?,?,?,nullif(?,''))
                    ON CONFLICT(run) DO UPDATE SET text=concat_ws(char(10),nullif(text,''),excluded.text),
                    reasoning=nullif(concat_ws(char(10),reasoning,excluded.reasoning),''),created_ms=excluded.created_ms",
                    params![run,msg.created_at,msg.content,thoughts])?;
                self.files(&msg.attachments, None, Some(run), None)?;
            }
            "TOOL" | "NOTICE" | "CHECKPOINT" | "ASSISTANT" => {}
            _ => return Err(Error::Content),
        }
        Ok(())
    }
}

pub(super) fn post_files(
    db: &Connection,
    root: &Path,
    report: &mut Report,
    post: i64,
    data: &str,
) -> Result<()> {
    let files: Vec<FileRef> = parse(data)?;
    Journal {
        db,
        source: Origin::Phone(root),
        id: "",
        latest: None,
        report,
    }
    .files(&files, None, None, Some(post))
}

pub(super) fn phone(
    old: &Connection,
    db: &Connection,
    root: &Path,
    owner: &str,
    id: &str,
    report: &mut Report,
) -> Result<()> {
    let journal = Journal {
        db,
        source: Origin::Phone(root),
        id,
        latest: None,
        report,
    };
    read_phone(old, db, owner, id, Some(journal))
}

// 38 and 39 already imported the underlying exchanges. Resolve only their
// immutable user-message keys; a missing or edited exchange stays missing.
pub(super) fn supplement(old: &Connection, db: &Connection) -> Result<()> {
    let mut people = old.prepare("SELECT conversationId FROM local_assistants")?;
    for row in people.query_map([], |row| row.get::<_, String>(0))? {
        let owner = row?;
        read_phone(old, db, &owner, &super::records::local_id(&owner), None)?;
    }
    Ok(())
}

fn read_phone(
    old: &Connection,
    db: &Connection,
    owner: &str,
    id: &str,
    mut journal: Option<Journal<'_>>,
) -> Result<()> {
    let mut details = details::Ledger::new(db, id);
    let mut stmt = old.prepare(
        "SELECT id,role,content,createdAt,attachmentsJson,thoughtsJson,isError,requiresReview,
            toolCallsJson,toolCallId,toolName,toolStatus,translation
        FROM messages WHERE conversationId=? ORDER BY position",
    )?;
    let mut rows = stmt.query([owner])?;
    while let Some(row) = rows.next()? {
        let message = Message {
            id: row.get(0)?,
            role: row.get(1)?,
            content: row.get(2)?,
            created_at: row.get(3)?,
            attachments: if journal.is_some() {
                parse(&row.get::<_, String>(4)?)?
            } else {
                Vec::new()
            },
            thoughts: if journal.is_some() {
                parse(&row.get::<_, String>(5)?)?
            } else {
                Vec::new()
            },
            is_error: row.get(6)?,
            requires_review: row.get(7)?,
            // The old reader accepted incomplete call lists. Record an
            // unknown outcome instead of discarding the entire conversation.
            tool_calls: serde_json::from_str(&row.get::<_, String>(8)?)
                .unwrap_or(serde_json::Value::Null),
            tool_call_id: row.get(9)?,
            tool_name: row.get(10)?,
            tool_status: row.get(11)?,
            translation: row.get(12)?,
        };
        if let Some(journal) = &mut journal {
            journal.push(&message)?;
        }
        details.push(&message)?;
    }
    details.finish()
}

pub(super) fn host(
    old: &Connection,
    db: &Connection,
    owner: &str,
    id: &str,
    report: &mut Report,
) -> Result<()> {
    let mut journal = Journal {
        db,
        source: Origin::Host(old, owner),
        id,
        latest: None,
        report,
    };
    let mut details = details::Ledger::new(db, id);
    let mut stmt =
        old.prepare("SELECT id,body FROM messages WHERE owner=? AND journal='' ORDER BY seq")?;
    let mut rows = stmt.query([owner])?;
    while let Some(row) = rows.next()? {
        let msg: Message = parse(&row.get::<_, String>(1)?)?;
        if msg.id != row.get::<_, String>(0)? {
            return Err(Error::Content);
        }
        journal.push(&msg)?;
        details.push(&msg)?;
    }
    details.finish()
}

pub(super) fn draft_files(
    home: &crate::Home,
    root: &Path,
    encoded: &str,
) -> Result<Vec<serde_json::Value>> {
    use std::io::Write;
    let mut output = Vec::new();
    for file in parse::<Vec<FileRef>>(encoded)? {
        let bytes = Origin::Phone(root).bytes(&file)?;
        let item = attachments::describe(file.name, file.mime_type, &bytes)?;
        let mut out = fs::File::create_new(item.path(home)?)?;
        out.write_all(&bytes)?;
        out.sync_all()?;
        output.push(serde_json::to_value(item).map_err(|_| Error::Content)?);
    }
    Ok(output)
}
