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
    pub(crate) const SELECT: &str =
        "SELECT h.seq,h.root,h.run,h.origin,h.question,h.answer,h.phase,h.pinned,
        coalesce(g.scope='forward',0),EXISTS(SELECT 1 FROM res_actions a WHERE a.run=h.run
        AND a.tool IN ('file_write','file_edit','file_delete') AND a.state='done' AND a.receipt IS NOT NULL),g.verifier IS NOT NULL,
        EXISTS(SELECT 1 FROM res_parts p JOIN res_routes t ON p.run=t.run
               WHERE p.run=h.run AND p.position=0 AND t.active=1),
        h.service,h.model,h.usage_source,h.input_tokens,h.output_tokens,h.cached_tokens,h.reasoning_tokens
        FROM chat_history h LEFT JOIN grants g ON g.id=h.origin";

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
        Ok(Self {
            seq: row.get(0)?,
            root: row.get(1)?,
            version: row.get(2)?,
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

pub(crate) fn batch_messages(db: &Connection, run: i64) -> Result<Vec<Message>> {
    let mut stmt =
        db.prepare("SELECT batch,messages FROM chat_batches WHERE run=? ORDER BY batch")?;
    let mut confirmed=db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='confirmed' AND receipt IS NOT NULL")?;
    // A refused call is paired with its error code only; it executed nothing.
    let mut refused=db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND kind='tool' AND call_id=? AND outcome='failed'")?;
    let mut ids = std::collections::HashSet::new();
    let mut all = Vec::new();
    let mut remaining = 8usize << 20;
    for (index, item) in stmt
        .query_map([run], |r| Ok((r.get::<_, i64>(0)?, r.get::<_, String>(1)?)))?
        .enumerate()
    {
        let (number, saved) = item?;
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
        all.extend(batch);
    }
    Ok(all)
}

impl Home {
    /// Newest questions first. Cursors are bound to home, assistant, query and
    /// revision. Search operates on the current version, not hidden candidates.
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
        let mut stmt = db.prepare(&format!(
            "{} WHERE h.assistant=?1 AND h.seq<?2 AND
            (?3='' OR instr(lower(h.question),lower(?3))>0 OR instr(lower(h.answer),lower(?3))>0)
            ORDER BY h.seq DESC LIMIT ?4",
            Record::SELECT
        ))?;
        let mut rows = stmt.query(params![
            target.assistant,
            before,
            search,
            (limit + 1) as i64
        ])?;
        let mut records = Vec::new();
        let mut revocable = std::collections::BTreeSet::new();
        let mut next = None;
        let mut bytes = 0;
        while let Some(row) = rows.next()? {
            let record = Record::read(db, &target.assistant, row)?;
            bytes += record.question.len() + record.answer.as_ref().map_or(0, String::len);
            if records.len() == limit || (!records.is_empty() && bytes > 2 << 20) {
                next = Some(Cursor {
                    target: target.clone(),
                    epoch: revision,
                    before,
                    search: search.to_owned(),
                });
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
        invalidate(&tx, &target.assistant, true)?;
        tx.commit()?;
        Ok(())
    }
}
