//! An attachment id never grants access. Re-evaluate the exact question or
//! the member's frozen public prefix for every read and every working copy.
use crate::{Error, Result, digest};
use rusqlite::{Connection, params};
use serde::Deserialize;
use serde_json::{Value, json};

pub(crate) const READ: &str = "read_turn_attachment";
pub(crate) const IMPORT: &str = "import_attachment";
pub(super) const INLINE_LIMIT: usize = 16 * 1024;
const CHUNK: usize = 4096;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Selector {
    id: Option<String>,
    offset: Option<usize>,
    encoding: Option<String>,
    message_id: Option<String>,
    index: Option<usize>,
}

pub(crate) const DOCUMENT: &str = "document";

impl Selector {
    pub(crate) fn document(&self) -> Result<Option<(&str, usize)>> {
        if self.encoding.as_deref() != Some(DOCUMENT) {
            return Ok(None);
        }
        if self.message_id.is_some() || self.index.is_some() {
            return Err(Error::Invalid);
        }
        Ok(Some((
            self.id.as_deref().ok_or(Error::Invalid)?,
            self.offset.unwrap_or_default(),
        )))
    }
}

pub(crate) fn document_chunk(text: &str, offset: usize) -> Result<Value> {
    if !text.is_char_boundary(offset) {
        return Err(Error::Invalid);
    }
    let mut end = text.len().min(offset + CHUNK);
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    Ok(json!({"ok":true,"data":&text[offset..end],"nextOffset":end,"eof":end==text.len()}))
}

pub(crate) fn available(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare_cached(
            "SELECT 1 FROM messages m JOIN chat_attachments f ON f.question=m.seq
        WHERE m.run=?1 AND m.reply=0 UNION ALL
        SELECT 1 FROM ch_group_work WHERE run=?1 AND reply_to IS NOT NULL LIMIT 1",
        )?
        .exists([run])?)
}

fn public_entry(name: &str, mime: &str, size: usize) -> Value {
    json!({"name":name,"mime":mime,"size":size})
}

pub(crate) fn public_files(files: &[super::Attachment]) -> Vec<Value> {
    files
        .iter()
        .map(|item| public_entry(&item.name, &item.mime_type, item.size_bytes))
        .collect()
}

pub(crate) fn at_post(db: &Connection, post: i64) -> Result<Vec<Value>> {
    let mut stmt = db.prepare_cached(
        "SELECT name,mime,length(bytes) FROM chat_attachments WHERE post=? ORDER BY ordinal",
    )?;
    Ok(stmt
        .query_map([post], |r| {
            Ok(public_entry(
                &r.get::<_, String>(0)?,
                &r.get::<_, String>(1)?,
                r.get::<_, u32>(2)? as usize,
            ))
        })?
        .collect::<rusqlite::Result<_>>()?)
}

struct Entry {
    id: String,
    name: String,
    mime: String,
    size: usize,
    sha: String,
}
#[derive(serde::Serialize, serde::Deserialize)]
pub struct ReviewedAttachment {
    pub id: String,
    pub name: String,
    pub mime: String,
    pub size: usize,
}
impl Entry {
    fn view(self) -> ReviewedAttachment {
        ReviewedAttachment {
            id: self.id,
            name: self.name,
            mime: self.mime,
            size: self.size,
        }
    }
}

