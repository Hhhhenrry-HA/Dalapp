use super::{Message, TurnUsage, Usage, UsageSource, invalidate};
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, Version, archive, work};
use rusqlite::{Connection, OptionalExtension, params};

#[derive(Clone, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Record {
    pub seq: i64,
    pub root: Option<i64>,
    pub version: Option<i64>,
    pub origin: Option<i64>,
    pub forwarded: bool,
    pub wrote_files: bool,
    pub has_reply: bool,
    pub question: String,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub additions: Vec<super::Addition>,
    pub answer: Option<String>,
    pub file: Option<Version>,
    pub pinned: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub service: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub model: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub usage: Option<TurnUsage>,
}

fn opt_u32(v: Option<i64>) -> Result<Option<u32>> {
    v.map(|n| u32::try_from(n).map_err(|_| Error::Storage))
        .transpose()
}

pub(crate) fn turn_usage_from(
    source: Option<String>,
    input: Option<i64>,
    output: Option<i64>,
    cached: Option<i64>,
    reasoning: Option<i64>,
) -> Result<Option<TurnUsage>> {
    let Some(raw) = source else {
        return Ok(None);
    };
    Ok(Some(TurnUsage {
        source: UsageSource::parse(&raw)?,
        counts: Usage {
            input: opt_u32(input)?,
            output: opt_u32(output)?,
            cached: opt_u32(cached)?,
            reasoning: opt_u32(reasoning)?,
        },
    }))
}

