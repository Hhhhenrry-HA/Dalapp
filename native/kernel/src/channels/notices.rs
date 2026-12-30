//! A platform reads references, posts in its own security context, then
//! acknowledges only what it actually handled. There is no second outbox:
//! pending work, receipts and session-local ch_seen are the source of truth.
use super::*;

const BATCH: usize = 64;

#[derive(Serialize)]
pub(crate) struct MemoryCounts {
    created: i64,
    updated: i64,
    shared: i64,
}

// Private in-chat hint only. Never put source text, shared memory names
// or a fake model run on Android's notification surface.
pub(crate) fn memory_counts(db: &Connection, who: &str, cutoff: i64) -> Result<MemoryCounts> {
    Ok(db
        .prepare_cached(
            "SELECT count(*)-count(u.prior_revision), count(u.prior_revision),
        count(*) FILTER (WHERE i.owner IS NULL)
        FROM res_memory_undo u JOIN res_items i ON i.id=u.item AND i.revision=u.revision
        WHERE u.assistant=? AND u.created_ms>?",
        )?
        .query_row(params![who, cutoff], |r| {
            Ok(MemoryCounts {
                created: r.get(0)?,
                updated: r.get(1)?,
                shared: r.get(2)?,
            })
        })?)
}

impl Notice {
    pub(super) fn event(&self) -> String {
        match &self.kind {
            NoticeKind::Approval(ticket) => {
                format!("approval:{}:{}", ticket.revision, !self.system)
            }
            NoticeKind::Tool { operation } => format!("tool:{operation}:{}", !self.system),
            NoticeKind::Answer { .. } => format!("answer:{}:{}", self.run, self.system),
            NoticeKind::Zone { plan, revision } => format!("zone:{plan}:{revision}"),
            _ => format!("result:{}", self.run),
        }
    }
}

pub(super) fn mark_seen(db: &Connection, recipient: i64, items: &[Notice]) -> Result<()> {
    let mut insert = db.prepare("INSERT INTO ch_seen(recipient,event) VALUES(?,?)")?;
    for item in items {
        insert.execute(params![recipient, item.event()])?;
    }
    Ok(())
}

// Only the latest committed owner answer may offer a reply. Not a group,
// forwarding result, hidden candidate, old session or superseded selection.
fn answers(
    db: &Connection,
    recipient: i64,
    system: bool,
    run: Option<i64>,
    limit: usize,
) -> Result<Vec<Notice>> {
    let mut query=db.prepare("SELECT r.id,h.identity,a.id,a.name,a.history_epoch,
        NOT EXISTS(SELECT 1 FROM assistants other WHERE other.id<>a.id AND trim(other.name)=trim(a.name) COLLATE NOCASE)
        FROM runs r
        JOIN assistants a ON a.id=r.assistant AND a.policy=r.policy
        JOIN chat_turns t ON t.run=r.id
        JOIN chat_selection s ON s.assistant=a.id AND s.revision=t.selection AND s.service=t.service
        JOIN home h ON h.singleton=1
        WHERE r.scope=0 AND r.origin=?1 AND r.phase=?2 AND r.id>(SELECT after_run FROM ch_session)
        AND ((?3 IS NULL AND NOT EXISTS(SELECT 1 FROM ch_seen WHERE recipient=?1
            AND event IN ('answer:'||r.id||':true','answer:'||r.id||':false'))) OR r.id=?3)
        AND NOT EXISTS(SELECT 1 FROM runs n WHERE n.assistant=r.assistant AND n.scope=0 AND n.id>r.id
          AND NOT (n.request GLOB ?5 AND EXISTS (
            SELECT 1 FROM chat_turns t WHERE t.run=n.id AND t.manual_epoch IS NOT NULL)))
        ORDER BY r.id LIMIT ?4")?;
    let rows = query.query_map(
        params![
            recipient,
            Phase::Answered,
            run,
            limit as i64,
            crate::chat::IDLE_PATTERN
        ],
        |r| {
            Ok(Notice {
                run: r.get(0)?,
                system,
                kind: NoticeKind::Answer {
                    target: Target {
                        home: r.get(1)?,
                        assistant: r.get(2)?,
                    },
                    name: r.get(3)?,
                    revision: r.get(4)?,
                    can_reply: system && r.get(5)?,
                },
            })
        },
    )?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}

pub(crate) fn check_reply(db: &Connection, recipient: i64, notice: &Notice) -> Result<()> {
    if !notice.system
        || !matches!(notice.kind, NoticeKind::Answer { .. })
        || !db
            .prepare("SELECT 1 FROM ch_seen WHERE recipient=? AND event=?")?
            .exists(params![recipient, notice.event()])?
        || answers(db, recipient, true, Some(notice.run), 1)?.first() != Some(notice)
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn batch(db: &Connection, recipient: i64, foreground: bool) -> Result<Vec<Notice>> {
    let mut result = approvals::channel_batch(db, recipient, true, foreground, BATCH)?;
    if result.len() == BATCH {
        return Ok(result);
    }
    let mut tools = db.prepare(
        "SELECT a.run,a.operation FROM res_actions a JOIN runs r ON r.id=a.run
        WHERE a.state='waiting' AND r.phase=? AND NOT EXISTS(SELECT 1 FROM ch_seen s
        WHERE s.recipient=? AND s.event='tool:'||a.operation||':'||?) ORDER BY a.run LIMIT ?",
    )?;
    for row in tools.query_map(
        params![
            Phase::Requesting,
            recipient,
            foreground.to_string(),
            (BATCH - result.len()) as i64
        ],
        |r| {
            Ok(Notice {
                run: r.get(0)?,
                kind: NoticeKind::Tool {
                    operation: r.get(1)?,
                },
                system: !foreground,
            })
        },
    )? {
        result.push(row?);
    }
    if result.len() < BATCH {
        result.extend(answers(
            db,
            recipient,
            !foreground,
            None,
            BATCH - result.len(),
        )?);
    }
    Ok(result)
}

pub(super) fn owner(db: &Connection, key: &Credential) -> Result<i64> {
    let (recipient, owner) = approvals::identity(db, key)?;
    if !owner {
        return Err(Error::Denied);
    }
    live(db)?;
    Ok(recipient)
}

impl Home {
    pub fn pending_notices(&self, key: &Credential, foreground: bool) -> Result<Vec<Notice>> {
        let state = self.state()?;
        let db = &state.db;
        batch(db, owner(db, key)?, foreground)
    }

    /// Never let a delayed acknowledgement consume newer work. Dismissed,
    /// replaced and already acknowledged entries are harmless no-ops.
    pub fn acknowledge_notices(
        &self,
        key: &Credential,
        foreground: bool,
        handled: &[Notice],
    ) -> Result<usize> {
        if handled.is_empty() || handled.len() > BATCH {
            return Err(Error::Invalid);
        }
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        let recipient = owner(&tx, key)?;
        let mut current = batch(&tx, recipient, foreground)?;
        current.retain(|notice| handled.contains(notice));
        // A mixed card is one presentation. If any reference expired, keep
        // the still-pending items available for the next projection.
        if current.len() != handled.len() {
            return Ok(0);
        }
        mark_seen(&tx, recipient, &current)?;
        tx.commit()?;
        Ok(current.len())
    }
}
