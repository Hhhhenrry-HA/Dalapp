//! Reference images are a temporary part of a reviewed generation. The model
//! can name a conversation attachment, never a project path or an arbitrary id.
use super::{Audience, delivery};
use crate::{Error, Phase, Result, Target, digest};
use rusqlite::{Connection, params};
use serde_json::Value;

#[derive(serde::Serialize, serde::Deserialize)]
pub struct ReviewedReference {
    pub name: String,
    pub sha256: String,
    pub bytes: usize,
}

#[derive(Clone)]
pub(super) struct Source {
    id: String,
    name: String,
    hash: String,
    bytes: usize,
    post: Option<i64>,
    released: Option<i64>,
}

impl Source {
    pub(super) fn summary(&self) -> ReviewedReference {
        ReviewedReference {
            name: self.name.clone(),
            sha256: self.hash.clone(),
            bytes: self.bytes,
        }
    }
    pub(super) fn recheck(&self, db: &Connection, audience: Audience) -> Result<()> {
        if let Some(run) = self.released {
            if delivery::published_to(db, run)? != Some(audience) {
                return Err(Error::Denied);
            }
            delivery::validate_release(db, run)?;
            if !db.prepare_cached("SELECT 1 FROM res_parts p JOIN res_files f ON f.id=p.file WHERE p.run=? AND p.file=? AND f.sha256=? AND f.private=0")?
                .exists(params![run,self.id,self.hash])? {return Err(Error::Stale)}
        } else if !db
            .prepare_cached(
                "SELECT 1 FROM chat_attachments WHERE id=? AND sha256=? AND post IS ? AND name=?",
            )?
            .exists(params![self.id, self.hash, self.post, self.name])?
        {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub(super) fn read(&self, db: &Connection, audience: Audience) -> Result<Vec<u8>> {
        self.recheck(db, audience)?;
        let sql = if self.released.is_some() {
            "SELECT bytes FROM res_files WHERE id=?"
        } else {
            "SELECT bytes FROM chat_attachments WHERE id=?"
        };
        let bytes: Vec<u8> = db.query_row(sql, [&self.id], |r| r.get(0))?;
        if bytes.len() != self.bytes || digest(&bytes) != self.hash {
            return Err(Error::Content);
        }
        Ok(bytes)
    }
}

const PRIVATE:&str="SELECT m.seq,f.rowid,f.id,f.name,f.sha256,length(f.bytes),NULL,NULL
    FROM messages m JOIN chat_attachments f ON f.question=m.seq
    WHERE m.assistant=?1 AND m.seq<=(SELECT seq FROM messages WHERE run=?2 AND reply=0)
      AND f.kind='IMAGE' AND m.reply=0
    UNION ALL
    SELECT m.seq,p.position,f.id,f.path,f.sha256,length(f.bytes),NULL,p.run
    FROM messages m JOIN runs r ON r.id=m.run JOIN res_parts p ON p.run=r.id JOIN res_files f ON f.id=p.file
    WHERE m.assistant=?1 AND m.seq<(SELECT seq FROM messages WHERE run=?2 AND reply=0)
      AND r.phase=?3 AND m.reply=1 AND f.kind='image' AND f.private=0
    ORDER BY 1 DESC,2 DESC";

const GROUP:&str="WITH visible AS (
    SELECT p.id FROM ch_group_work w
    JOIN ch_posts t ON t.id=w.trigger_post JOIN ch_members a ON a.room=t.room AND a.assistant=w.assistant
    JOIN ch_groups g ON g.id=t.room AND g.revision=t.revision
    JOIN ch_posts p ON p.room=t.room AND p.id BETWEEN a.joined AND t.anchor
    WHERE w.run=?2 AND w.assistant=?1 AND w.reply_to IS NOT NULL AND w.decision IS NULL AND a.joined<=t.id
)
SELECT v.id,f.ordinal,f.id,f.name,f.sha256,length(f.bytes),v.id,NULL
    FROM visible v JOIN chat_attachments f ON f.post=v.id WHERE f.kind='IMAGE'
    UNION ALL
    SELECT v.id,p.position,f.id,f.path,f.sha256,length(f.bytes),NULL,p.run
    FROM visible v JOIN ch_group_work w ON w.publication=v.id
    JOIN res_parts p ON p.run=w.run JOIN res_files f ON f.id=p.file
    WHERE w.decision='published' AND f.kind='image' AND f.private=0
    ORDER BY 1 DESC,2 DESC";

const WORK:&str="SELECT w.run,p.position,f.id,f.path,f.sha256,length(f.bytes),NULL,p.run
    FROM ch_work_turns w JOIN runs r ON r.id=w.run JOIN res_parts p ON p.run=w.run JOIN res_files f ON f.id=p.file
    WHERE r.assistant=?1 AND w.run<?2 AND w.thread=?3 AND w.handoff IS NULL
    AND f.kind='image' AND f.private=0
    ORDER BY 1 DESC,2 DESC";

pub(super) fn select(
    db: &Connection,
    target: &Target,
    run: i64,
    route: Audience,
    spec: &Value,
    limit: usize,
) -> Result<Vec<Source>> {
    let (count, names) = match (spec.get("use_recent_images"), spec.get("reference_names")) {
        (None, None) => return Ok(vec![]),
        (Some(n), None) => (
            n.as_u64()
                .and_then(|v| usize::try_from(v).ok())
                .ok_or(Error::Invalid)?,
            vec![],
        ),
        (None, Some(v)) => {
            let names: Vec<String> =
                serde_json::from_value(v.clone()).map_err(|_| Error::Invalid)?;
            (names.len(), names)
        }
        _ => return Err(Error::Invalid),
    };
    if count == 0 || count > limit || names.iter().any(|s| s.trim().is_empty()) {
        return Err(Error::Invalid);
    }
    let sql = match route {
        Audience::Private => PRIVATE,
        Audience::Group(_) => GROUP,
        Audience::Work(_) => WORK,
        _ => return Err(Error::Denied),
    };
    let mut stmt = db.prepare_cached(sql)?;
    let mut rows = match route {
        Audience::Private => stmt.query(params![target.assistant, run, Phase::Answered])?,
        Audience::Work(thread) => stmt.query(params![target.assistant, run, thread])?,
        _ => stmt.query(params![target.assistant, run])?,
    };
    let mut selected = vec![None; count];
    let mut filled = 0;
    while let Some(row) = rows.next()? {
        let name: String = row.get(3)?;
        let filename = name.rsplit('/').next().ok_or(Error::Invalid)?;
        let index = if names.is_empty() {
            count - filled - 1
        } else {
            let Some(i) = names.iter().enumerate().position(|(i, n)| {
                selected[i].is_none()
                    && (name.eq_ignore_ascii_case(n.trim())
                        || filename.eq_ignore_ascii_case(n.trim()))
            }) else {
                continue;
            };
            i
        };
        let source = Source {
            id: row.get(2)?,
            name,
            hash: row.get(4)?,
            bytes: row.get::<_, u32>(5)? as usize,
            post: row.get(6)?,
            released: row.get(7)?,
        };
        source.recheck(db, route)?;
        selected[index] = Some(source);
        filled += 1;
        if filled == count {
            break;
        }
    }
    if filled != count {
        return Err(Error::Missing);
    }
    let selected: Vec<_> = selected.into_iter().flatten().collect();
    if selected.iter().map(|s| s.bytes).sum::<usize>() > super::MAX_INPUT_BYTES {
        return Err(Error::Budget);
    }
    Ok(selected)
}