impl Record {
    // Both the live and offline history derive provenance from the original
    // grant, even after the verifier was revoked. Never export its material.
    pub(crate) fn select(source: &str) -> String {
        format!(
        "SELECT h.seq,h.root,h.run,h.origin,h.question,h.answer,h.phase,h.pinned,
        coalesce(g.scope='forward',0),EXISTS(SELECT 1 FROM res_actions a WHERE a.run=h.run
        AND a.tool IN ('file_write','file_edit','file_delete') AND a.state='done' AND a.receipt IS NOT NULL),g.verifier IS NOT NULL,
        EXISTS(SELECT 1 FROM res_parts p JOIN res_routes t ON p.run=t.run
               WHERE p.run=h.run AND p.position=0 AND t.active=1),
        h.service,h.model,h.usage_source,h.input_tokens,h.output_tokens,h.cached_tokens,h.reasoning_tokens,h.has_inputs
        FROM {source} LEFT JOIN grants g ON g.id=h.origin")
    }

    pub(crate) fn read(db: &Connection, assistant: &str, row: &rusqlite::Row<'_>) -> Result<Self> {
        let file = if row.get::<_, Option<Phase>>(6)? == Some(Phase::Delivered) {
            Some(archive::version(db, row.get(2)?, assistant)?)
        } else {
            None
        };
        let usage = turn_usage_from(
            row.get(14)?,
            row.get(15)?,
            row.get(16)?,
            row.get(17)?,
            row.get(18)?,
        )?;
        let version: Option<i64> = row.get(2)?;
        Ok(Self {
            seq: row.get(0)?,
            root: row.get(1)?,
            version,
            additions: if row.get("has_inputs")? {
                super::input::read(db, version.ok_or(Error::Storage)?)?
            } else {
                Vec::new()
            },
            origin: row.get(3)?,
            question: row.get(4)?,
            answer: row.get(5)?,
            file,
            pinned: row.get(7)?,
            forwarded: row.get(8)?,
            wrote_files: row.get(9)?,
            has_reply: row.get::<_, Option<Phase>>(6)? == Some(Phase::Answered) && row.get(11)?,
            service: row.get(12)?,
            model: row.get(13)?,
            usage,
        })
    }
}

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Cursor {
    target: Target,
    epoch: i64,
    before: i64,
    search: String,
}

impl Cursor {
    pub(crate) fn before(target: &Target, epoch: i64, before: i64, search: &str) -> Self {
        Self {
            target: target.clone(),
            epoch,
            before,
            search: search.to_owned(),
        }
    }
}

#[derive(Debug, serde::Serialize)]
pub struct Page {
    pub records: Vec<Record>,
    pub revocable: Vec<i64>,
    pub next: Option<Cursor>,
    pub revision: i64,
}

pub(crate) fn epoch(db: &Connection, assistant: &str) -> Result<i64> {
    Ok(db.query_row(
        "SELECT history_epoch FROM assistants WHERE id=?",
        [assistant],
        |r| r.get(0),
    )?)
}

/// A committed pair whose call was refused before it ran: it carries only a
/// refusal code and its operation failed. It delivered and recorded nothing.
pub(crate) fn refused_pair(
    db: &Connection,
    run: i64,
    call: &super::ToolCall,
    id: &str,
    value: &serde_json::Value,
) -> Result<bool> {
    Ok(call.id == id
        && super::runner::is_refusal(value)
        && db
            .prepare_cached("SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='failed'")?
            .exists(params![run, id])?)
}

pub(super) struct Batch {
    pub created_ms: i64,
    pub messages: Vec<Message>,
}

pub(super) fn batches(db: &Connection, run: i64) -> Result<Vec<Batch>> {
    let mut stmt = db.prepare_cached(
        "SELECT batch,messages,created_ms FROM chat_batches WHERE run=? ORDER BY batch",
    )?;
    let mut confirmed=db.prepare_cached("SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='confirmed' AND receipt IS NOT NULL")?;
    // A refused call is paired with its error code only; it executed nothing.
    let mut refused=db.prepare_cached("SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='failed'")?;
    let mut ids = std::collections::HashSet::new();
    let mut all = Vec::new();
    let mut remaining = 8usize << 20;
    for (index, item) in stmt
        .query_map([run], |r| {
            Ok((
                r.get::<_, i64>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, i64>(2)?,
            ))
        })?
        .enumerate()
    {
        let (number, saved, created_ms) = item?;
        if number != index as i64 {
            return Err(Error::Storage);
        }
        remaining = remaining.checked_sub(saved.len()).ok_or(Error::Budget)?;
        let batch: Vec<Message> = serde_json::from_str(&saved).map_err(|_| Error::Storage)?;
        let Some(Message::Assistant { calls, .. }) = batch.first() else {
            return Err(Error::Storage);
        };
        if calls.is_empty()
            || batch.len() != calls.len() + 1
            || !calls
                .iter()
                .zip(&batch[1..])
                .all(|(call, reply)| matches!(reply,Message::Tool{id,..} if *id==call.id))
        {
            return Err(Error::Storage);
        }
        for (call, reply) in calls.iter().zip(&batch[1..]) {
            let ok = confirmed.exists(params![run, call.id])?
                || matches!(reply, Message::Tool { value, .. } if super::runner::is_refusal(value))
                    && refused.exists(params![run, call.id])?;
            if !ids.insert(call.id.clone()) || !ok {
                return Err(Error::Storage);
            }
        }
        all.push(Batch {
            created_ms,
            messages: batch,
        });
    }
    Ok(all)
}

pub(super) enum Part {
    Input(super::Addition),
    Tools(Batch),
}

pub(super) fn parts(
    db: &Connection,
    run: i64,
    additions: Vec<super::Addition>,
) -> Result<Vec<Part>> {
    let mut parts = Vec::new();
    let mut inputs = additions.into_iter().peekable();
    let batches = batches(db, run)?;
    let count = batches.len();
    for (index, batch) in batches.into_iter().enumerate() {
        while inputs.peek().is_some_and(|i| i.after_batch == index) {
            parts.push(Part::Input(inputs.next().ok_or(Error::Storage)?));
        }
        parts.push(Part::Tools(batch));
    }
    for input in inputs {
        if input.after_batch != count {
            return Err(Error::Storage);
        }
        parts.push(Part::Input(input));
    }
    Ok(parts)
}

pub(crate) fn batch_messages(db: &Connection, run: i64) -> Result<Vec<Message>> {
    let mut all = Vec::new();
    for part in parts(db, run, super::input::read(db, run)?)? {
        match part {
            Part::Input(input) => input.append(&mut all),
            Part::Tools(batch) => all.extend(batch.messages),
        }
    }
    Ok(all)
}

impl Home {
    /// A paired owner follows a search hit back to this exact private turn.
    /// Reject a changed history or a deleted hit instead of displaying its neighbour.
    pub fn history_at(
        &self,
        owner: &Credential,
        target: &Target,
        seq: i64,
        revision: i64,
    ) -> Result<Page> {
        let before = seq.checked_add(1).ok_or(Error::Invalid)?;
        let cursor = Cursor::before(target, revision, before, "");
        let page = self.history(owner, target, "", Some(&cursor), 1)?;
        if page.records.first().is_none_or(|record| record.seq != seq) {
            return Err(Error::Stale);
        }
        Ok(page)
    }

    /// Newest questions first. Cursors are bound to home, assistant, query and
    /// revision. Search only covers committed questions, additions and answers.
    pub fn history(
        &self,
        owner: &Credential,
        target: &Target,
        search: &str,
        after: Option<&Cursor>,
        limit: usize,
    ) -> Result<Page> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        page(db, target, search, after, limit)
    }
}