fn files(
    db: &Connection,
    run: i64,
    id: Option<&str>,
    at: Option<(i64, usize)>,
) -> Result<Vec<Entry>> {
    let (message, index) = at.unzip();
    // The turn includes its consumed interjections. A group selector cannot
    // reach an earlier membership, a later post, or any other room.
    let mut stmt=db.prepare_cached(
        "SELECT f.id,f.name,f.mime,length(f.bytes),f.sha256 FROM messages m JOIN chat_attachments f ON f.question=m.seq
         WHERE m.run=?1 AND m.reply=0 AND ?3 IS NULL AND (?2 IS NULL OR f.id=?2)
         UNION ALL
         SELECT f.id,f.name,f.mime,length(f.bytes),f.sha256 FROM ch_group_work w
         JOIN ch_posts t ON t.id=w.trigger_post JOIN ch_members a ON a.room=t.room AND a.assistant=w.assistant
         JOIN ch_groups g ON g.id=t.room AND g.revision=t.revision
         JOIN ch_posts p ON p.room=t.room AND p.id BETWEEN a.joined AND t.anchor
         JOIN chat_attachments f ON f.post=p.id
         WHERE w.run=?1 AND w.decision IS NULL AND w.reply_to IS NOT NULL AND a.joined<=t.id
         AND ((?2 IS NOT NULL AND f.id=?2) OR (?2 IS NULL AND p.id=coalesce(?3,t.id) AND (?4 IS NULL OR f.ordinal=?4)))"
    )?;
    Ok(stmt
        .query_map(
            params![
                run,
                id,
                message,
                index
                    .map(i64::try_from)
                    .transpose()
                    .map_err(|_| Error::Invalid)?
            ],
            |r| {
                Ok(Entry {
                    id: r.get(0)?,
                    name: r.get(1)?,
                    mime: r.get(2)?,
                    size: r.get::<_, u32>(3)? as usize,
                    sha: r.get(4)?,
                })
            },
        )?
        .collect::<rusqlite::Result<_>>()?)
}

fn find(db: &Connection, run: i64, id: &str) -> Result<Entry> {
    if !super::valid_id(id) {
        return Err(Error::Invalid);
    }
    files(db, run, Some(id), None)?.pop().ok_or(Error::Denied)
}

pub(crate) fn metadata(db: &Connection, run: i64, id: &str) -> Result<ReviewedAttachment> {
    Ok(find(db, run, id)?.view())
}

pub(crate) fn original(db: &Connection, run: i64, id: &str) -> Result<Vec<u8>> {
    let entry = find(db, run, id)?;
    let bytes: Vec<u8> =
        db.query_row("SELECT bytes FROM chat_attachments WHERE id=?", [id], |r| {
            r.get(0)
        })?;
    if digest(&bytes) != entry.sha {
        return Err(Error::Content);
    }
    Ok(bytes)
}

pub(crate) fn read(db: &Connection, run: i64, sel: Selector) -> Result<Value> {
    if sel.message_id.is_some() || sel.index.is_some() {
        if sel.id.is_some() || sel.offset.is_some() || sel.encoding.is_some() {
            return Err(Error::Invalid);
        }
        let at = sel
            .message_id
            .and_then(|id| id.parse::<i64>().ok())
            .filter(|n| *n > 0)
            .ok_or(Error::Invalid)?;
        let index = sel
            .index
            .and_then(|i| i.checked_sub(1))
            .ok_or(Error::Invalid)?;
        let file = files(db, run, None, Some((at, index)))?
            .pop()
            .ok_or(Error::Denied)?;
        return Ok(json!({"ok":true,"file":file.view()}));
    }
    let Some(id) = sel.id else {
        if sel.offset.is_some() || sel.encoding.is_some() {
            return Err(Error::Invalid);
        }
        let items = files(db, run, None, None)?;
        return Ok(
            json!({"ok":true,"files":items.into_iter().map(Entry::view).collect::<Vec<_>>()}),
        );
    };
    let entry = find(db, run, &id)?;
    let offset = sel.offset.unwrap_or(0);
    if offset > entry.size {
        return Err(Error::Invalid);
    }
    let bytes: Vec<u8> = if offset == entry.size {
        vec![]
    } else {
        db.query_row(
            "SELECT substr(bytes,?+1,?) FROM chat_attachments WHERE id=?",
            params![offset as i64, CHUNK as i64, id],
            |r| r.get(0),
        )?
    };
    let (data, count) = match sel.encoding.as_deref().unwrap_or("base64") {
        "base64" => (crate::resources::encode_image(&bytes), bytes.len()),
        "utf8" => {
            let text = match std::str::from_utf8(&bytes) {
                Ok(text) => text,
                Err(e)
                    if e.error_len().is_none()
                        && offset + bytes.len() < entry.size
                        && e.valid_up_to() > 0 =>
                {
                    std::str::from_utf8(&bytes[..e.valid_up_to()]).map_err(|_| Error::Content)?
                }
                Err(_) => return Err(Error::Content),
            };
            (text.to_owned(), text.len())
        }
        _ => return Err(Error::Invalid),
    };
    Ok(json!({"ok":true,"data":data,"nextOffset":offset+count,"eof":offset+count==entry.size}))
}
