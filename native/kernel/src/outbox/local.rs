//! An Android composer releases its draft before admission. Once the
//! foreground host is ready, it can post only the stored message it saw.
use super::{Delivery, Event, find, store, transition, work_address};
use crate::{
    Credential, Error, Grant, Home, Receipt, Result, Submission, Target, channels, chat, work,
};
use rusqlite::{Connection, OptionalExtension};
use serde::Deserialize;

#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Post {
    address: String,
    attempt: Attempt,
    to: Destination,
}

impl Post {
    pub fn private(&self) -> bool {
        matches!(self.to, Destination::Private { .. })
    }
}

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Attempt {
    New { letter: Letter },
    Retry { id: String, revision: i64 },
}

/// Either outcome means the device has durably accepted the user's text.
/// An error before this point leaves the editor in charge of it.
pub enum Posting {
    Admitted(i64),
    Undelivered(Error),
}

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
enum Destination {
    Private {
        history: i64,
        policy: i64,
        compaction: chat::CompactionChoice,
    },
    Work {
        thread: i64,
        expected: i64,
        policy: i64,
        compaction: chat::CompactionChoice,
    },
    During {
        run: i64,
        thread: Option<i64>,
        token: String,
    },
}

/// A fresh local send has only owner content and the choices shown on screen.
/// A retry never receives another copy of these facts from the phone.
#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Letter {
    message: UserMessage,
    revision: i64,
    model: String,
    mode: channels::ApprovalMode,
    during: Option<String>,
    later: bool,
}

#[derive(Clone, serde::Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UserMessage {
    id: String,
    content: String,
    attachments: Vec<chat::Attachment>,
    created_at: i64,
}

#[derive(serde::Serialize)]
pub struct PendingLetter {
    position: i64,
    revision: i64,
    state: PendingState,
    letter: Letter,
}

#[derive(serde::Serialize)]
#[serde(rename_all = "snake_case")]
pub enum PendingState {
    Checking,
    Failed,
}

impl TryFrom<super::Outgoing> for PendingLetter {
    type Error = Error;
    fn try_from(row: super::Outgoing) -> Result<Self> {
        let state = match row.state {
            Delivery::Checking => PendingState::Checking,
            Delivery::Failed => PendingState::Failed,
            _ => return Err(Error::Conflict),
        };
        Ok(Self {
            position: row.position,
            revision: row.revision,
            state,
            letter: Letter::stored(&row.packet, &row.id)?,
        })
    }
}

// Only the facts of a new user message enter the device journal. Reading a
// pre-existing row projects these same facts without replacing its display
// fields. RetryAsMessage changes only during/later on the original packet.
#[derive(serde::Serialize, Deserialize)]
struct Packet {
    message: Snapshot,
    revision: i64,
    model: String,
    mode: StoredMode,
    during: Option<String>,
    later: bool,
}

#[derive(serde::Serialize, Deserialize)]
#[serde(rename_all = "UPPERCASE")]
enum StoredMode {
    Ask,
    Auto,
}

#[derive(serde::Serialize, Deserialize)]
enum Author {
    #[serde(rename = "USER")]
    User,
}

#[derive(serde::Serialize, Deserialize)]
struct Snapshot {
    role: Author,
    #[serde(flatten)]
    facts: UserMessage,
}

impl Letter {
    fn packet(&self) -> Result<String> {
        let snapshot = Packet {
            message: Snapshot {
                role: Author::User,
                facts: self.message.clone(),
            },
            revision: self.revision,
            model: self.model.clone(),
            mode: match self.mode {
                channels::ApprovalMode::Ask => StoredMode::Ask,
                channels::ApprovalMode::Automatic => StoredMode::Auto,
            },
            during: self.during.clone(),
            later: self.later,
        };
        serde_json::to_string(&snapshot).map_err(|_| Error::Invalid)
    }

    fn stored(packet: &str, id: &str) -> Result<Self> {
        let packet: Packet = serde_json::from_str(packet).map_err(|_| Error::Content)?;
        if packet.message.facts.id != id {
            return Err(Error::Conflict);
        }
        Ok(Self {
            message: packet.message.facts,
            revision: packet.revision,
            model: packet.model,
            mode: match packet.mode {
                StoredMode::Ask => channels::ApprovalMode::Ask,
                StoredMode::Auto => channels::ApprovalMode::Automatic,
            },
            during: packet.during,
            later: packet.later,
        })
    }
}

