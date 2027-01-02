//! The client keeps an outgoing message until lookup confirms consumption.
//! Offers, the admission token and the interrupt signal die with this worker.
use super::{Message, runner::Active};
use crate::{Credential, Error, Grant, Home, Phase, Result, Target, home::Inner, unique, work};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use std::{
    collections::VecDeque,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

pub(super) const PENDING: &str = "user_input_pending";

#[derive(serde::Serialize, Debug, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Input {
    pub request: String,
    pub text: String,
    pub later: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Addition {
    pub request: String,
    pub created_ms: i64,
    pub after_batch: usize,
    pub text: String,
    /// Only the visible prefix of a superseded completion. Never a tool call.
    pub fragment: Option<String>,
}

impl Addition {
    pub(super) fn append(mut self, messages: &mut Vec<Message>) {
        self.prefix(messages);
        messages.push(Message::User(self.text));
    }

    pub(super) fn present(
        mut self,
        db: &Connection,
        seq: i64,
        active: Option<&super::Preset>,
        messages: &mut Vec<Message>,
    ) -> Result<()> {
        self.prefix(messages);
        super::attachments::append(db, seq, Some(&self.request), self.text, active, messages)
    }

    fn prefix(&mut self, messages: &mut Vec<Message>) {
        if let Some(text) = self.fragment.take() {
            messages.push(Message::Assistant {
                text,
                reasoning: None,
                calls: vec![],
            });
        }
    }
}

#[derive(PartialEq)]
pub(crate) struct Offer {
    pub input: Input,
    pub files: Vec<super::attachments::Attachment>,
}

#[derive(Default)]
pub(crate) struct Window {
    token: Option<String>,
    cancel: Option<Arc<AtomicBool>>,
    reading: bool,
    now: VecDeque<Offer>,
    later: VecDeque<Offer>,
}

impl Window {
    pub(super) fn token(&self) -> Option<String> {
        self.token.clone()
    }

    pub(crate) fn pending(&self, request: &str) -> Option<&Offer> {
        self.now
            .iter()
            .chain(&self.later)
            .find(|i| i.input.request == request)
    }

    pub(super) fn open(&mut self, token: String, cancel: Arc<AtomicBool>) {
        self.token = Some(token);
        self.cancel = Some(cancel);
    }

    pub(crate) fn changed(&self) -> bool {
        !self.now.is_empty()
    }

    pub(super) fn begin_read(&mut self) {
        self.reading = true;
    }
}

pub(crate) fn reserved(state: &Inner, request: &str) -> Result<bool> {
    Ok(state.inputs.values().any(|w| w.pending(request).is_some())
        || state
            .db
            .prepare_cached("SELECT 1 FROM chat_inputs WHERE request=?")?
            .exists([request])?)
}

impl Home {
    pub fn input_token(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
    ) -> Result<Option<String>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let Some(window) = state.inputs.get(&run) else {
            return Ok(None);
        };
        let open = state
            .db
            .prepare_cached("SELECT 1 FROM runs WHERE id=? AND assistant=? AND phase=?")?
            .exists(params![run, target.assistant, Phase::Requesting])?;
        Ok(if open { window.token() } else { None })
    }

    /// Acknowledges an offer, not delivery. In particular an approval that
    /// already reached the owner remains outstanding until explicitly decided.
    pub fn offer_input(
        &self,
        owner: &Credential,
        target: &Target,
        run: i64,
        token: &str,
        input: Input,
    ) -> Result<()> {
        let mut state = self.state()?;
        self.offer_locked(
            &mut state,
            owner,
            target,
            run,
            token,
            Offer {
                input,
                files: vec![],
            },
        )
    }

    pub(crate) fn offer_locked(
        &self,
        state: &mut Inner,
        owner: &Credential,
        target: &Target,
        run: i64,
        token: &str,
        offer: Offer,
    ) -> Result<()> {
        let input = &offer.input;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        if input.request.trim().is_empty()
            || input.request.len() > 128
            || input.request.starts_with(work::INLINE_PREFIX)
            || (input.text.trim().is_empty() && offer.files.is_empty())
            || input.text.len() > 65536
        {
            return Err(Error::Invalid);
        }
        let window = state.inputs.get(&run).ok_or(Error::Stale)?;
        if window.token.as_deref()!=Some(token) || !state.db.prepare_cached(
            "SELECT 1 FROM runs r JOIN assistants a ON a.id=r.assistant
             JOIN chat_turns t ON t.run=r.id JOIN chat_selection s ON s.assistant=a.id
             WHERE r.id=? AND a.id=? AND r.phase=? AND r.policy=a.policy AND s.revision=t.selection"
        )?.exists(params![run,target.assistant,Phase::Requesting])? {
            return Err(Error::Stale);
        }
        if let Some(existing) = window.pending(&input.request) {
            return if existing == &offer {
                Ok(())
            } else {
                Err(Error::Conflict)
            };
        }
        if reserved(state, &input.request)?
            || state
                .db
                .prepare_cached(
                    "SELECT 1 FROM runs WHERE origin=(SELECT id FROM grants WHERE scope='owner')
                AND ((scope=0 AND request=?1) OR (scope=1 AND request=?2))",
                )?
                .exists(params![
                    input.request,
                    crate::channels::work_input_key(&input.request)
                ])?
        {
            return Err(Error::Conflict);
        }
        let window = state.inputs.get_mut(&run).ok_or(Error::Stale)?;
        if input.later {
            window.later.push_back(offer);
        } else {
            window.now.push_back(offer);
            if window.reading
                && let Some(cancel) = &window.cancel
            {
                cancel.store(true, Ordering::Release);
            }
        }
        Ok(())
    }
}

