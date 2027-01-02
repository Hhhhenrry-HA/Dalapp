//! Device-owned outgoing messages. Only the receiving chat owns its transcript.
//! In particular these rows must never travel with a portable assistant backup.
use crate::{Credential, Error, Grant, Home, Result, channels, home::Inner};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
mod local;
pub use local::{PendingLetter, Post, Posting};

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Change {
    /// An opaque platform message (including durable, app-private attachment references).
    /// Transport credentials never enter this payload.
    Save {
        id: String,
        packet: String,
    },
    Read {
        after: Option<i64>,
    },
    Move {
        id: String,
        revision: i64,
        event: Event,
    },
    Retire,
}

#[derive(serde::Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Event {
    Detached,
    Dispatch,
    Failed,
    Accepted,
    Retry,
    RetryAsMessage,
    Discard,
    Published,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Delivery {
    // Saving comes before releasing the editor. Recover this handoff before editing.
    Detaching,
    Ready,
    // The exact recipient may already have committed. Never replay from this state.
    Checking,
    Failed,
    // Keep the bubble until authoritative history catches up.
    Accepted,
}

#[derive(Debug, Serialize)]
pub struct Outgoing {
    pub position: i64,
    pub id: String,
    pub revision: i64,
    pub state: crate::outbox::Delivery,
    pub packet: String,
}

impl Delivery {
    fn step(self, event: Event) -> Result<Option<Self>> {
        match (self, event) {
            (Self::Detaching, Event::Detached)
            | (Self::Failed, Event::Retry | Event::RetryAsMessage) => Ok(Some(Self::Ready)),
            (Self::Ready, Event::Dispatch) => Ok(Some(Self::Checking)),
            (Self::Ready | Self::Checking, Event::Failed) => Ok(Some(Self::Failed)),
            (Self::Checking, Event::Accepted) => Ok(Some(Self::Accepted)),
            (Self::Ready | Self::Failed, Event::Discard) | (Self::Accepted, Event::Published) => {
                Ok(None)
            }
            _ => Err(Error::Stale),
        }
    }
}

fn decode(row: &rusqlite::Row<'_>) -> rusqlite::Result<Outgoing> {
    let raw: String = row.get(3)?;
    let state = serde_json::from_str(&raw).map_err(|_| rusqlite::Error::InvalidQuery)?;
    Ok(Outgoing {
        position: row.get(0)?,
        id: row.get(1)?,
        revision: row.get(2)?,
        state,
        packet: row.get(4)?,
    })
}

fn encode(state: Delivery) -> Result<String> {
    serde_json::to_string(&state).map_err(|_| Error::Storage)
}

pub(crate) fn find(db: &Connection, address: &str, id: &str) -> Result<Option<Outgoing>> {
    Ok(db
        .query_row(
            "SELECT position,id,revision,state,packet FROM outgoing WHERE address=? AND id=?",
            params![address, id],
            decode,
        )
        .optional()?)
}

const WORK: &str = "work:";
pub(crate) fn work_address(thread: i64) -> String {
    format!("{WORK}{thread}")
}

/// The execution journal is authoritative. A queued offer only lives in
/// memory; checking it must neither acknowledge it nor make it retriable.
/// The same Home lock covers the lookup, queue advancement and receipt CAS.
fn local_delivery(inner: &Inner, address: &str, id: &str) -> Result<Delivery> {
    let db = &inner.db;
    let matches = |run: i64| -> Result<bool> {
        if let Some(thread) = channels::work_thread(db, run)? {
            return Ok(work_address(thread) == address);
        }
        Ok(db
            .prepare_cached("SELECT 1 FROM runs WHERE id=? AND scope=0 AND assistant=?")?
            .exists(params![run, address])?)
    };
    for (&run, window) in &inner.inputs {
        if window.pending(id).is_some() {
            return if matches(run)? {
                Ok(Delivery::Checking)
            } else {
                Err(Error::Conflict)
            };
        }
    }
    // Include a removed private question: it was received. Restoring the
    // phone after an edit or deletion must never resurrect the old text.
    let mut stmt = db.prepare_cached(
        "SELECT id FROM runs WHERE origin=(SELECT id FROM grants WHERE scope='owner')
             AND scope=0 AND request=?1
         UNION ALL SELECT id FROM runs WHERE origin=(SELECT id FROM grants WHERE scope='owner')
             AND scope=1 AND request=?2
         UNION ALL SELECT run FROM chat_inputs WHERE request=?1",
    )?;
    let mut found = false;
    for row in stmt.query_map(params![id, channels::work_input_key(id)], |r| r.get(0))? {
        if matches(row?)? {
            return Ok(Delivery::Accepted);
        }
        found = true;
    }
    if found {
        return Err(Error::Conflict);
    }
    Ok(Delivery::Failed)
}

fn page(db: &Connection, address: &str, after: i64) -> Result<Vec<Outgoing>> {
    let mut stmt = db.prepare_cached(
        "SELECT position,id,revision,state,packet FROM outgoing
         WHERE address=? AND position>? ORDER BY position LIMIT 64",
    )?;
    let mut rows = Vec::new();
    let mut bytes = 0;
    for item in stmt.query_map(params![address, after], decode)? {
        let item = item?;
        bytes += item.packet.len();
        if bytes > 4 << 20 && !rows.is_empty() {
            break;
        }
        rows.push(item);
    }
    Ok(rows)
}

