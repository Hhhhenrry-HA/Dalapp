//! The sender owns the receipt, the worker owns a distinct journal. Dispatch
//! and the local acceptance receipt commit together; reading either cannot send.
use super::*;
use serde_json::json;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
pub enum HandoffStatus {
    Pending,
    Denied,
    Expired,
    Revoked,
    Worker(Phase),
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Handoff {
    pub id: i64,
    pub source: i64,
    pub target: String,
    pub instruction: String,
    pub follow: bool,
    pub status: HandoffStatus,
    pub worker: Option<i64>,
    pub answer: Option<String>,
    pub parts: Vec<crate::resources::Part>,
}
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Followup {
    pub run: i64,
    pub phase: Phase,
    pub answer: Option<String>,
}

#[derive(Serialize)]
pub struct DelegationCard {
    id: i64,
    target: String,
    title: String,
    status: HandoffStatus,
    work: Option<WorkHead>,
    answer: Option<String>,
    audience: Option<crate::resources::Audience>,
}

#[derive(Serialize)]
pub struct DelegationPanel {
    cards: Vec<DelegationCard>,
    followup: Option<Followup>,
    live: bool,
}

fn sender(db: &Connection, source: i64) -> Result<(String, Authority, Phase)> {
    let (id,policy,selection,phase):(String,i64,i64,Phase)=db.query_row(
        "SELECT r.assistant,r.policy,t.selection,r.phase FROM runs r JOIN grants g ON g.id=r.origin
        JOIN chat_turns t ON t.run=r.id WHERE r.id=? AND r.scope=0 AND g.scope='owner'",
        [source],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()?.ok_or(Error::Denied)?;
    let stamp = authority(db, &id)?;
    crate::chat::check_resources(db, &id, source)?;
    if stamp.policy != policy
        || stamp.selection != selection
        || !matches!(phase, Phase::Accepted | Phase::Requesting | Phase::Answered)
    {
        return Err(Error::Stale);
    }
    Ok((id, stamp, phase))
}

fn card(db: &Connection, id: i64, issuer: &str) -> Result<Handoff> {
    db.query_row(
        "SELECT h.source,h.target,h.instruction,h.follow,h.worker,h.decision,w.phase,
        CASE WHEN h.decision='accepted' AND w.phase=? THEN c.answer END
        FROM ch_handoffs h JOIN runs s ON s.id=h.source LEFT JOIN runs w ON w.id=h.worker
        LEFT JOIN ch_runs c ON c.run=h.worker WHERE h.id=? AND s.assistant=?",
        params![Phase::Answered, id, issuer],
        |r| {
            let status = match r.get::<_, Option<String>>(5)?.as_deref() {
                None => HandoffStatus::Pending,
                Some("denied") => HandoffStatus::Denied,
                Some("expired") => HandoffStatus::Expired,
                Some("revoked") => HandoffStatus::Revoked,
                Some("accepted") => HandoffStatus::Worker(r.get(6)?),
                _ => return Err(rusqlite::Error::InvalidQuery),
            };
            Ok(Handoff {
                id,
                source: r.get(0)?,
                target: r.get(1)?,
                instruction: r.get(2)?,
                follow: r.get(3)?,
                worker: r.get(4)?,
                status,
                answer: r.get(7)?,
                parts: vec![],
            })
        },
    )
    .optional()?
    .ok_or(Error::Denied)
    .and_then(|mut handoff| {
        if handoff.status == HandoffStatus::Worker(Phase::Answered) {
            let run = handoff.worker.ok_or(Error::Storage)?;
            if resource_route(db, run, true)? != crate::resources::Audience::Delegated(handoff.id) {
                return Err(Error::Denied);
            }
            let parts = crate::resources::preview_parts(db, run)?;
            if !parts.is_empty() {
                match crate::resources::validate_release(db, run) {
                    Ok(()) => handoff.parts = parts,
                    Err(Error::Denied) => (),
                    Err(error) => return Err(error),
                }
            }
        }
        Ok(handoff)
    })
}

fn issued(db: &Connection, issuer: &str, source: i64) -> Result<Vec<Handoff>> {
    let mut query = db.prepare_cached(
        "SELECT h.id FROM ch_handoffs h JOIN runs s ON s.id=h.source
         WHERE h.source=? AND s.assistant=? ORDER BY h.id",
    )?;
    let ids = query.query_map(params![source, issuer], |r| r.get(0))?;
    ids.map(|id| card(db, id?, issuer)).collect()
}

fn followup(db: &Connection, issuer: &str, source: i64) -> Result<Option<Followup>> {
    Ok(db.query_row("SELECT f.run,r.phase,c.answer FROM ch_followups f JOIN runs r ON r.id=f.run JOIN ch_runs c ON c.run=f.run
            WHERE f.source=? AND r.assistant=?",params![source,issuer],
        |r|Ok(Followup{run:r.get(0)?,phase:r.get(1)?,answer:r.get(2)?})).optional()?)
}

impl Home {
    /// A receipt references one private owner turn. Neither another scoped run
    /// nor an untrusted forwarding channel is a delegation authority.
    pub fn delegate(
        &self,
        owner: &Credential,
        source: i64,
        target: &Target,
        request: &str,
        instruction: &str,
        follow: bool,
    ) -> Result<Handoff> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, target)?;
        live(&tx)?;
        if !valid(request, 128) || !valid(instruction, 32000) {
            return Err(Error::Invalid);
        }
        if let Some((id, issuer)) = tx
            .query_row(
                "SELECT h.id,s.assistant FROM ch_handoffs h JOIN runs s ON s.id=h.source
            WHERE h.source=? AND h.request=?",
                params![source, request],
                |r| Ok((r.get(0)?, r.get::<_, String>(1)?)),
            )
            .optional()?
        {
            let original = card(&tx, id, &issuer)?;
            if original.target != target.assistant
                || original.instruction != instruction
                || original.follow != follow
            {
                return Err(Error::Conflict);
            }
            return Ok(original);
        }
        let (issuer, from, _) = sender(&tx, source)?;
        if issuer == target.assistant {
            return Err(Error::Denied);
        }
        if tx
            .prepare("SELECT 1 FROM ch_followups WHERE source=?")?
            .exists([source])?
        {
            return Err(Error::Stale);
        }
        let to = authority(&tx, &target.assistant)?;
        tx.execute("INSERT INTO ch_handoffs(source,request,target,instruction,follow,sender_selection,sender_mode,
            target_selection,target_mode,target_policy) VALUES(?,?,?,?,?,?,?,?,?,?)",
            params![source,request,target.assistant,instruction,follow,from.selection,from.mode,to.selection,to.mode,to.policy])?;
        let id = tx.last_insert_rowid();
        if follow {
            tx.execute(
                "INSERT OR IGNORE INTO ch_waiting(source,first_receipt) VALUES(?,?)",
                params![source, id],
            )?;
        }
        if from.automatic {
            decide(&tx, id, true)?;
        } else {
            approvals::issue(&tx, source, approvals::DELEGATE, id)?;
        }
        let item = card(&tx, id, &issuer)?;
        tx.commit()?;
        Ok(item)
    }

    pub fn handoff(&self, owner: &Credential, issuer: &Target, id: i64) -> Result<Handoff> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, issuer)?;
        card(&state.db, id, &issuer.assistant)
    }

    /// Every receipt issued from one private turn, oldest first: the turn's cards.
    pub fn handoffs(
        &self,
        owner: &Credential,
        issuer: &Target,
        source: i64,
    ) -> Result<Vec<Handoff>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, issuer)?;
        issued(db, &issuer.assistant, source)
    }

    /// Visible cards belong to a specific question, not to the most recent
    /// page of work. A continuation never replaces the original delivery.
    pub fn delegation_panel(
        &self,
        owner: &Credential,
        issuer: &Target,
        source: i64,
    ) -> Result<DelegationPanel> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, issuer)?;
        live(db)?;
        let mut cards = Vec::new();
        let mut active = false;
        for entry in issued(db, &issuer.assistant, source)? {
            let work = match entry.status {
                HandoffStatus::Worker(_) => {
                    let id = entry.worker.ok_or(Error::Storage)?;
                    let work = background::attempt(db, &entry.target, id, Some(id))?;
                    active |= work.active;
                    Some(work)
                }
                other => {
                    active |= other == HandoffStatus::Pending;
                    None
                }
            };
            cards.push(DelegationCard {
                id: entry.id,
                target: entry.target,
                title: entry.instruction.chars().take(80).collect(),
                status: entry.status,
                work,
                answer: entry.answer,
                audience: (!entry.parts.is_empty())
                    .then_some(crate::resources::Audience::Delegated(entry.id)),
            });
        }
        let followup = followup(db, &issuer.assistant, source)?;
        active |= followup.as_ref().is_some_and(|f| f.phase.running());
        if !cards.is_empty() {
            active |= db
                .prepare_cached("SELECT 1 FROM ch_waiting WHERE source=?")?
                .exists([source])?;
        }
        Ok(DelegationPanel {
            cards,
            followup,
            live: active,
        })
    }

    /// Canceling a notification/wakeup has no authority to stop a worker or an
    /// already started follow-up. The issuer retains access to the receipt.
    pub fn cancel_followups(&self, owner: &Credential, issuer: &Target) -> Result<usize> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, issuer)?;
        live(db)?;
        Ok(db.execute(
            "DELETE FROM ch_waiting WHERE source IN (SELECT id FROM runs WHERE assistant=?)",
            [&issuer.assistant],
        )?)
    }

    /// This is a separate, explicit withdrawal of one outstanding assignment.
    /// Other handoffs of the same turn keep working and keep its follow-up.
    pub fn revoke_handoff(&self, owner: &Credential, issuer: &Target, id: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        self.check_target(&tx, issuer)?;
        live(&tx)?;
        let (source, worker): (i64, Option<i64>) = tx
            .query_row(
                "SELECT h.source,h.worker FROM ch_handoffs h JOIN runs s ON s.id=h.source
            WHERE h.id=? AND s.assistant=?",
                params![id, issuer.assistant],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Denied)?;
        if !tx
            .prepare("SELECT 1 FROM ch_handoffs WHERE id=? AND (decision IS NULL OR decision='accepted')")?
            .exists([id])?
        {
            return Err(Error::Stale);
        }
        if let Some(run) = worker {
            match work::phase(&tx, run)? {
                phase @ (Phase::Accepted | Phase::AwaitingApproval | Phase::Suspended) => {
                    work::transition(&tx, run, phase, Phase::Stopped)?
                }
                Phase::Requesting => {
                    work::transition(&tx, run, Phase::Requesting, Phase::Stopping)?
                }
                Phase::Unconfirmed => return Err(Error::Unconfirmed),
                _ => return Err(Error::Stale),
            }
        }
        tx.execute("UPDATE ch_handoffs SET decision='revoked' WHERE id=?", [id])?;
        // Keep the wait only while another followed handoff can still return.
        tx.execute(
            "DELETE FROM ch_waiting WHERE source=?1 AND NOT EXISTS(SELECT 1 FROM ch_handoffs
            WHERE source=?1 AND follow=1 AND id>=ch_waiting.first_receipt
            AND (decision IS NULL OR decision='accepted'))",
            [source],
        )?;
        tx.commit()?;
        Ok(())
    }

    /// Hints only. The live wait set vanishes on restart. Completed handoffs
    /// alone must never authorize an automatic follow-up in a new process.
    pub fn waiting_sources(&self, owner: &Credential, after: i64) -> Result<Vec<i64>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        live(&state.db)?;
        let mut query = state
            .db
            .prepare("SELECT source FROM ch_waiting WHERE source>? ORDER BY source LIMIT 64")?;
        Ok(query
            .query_map([after], |r| r.get(0))?
            .collect::<rusqlite::Result<_>>()?)
    }

    /// One follow-up per original turn. Busy keeps the in-process wait intact.
    pub fn claim_followup(&self, owner: &Credential, source: i64) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        live(&tx)?;
        if !tx
            .prepare("SELECT 1 FROM ch_waiting WHERE source=?")?
            .exists([source])?
        {
            return Err(Error::Stale);
        }
        let (issuer, _, phase) = sender(&tx, source)?;
        if phase != Phase::Answered {
            return Err(Error::Busy);
        }
        let (_, ids) = returns(&tx, &issuer, source)?;
        let question = json!({"originalTurn":source,"receipts":ids}).to_string();
        let run = admit(&tx, &issuer, &format!("follow:{source}"), &question)?;
        tx.execute(
            "INSERT INTO ch_followups(source,run) VALUES(?,?)",
            params![source, run],
        )?;
        tx.execute("DELETE FROM ch_waiting WHERE source=?", [source])?;
        tx.commit()?;
        Ok(run)
    }

    pub fn followup(&self, owner: &Credential, issuer: &Target, source: i64) -> Result<Followup> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, issuer)?;
        followup(&state.db, &issuer.assistant, source)?.ok_or(Error::Missing)
    }

    pub fn delete_handoffs(&self, owner: &Credential, source: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        live(&tx)?;
        let threads = tx
            .prepare("SELECT worker FROM ch_handoffs WHERE source=? AND worker IS NOT NULL")?
            .query_map([source], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        let runs = tx
            .prepare(
                "SELECT worker FROM ch_handoffs WHERE source=?1 AND worker IS NOT NULL
            UNION ALL SELECT w.run FROM ch_work w JOIN ch_handoffs h ON h.worker=w.thread WHERE h.source=?1
            UNION ALL SELECT run FROM ch_followups WHERE source=?1 ORDER BY 1 DESC",
            )?
            .query_map([source], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        tx.execute(
            "DELETE FROM ch_approvals WHERE run=? AND subject=?",
            params![source, approvals::DELEGATE],
        )?;
        tx.execute("DELETE FROM ch_waiting WHERE source=?", [source])?;
        tx.execute("DELETE FROM ch_handoffs WHERE source=?", [source])?;
        forget_runs(&tx, &runs)?;
        tx.commit()?;
        crate::device::forget_threads(self, &mut state, &threads)
    }
}

pub(super) fn preview(db: &Connection, id: i64) -> Result<Action> {
    let (source,target,instruction,follow):(i64,String,String,bool)=db.query_row(
        "SELECT source,target,instruction,follow FROM ch_handoffs WHERE id=? AND decision IS NULL",[id],
        |r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?))).optional()?.ok_or(Error::Stale)?;
    let (_, from, _) = sender(db, source)?;
    let to = authority(db, &target)?;
    if !db
        .prepare(
            "SELECT 1 FROM ch_handoffs WHERE id=? AND sender_selection=? AND sender_mode=?
        AND target_selection=? AND target_mode=? AND target_policy=?",
        )?
        .exists(params![
            id,
            from.selection,
            from.mode,
            to.selection,
            to.mode,
            to.policy
        ])?
    {
        return Err(Error::Stale);
    }
    Ok(Action::Delegate {
        receipt: id,
        target,
        instruction,
        follow,
    })
}

