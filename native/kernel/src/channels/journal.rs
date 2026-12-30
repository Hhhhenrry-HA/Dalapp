//! Owner search returns a short piece of the matching field and its original
//! address. The phone only reads a full transcript after the owner opens a hit.
use super::*;
use serde::Deserialize;

#[derive(Clone, Deserialize, PartialEq, Eq, Serialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum JournalScope {
    All,
    Group { room: i64 },
    Private { target: Target },
    Work { target: Target, thread: i64 },
}

// The two journals have independent rowid sequences. Neither cursor is a
// timestamp: equal clocks and clock changes must not lose or repeat a hit.
#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct JournalCursor {
    scope: JournalScope,
    query: String,
    before: i64,
    post: i64,
}

#[derive(Serialize)]
pub struct JournalHit {
    pub seq: i64,
    pub revision: i64,
    pub owner: Option<String>,
    pub work: Option<WorkHead>,
    pub room: Option<i64>,
    pub run: Option<i64>,
    pub title: String,
    pub sender: Option<String>,
    pub forwarded: bool,
    pub at: i64,
    pub text: String,
}

#[derive(Serialize)]
pub struct JournalPage {
    pub hits: Vec<JournalHit>,
    pub next: Option<JournalCursor>,
}

#[derive(Serialize)]
pub struct JournalLocation {
    pub seq: i64,
    pub owner: String,
    pub revision: i64,
    pub work: Option<WorkHead>,
}

fn snippet(body: &str, query: &str) -> Option<String> {
    let lower = body.to_lowercase();
    let pos = lower.find(query)?;
    let start = lower[..pos].chars().count().saturating_sub(120);
    Some(body.chars().skip(start).take(1200).collect())
}

pub(super) struct Fragment {
    pub text: String,
    at: i64,
    author: bool,
    forwarded: bool,
}

/// Recheck the original fields, even when FTS has a posting. Only final
/// receipts are visible. In particular don't expose the replay or reasoning.
pub(super) fn fragment(db: &Connection, seq: i64, query: &str) -> Result<Option<Fragment>> {
    let mut statement = db.prepare_cached(
        "WITH hit AS (
             SELECT q.run,q.content,q.created_ms,g.scope='forward' AS forwarded,
                    coalesce(a.text,c.answer) AS answer,coalesce(a.created_ms,q.created_ms) AS finished
             FROM messages q LEFT JOIN runs r ON r.id=q.run LEFT JOIN grants g ON g.id=r.origin
             LEFT JOIN chat_answers a ON a.run=q.run LEFT JOIN ch_runs c ON c.run=q.run
             WHERE q.seq=? AND NOT q.reply
         )
         SELECT content,created_ms,1,coalesce(forwarded,0) FROM hit
         UNION ALL SELECT answer,finished,0,0 FROM hit WHERE answer IS NOT NULL
         UNION ALL SELECT i.content,i.created_ms,1,0 FROM hit h CROSS JOIN chat_inputs i
             ON i.run=h.run WHERE i.content IS NOT NULL
         UNION ALL SELECT i.fragment,i.created_ms,0,0 FROM hit h CROSS JOIN chat_inputs i
             ON i.run=h.run WHERE i.fragment IS NOT NULL
         UNION ALL SELECT t.content,t.created_ms,0,0 FROM hit h CROSS JOIN private_trace t
             ON t.run=h.run WHERE h.answer IS NOT NULL",
    )?;
    let mut fields = statement.query([seq])?;
    while let Some(field) = fields.next()? {
        if let Some(body) = field
            .get_ref(0)?
            .as_str_or_null()
            .map_err(|_| Error::Storage)?
            && let Some(text) = snippet(body, query)
        {
            return Ok(Some(Fragment {
                text,
                at: field.get(1)?,
                author: field.get(2)?,
                forwarded: field.get(3)?,
            }));
        }
    }
    Ok(None)
}

fn questions(
    db: &Connection,
    cursor: &JournalCursor,
    term: &str,
    limit: usize,
) -> Result<Vec<JournalHit>> {
    let (owner, thread) = match &cursor.scope {
        JournalScope::Group { .. } => return Ok(Vec::new()),
        JournalScope::All => (None, None),
        JournalScope::Private { target } => (Some(&target.assistant), None),
        JournalScope::Work { target, thread } => (Some(&target.assistant), Some(*thread)),
    };
    let mut stmt = db.prepare_cached(
        "SELECT q.seq,a.id,q.run,coalesce(r.scope,0),a.name,a.history_epoch
         FROM private_fts CROSS JOIN messages q ON q.seq=private_fts.rowid
         CROSS JOIN active_contacts a ON a.id=q.assistant LEFT JOIN runs r ON r.id=q.run
         WHERE private_fts MATCH CASE WHEN ?1 IS NULL THEN ?2
                WHEN ?3 IS NOT NULL THEN 'scope : t'||?3||' AND '||?2
                ELSE 'scope : '||hex(?1)||' AND '||?2 END
           AND private_fts.rowid<?4 AND q.reply=0
           AND (?1 IS NULL OR (a.id=?1 AND coalesce(r.scope,0)=(?3 IS NOT NULL)))
         ORDER BY private_fts.rowid DESC",
    )?;
    let mut rows = stmt.query(params![owner, term, thread, cursor.before])?;
    let query = cursor.query.to_lowercase();
    let mut hits = Vec::new();
    while let Some(row) = rows.next()? {
        let seq = row.get(0)?;
        let who: String = row.get(1)?;
        let run: Option<i64> = row.get(2)?;
        let work = if row.get::<_, bool>(3)? {
            let Some(id) = work_thread(db, run.ok_or(Error::Storage)?)? else {
                continue;
            };
            if thread.is_some_and(|wanted| wanted != id) {
                continue;
            }
            Some(background::head(db, &who, id, false)?)
        } else {
            None
        };
        let Some(found) = fragment(db, seq, &query)? else {
            continue;
        };
        let name: String = row.get(4)?;
        hits.push(JournalHit {
            seq,
            revision: row.get(5)?,
            owner: Some(who),
            title: work
                .as_ref()
                .map_or_else(|| name.clone(), |w| w.title.clone()),
            work,
            room: None,
            run,
            sender: (!found.author).then_some(name),
            forwarded: found.forwarded,
            at: found.at,
            text: found.text,
        });
        if hits.len() == limit {
            break;
        }
    }
    Ok(hits)
}

