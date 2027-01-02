//! A reviewer sees only a concrete action for an assistant they could review
//! when the preview was issued. Notification payloads are references, not text.
use super::*;
use crate::Ticket;

pub(super) const PUBLISH: &str = "publish";
pub(super) const DELEGATE: &str = "delegate";
pub(super) const EXECUTE: &str = "execute";

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub enum Action {
    Publish {
        room: i64,
        author: String,
        text: String,
        mentions: Vec<String>,
        reply_to: i64,
        parts: Vec<crate::resources::Part>,
        recovered: bool,
    },
    Execute {
        plan: i64,
        workspace: Option<crate::resources::TaskSpace>,
        instruction: String,
        check: bool,
    },
    Delegate {
        receipt: i64,
        target: String,
        instruction: String,
        follow: bool,
    },
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Approval {
    pub ticket: Ticket,
    pub assistant: String,
    pub action: Action,
    pub reviewable: bool,
}

impl Action {
    fn reviewable(&self) -> bool {
        use crate::resources::{
            Part,
            review_text::{body, label},
        };
        match self {
            Self::Publish { text, parts, .. } => {
                body(text)
                    && parts.iter().all(|part| match part {
                        Part::Text(text) => body(text),
                        Part::File(file) => label(&file.path),
                    })
            }
            Self::Execute {
                instruction,
                workspace,
                ..
            } => body(instruction) && workspace.as_ref().is_none_or(|space| space.reviewable()),
            Self::Delegate { instruction, .. } => body(instruction),
        }
    }
}

pub(super) fn issue(db: &Connection, run: i64, subject: &str, item: i64) -> Result<()> {
    live(db)?;
    let fingerprint = crate::digest(encode(&preview(db, subject, item)?)?.as_bytes());
    db.execute(
        "INSERT INTO ch_approvals(ticket,run,subject,item,issued_through,digest)
        SELECT ?,?,?,?,max(id),? FROM grants",
        params![crate::unique()?, run, subject, item, fingerprint],
    )?;
    Ok(())
}

fn preview(db: &Connection, subject: &str, item: i64) -> Result<Action> {
    match subject {
        PUBLISH => groups::preview(db, item),
        EXECUTE => tasks::preview(db, item),
        DELEGATE => delegation::preview(db, item),
        _ => Err(Error::Storage),
    }
}

pub(super) fn identity(db: &Connection, key: &Credential) -> Result<(i64, bool)> {
    db.query_row(
        "SELECT id,scope='owner' FROM grants WHERE verifier=? AND scope IN ('owner','review')",
        [key.verifier()],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )
    .optional()?
    .ok_or(Error::Denied)
}

pub(super) fn pending(db: &Connection, recipient: i64) -> Result<Vec<Approval>> {
    live(db)?;
    let mut result = Vec::new();
    let mut query=db.prepare("SELECT p.ticket,p.run,r.assistant,p.subject,p.item,p.digest FROM ch_approvals p
        JOIN runs r ON r.id=p.run JOIN grants g ON g.id=? AND g.id<=p.issued_through
        WHERE g.verifier IS NOT NULL AND (g.scope='owner' OR (g.scope='review' AND g.assistant=r.assistant)) ORDER BY p.rowid")?;
    let mut rows = query.query([recipient])?;
    while let Some(row) = rows.next()? {
        let action = match preview(db, &row.get::<_, String>(3)?, row.get(4)?) {
            Ok(action) => action,
            Err(Error::Stale | Error::Denied | Error::Missing) => continue,
            Err(error) => return Err(error),
        };
        if row.get::<_, String>(5)? != crate::digest(encode(&action)?.as_bytes()) {
            continue;
        }
        result.push(Approval {
            ticket: Ticket {
                run: row.get(1)?,
                revision: row.get(0)?,
            },
            assistant: row.get(2)?,
            reviewable: action.reviewable(),
            action,
        });
    }
    Ok(result)
}

/// The active chat may show only its own still-valid delegation ticket.
pub(crate) fn delegation_review(db: &Connection, run: i64) -> Result<Option<Approval>> {
    let ticket = db.prepare_cached(
        "SELECT ticket,item,digest FROM ch_approvals WHERE run=? AND subject=? ORDER BY rowid LIMIT 1",
    )?.query_row(params![run, DELEGATE], |r| {
        Ok((r.get::<_,String>(0)?, r.get::<_,i64>(1)?, r.get::<_,String>(2)?))
    }).optional()?;
    let Some((revision, id, digest)) = ticket else {
        return Ok(None);
    };
    let action = preview(db, DELEGATE, id)?;
    if crate::digest(encode(&action)?.as_bytes()) != digest {
        return Err(Error::Stale);
    }
    let assistant = db.query_row("SELECT assistant FROM runs WHERE id=?", [run], |r| r.get(0))?;
    Ok(Some(Approval {
        ticket: Ticket { run, revision },
        assistant,
        reviewable: action.reviewable(),
        action,
    }))
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub enum NoticeKind {
    Approval(Ticket),
    Tool {
        operation: String,
    },
    Answer {
        target: Target,
        name: String,
        revision: i64,
        can_reply: bool,
    },
    Task {
        plan: i64,
        outcome: TaskOutcome,
    },
    Group {
        room: i64,
        post: i64,
    },
    Work {
        thread: i64,
    },
    Return {
        receipt: i64,
        phase: Phase,
    },
    Followup {
        source: i64,
        phase: Phase,
    },
    /// This host cannot resolve the plan's zone; the owner must give it a new timing.
    Zone {
        plan: i64,
        revision: i64,
    },
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Notice {
    pub run: i64,
    pub kind: NoticeKind,
    pub system: bool,
}

fn result_notice(db: &Connection, run: i64, phase: Phase) -> Result<Option<NoticeKind>> {
    if phase.occupies_slot() && phase != Phase::Unconfirmed {
        return Ok(None);
    }
    Ok(match route(db, run)? {
        Route::Work if phase == Phase::Answered => Some(NoticeKind::Work {
            thread: background::thread(db, run)?,
        }),
        Route::Work => None,
        Route::Group => db
            .query_row(
                "SELECT p.room,p.id FROM ch_group_work w JOIN ch_posts p ON p.id=w.publication
            WHERE w.run=? AND w.decision='published'",
                [run],
                |r| {
                    Ok(NoticeKind::Group {
                        room: r.get(0)?,
                        post: r.get(1)?,
                    })
                },
            )
            .optional()?,
        Route::Task => {
            let (plan, notice): (i64, String) = db.query_row(
                "SELECT o.plan,o.notice FROM ch_occurrences o
                WHERE o.run=?",
                [run],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )?;
            let outcome = tasks::outcome(db, run)?;
            outcome
                .should_notify(&notice)
                .then_some(NoticeKind::Task { plan, outcome })
        }
        Route::Delegate => db
            .query_row(
                "SELECT id FROM ch_handoffs WHERE worker=? AND decision='accepted'",
                [run],
                |r| {
                    Ok(NoticeKind::Return {
                        receipt: r.get(0)?,
                        phase,
                    })
                },
            )
            .optional()?,
        Route::Follow => Some(NoticeKind::Followup {
            source: db.query_row("SELECT source FROM ch_followups WHERE run=?", [run], |r| {
                r.get(0)
            })?,
            phase,
        }),
    })
}

impl Home {
    pub fn channel_approvals(&self, key: &Credential) -> Result<Vec<Approval>> {
        let state = self.state()?;
        let (recipient, _) = identity(&state.db, key)?;
        pending(&state.db, recipient)
    }

    /// The durable decision, any local side effect, and consuming the ticket
    /// are one transaction. Busy rolls back and leaves the same proposal open.
    pub fn decide_channel(
        &self,
        key: &Credential,
        ticket: &Ticket,
        accept: bool,
    ) -> Result<Option<i64>> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        let reviewer = Grant::reviewer(&tx, key, ticket.run)?;
        live(&tx)?;
        let (subject, item, through): (String, i64, i64) = tx
            .query_row(
                "SELECT subject,item,issued_through FROM ch_approvals WHERE ticket=? AND run=?",
                params![ticket.revision, ticket.run],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        if reviewer > through {
            return Err(Error::Denied);
        }
        if accept {
            let action = preview(&tx, &subject, item)?;
            if !action.reviewable() {
                return Err(Error::Denied);
            }
            let hash = crate::digest(encode(&action)?.as_bytes());
            if !tx
                .prepare("SELECT 1 FROM ch_approvals WHERE ticket=? AND digest=?")?
                .exists(params![ticket.revision, hash])?
            {
                return Err(Error::Stale);
            }
        }
        let result = match subject.as_str() {
            PUBLISH => {
                groups::decide(&tx, item, accept)?;
                None
            }
            EXECUTE => {
                tasks::preview(&tx, item)?;
                work::transition(
                    &tx,
                    item,
                    Phase::AwaitingApproval,
                    if accept {
                        Phase::Accepted
                    } else {
                        Phase::Rejected
                    },
                )?;
                accept.then_some(item)
            }
            DELEGATE => delegation::decide(&tx, item, accept)?,
            _ => return Err(Error::Storage),
        };
        tx.execute(
            "DELETE FROM ch_approvals WHERE ticket=?",
            [&ticket.revision],
        )?;
        tx.commit()?;
        Ok(result)
    }

    /// A foreground result is consumed in-app, never replayed on backgrounding.
    /// An outstanding approval may still generate one system reminder then.
    pub fn channel_notices(&self, key: &Credential, foreground: bool) -> Result<Vec<Notice>> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        let (recipient, owner) = identity(&tx, key)?;
        let notices = channel_batch(&tx, recipient, owner, foreground, usize::MAX)?;
        mark_seen(&tx, recipient, &notices)?;
        tx.commit()?;
        Ok(notices)
    }
}

pub(super) fn channel_batch(
    db: &Connection,
    recipient: i64,
    owner: bool,
    foreground: bool,
    limit: usize,
) -> Result<Vec<Notice>> {
    let mut notices = Vec::new();
    let mut seen = db.prepare("SELECT 1 FROM ch_seen WHERE recipient=? AND event=?")?;
    for approval in pending(db, recipient)? {
        let ticket = approval.ticket;
        let item = Notice {
            run: ticket.run,
            kind: NoticeKind::Approval(ticket),
            system: !foreground,
        };
        if !seen.exists(params![recipient, item.event()])? {
            notices.push(item);
            if notices.len() == limit {
                return Ok(notices);
            }
        }
    }
    if owner {
        // Seek into this session's tail and look up the few older resumed
        // jobs separately, keeping one ordered stream of unseen receipts.
        let mut q=db.prepare_cached("WITH recent(run) AS (
            SELECT run FROM ch_runs WHERE run>(SELECT after_run FROM ch_session)
            UNION ALL
            SELECT c.run FROM ch_resumed x CROSS JOIN ch_runs c ON c.run=x.run
              WHERE x.run<=(SELECT after_run FROM ch_session)
        ) SELECT c.run,r.phase FROM recent c CROSS JOIN runs r ON r.id=c.run
        WHERE NOT EXISTS(SELECT 1 FROM ch_seen s WHERE s.recipient=? AND s.event='result:'||c.run) ORDER BY c.run")?;
        let mut rows = q.query([recipient])?;
        while let Some(row) = rows.next()? {
            let run = row.get(0)?;
            if let Some(kind) = result_notice(db, run, row.get(1)?)? {
                notices.push(Notice {
                    run,
                    kind,
                    system: !foreground,
                });
                if notices.len() == limit {
                    break;
                }
            }
        }
        // Once per host session: the condition persists until the owner acts.
        let mut lost = db.prepare(
            "SELECT p.id,p.revision,(SELECT max(o.run) FROM ch_occurrences o WHERE o.plan=p.id)
            FROM ch_plans p WHERE p.zone_lost=1 AND p.assistant IS NOT NULL ORDER BY p.id",
        )?;
        let mut rows = lost.query([])?;
        while notices.len() < limit
            && let Some(row) = rows.next()?
        {
            let item = Notice {
                run: row.get(2)?,
                kind: NoticeKind::Zone {
                    plan: row.get(0)?,
                    revision: row.get(1)?,
                },
                system: !foreground,
            };
            if !seen.exists(params![recipient, item.event()])? {
                notices.push(item);
            }
        }
    }
    Ok(notices)
}