fn stage(db: &mut Connection, address: &str, attempt: Attempt) -> Result<Letter> {
    let tx = db.transaction()?;
    let letter = match attempt {
        Attempt::New { letter } => {
            let message = &letter.message;
            if message.attachments.iter().any(|file| !file.valid())
                || (message.content.trim().is_empty() && message.attachments.is_empty())
            {
                return Err(Error::Invalid);
            }
            store(
                &tx,
                address,
                &message.id,
                &letter.packet()?,
                Delivery::Checking,
            )?;
            // Another editor may already have changed the draft. Compare
            // structured attachments, not the order of their JSON keys.
            let raw: Option<String> = tx
                .query_row(
                    "SELECT content FROM drafts WHERE address=?",
                    [address],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(raw) = raw {
                let draft: crate::inbox::Draft =
                    serde_json::from_str(&raw).map_err(|_| Error::Content)?;
                if message.content == draft.text && message.attachments == draft.files {
                    tx.execute("DELETE FROM drafts WHERE address=?", [address])?;
                }
            }
            letter
        }
        Attempt::Retry { id, revision } => {
            let saved = find(&tx, address, &id)?.ok_or(Error::Missing)?;
            let letter = Letter::stored(&saved.packet, &id)?;
            let event = if letter.during.is_some() {
                Event::RetryAsMessage
            } else {
                Event::Retry
            };
            let ready = transition(&tx, address, &id, revision, event)?.ok_or(Error::Stale)?;
            transition(&tx, address, &id, ready.revision, Event::Dispatch)?;
            Letter::stored(&ready.packet, &id)?
        }
    };
    tx.commit()?;
    Ok(letter)
}

impl Home {
    /// Commit the device letter first. Hold the home lock from that commit
    /// through admission so a simultaneous page read cannot declare it lost.
    /// A crash in between is reconciled from the journal, never replayed.
    pub fn post_local(
        &self,
        owner: &Credential,
        target: &Target,
        post: Post,
        installed: &[(&str, i64)],
    ) -> Result<Posting> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let thread = match &post.to {
            Destination::Private { .. } => None,
            Destination::Work { thread, .. } => Some(*thread),
            Destination::During { thread, .. } => *thread,
        };
        if let Some(id) = thread {
            if work_address(id) != post.address
                || !state
                    .db
                    .prepare_cached("SELECT 1 FROM ch_inbox WHERE thread=? AND assistant=?")?
                    .exists(rusqlite::params![id, target.assistant])?
            {
                return Err(Error::Stale);
            }
        } else if post.address != target.assistant {
            return Err(Error::Stale);
        }
        let letter = stage(state.device(self)?, &post.address, post.attempt)?;
        Ok(
            match self.deliver(&mut state, owner, target, post.to, letter, installed) {
                Ok(run) => Posting::Admitted(run),
                Err(error) => Posting::Undelivered(error),
            },
        )
    }

    fn deliver(
        &self,
        state: &mut crate::home::Inner,
        owner: &Credential,
        target: &Target,
        to: Destination,
        letter: Letter,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        let message = letter.message;
        match &to {
            Destination::During { run, thread, .. }
                if letter.during == Some(run.to_string())
                    && channels::work_thread(&state.db, *run)? == *thread => {}
            Destination::Private { .. } | Destination::Work { .. }
                if letter.during.is_none() && !letter.later => {}
            _ => return Err(Error::Stale),
        }
        let selected = chat::selection(&state.db, &target.assistant)?.ok_or(Error::Missing)?;
        if !selected.model.vision && message.attachments.iter().any(|a| a.is_image()) {
            return Err(Error::Denied);
        }
        let mode = channels::approval_mode(&state.db, &target.assistant)?;
        if selected.revision != letter.revision
            || letter.mode != mode
            || !selected.model.record.is_some_and(|r| r.id == letter.model)
        {
            return Err(Error::Stale);
        }
        let request = message.id;
        let text = message.content;
        let selection = letter.revision;
        match to {
            Destination::Private {
                history,
                policy,
                compaction,
            } => {
                let input = Submission {
                    target: target.clone(),
                    request,
                    text,
                    base: None,
                };
                let seen = chat::Seen {
                    history,
                    policy,
                    selection,
                    compaction: Some(compaction),
                };
                match self.submit_locked(
                    state,
                    owner,
                    &input,
                    Some(installed),
                    work::Entry::Local(&message.attachments),
                    Some(seen),
                )? {
                    Receipt::Admitted { run } => Ok(run),
                    Receipt::Accepted => Err(Error::Denied),
                }
            }
            Destination::Work {
                thread,
                expected,
                policy,
                compaction,
            } => {
                let input = channels::WorkSubmission {
                    id: thread,
                    expected,
                    selection,
                    policy,
                    request,
                    text,
                    compaction,
                };
                self.continue_work_locked(
                    state,
                    owner,
                    target,
                    &input,
                    installed,
                    chat::attachments::InputFiles::Device(&message.attachments),
                )
            }
            Destination::During { run, token, .. } => {
                let input = chat::Input {
                    request,
                    text,
                    later: letter.later,
                };
                self.offer_locked(
                    state,
                    owner,
                    target,
                    run,
                    &token,
                    chat::input::Offer {
                        input,
                        files: message.attachments,
                    },
                )?;
                Ok(run)
            }
        }
    }
}
