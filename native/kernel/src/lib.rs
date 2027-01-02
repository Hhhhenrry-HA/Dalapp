//! One local authority. No transport, UI lifecycle or platform SDK owns the work.
#![forbid(unsafe_code)]

mod access;
mod archive;
pub mod channels;
pub mod chat;
mod contacts;
mod delivery;
mod device;
mod home;
pub mod inbox;
mod model;
pub mod outbox;
pub mod portable;
pub mod resources;
mod search;
mod work;

use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub use access::{Credential, Grant, Scope};
pub use archive::CHUNK_BYTES;
pub use delivery::Publication;
pub use device::{Appearance, Display};
pub use home::Home;
pub use model::{Model, ModelInput, ModelReply};
pub use work::{Contact, PhoneReplyReceipt, Ready, ReplySurface};

pub type Result<T> = std::result::Result<T, Error>;

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error("storage in use")]
    Locked,
    #[error("unrecognized or incomplete home")]
    Storage,
    #[error("access denied")]
    Denied,
    #[error("invalid input")]
    Invalid,
    #[error("request key already bound to other input")]
    Conflict,
    #[error("assistant has unfinished work")]
    Busy,
    #[error("approval or file version is stale")]
    Stale,
    #[error("record not found")]
    Missing,
    #[error("unavailable or damaged content")]
    Content,
    #[error("external outcome not confirmed")]
    Unconfirmed,
    #[error("confirmed malformed model batch")]
    Format,
    #[error("confirmed model step failed before producing a reply")]
    Retryable,
    #[error("context budget exceeded")]
    Budget,
    #[error("randomness unavailable")]
    Random,
    #[error("storage lock poisoned")]
    Poisoned,
    #[error("storage IO")]
    Io(#[from] std::io::Error),
    #[error("database error")]
    Database(#[from] rusqlite::Error),
}

/// TEXT columns store serde unit variants by name, without JSON quotes.
fn stored_name(value: impl Serialize) -> Result<String> {
    match serde_json::to_value(value).map_err(|_| Error::Storage)? {
        serde_json::Value::String(name) => Ok(name),
        _ => Err(Error::Storage),
    }
}

fn stored_variant<T: serde::de::DeserializeOwned>(name: &str) -> Result<T> {
    T::deserialize(serde::de::value::StrDeserializer::<serde::de::value::Error>::new(name))
        .map_err(|_| Error::Storage)
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Target {
    pub home: String,
    pub assistant: String,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub struct Version {
    pub run: i64,
    pub id: String,
    pub bytes: usize,
    pub digest: String,
}

/// Refers to a specific earlier delivery, never a client-provided path.
#[derive(Clone, Debug)]
pub struct Submission {
    pub target: Target,
    pub request: String,
    pub text: String,
    pub base: Option<Version>,
}

/// A forwarding channel has no run identifier, polling right or transcript.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum Receipt {
    Accepted,
    Admitted { run: i64 },
}

// The discriminants are stable SQLite values, not UI strings.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[repr(i64)]
pub enum Phase {
    Accepted = 1,
    Requesting = 2,
    AwaitingApproval = 3,
    Writing = 4,
    Delivered = 5,
    Rejected = 6,
    Stopped = 7,
    Interrupted = 8,
    Unconfirmed = 9,
    Stopping = 10,
    Changed = 11,
    Answered = 12,
    Failed = 13,
    Removed = 14,
    Suspended = 15,
    /// Private edit committed, waiting for the host's foreground grant.
    Prepared = 16,
    /// Completed a manual compression, with no new conversation message.
    Compacted = 17,
    /// No earlier material, or the summary would not reduce input.
    Unchanged = 18,
}

impl Phase {
    pub fn running(self) -> bool {
        matches!(
            self,
            Self::Accepted
                | Self::Requesting
                | Self::Stopping
                | Self::Writing
                | Self::AwaitingApproval
        )
    }
}

impl rusqlite::types::ToSql for Phase {
    fn to_sql(&self) -> rusqlite::Result<rusqlite::types::ToSqlOutput<'_>> {
        Ok((*self as i64).into())
    }
}

impl rusqlite::types::FromSql for Phase {
    fn column_result(value: rusqlite::types::ValueRef<'_>) -> rusqlite::types::FromSqlResult<Self> {
        use Phase::*;
        let raw = value.as_i64()?;
        [
            Accepted,
            Requesting,
            AwaitingApproval,
            Writing,
            Delivered,
            Rejected,
            Stopped,
            Interrupted,
            Unconfirmed,
            Stopping,
            Changed,
            Answered,
            Failed,
            Removed,
            Suspended,
            Prepared,
            Compacted,
            Unchanged,
        ]
        .into_iter()
        .find(|phase| *phase as i64 == raw)
        .ok_or(rusqlite::types::FromSqlError::OutOfRange(raw))
    }
}

impl Phase {
    const OCCUPYING: [Self; 8] = [
        Self::Prepared,
        Self::Accepted,
        Self::Requesting,
        Self::AwaitingApproval,
        Self::Writing,
        Self::Stopping,
        Self::Unconfirmed,
        Self::Suspended,
    ];

    fn occupies_slot(self) -> bool {
        Self::OCCUPYING.contains(&self)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Ticket {
    pub run: i64,
    pub revision: String,
}

#[derive(Clone, Debug)]
pub struct Preview {
    pub ticket: Ticket,
    pub document: String,
    pub source_digest: String,
    pub(crate) issued_through: i64,
}

#[derive(Debug, Clone)]
pub struct Status {
    pub run: i64,
    pub phase: Phase,
    pub origin: i64,
    pub forwarded: bool,
    pub question: String,
    pub operation: Option<String>,
    pub model_receipt: Option<String>,
    pub preview: Option<Preview>,
    pub delivery: Option<Version>,
    pub service: Option<String>,
    pub model: Option<String>,
    pub usage: Option<chat::TurnUsage>,
    pub over_budget: bool,
}

fn random<const N: usize>() -> Result<[u8; N]> {
    let mut bytes = [0; N];
    getrandom::fill(&mut bytes).map_err(|_| Error::Random)?;
    Ok(bytes)
}

fn unique() -> Result<String> {
    Ok(format!("{:032x}", u128::from_be_bytes(random()?)))
}

fn digest(data: &[u8]) -> String {
    hex_digest(&Sha256::digest(data))
}

fn hex_digest(bytes: &[u8]) -> String {
    use std::fmt::Write;
    let mut hex = String::with_capacity(64);
    for byte in bytes {
        write!(hex, "{byte:02x}").expect("String writes are infallible");
    }
    hex
}