fn posts(
    db: &Connection,
    cursor: &JournalCursor,
    term: &str,
    limit: usize,
) -> Result<Vec<JournalHit>> {
    let room = match &cursor.scope {
        JournalScope::Group { room } => Some(*room),
        JournalScope::All => None,
        _ => return Ok(Vec::new()),
    };
    let mut stmt = db.prepare_cached(
        "SELECT p.id,p.room,g.title,p.author_name,p.created_ms,p.body,g.revision
         FROM group_fts CROSS JOIN ch_posts p ON p.id=group_fts.rowid
         CROSS JOIN ch_groups g ON g.id=p.room
         WHERE group_fts MATCH CASE WHEN ?3 IS NULL THEN ?1
               ELSE 'scope : '||hex(?3)||' AND '||?1 END
           AND group_fts.rowid<?2 AND NOT p.profile AND (?3 IS NULL OR p.room=?3)
         ORDER BY group_fts.rowid DESC",
    )?;
    let mut rows = stmt.query(params![term, cursor.post, room])?;
    let query = cursor.query.to_lowercase();
    let mut hits = Vec::new();
    while let Some(row) = rows.next()? {
        let Some(text) = snippet(&row.get::<_, String>(5)?, &query) else {
            continue;
        };
        hits.push(JournalHit {
            seq: row.get(0)?,
            revision: row.get(6)?,
            owner: None,
            work: None,
            room: Some(row.get(1)?),
            run: None,
            title: row.get(2)?,
            sender: row.get(3)?,
            forwarded: false,
            at: row.get(4)?,
            text,
        });
        if hits.len() == limit {
            break;
        }
    }
    Ok(hits)
}

impl Home {
    /// Owner-only deep link. A citation is an address, never a read grant.
    pub fn journal_location(&self, key: &Credential, seq: i64) -> Result<JournalLocation> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        let (owner, revision, run, scoped): (String, i64, Option<i64>, bool) = db
            .query_row(
                "SELECT a.id,a.history_epoch,q.run,coalesce(r.scope,0)
             FROM messages q JOIN active_contacts a ON a.id=q.assistant
             LEFT JOIN runs r ON r.id=q.run WHERE q.seq=? AND q.reply=0",
                [seq],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?
            .ok_or(Error::Missing)?;
        let work = if scoped {
            let thread = work_thread(db, run.ok_or(Error::Storage)?)?.ok_or(Error::Missing)?;
            Some(background::head(db, &owner, thread, false)?)
        } else {
            None
        };
        Ok(JournalLocation {
            seq,
            owner,
            revision,
            work,
        })
    }

    pub fn find_messages(
        &self,
        key: &Credential,
        scope: &JournalScope,
        query: &str,
        after: Option<JournalCursor>,
        limit: usize,
    ) -> Result<JournalPage> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, key)?;
        if !(1..=64).contains(&limit) {
            return Err(Error::Invalid);
        }
        match scope {
            JournalScope::All => (),
            JournalScope::Group { room } => {
                if !db
                    .prepare_cached("SELECT 1 FROM ch_groups WHERE id=?")?
                    .exists([room])?
                {
                    return Err(Error::Missing);
                }
            }
            JournalScope::Private { target } => self.check_target(db, target)?,
            JournalScope::Work { target, thread } => {
                self.check_target(db, target)?;
                background::head(db, &target.assistant, *thread, false)?;
            }
        }
        let term = crate::search::literal(query)?;
        let mut cursor = after.unwrap_or_else(|| JournalCursor {
            scope: scope.clone(),
            query: query.into(),
            before: i64::MAX,
            post: i64::MAX,
        });
        if cursor.scope != *scope || cursor.query != query {
            return Err(Error::Stale);
        }
        let mut turns = questions(db, &cursor, &term, limit + 1)?
            .into_iter()
            .peekable();
        let mut public = posts(db, &cursor, &term, limit + 1)?.into_iter().peekable();
        let mut hits = Vec::new();
        while hits.len() < limit {
            let group = match (turns.peek(), public.peek()) {
                (Some(a), Some(b)) => b.at > a.at,
                (None, None) => break,
                (_, post) => post.is_some(),
            };
            let hit = if group { public.next() } else { turns.next() }.ok_or(Error::Storage)?;
            if group {
                cursor.post = hit.seq;
            } else {
                cursor.before = hit.seq;
            }
            hits.push(hit);
        }
        let more = turns.peek().is_some() || public.peek().is_some();
        Ok(JournalPage {
            hits,
            next: more.then_some(cursor),
        })
    }
}
