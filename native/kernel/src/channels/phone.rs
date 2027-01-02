//! Derive Android actions from live runs and the same receipts used by the
//! resident. No shadow job list, transcript, or remote authorization.
use super::*;
use serde::Deserialize;

#[derive(Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct PhoneControls {
    pub(super) alerts: bool,
    inline_reply: bool,
    assistant: bool,
    share: Vec<String>,
}

#[derive(Serialize)]
pub struct PhoneRun {
    run: i64,
    address: String,
    name: String,
    thread: Option<i64>,
    owner: String,
}

#[derive(Serialize)]
pub struct PhoneCard {
    notice: Notice,
    address: String,
    name: String,
    thread: Option<i64>,
    input: bool,
    // Opaque snapshot of the posted answer. Never reconstruct it from the latest run.
    reply: Option<String>,
}

#[derive(Serialize)]
pub struct PhoneSignals {
    running: Vec<PhoneRun>,
    attention: std::collections::BTreeSet<i64>,
    cards: Vec<PhoneCard>,
    silent: Vec<Notice>,
    alerts: bool,
    inline_reply: bool,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum WidgetAction {
    Open,
    Voice,
    Camera,
}

#[derive(Serialize)]
pub struct QuickAnswer {
    waiting: bool,
    review: bool,
    text: Option<String>,
}

#[derive(Serialize)]
pub struct PhoneWidget {
    address: String,
    action: WidgetAction,
}

#[derive(Serialize)]
pub struct PendingPhoneReply {
    run: i64,
    body: String,
}

#[derive(Serialize)]
#[serde(untagged)]
pub enum ReplyDraftReceipt {
    Pending(PendingPhoneReply),
    Accepted(crate::inbox::Draft),
    Empty,
}

pub(super) fn controls(db: &Connection) -> Result<PhoneControls> {
    let share = db
        .prepare_cached("SELECT address FROM phone_share ORDER BY position")?
        .query_map([], |r| r.get(0))?
        .collect::<rusqlite::Result<Vec<String>>>()?;
    Ok(db.query_row(
        "SELECT alerts,inline_reply,assistant FROM phone_controls WHERE singleton=1",
        [],
        |r| {
            Ok(PhoneControls {
                alerts: r.get(0)?,
                inline_reply: r.get(1)?,
                assistant: r.get(2)?,
                share,
            })
        },
    )?)
}

fn accepts(db: &Connection, address: &str) -> Result<bool> {
    Ok(if let Some(room) = address.strip_prefix("group:") {
        db.prepare_cached("SELECT 1 FROM ch_groups WHERE id=? AND 'group:'||id=?")?
            .exists([room, address])?
    } else {
        db.prepare_cached("SELECT 1 FROM active_contacts WHERE id=?")?
            .exists([address])?
    })
}

fn muted(device: &Connection, address: &str) -> Result<bool> {
    Ok(device
        .prepare_cached("SELECT 1 FROM chat_display WHERE address=? AND muted")?
        .exists([address])?)
}

// Scheduled results and approvals already have their own durable TaskLink.
// Keep them out of the second set of cards, including on an acknowledgement race.
struct Destination {
    address: String,
    name: String,
    thread: Option<i64>,
}

fn destination(db: &Connection, run: i64) -> Result<Option<Destination>> {
    let row = db
        .query_row(
            "SELECT r.assistant,p.room,coalesce(g.title,a.name) FROM runs r
        JOIN active_contacts a ON r.assistant=a.id
        LEFT JOIN ch_group_work w ON w.run=r.id LEFT JOIN ch_posts p ON p.id=w.trigger_post
        LEFT JOIN ch_groups g ON g.id=p.room
        WHERE r.id=? AND NOT EXISTS (SELECT 1 FROM ch_occurrences o WHERE o.run=r.id)",
            [run],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, Option<i64>>(1)?,
                    r.get::<_, String>(2)?,
                ))
            },
        )
        .optional()?;
    match row {
        Some((_, Some(room), name)) => Ok(Some(Destination {
            address: format!("group:{room}"),
            name,
            thread: None,
        })),
        Some((address, None, name)) => Ok(Some(Destination {
            address,
            name,
            thread: work_thread(db, run)?,
        })),
        None => Ok(None),
    }
}

impl Home {
    pub(crate) fn phone_choice(
        &self,
        state: &mut crate::home::Inner,
        who: &str,
    ) -> Result<crate::chat::Seen> {
        let compaction = Some(crate::chat::preference(state.device(self)?)?);
        let (policy, _, history_rev) = crate::chat::conditions(&state.db, who)?;
        let selection = crate::chat::selection(&state.db, who)?
            .ok_or(Error::Missing)?
            .revision;
        Ok(crate::chat::Seen {
            policy,
            history: history_rev,
            selection,
            compaction,
        })
    }