fn store(
    db: &Connection,
    address: &str,
    id: &str,
    packet: &str,
    stage: Delivery,
) -> Result<Outgoing> {
    if id.trim().is_empty() || id.len() > 128 || packet.is_empty() || packet.len() > 4 << 20 {
        return Err(Error::Invalid);
    }
    let inserted = db.execute(
        "INSERT INTO outgoing(address,id,state,packet) VALUES(?,?,?,?)
         ON CONFLICT(id) DO NOTHING",
        params![address, id, encode(stage)?, packet],
    )?;
    if inserted == 0 && stage == Delivery::Checking {
        return Err(Error::Conflict);
    }
    let item = find(db, address, id)?.ok_or(Error::Conflict)?;
    if item.packet != packet {
        return Err(Error::Conflict);
    }
    Ok(item)
}

impl Home {
    /// Inspect one page with the same home lock as local queue advancement.
    /// Only the actual receiving journal can retire an Android bubble.
    pub fn pending_local(
        &self,
        owner: &Credential,
        address: &str,
        after: Option<i64>,
    ) -> Result<Vec<PendingLetter>> {
        let mut inner = self.state()?;
        Grant::owner(&inner.db, owner)?;
        // Remote delivery requires the recipient's own receipt. A missing
        // message in this phone's journal says nothing about a remote one.
        if let Some(thread) = address.strip_prefix(WORK) {
            let id = thread.parse::<i64>().map_err(|_| Error::Invalid)?;
            if address != work_address(id) || channels::work_thread(&inner.db, id)? != Some(id) {
                return Err(Error::Missing);
            }
        } else if !inner
            .db
            .prepare_cached("SELECT 1 FROM active_contacts WHERE id=?")?
            .exists([address])?
        {
            return Err(Error::Missing);
        }
        let mut after = after.unwrap_or(0);
        loop {
            let batch = page(inner.device(self)?, address, after)?;
            let Some(last) = batch.last() else {
                return Ok(Vec::new());
            };
            after = last.position;
            let mut updates = Vec::new();
            for row in &batch {
                let state = match row.state {
                    Delivery::Checking => local_delivery(&inner, address, &row.id)?,
                    Delivery::Failed | Delivery::Accepted => row.state,
                    _ => return Err(Error::Conflict),
                };
                updates.push(state);
            }
            let device = inner.device(self)?;
            let tx = device.transaction()?;
            let mut visible = Vec::new();
            let mut staged = Vec::new();
            for (row, state) in batch.into_iter().zip(updates) {
                if state == Delivery::Accepted {
                    staged.extend(crate::device::staged(&tx, address, Some(&row.id), false)?);
                    tx.execute("DELETE FROM outgoing WHERE position=?", [row.position])?;
                } else if state != row.state {
                    let failed = transition(&tx, address, &row.id, row.revision, Event::Failed)?;
                    visible.push(PendingLetter::try_from(failed.ok_or(Error::Storage)?)?);
                } else {
                    visible.push(PendingLetter::try_from(row)?);
                }
            }
            tx.commit()?;
            crate::device::release(self, device, staged)?;
            // A page of receipts must not hide the next page of unsent messages.
            if !visible.is_empty() {
                return Ok(visible);
            }
        }
    }

    /// One writer per installation. Receipt changes are conditional on the
    /// generation which initiated the I/O, even after the window is recreated.
    pub fn outbox(
        &self,
        owner: &Credential,
        address: &str,
        change: Change,
    ) -> Result<Vec<Outgoing>> {
        let mut inner = self.state()?;
        Grant::owner(&inner.db, owner)?;
        if address.is_empty() || address.len() > 512 || address.contains(char::is_control) {
            return Err(Error::Invalid);
        }
        crate::device::check_address(&inner.db, address)?;
        let db = inner.device(self)?;
        let tx = db.transaction()?;
        let old = match &change {
            Change::Move {
                id,
                event: Event::Discard | Event::Published,
                ..
            } => crate::device::staged(&tx, address, Some(id), false)?,
            Change::Retire => crate::device::staged(&tx, address, None, true)?,
            _ => Vec::new(),
        };
        let mut rows = Vec::new();
        match change {
            Change::Read { after } => rows = page(&tx, address, after.unwrap_or(0))?,
            Change::Save { id, packet } => {
                rows.push(store(&tx, address, &id, &packet, Delivery::Detaching)?);
            }
            Change::Move {
                id,
                revision,
                event,
            } => {
                rows.extend(transition(&tx, address, &id, revision, event)?);
            }
            Change::Retire => crate::device::forget(&tx, address)?,
        }
        tx.commit()?;
        crate::device::release(self, db, old)?;
        Ok(rows)
    }
}

fn transition(
    db: &Connection,
    address: &str,
    id: &str,
    revision: i64,
    event: Event,
) -> Result<Option<Outgoing>> {
    let mut item = find(db, address, id)?.ok_or(Error::Missing)?;
    if item.revision != revision {
        return Err(Error::Stale);
    }
    let retry_as_message = matches!(event, Event::RetryAsMessage);
    let Some(next) = item.state.step(event)? else {
        db.execute("DELETE FROM outgoing WHERE position=?", [item.position])?;
        return Ok(None);
    };
    item.state = next;
    item.revision += 1;
    if retry_as_message {
        // Only an explicit retry of an undelivered local offer may detach
        // it from the old input window. Preserve the actual message and model.
        item.packet = db.query_row(
            "UPDATE outgoing SET packet=json_set(packet,'$.during',NULL,'$.later',json('false'))
             WHERE position=? AND json_type(packet,'$.during')='text' RETURNING packet",
            [item.position],
            |row| row.get(0),
        ).optional()?.ok_or(Error::Invalid)?;
    }
    db.execute(
        "UPDATE outgoing SET state=?, revision=? WHERE position=?",
        params![encode(next)?, item.revision, item.position],
    )?;
    Ok(Some(item))
}