pub(super) fn expire_pending(db: &Connection, id: i64) -> Result<()> {
    let tx = db.unchecked_transaction()?;
    tx.execute(
        "UPDATE ch_handoffs SET decision='expired' WHERE id=? AND decision IS NULL",
        [id],
    )?;
    tx.execute(
        "DELETE FROM ch_approvals WHERE item=? AND subject=?",
        params![id, approvals::DELEGATE],
    )?;
    tx.commit()?;
    Ok(())
}

pub(super) fn decide(db: &Connection, id: i64, accept: bool) -> Result<Option<i64>> {
    let Action::Delegate {
        target,
        instruction,
        ..
    } = preview(db, id)?
    else {
        return Err(Error::Storage);
    };
    if !accept {
        db.execute("UPDATE ch_handoffs SET decision='denied' WHERE id=?", [id])?;
        return Ok(None);
    }
    let (source, request): (i64, String) = db.query_row(
        "SELECT source,request FROM ch_handoffs WHERE id=?",
        [id],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    let run = admit(
        db,
        &target,
        &format!("handoff:{source}:{}", crate::digest(request.as_bytes())),
        &instruction,
    )?;
    db.execute(
        "UPDATE ch_handoffs SET decision='accepted',worker=? WHERE id=?",
        params![run, id],
    )?;
    Ok(Some(run))
}

pub(super) fn history(db: &Connection, run: i64, who: &str) -> Result<History> {
    let (id,issuer,name):(i64,String,String)=db.query_row("SELECT h.id,s.assistant,a.name FROM ch_handoffs h
        JOIN runs s ON s.id=h.source JOIN assistants a ON a.id=s.assistant JOIN messages m ON m.run=h.worker AND m.reply=0
        WHERE h.worker=? AND h.target=? AND h.decision='accepted' AND h.instruction=m.content",params![run,who],
        |r|Ok((r.get(0)?,r.get(1)?,r.get(2)?))).optional()?.ok_or(Error::Denied)?;
    Ok(vec![(
        false,
        json!({"delegatedBy":issuer,"name":name,"receipt":id}).to_string(),
    )])
}

fn returns(db: &Connection, issuer: &str, source: i64) -> Result<(History, Vec<i64>)> {
    let (sender, stamp, phase) = sender(db, source)?;
    if sender != issuer || phase != Phase::Answered {
        return Err(Error::Stale);
    }
    let question: String = db.query_row(
        "SELECT content FROM messages WHERE run=? AND reply=0",
        [source],
        |r| r.get(0),
    )?;
    let mut history = vec![(false, question)];
    let mut ids = Vec::new();
    let mut statement = db.prepare(
        "SELECT id,sender_selection,sender_mode FROM ch_handoffs WHERE source=?1 AND follow=1
        AND (decision='accepted' OR decision IS NULL) AND (
            id>=(SELECT first_receipt FROM ch_waiting WHERE source=?1)
            OR id IN (SELECT j.value FROM ch_followups f JOIN messages m ON m.run=f.run AND m.reply=0,
                json_each(m.content,'$.receipts') j WHERE f.source=?1)) ORDER BY id",
    )?;
    let mut rows = statement.query([source])?;
    while let Some(row) = rows.next()? {
        let id = row.get::<_, i64>(0)?;
        if row.get::<_, i64>(1)? != stamp.selection || row.get::<_, i64>(2)? != stamp.mode {
            return Err(Error::Stale);
        }
        let handoff = card(db, id, issuer)?;
        let phase = match handoff.status {
            HandoffStatus::Worker(Phase::Unconfirmed) => return Err(Error::Unconfirmed),
            HandoffStatus::Worker(phase) if !phase.occupies_slot() => phase,
            _ => return Err(Error::Busy),
        };
        ids.push(id);
        history.push((
            false,
            json!({"receipt":id,"from":handoff.target,"status":phase,"result":handoff.answer})
                .to_string(),
        ));
    }
    if ids.is_empty() {
        return Err(Error::Stale);
    }
    Ok((history, ids))
}

pub(super) fn validate_follow(db: &Connection, run: i64, who: &str) -> Result<()> {
    let source = db.query_row("SELECT source FROM ch_followups WHERE run=?", [run], |r| {
        r.get(0)
    })?;
    let (issuer, stamp, phase) = sender(db, source)?;
    if issuer != who
        || phase != Phase::Answered
        || !db
            .prepare(
                "SELECT 1 FROM ch_handoffs WHERE source=? AND follow=1
        AND sender_selection=? AND sender_mode=? AND decision='accepted'",
            )?
            .exists(params![source, stamp.selection, stamp.mode])?
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn follow_history(db: &Connection, run: i64, who: &str) -> Result<History> {
    let source = db.query_row("SELECT source FROM ch_followups WHERE run=?", [run], |r| {
        r.get(0)
    })?;
    Ok(returns(db, who, source)?.0)
}