    pub fn quick_question(
        &self,
        key: &Credential,
        input: &crate::Submission,
        system: bool,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        let device = state.device(self)?;
        if system && !controls(device)?.assistant {
            return Err(Error::Denied);
        }
        if input.text.encode_utf16().count() > 16_000 {
            return Err(Error::Budget);
        }
        let seen = self.phone_choice(&mut state, &input.target.assistant)?;
        match self.submit_locked(
            &mut state,
            key,
            input,
            Some(installed),
            work::Entry::Local(&[]),
            Some(seen),
        )? {
            crate::Receipt::Admitted { run } => Ok(run),
            crate::Receipt::Accepted => Err(Error::Denied),
        }
    }

    pub fn quick_answer(
        &self,
        key: &Credential,
        target: &Target,
        run: i64,
        request: &str,
    ) -> Result<QuickAnswer> {
        let state = self.state()?;
        let origin = notices::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        // Only the confirmed answer to this specific question is visible on
        // an overlay. Do not expose tool results, thoughts or adjacent turns.
        state
            .db
            .query_row(
                "SELECT r.phase,a.text,
            EXISTS(SELECT 1 FROM res_actions WHERE run=r.id AND state='waiting')
            OR EXISTS(SELECT 1 FROM ch_approvals WHERE run=r.id) FROM runs r
            LEFT JOIN chat_answers a ON a.run=r.id WHERE r.id=? AND r.assistant=?
            AND r.request=? AND r.scope=0 AND r.origin=?",
                params![run, target.assistant, request, origin],
                |r| {
                    let phase: Phase = r.get(0)?;
                    let text: Option<String> = r.get(1)?;
                    let review = r.get::<_, bool>(2)? || phase == Phase::AwaitingApproval;
                    Ok(QuickAnswer {
                        waiting: phase.running(),
                        review,
                        text: text.filter(|_| phase == Phase::Answered),
                    })
                },
            )
            .optional()?
            .ok_or(Error::Missing)
    }

