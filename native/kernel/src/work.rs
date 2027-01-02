use crate::{
    Credential, Error, Grant, Home, Phase, Receipt, Result, Scope, Status, Submission, Target,
    archive,
};
use rusqlite::{Connection, OptionalExtension, params};

pub(crate) const INLINE_PREFIX: &str = "inline:";

#[derive(serde::Serialize)]
pub enum PhoneReplyReceipt {
    Expired,
    NotSaved,
    Admitted { run: i64 },
    Retained,
}

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ReplySurface {
    unlocked: bool,
    permitted: bool,
    posted: bool,
    timely: bool,
}

impl ReplySurface {
    fn live(&self) -> bool {
        self.unlocked && self.permitted && self.posted && self.timely
    }
}

pub(crate) fn require_transport(
    db: &Connection,
    assistant: &str,
    installed: &[(&str, i64)],
) -> Result<()> {
    let (service, revision): (String, i64) = db
        .query_row(
            "SELECT s.id,s.revision FROM chat_selection c JOIN chat_services s ON s.id=c.service
         WHERE c.assistant=? AND s.presets IS NOT NULL",
            [assistant],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    if !installed.contains(&(service.as_str(), revision)) {
        return Err(Error::Missing);
    }
    Ok(())
}

// Which trusted boundary supplied the command, never chosen by message data.
pub(crate) enum Entry<'a> {
    Direct,
    Local(&'a [crate::chat::attachments::Attachment]),
    Workspace(&'a crate::resources::WorkspaceFile),
    Forward,
    Notification(&'a crate::channels::Notice),
}

pub(crate) fn phase(db: &Connection, run: i64) -> Result<Phase> {
    db.query_row("SELECT phase FROM runs WHERE id=?", [run], |r| r.get(0))
        .optional()?
        .ok_or(Error::Missing)
}

pub(crate) fn transition(db: &Connection, run: i64, from: Phase, to: Phase) -> Result<()> {
    if db.execute(
        "UPDATE runs SET phase=? WHERE id=? AND phase=?",
        params![to, run, from],
    )? != 1
    {
        return Err(Error::Stale);
    }
    Ok(())
}

/// A private chat and its background conversations have independent lanes.
/// Model selection still belongs to the assistant and requires all lanes idle.
pub(crate) fn idle(db: &Connection, assistant: &str) -> Result<()> {
    check_lanes(db, assistant, false)
}

pub(crate) fn all_idle(db: &Connection, assistant: &str) -> Result<()> {
    check_lanes(db, assistant, true)
}

fn check_lanes(db: &Connection, assistant: &str, all: bool) -> Result<()> {
    let mut query = db.prepare_cached(
        "SELECT 1 FROM runs r WHERE assistant=? AND phase=?
         AND (? OR NOT EXISTS(SELECT 1 FROM ch_work WHERE run=r.id)) LIMIT 1",
    )?;
    for phase in Phase::OCCUPYING {
        if query.exists(params![assistant, phase, all])? {
            return Err(Error::Busy);
        }
    }
    Ok(())
}

pub(crate) fn reserve_run(
    db: &Connection,
    assistant: &str,
    origin: i64,
    request: &str,
    base: Option<i64>,
    scoped: bool,
) -> Result<i64> {
    idle(db, assistant)?;
    insert_run(db, assistant, origin, request, base, scoped)
}

fn insert_run(
    db: &Connection,
    assistant: &str,
    origin: i64,
    request: &str,
    base: Option<i64>,
    scoped: bool,
) -> Result<i64> {
    if db.execute(
        "INSERT INTO runs(assistant,origin,request,base_run,policy,phase,scope)
        SELECT id,?1,?2,?3,policy,?4,?5 FROM assistants WHERE id=?6",
        params![origin, request, base, Phase::Accepted, scoped, assistant],
    )? != 1
    {
        return Err(Error::Denied);
    }
    Ok(db.last_insert_rowid())
}

pub(crate) fn admit(
    db: &Connection,
    assistant: &str,
    origin: i64,
    request: &str,
    text: &str,
    base: Option<i64>,
    scoped: bool,
) -> Result<i64> {
    let run = reserve_run(db, assistant, origin, request, base, scoped)?;
    save_turn(db, assistant, run, text, scoped)
}

fn save_turn(db: &Connection, assistant: &str, run: i64, text: &str, scoped: bool) -> Result<i64> {
    db.execute(
        "INSERT INTO messages(assistant,run,content) VALUES (?,?,?)",
        params![assistant, run, text],
    )?;
    crate::chat::bind_turn(db, assistant, run, scoped)?;
    if !scoped {
        crate::chat::invalidate(db, assistant)?;
    }
    Ok(run)
}

pub(crate) fn admit_scoped(
    db: &Connection,
    assistant: &str,
    request: &str,
    question: &str,
) -> Result<i64> {
    idle(db, assistant)?;
    admit_in_lane(db, assistant, request, question, false)
}

/// The caller already checked the exact lane in this same write transaction.
pub(crate) fn admit_in_lane(
    db: &Connection,
    assistant: &str,
    request: &str,
    question: &str,
    attached: bool,
) -> Result<i64> {
    if request.trim().is_empty()
        || request.len() > 512
        || (!attached && question.trim().is_empty())
        || question.len() > 65536
    {
        return Err(Error::Invalid);
    }
    let run = reserve_in_lane(db, assistant, request)?;
    save_turn(db, assistant, run, question, true)
}

/// Work summaries share the lane, without inserting an artificial user turn.
pub(crate) fn reserve_in_lane(db: &Connection, assistant: &str, request: &str) -> Result<i64> {
    let owner = db.query_row("SELECT id FROM grants WHERE scope='owner'", [], |r| {
        r.get::<_, i64>(0)
    })?;
    if db
        .prepare("SELECT 1 FROM runs WHERE scope=1 AND origin=? AND request=?")?
        .exists(params![owner, request])?
    {
        return Err(Error::Conflict);
    }
    insert_run(db, assistant, owner, request, None, true)
}

pub(crate) fn admit_scoped_model(
    db: &Connection,
    assistant: &str,
    request: &str,
    question: &str,
    revision: i64,
    service: &str,
    model: &str,
) -> Result<i64> {
    if request.trim().is_empty()
        || request.len() > 512
        || question.trim().is_empty()
        || question.len() > 65536
    {
        return Err(Error::Invalid);
    }
    let owner = db.query_row("SELECT id FROM grants WHERE scope='owner'", [], |r| {
        r.get::<_, i64>(0)
    })?;
    if db
        .prepare("SELECT 1 FROM runs WHERE scope=1 AND origin=? AND request=?")?
        .exists(params![owner, request])?
    {
        return Err(Error::Conflict);
    }
    idle(db, assistant)?;
    if db.execute(
        "INSERT INTO runs(assistant,origin,request,base_run,policy,phase,scope)
        SELECT id,?1,?2,NULL,policy,?3,1 FROM assistants WHERE id=?4",
        params![owner, request, Phase::Accepted, assistant],
    )? != 1
    {
        return Err(Error::Denied);
    }
    let run = db.last_insert_rowid();
    db.execute(
        "INSERT INTO messages(assistant,run,content) VALUES (?,?,?)",
        params![assistant, run, question],
    )?;
    crate::chat::bind_turn_model(db, run, revision, service, model)?;
    Ok(run)
}

pub(crate) fn delete_scoped(db: &Connection, run: i64) -> Result<()> {
    if !db
        .prepare("SELECT 1 FROM runs WHERE id=? AND scope=1")?
        .exists([run])?
    {
        return Err(Error::Denied);
    }
    if phase(db, run)?.occupies_slot() {
        return Err(Error::Busy);
    }
    forget_run(db, run)
}

pub(crate) fn forget_run(db: &Connection, run: i64) -> Result<()> {
    crate::resources::forget_run(db, run)?;
    db.execute(
        "UPDATE chat_inputs SET content=NULL,fragment=NULL,after_batch=0 WHERE run=?",
        [run],
    )?;
    db.execute("DELETE FROM chat_operations WHERE run=?", [run])?;
    db.execute("DELETE FROM chat_turns WHERE run=?", [run])?;
    db.execute("DELETE FROM messages WHERE run=?", [run])?;
    db.execute(
        "UPDATE runs SET phase=?,base_run=NULL,operation=NULL,model_receipt=NULL WHERE id=?",
        params![Phase::Removed, run],
    )?;
    Ok(())
}

#[derive(Debug, serde::Deserialize, serde::Serialize)]
pub struct Contact {
    pub target: Target,
    pub name: String,
    pub revision: i64,
    pub last_private: Option<i64>,
}

/// A hint for this writer. Never a lease: the runner still claims the row and
/// checks its original model, permissions, and channel in its own transaction.
#[derive(Debug)]
pub struct Ready {
    pub run: i64,
    pub target: Target,
    pub service: String,
    pub revision: i64,
    pub recipient: crate::resources::Audience,
    pub compaction: Option<crate::chat::CompactionPolicy>,
}

pub(crate) fn latest_private(db: &Connection, assistant: &str) -> Result<Option<i64>> {
    Ok(db.prepare_cached(
        "SELECT id FROM runs WHERE assistant=? AND scope=0 AND phase!=?
         AND NOT (request GLOB ? AND EXISTS (SELECT 1 FROM chat_turns t WHERE t.run=runs.id AND t.manual_epoch IS NOT NULL))
         ORDER BY id DESC LIMIT 1",
    )?.query_row(params![assistant, Phase::Removed,crate::chat::IDLE_PATTERN], |r| r.get(0)).optional()?)
}

impl Home {
    pub fn identity(&self, owner: &Credential) -> Result<&str> {
        Grant::owner(&self.state()?.db, owner)?;
        Ok(&self.id)
    }

    pub fn contacts(&self, owner: &Credential, after: &str, limit: usize) -> Result<Vec<Contact>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if !(1..=256).contains(&limit) || after.len() > 32 {
            return Err(Error::Invalid);
        }
        let mut q = state.db.prepare("SELECT id,name,history_epoch,
            (SELECT id FROM runs WHERE assistant=a.id AND scope=0 AND phase!=?
             AND NOT (request GLOB ? AND EXISTS (SELECT 1 FROM chat_turns t WHERE t.run=runs.id AND t.manual_epoch IS NOT NULL))
             ORDER BY id DESC LIMIT 1)
            FROM active_contacts a WHERE id>? ORDER BY id LIMIT ?")?;
        Ok(q.query_map(
            params![
                Phase::Removed,
                crate::chat::IDLE_PATTERN,
                after,
                limit as i64
            ],
            |row| {
                Ok(Contact {
                    target: Target {
                        home: self.id.clone(),
                        assistant: row.get(0)?,
                    },
                    name: row.get(1)?,
                    revision: row.get(2)?,
                    last_private: row.get(3)?,
                })
            },
        )?
        .collect::<rusqlite::Result<_>>()?)
    }

    pub fn ready(&self, owner: &Credential, limit: usize) -> Result<Vec<Ready>> {
        self.ready_lanes(owner, limit, false)
    }

    /// An already-running primary may itself be waiting for a child. A
    /// dedicated work admission must not be blocked by queued primary chats.
    pub fn ready_lanes(
        &self,
        owner: &Credential,
        limit: usize,
        work_only: bool,
    ) -> Result<Vec<Ready>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        if !(1..=128).contains(&limit) {
            return Err(Error::Invalid);
        }
        let mut q = db.prepare(
            "SELECT r.id,r.assistant,t.service,s.revision,r.scope
            FROM runs r JOIN chat_turns t ON t.run=r.id JOIN chat_services s ON s.id=t.service
            WHERE r.phase=? AND (NOT ? OR EXISTS(SELECT 1 FROM ch_work WHERE run=r.id))
            AND NOT (t.manual_epoch IS NOT NULL AND r.request GLOB ?3)
            ORDER BY r.id LIMIT ?",
        )?;
        let mut rows = q.query(params![
            Phase::Accepted,
            work_only,
            crate::chat::IDLE_PATTERN,
            limit as i64
        ])?;
        let mut hints = Vec::new();
        while let Some(row) = rows.next()? {
            let run = row.get(0)?;
            // A forwarding grant is the submitter, never the recipient. Its
            // removal cannot redirect or disable the owner's original chat.
            let recipient = if row.get::<_, bool>(4)? {
                crate::channels::recorded_audience(db, run)?
            } else {
                crate::resources::Audience::Private
            };
            hints.push(Ready {
                run,
                target: Target {
                    home: self.id.clone(),
                    assistant: row.get(1)?,
                },
                service: row.get(2)?,
                revision: row.get(3)?,
                recipient,
                compaction: crate::chat::CompactionPolicy::read(db, run)?,
            });
        }
        Ok(hints)
    }

    /// Local adapter unavailable before dispatch. This is NOT a claim that an
    /// already sent model request failed. Never release another worker's slot.
    pub fn fail_admission(&self, owner: &Credential, run: i64) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        transition(&state.db, run, Phase::Accepted, Phase::Failed)?;
        state.inputs.remove(&run);
        Ok(())
    }

    pub fn check_run_target(&self, owner: &Credential, run: i64, target: &Target) -> Result<()> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        if !state
            .db
            .prepare("SELECT 1 FROM runs WHERE id=? AND assistant=? AND phase!=?")?
            .exists(params![run, target.assistant, Phase::Removed])?
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    pub fn submit(&self, credential: &Credential, input: &Submission) -> Result<Receipt> {
        self.submit_checked(credential, input, None, Entry::Direct, None)
    }

    /// A client retry can still obtain its original receipt after an adapter
    /// disappears. Only a NEW intent must have a currently installed transport.
    pub fn submit_chat(
        &self,
        credential: &Credential,
        input: &Submission,
        installed: &[(&str, i64)],
    ) -> Result<Receipt> {
        self.submit_checked(credential, input, Some(installed), Entry::Direct, None)
    }

    /// Check the selection revision together with the observed execution policy
    /// (writable + approval mode) and history epoch so a stale window refuses
    /// new sends with zero model calls and preserves the owner's draft.
    /// A retry of an already admitted identical request still returns its receipt.
    pub fn submit_chat_checked(
        &self,
        credential: &Credential,
        input: &Submission,
        installed: &[(&str, i64)],
        seen: i64,
        policy: i64,
        history: i64,
    ) -> Result<Receipt> {
        self.submit_checked(
            credential,
            input,
            Some(installed),
            Entry::Direct,
            Some(crate::chat::Seen {
                selection: seen,
                policy,
                history,
                compaction: None,
            }),
        )
    }

    pub fn submit_conversation(
        &self,
        owner: &Credential,
        input: &Submission,
        installed: &[(&str, i64)],
        seen: crate::chat::Seen,
    ) -> Result<Receipt> {
        self.submit_with_file(owner, input, installed, seen, None)
    }

    pub fn submit_with_file(
        &self,
        owner: &Credential,
        input: &Submission,
        installed: &[(&str, i64)],
        seen: crate::chat::Seen,
        file: Option<&crate::resources::WorkspaceFile>,
    ) -> Result<Receipt> {
        let entry = file.map_or(Entry::Direct, Entry::Workspace);
        self.submit_checked(owner, input, Some(installed), entry, Some(seen))
    }

    /// Accept a text handoff only with a live grant for this assistant. Never
    /// fall back to an owner submission, even if given the owner's actual key.
    pub fn forward_chat(
        &self,
        credential: &Credential,
        input: &Submission,
        installed: &[(&str, i64)],
        seen: Option<crate::chat::Seen>,
    ) -> Result<()> {
        if seen.as_ref().is_some_and(|s| s.compaction.is_some()) {
            return Err(Error::Denied);
        }
        self.submit_checked(credential, input, Some(installed), Entry::Forward, seen)?;
        Ok(())
    }

    /// Inline reply is an owner submission, not an independent queue. Neither
    /// target nor request identity comes from RemoteInput. One intent per card.
    pub fn reply_to_notice(
        &self,
        owner: &Credential,
        notice: &crate::channels::Notice,
        text: String,
        installed: &[(&str, i64)],
    ) -> Result<Receipt> {
        self.submit_reply(owner, notice, text, installed, false)
    }

    pub fn phone_reply(
        &self,
        owner: &Credential,
        run: i64,
        reply: &str,
        text: String,
        received: ReplySurface,
        current: ReplySurface,
        installed: &[(&str, i64)],
    ) -> Result<PhoneReplyReceipt> {
        use PhoneReplyReceipt::*;
        let Ok(notice) = serde_json::from_str::<crate::channels::Notice>(reply) else {
            return Ok(Expired);
        };
        if run != notice.run || text.trim().is_empty() {
            return Ok(Expired);
        }
        let result = if received.live() && current.live() {
            self.submit_reply(owner, &notice, text.clone(), installed, true)
        } else {
            Err(Error::Denied)
        };
        match result {
            Ok(Receipt::Admitted { run }) => Ok(Admitted { run }),
            Ok(Receipt::Accepted) => Err(Error::Storage),
            Err(
                error @ (Error::Denied
                | Error::Busy
                | Error::Missing
                | Error::Stale
                | Error::Budget),
            ) => match self.keep_reply(owner, &notice, &text) {
                Ok(true) => Ok(Retained),
                Ok(false) => Ok(match error {
                    Error::Denied | Error::Stale => Expired,
                    _ => NotSaved,
                }),
                Err(Error::Denied | Error::Stale | Error::Conflict) => Ok(Expired),
                Err(Error::Missing | Error::Invalid | Error::Budget | Error::Busy) => Ok(NotSaved),
                Err(e) => Err(e),
            },
            Err(Error::Conflict) => Ok(Expired),
            Err(Error::Invalid) => Ok(NotSaved),
            Err(error) => Err(error),
        }
    }

    fn submit_reply(
        &self,
        owner: &Credential,
        notice: &crate::channels::Notice,
        text: String,
        installed: &[(&str, i64)],
        phone: bool,
    ) -> Result<Receipt> {
        let crate::channels::NoticeKind::Answer {
            target,
            can_reply: true,
            ..
        } = &notice.kind
        else {
            return Err(Error::Denied);
        };
        if !notice.system {
            return Err(Error::Denied);
        }
        let mut state = self.state()?;
        let seen = if phone {
            Grant::owner(&state.db, owner)?;
            self.allow_phone_reply(&mut state, &target.assistant, notice.run)?;
            Some(self.phone_choice(&mut state, &target.assistant)?)
        } else {
            None
        };
        self.submit_locked(
            &mut state,
            owner,
            &Submission {
                target: target.clone(),
                request: format!("{INLINE_PREFIX}{}", notice.run),
                text,
                base: None,
            },
            Some(installed),
            Entry::Notification(notice),
            seen,
        )
    }

    fn submit_checked(
        &self,
        credential: &Credential,
        input: &Submission,
        installed: Option<&[(&str, i64)]>,
        entry: Entry<'_>,
        seen: Option<crate::chat::Seen>,
    ) -> Result<Receipt> {
        let mut state = self.state()?;
        self.submit_locked(&mut state, credential, input, installed, entry, seen)
    }

    pub(crate) fn submit_locked(
        &self,
        state: &mut crate::home::Inner,
        credential: &Credential,
        input: &Submission,
        installed: Option<&[(&str, i64)]>,
        entry: Entry<'_>,
        seen: Option<crate::chat::Seen>,
    ) -> Result<Receipt> {
        let reserved = crate::chat::input::reserved(state, &input.request)?;
        let tx = state.db.transaction()?;
        let assistant = &input.target.assistant;
        let actor = Grant::for_assistant(&tx, credential, assistant)?;
        if actor.scope.is_none() && reserved {
            return Err(Error::Conflict);
        }
        use crate::chat::attachments::InputFiles;
        let files = match entry {
            Entry::Local(files) => InputFiles::Device(files),
            Entry::Workspace(file) => InputFiles::Workspace(file),
            _ => InputFiles::Device(&[]),
        };
        let reply = match (entry, actor.scope) {
            (Entry::Local(_) | Entry::Workspace(_), None) => None,
            (Entry::Notification(notice), None) => Some(notice),
            (Entry::Forward, Some(Scope::Forward))
            | (Entry::Direct, None | Some(Scope::Forward)) => None,
            _ => return Err(Error::Denied),
        };
        if reply.is_none() && actor.scope.is_none() && input.request.starts_with(INLINE_PREFIX) {
            return Err(Error::Invalid);
        }
        self.check_target(&tx, &input.target)?;
        if input.request.trim().is_empty()
            || input.request.len() > 128
            || (input.text.trim().is_empty() && files.is_empty())
            || input.text.len() > 65536
        {
            return Err(Error::Invalid);
        }
        // A forwarding identity never supplies a private object reference or learns if one exists.
        if actor.scope == Some(Scope::Forward) && input.base.is_some() {
            return Err(Error::Denied);
        }
        let receipt = |run| {
            if actor.scope == Some(Scope::Forward) {
                Receipt::Accepted
            } else {
                Receipt::Admitted { run }
            }
        };
        let previous = tx
            .query_row(
                "SELECT r.id,r.assistant,r.base_run,m.content FROM runs r
            JOIN messages m ON r.id=m.run AND m.reply=0 WHERE origin=? AND request=? AND scope=0
            AND NOT EXISTS (SELECT 1 FROM chat_turns c WHERE c.run=r.id AND c.replaces IS NOT NULL)",
                params![actor.id, input.request],
                |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, Option<i64>>(2)?,
                        r.get::<_, String>(3)?,
                    ))
                },
            )
            .optional()?;
        if let Some((run, who, base, text)) = previous {
            if who != *assistant || text != input.text || base != input.base.as_ref().map(|v| v.run)
            {
                return Err(Error::Conflict);
            }
            if let Some(v) = &input.base
                && &archive::version(&tx, v.run, assistant)? != v
            {
                return Err(Error::Conflict);
            }
            return Ok(receipt(run));
        }
        if let Some(base) = &input.base {
            if archive::version(&tx, base.run, assistant)? != *base {
                return Err(Error::Stale);
            }
            archive::sealed(&self.root, base)?;
        }
        if tx
            .prepare("SELECT 1 FROM runs WHERE scope=0 AND origin=? AND request=?")?
            .exists(params![actor.id, input.request])?
        {
            return Err(Error::Conflict);
        }
        if let Some(notice) = reply {
            crate::channels::check_reply(&tx, actor.id, notice)?;
        }
        if let Some(installed) = installed {
            require_transport(&tx, assistant, installed)?;
        }
        // After Missing: a withdrawn model asks for a new choice, not a resend.
        if let Some(stamp) = &seen {
            stamp.check(&tx, assistant)?;
        }
        let run = admit(
            &tx,
            assistant,
            actor.id,
            &input.request,
            &input.text,
            input.base.as_ref().map(|v| v.run),
            false,
        )?;
        files.commit(self, &tx, &input.target, run)?;
        if let Some(choice) = seen.and_then(|s| s.compaction) {
            choice.bind(&tx, run)?;
        }
        tx.commit()?;
        Ok(receipt(run))
    }

    /// For a second trusted client reconciling a lost acknowledgement. Origin is durable
    /// even if the transport credential was revoked after admission.
    pub fn lookup(&self, owner: &Credential, origin: i64, request: &str) -> Result<i64> {
        self.find_private_request(owner, None, Some(origin), request)
    }

    /// Resolve a lost private submission response without resending. No origin
    /// supplied means this owner, not the newest request from any client.
    pub fn lookup_private(
        &self,
        owner: &Credential,
        target: &Target,
        origin: Option<i64>,
        request: &str,
    ) -> Result<i64> {
        self.find_private_request(owner, Some(target), origin, request)
    }

    fn find_private_request(
        &self,
        owner: &Credential,
        target: Option<&Target>,
        origin: Option<i64>,
        request: &str,
    ) -> Result<i64> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        if let Some(target) = target {
            self.check_target(db, target)?;
        }
        db.query_row(
            "SELECT coalesce(t.run,r.id) FROM runs r LEFT JOIN chat_turns t ON t.root=r.id
             WHERE r.scope=0 AND r.origin=coalesce(?1,(SELECT id FROM grants WHERE scope='owner'))
             AND r.request=?2 AND (?3 IS NULL OR r.assistant=?3) AND (r.phase!=?4 OR t.run IS NOT NULL)
             UNION ALL SELECT r.id FROM chat_inputs i JOIN runs r ON i.run=r.id
             WHERE r.scope=0 AND i.request=?2 AND i.content IS NOT NULL AND r.origin=coalesce(?1,(SELECT id FROM grants WHERE scope='owner'))
             AND (?3 IS NULL OR r.assistant=?3)",
            params![origin, request, target.map(|t| &t.assistant), Phase::Removed],
            |r| r.get(0),
        ).optional()?.ok_or(Error::Missing)
    }

    pub fn latest(&self, owner: &Credential, target: &Target) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        latest_private(&state.db, &target.assistant)?.ok_or(Error::Missing)
    }

    pub fn status(&self, owner: &Credential, run: i64) -> Result<Status> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let (phase, origin, assistant, question, operation, model_receipt, forwarded) = state
            .db
            .query_row(
                "SELECT r.phase,r.origin,r.assistant,
                 CASE WHEN t.manual_epoch IS NOT NULL THEN '' ELSE m.content END,
                 r.operation,r.model_receipt,g.scope='forward'
             FROM runs r JOIN grants g ON g.id=r.origin
             LEFT JOIN messages m ON m.run=r.id AND m.reply=0 LEFT JOIN chat_turns t ON t.run=r.id
             WHERE r.id=? AND (m.seq IS NOT NULL OR t.manual_epoch IS NOT NULL)",
                [run],
                |r| {
                    Ok((
                        r.get::<_, Phase>(0)?,
                        r.get(1)?,
                        r.get::<_, String>(2)?,
                        r.get(3)?,
                        r.get(4)?,
                        r.get(5)?,
                        r.get(6)?,
                    ))
                },
            )
            .optional()?
            .ok_or(Error::Missing)?;
        let delivery = if phase == Phase::Delivered {
            Some(archive::version(&state.db, run, &assistant)?)
        } else {
            None
        };
        let turn_info = state
            .db
            .query_row(
                "SELECT service,model,usage_source,input_tokens,output_tokens,cached_tokens,reasoning_tokens
                 FROM chat_turns WHERE run=?",
                [run],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, Option<i64>>(3)?,
                        r.get::<_, Option<i64>>(4)?,
                        r.get::<_, Option<i64>>(5)?,
                        r.get::<_, Option<i64>>(6)?,
                    ))
                },
            )
            .optional()?;
        let (service, model, usage) = match turn_info {
            Some((s, m, src, i, o, c, r)) => (
                Some(s),
                Some(m),
                crate::chat::turn_usage_from(Some(src), i, o, c, r)?,
            ),
            None => (None, None, None),
        };
        Ok(Status {
            run,
            phase,
            origin,
            forwarded,
            question,
            operation,
            model_receipt,
            delivery,
            preview: state.proposals.get(&run).cloned(),
            over_budget: phase == Phase::Failed && state.over_budget.get(&assistant) == Some(&run),
            service,
            model,
            usage,
        })
    }

    pub fn stop(&self, owner: &Credential, run: i64) -> Result<Phase> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let current = phase(&state.db, run)?;
        let next = match current {
            Phase::Prepared | Phase::Accepted | Phase::AwaitingApproval | Phase::Suspended => {
                Phase::Stopped
            }
            Phase::Requesting => Phase::Stopping,
            Phase::Writing => {
                // The copy is synced, but still private to this uncommitted publication.
                let id: String =
                    state
                        .db
                        .query_row("SELECT object FROM runs WHERE id=?", [run], |r| r.get(0))?;
                archive::discard(&self.root, &id)?;
                state.db.execute(
                    "UPDATE runs SET phase=?,object=NULL WHERE id=?",
                    params![Phase::Stopped, run],
                )?;
                return Ok(Phase::Stopped);
            }
            _ => return Ok(current),
        };
        transition(&state.db, run, current, next)?;
        state.proposals.remove(&run);
        state.inputs.remove(&run);
        Ok(next)
    }
}