pub(crate) fn page(
    db: &Connection,
    target: &Target,
    search: &str,
    after: Option<&Cursor>,
    limit: usize,
) -> Result<Page> {
    if !(1..=100).contains(&limit) || search.len() > 1024 {
        return Err(Error::Invalid);
    }
    let revision = epoch(db, &target.assistant)?;
    let mut before = i64::MAX;
    if let Some(c) = after {
        if c.epoch != revision || c.target != *target || c.search != search {
            return Err(Error::Stale);
        }
        before = c.before;
    }
    // Start at the index, not the assistant's first message. An old posting
    // can never authorize a hit or stand in for the current text.
    let sql = if search.is_empty() {
        format!(
            "{} WHERE h.owner=?1 AND h.position<?2 ORDER BY h.position DESC LIMIT ?3",
            Record::select("private_page h")
        )
    } else {
        format!(
            "{} WHERE private_fts MATCH ('scope : ' || hex(?1) || ' AND ' || ?4)
            AND private_fts.rowid<?2 AND h.assistant=?1
            AND (history_contains(h.question,?5) OR history_contains(h.answer,?5)
             OR h.answer IS NOT NULL AND EXISTS (SELECT 1 FROM private_trace s WHERE s.run=h.run
                AND history_contains(s.content,?5))
             OR h.has_inputs AND EXISTS (SELECT 1 FROM chat_inputs i WHERE i.run=h.run
                AND (history_contains(i.content,?5) OR history_contains(i.fragment,?5))))
            ORDER BY private_fts.rowid DESC LIMIT ?3",
            Record::select("private_fts CROSS JOIN chat_history h ON h.seq=private_fts.rowid")
        )
    };
    let mut stmt = db.prepare_cached(&sql)?;
    let mut rows = if search.is_empty() {
        stmt.query(params![target.assistant, before, limit as i64 + 1])?
    } else {
        stmt.query(params![
            target.assistant,
            before,
            limit as i64 + 1,
            crate::search::literal(search)?,
            search
        ])?
    };
    let mut records = Vec::new();
    let mut revocable = std::collections::BTreeSet::new();
    let mut next = None;
    let mut bytes = 0;
    while let Some(row) = rows.next()? {
        let record = Record::read(db, &target.assistant, row)?;
        bytes += record.question.len() + record.answer.as_ref().map_or(0, String::len);
        bytes += record
            .additions
            .iter()
            .map(|i| i.text.len() + i.fragment.as_ref().map_or(0, String::len))
            .sum::<usize>();
        if records.len() == limit || (!records.is_empty() && bytes > 2 << 20) {
            next = Some(Cursor::before(target, revision, before, search));
            break;
        }
        if record.forwarded && row.get::<_, bool>(10)? {
            revocable.insert(record.origin.ok_or(Error::Storage)?);
        }
        before = record.seq;
        records.push(record);
    }
    Ok(Page {
        records,
        revocable: revocable.into_iter().collect(),
        next,
        revision,
    })
}

impl Home {
    /// Owner inspection is separate from context: the next question does not send
    /// raw historical tool results or a provider's earlier reasoning to a new service.
    pub fn answer_trace(
        &self,
        owner: &Credential,
        target: &Target,
        version: i64,
    ) -> Result<Vec<Message>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let answer=state.db.query_row("SELECT a.text,a.reasoning FROM chat_answers a JOIN runs r ON r.id=a.run WHERE r.scope=0 AND a.run=? AND r.assistant=?",params![version,target.assistant],|r|Ok(Message::Assistant{text:r.get(0)?,reasoning:r.get(1)?,calls:vec![]})).optional()?.ok_or(Error::Missing)?;
        let mut trace = batch_messages(&state.db, version)?;
        trace.push(answer);
        Ok(trace)
    }

    pub fn pin_history(
        &self,
        owner: &Credential,
        target: &Target,
        seq: i64,
        revision: i64,
        pinned: bool,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        work::idle(&tx, &target.assistant)?;
        if epoch(&tx,&target.assistant)?!=revision || tx.execute("UPDATE messages SET pinned=?1 WHERE seq=?2 AND assistant=?3 AND EXISTS(SELECT 1 FROM chat_history WHERE seq=?2)",params![pinned,seq,target.assistant])?!=1 {return Err(Error::Stale);}
        invalidate(&tx, &target.assistant)?;
        tx.commit()?;
        Ok(())
    }
}