    pub fn accept_share(
        &self,
        key: &Credential,
        address: &str,
        text: String,
        files: Vec<crate::chat::Attachment>,
    ) -> Result<crate::inbox::Draft> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        if !accepts(&state.db, address)? {
            return Err(Error::Missing);
        }
        if files.len() > 10 || text.len() > 65536 || text.trim().is_empty() && files.is_empty() {
            return Err(Error::Invalid);
        }
        if files.iter().any(|file| !file.valid()) {
            return Err(Error::Invalid);
        }
        let tx = state.device(self)?.transaction()?;
        let result = Self::append_input(&tx, address, text, files)?;
        tx.commit()?;
        Ok(result)
    }

    fn append_input(
        tx: &Connection,
        address: &str,
        text: String,
        files: Vec<crate::chat::Attachment>,
    ) -> Result<crate::inbox::Draft> {
        let existing: Option<String> = tx
            .query_row(
                "SELECT content FROM drafts WHERE address=?",
                [address],
                |r| r.get(0),
            )
            .optional()?;
        let mut draft: crate::inbox::Draft = if let Some(raw) = existing {
            decode(&raw)?
        } else {
            crate::inbox::Draft {
                text: String::new(),
                files: vec![],
                group: None,
            }
        };
        if !text.is_empty() && !draft.text.is_empty() && !draft.text.ends_with('\n') {
            draft.text.push('\n');
        }
        draft.text.push_str(&text);
        if draft.text.len() > 65536 {
            return Err(Error::Budget);
        }
        draft.files.extend(files);
        if address.starts_with("group:") {
            draft.renew_group_request()?;
        }
        let updated = encode(&draft)?;
        tx.execute("INSERT INTO drafts VALUES(?,?) ON CONFLICT(address) DO UPDATE SET content=excluded.content",
            params![address,updated])?;
        Ok(draft)
    }

    /// Only a definitely unaccepted reply to a card from this session is
    /// eligible for manual recovery. Revoking permission to send does not
    /// prevent the owner from retrieving the input in the original chat.
    pub(crate) fn keep_reply(&self, key: &Credential, notice: &Notice, text: &str) -> Result<bool> {
        let NoticeKind::Answer {
            target,
            can_reply: true,
            ..
        } = &notice.kind
        else {
            return Ok(false);
        };
        if !notice.system || !valid(text, 65536) {
            return Ok(false);
        }
        let mut state = self.state()?;
        let recipient = notices::owner(&state.db, key)?;
        self.check_target(&state.db, target)?;
        let address = &target.assistant;
        if !state
            .db
            .prepare_cached(
                "SELECT 1 FROM runs r JOIN ch_seen s ON s.recipient=r.origin
            WHERE r.id=? AND r.origin=? AND r.assistant=? AND r.scope=0 AND s.event=?
            AND NOT EXISTS (SELECT 1 FROM runs WHERE origin=r.origin AND request=?)",
            )?
            .exists(params![
                notice.run,
                recipient,
                address,
                notice.event(),
                format!("{}{}", work::INLINE_PREFIX, notice.run)
            ])?
        {
            return Ok(false);
        }
        let db = state.device(self)?;
        Ok(db.execute(
            "INSERT INTO phone_unsent(run,address,body)
            SELECT ?,?,? WHERE (SELECT count(body) FROM phone_unsent)<32 ON CONFLICT(run) DO NOTHING",
            params![notice.run, address, text],
        )? == 1)
    }

    pub fn reply_draft(
        &self,
        key: &Credential,
        address: &str,
        run: Option<i64>,
        accept: Option<bool>,
    ) -> Result<ReplyDraftReceipt> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        if !accepts(&state.db, address)? {
            return Err(Error::Missing);
        }
        let tx = state.device(self)?.transaction()?;
        if run.is_none() && accept.is_none() {
            return Ok(tx
                .query_row(
                    "SELECT run,body FROM phone_unsent WHERE address=? AND body IS NOT NULL ORDER BY run LIMIT 1",
                    [address],
                    |r| Ok(PendingPhoneReply { run: r.get(0)?, body: r.get(1)? }),
                )
                .optional()?
                .map(ReplyDraftReceipt::Pending)
                .unwrap_or(ReplyDraftReceipt::Empty));
        }
        let (Some(run), Some(accept)) = (run, accept) else {
            return Err(Error::Invalid);
        };
        let text = tx
            .query_row(
                "SELECT body FROM phone_unsent WHERE address=? AND run=? AND body IS NOT NULL",
                params![address, run],
                |r| r.get::<_, String>(0),
            )
            .optional()?
            .ok_or(Error::Stale)?;
        let result = if accept {
            ReplyDraftReceipt::Accepted(Self::append_input(&tx, address, text, vec![])?)
        } else {
            ReplyDraftReceipt::Empty
        };
        // Keep only the consumed ticket for this process. A delayed delivery
        // cannot send or reinsert the input after an accept or discard.
        tx.execute("UPDATE phone_unsent SET body=NULL WHERE run=?", [run])?;
        tx.commit()?;
        Ok(result)
    }

    pub fn discard_share(&self, key: &Credential, files: Vec<String>) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        crate::device::release(self, state.device(self)?, files)
    }

    pub(crate) fn allow_phone_reply(
        &self,
        state: &mut crate::home::Inner,
        address: &str,
        run: i64,
    ) -> Result<()> {
        let device = state.device(self)?;
        let prefs = controls(device)?;
        if !prefs.alerts || !prefs.inline_reply || muted(device, address)? {
            return Err(Error::Denied);
        }
        if device
            .prepare_cached("SELECT 1 FROM phone_unsent WHERE run=?")?
            .exists([run])?
        {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub fn phone_signals(&self, key: &Credential, foreground: bool) -> Result<PhoneSignals> {
        let mut state = self.state()?;
        let recipient = notices::owner(&state.db, key)?;
        let prefs = controls(state.device(self)?)?;
        let db = &state.db;
        let device = state.device.as_ref().ok_or(Error::Storage)?;
        let mut running = Vec::new();
        // A moderated post or a delegated job can still require a decision
        // after its model run has finished. Use live tickets, not its phase.
        let mut attention = std::collections::BTreeSet::new();
        for approval in approvals::pending(db, recipient)? {
            attention.insert(approval.ticket.run);
        }
        let mut query = db.prepare_cached(
            "SELECT r.id,r.phase=?1 OR EXISTS (
            SELECT 1 FROM res_actions a WHERE a.run=r.id AND a.state='waiting'), r.assistant
            FROM runs r WHERE phase IN (?1,?2,?3,?4,?5)
            ORDER BY r.id",
        )?;
        let rows = query.query_map(
            params![
                Phase::AwaitingApproval,
                Phase::Accepted,
                Phase::Requesting,
                Phase::Writing,
                Phase::Stopping
            ],
            |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, bool>(1)?,
                    r.get::<_, String>(2)?,
                ))
            },
        )?;
        for row in rows {
            let (run, waiting, owner) = row?;
            if waiting || attention.contains(&run) {
                attention.insert(run);
                continue;
            }
            if let Some(Destination {
                address,
                name,
                thread,
            }) = destination(db, run)?
            {
                running.push(PhoneRun {
                    run,
                    address,
                    name,
                    thread,
                    owner,
                });
            }
        }
        let mut cards = Vec::new();
        let mut silent = Vec::new();
        for notice in notices::batch(db, recipient, foreground)? {
            if foreground || !prefs.alerts {
                silent.push(notice);
                continue;
            }
            let input = matches!(
                notice.kind,
                NoticeKind::Tool { .. } | NoticeKind::Approval(_)
            );
            let Some(Destination {
                address,
                name,
                thread,
            }) = destination(db, notice.run)?
            else {
                // Scheduled approvals share ch_seen with task cards. A blocked task
                // channel must not be acknowledged by the chat collector.
                // Result markers are separate: their durable delivery bit belongs to ch_occurrences.
                if !input
                    || !db
                        .prepare_cached("SELECT 1 FROM ch_occurrences WHERE run=?")?
                        .exists([notice.run])?
                {
                    silent.push(notice);
                }
                continue;
            };
            if !input && muted(device, &address)? {
                silent.push(notice);
                continue;
            }
            let reply = if prefs.inline_reply
                && matches!(
                    notice.kind,
                    NoticeKind::Answer {
                        can_reply: true,
                        ..
                    }
                ) {
                Some(serde_json::to_string(&notice).map_err(|_| Error::Content)?)
            } else {
                None
            };
            cards.push(PhoneCard {
                notice,
                address,
                name,
                thread,
                input,
                reply,
            });
        }
        Ok(PhoneSignals {
            running,
            attention,
            cards,
            silent,
            alerts: prefs.alerts,
            inline_reply: prefs.inline_reply,
        })
    }
}