impl Active {
    pub(super) fn window_token(db: &Connection, run: i64) -> Result<Option<String>> {
        db.prepare_cached(
            "SELECT 1 FROM runs r JOIN grants g ON g.id=r.origin JOIN chat_turns t ON t.run=r.id
             WHERE r.id=? AND t.manual_epoch IS NULL AND (r.scope=0 OR EXISTS(SELECT 1 FROM ch_work_turns WHERE run=r.id)) AND g.scope='owner'",
        )?
        .exists([run])?
        .then(unique)
        .transpose()
    }

    pub(super) fn changed(&self, state: &Inner) -> bool {
        state.inputs.get(&self.run).is_some_and(Window::changed)
    }

    pub(super) fn end_read(&self, home: &Home) -> Result<bool> {
        let mut state = home.state()?;
        let Some(window) = state.inputs.get_mut(&self.run) else {
            return Ok(false);
        };
        window.reading = false;
        if window.changed() {
            self.check(&state.db)?;
            if let Some(cancel) = &state.inputs[&self.run].cancel {
                cancel.store(false, Ordering::Release);
            }
            return Ok(true);
        }
        Ok(false)
    }

    pub(super) fn consume(
        &self,
        home: &Home,
        batch: usize,
        mut fragment: Option<String>,
    ) -> Result<Vec<Addition>> {
        let mut state = home.state()?;
        if !self.changed(&state) {
            return Ok(Vec::new());
        }
        let Inner { db, inputs, .. } = &mut *state;
        let window = inputs.get_mut(&self.run).ok_or(Error::Stale)?;
        let tx = db.transaction()?;
        self.check(&tx)?;
        let mut additions = Vec::new();
        for Offer { input: item, files } in &window.now {
            let prefix = fragment.take().filter(|s| !s.trim().is_empty());
            let created_ms=tx.query_row(
                "INSERT INTO chat_inputs(run,request,after_batch,content,fragment) VALUES (?,?,?,?,?) RETURNING created_ms",
                params![self.run,item.request,batch as i64,item.text,prefix],|r|r.get(0)
            )?;
            super::attachments::store(home, &tx, self.run, Some(&item.request), files)?;
            additions.push(Addition {
                request: item.request.clone(),
                created_ms,
                text: item.text.clone(),
                after_batch: batch,
                fragment: prefix,
            });
        }
        if !self.scoped {
            super::invalidate(&tx, &self.target.assistant)?;
        }
        tx.commit()?;
        window.now.clear();
        Ok(additions)
    }
}

/// Called under the same lock as the final answer. No other sender can take
/// the newly freed slot between the commit and admission of the next letter.
pub(super) fn advance(home: &Home, state: &mut Inner, run: i64, target: &Target) -> Result<()> {
    let Some(mut window) = state.inputs.remove(&run) else {
        return Ok(());
    };
    let Some(Offer { input, files }) = window.later.pop_front() else {
        return Ok(());
    };
    let tx = state.db.transaction()?;
    let owner = tx.query_row("SELECT origin FROM runs WHERE id=?", [run], |r| r.get(0))?;
    let next = if let Some(thread) = crate::channels::work_thread(&tx, run)? {
        crate::channels::queue_work(
            &tx,
            &target.assistant,
            thread,
            run,
            &input.request,
            &input.text,
            !files.is_empty(),
        )?
    } else {
        work::admit(
            &tx,
            &target.assistant,
            owner,
            &input.request,
            &input.text,
            None,
            false,
        )?
    };
    super::attachments::store(home, &tx, next, None, &files)?;
    super::inherit_compaction(&tx, next, run)?;
    tx.commit()?;
    if !window.later.is_empty() {
        state.inputs.insert(
            next,
            Window {
                later: window.later,
                ..Window::default()
            },
        );
    }
    Ok(())
}

pub(crate) fn read(db: &Connection, run: i64) -> Result<Vec<Addition>> {
    let mut stmt = db.prepare_cached(
        "SELECT request,after_batch,content,fragment,created_ms
         FROM chat_inputs WHERE run=? AND content IS NOT NULL ORDER BY position",
    )?;
    let rows = stmt.query_map([run], |r| {
        Ok(Addition {
            request: r.get(0)?,
            created_ms: r.get(4)?,
            after_batch: r.get::<_, u32>(1)? as usize,
            text: r.get(2)?,
            fragment: r.get(3)?,
        })
    })?;
    rows.collect::<rusqlite::Result<_>>().map_err(Into::into)
}
