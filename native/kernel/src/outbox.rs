//! Device-owned outgoing messages. Only the receiving chat owns its transcript.
//! In particular these rows must never travel with a portable assistant backup.
use crate::{Credential, Error, Grant, Home, Result};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

#[derive(Deserialize)]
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

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Event {
    Detached,
    Dispatch,
    Failed,
    Accepted,
    Retry,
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
    pub state: Delivery,
    pub packet: String,
}

impl Delivery {
    fn step(self, event: Event) -> Result<Option<Self>> {
        match (self, event) {
            (Self::Detaching, Event::Detached) | (Self::Failed, Event::Retry) => {
                Ok(Some(Self::Ready))
            }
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

impl Home {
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
        let db = inner.device(self)?;
        let tx = db.transaction()?;
        let mut rows = Vec::new();
        match change {
            Change::Read { after } => {
                let mut query = tx.prepare(
                    "SELECT position,id,revision,state,packet FROM outgoing
                    WHERE address=? AND position>? ORDER BY position LIMIT 64",
                )?;
                let mut size = 0;
                for item in query.query_map(params![address, after.unwrap_or(0)], decode)? {
                    let item = item?;
                    size += item.packet.len();
                    if size > 4 << 20 && !rows.is_empty() {
                        break;
                    }
                    rows.push(item)
                }
            }
            Change::Save { id, packet } => {
                if id.trim().is_empty()
                    || id.len() > 128
                    || packet.is_empty()
                    || packet.len() > 4 << 20
                {
                    return Err(Error::Invalid);
                }
                tx.execute(
                    "INSERT INTO outgoing(address,id,state,packet) VALUES(?,?,?,?)
                    ON CONFLICT(id) DO NOTHING",
                    params![address, id, encode(Delivery::Detaching)?, packet],
                )?;
                let item = find(&tx, address, &id)?.ok_or(Error::Conflict)?;
                if item.packet != packet {
                    return Err(Error::Conflict);
                }
                rows.push(item);
            }
            Change::Move {
                id,
                revision,
                event,
            } => {
                let mut item = find(&tx, address, &id)?.ok_or(Error::Missing)?;
                if item.revision != revision {
                    return Err(Error::Stale);
                }
                if let Some(next) = item.state.step(event)? {
                    item.state = next;
                    item.revision += 1;
                    tx.execute(
                        "UPDATE outgoing SET state=?, revision=? WHERE position=?",
                        params![encode(next)?, item.revision, item.position],
                    )?;
                    rows.push(item);
                } else {
                    tx.execute("DELETE FROM outgoing WHERE position=?", [item.position])?;
                }
            }
            Change::Retire => {
                tx.execute("DELETE FROM outgoing WHERE address=?", [address])?;
            }
        }
        tx.commit()?;
        Ok(rows)
    }
}