impl Home {
    pub fn phone_controls(
        &self,
        key: &Credential,
        edit: Option<(PhoneControls, PhoneControls)>,
    ) -> Result<PhoneControls> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        let db = state.device(self)?;
        let current = controls(db)?;
        let Some((seen, next)) = edit else {
            return Ok(current);
        };
        if current != seen {
            return Err(Error::Stale);
        }
        if next.share != current.share {
            let mut unique = std::collections::HashSet::new();
            for address in &next.share {
                if !unique.insert(address) || !accepts(&state.db, address)? {
                    return Err(Error::Invalid);
                }
            }
        }
        let db = state.device(self)?;
        let tx = db.transaction()?;
        if next.share != current.share {
            tx.execute("DELETE FROM phone_share", [])?;
            for address in &next.share {
                tx.execute("INSERT INTO phone_share(address) VALUES(?)", [address])?;
            }
        }
        tx.execute(
            "UPDATE phone_controls SET alerts=?,inline_reply=?,assistant=? WHERE singleton=1",
            params![
                next.alerts,
                next.inline_reply && next.alerts,
                next.assistant
            ],
        )?;
        tx.commit()?;
        controls(db)
    }

    pub fn widget(
        &self,
        key: &Credential,
        id: i32,
        edit: Option<(String, WidgetAction)>,
    ) -> Result<Option<PhoneWidget>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        if id <= 0 {
            return Err(Error::Invalid);
        }
        if let Some((address, action)) = edit {
            if !accepts(&state.db, &address)? {
                return Err(Error::Missing);
            }
            if address.starts_with("group:") && !matches!(action, WidgetAction::Open) {
                return Err(Error::Denied);
            }
            state.device(self)?.execute(
                "INSERT INTO phone_widgets VALUES(?,?,?)
                ON CONFLICT(widget) DO UPDATE SET address=excluded.address, action=excluded.action",
                params![id, address, encode(&action)?],
            )?;
        }
        let record: Option<(String, String)> = state
            .device(self)?
            .query_row(
                "SELECT address,action FROM phone_widgets WHERE widget=?",
                [id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?;
        let Some((address, action)) = record else {
            return Ok(None);
        };
        if !accepts(&state.db, &address)? {
            return Ok(None);
        }
        let action: WidgetAction = decode(&action)?;
        Ok(Some(PhoneWidget { address, action }))
    }

    pub fn delete_widgets(&self, key: &Credential, ids: &[i32]) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, key)?;
        let tx = state.device(self)?.transaction()?;
        for id in ids {
            tx.execute("DELETE FROM phone_widgets WHERE widget=?", [id])?;
        }
        tx.commit()?;
        Ok(())
    }
}
