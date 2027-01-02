//! Latest excerpts and local reading marks. Opening Messages must not expand
//! an entire turn, a tool trace, or a list of historical attachments.
use crate::{Credential, Error, Grant, Home, Phase, Result, home::Inner};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};

#[derive(Serialize)]
pub struct Entry {
    pub address: String,
    pub name: String,
    history_epoch: i64,
    pub room: Option<i64>,
    members: i64,
    pub run: Option<i64>,
    pub phase: Option<Phase>,
    pub active: bool,
    pub attention: bool,
    automatic: bool,
    pub muted: bool,
    pub pinned: bool,
    pub hidden: bool,
    pub unread: bool,
    stamp: i64,
    at: i64,
    excerpt: String,
    draft: Option<String>,
    #[serde(skip)]
    position: i64,
}

#[derive(serde::Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum Change {
    Pin { value: bool },
    Mute { value: bool },
    Hide { stamp: Option<i64> },
    Read { stamp: i64 },
    Viewed { stamp: i64 },
    Move { up: bool },
}

/// The latest question and its final answer are distinct reading positions.
/// A manual compression never becomes a visible message.
pub(crate) fn stamp(seq: i64, run: Option<i64>, phase: Option<Phase>) -> i64 {
    run.map_or(seq, |id| id * 2 + i64::from(phase == Some(Phase::Answered)))
}

fn rows(home: &Home, state: &mut Inner) -> Result<Vec<Entry>> {
    let mut rows = {
        let mut query = state.db.prepare_cached(
            "SELECT a.id,a.name,NULL,0,r.id,r.phase,
               coalesce(ans.created_ms,q.created_ms,0),coalesce(q.seq,0),
               substr(coalesce(ans.text,q.content,''),1,180),coalesce(m.automatic,0),a.history_epoch
             FROM active_contacts a
             LEFT JOIN ch_modes m ON m.assistant=a.id
             LEFT JOIN messages q ON q.seq=(
                SELECT position FROM private_page WHERE owner=a.id ORDER BY position DESC LIMIT 1)
             LEFT JOIN runs r ON r.id=q.run
             LEFT JOIN chat_answers ans ON ans.run=q.run
             UNION ALL
             SELECT 'group:'||g.id,g.title,g.id,
                (SELECT count(*) FROM ch_members WHERE room=g.id),NULL,NULL,
                coalesce(p.created_ms,0),coalesce(p.id,0),substr(coalesce(p.body,''),1,180),0,0
             FROM ch_groups g LEFT JOIN ch_posts p ON p.id=(
                SELECT id FROM ch_posts WHERE room=g.id AND NOT profile ORDER BY id DESC LIMIT 1)",
        )?;
        query
            .query_map([], |r| {
                let run: Option<i64> = r.get(4)?;
                let phase = r.get(5)?;
                let seq: i64 = r.get(7)?;
                Ok(Entry {
                    address: r.get(0)?,
                    name: r.get(1)?,
                    history_epoch: r.get(10)?,
                    room: r.get(2)?,
                    members: r.get(3)?,
                    run,
                    phase,
                    active: phase.is_some_and(Phase::running),
                    attention: phase == Some(Phase::AwaitingApproval),
                    automatic: r.get(9)?,
                    pinned: false,
                    muted: false,
                    hidden: false,
                    unread: false,
                    stamp: stamp(seq, run, phase),
                    at: r.get(6)?,
                    excerpt: r.get(8)?,
                    draft: None,
                    position: i64::MAX,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?
    };
    let db = state.device(home)?;
    let mut settings = db.prepare_cached(
        "SELECT pinned,muted,hidden,seen,position FROM chat_display WHERE address=?",
    )?;
    let mut draft = db.prepare_cached(
        "SELECT substr(json_extract(content,'$.text'),1,180) FROM drafts WHERE address=?",
    )?;
    for row in &mut rows {
        row.draft = draft.query_row([&row.address], |r| r.get(0)).optional()?;
        let mut read = 0;
        if let Some((pinned, muted, hidden, seen, position)) = settings
            .query_row([&row.address], |r| {
                Ok((
                    r.get(0)?,
                    r.get(1)?,
                    r.get::<_, Option<i64>>(2)?,
                    r.get(3)?,
                    r.get::<_, Option<i64>>(4)?,
                ))
            })
            .optional()?
        {
            row.pinned = pinned;
            row.muted = muted;
            row.hidden = hidden == Some(row.stamp) && row.draft.is_none() && !row.attention;
            read = seen;
            row.position = position.unwrap_or(i64::MAX);
        }
        row.unread = row.stamp != 0 && read != row.stamp;
    }
    rows.sort_by(|a, b| {
        a.position
            .cmp(&b.position)
            .then_with(|| a.address.cmp(&b.address))
    });
    Ok(rows)
}

#[derive(Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Draft {
    pub text: String,
    pub files: Vec<crate::chat::Attachment>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub group: Option<GroupDraft>,
}

#[derive(Deserialize, Serialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct GroupDraft {
    pub request: String,
    pub mentions: Vec<String>,
    pub everyone: bool,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub struct GroupDraftEdit {
    pub text: String,
    pub files: Vec<crate::chat::Attachment>,
    pub mentions: Vec<String>,
    pub everyone: bool,
}

impl GroupDraft {
    fn fresh(mentions: Vec<String>, everyone: bool) -> Result<Self> {
        Ok(Self {
            request: crate::unique()?,
            mentions,
            everyone,
        })
    }
}

impl Draft {
    pub(crate) fn renew_group_request(&mut self) -> Result<()> {
        let (mentions, everyone) = self.group.take()
            .map(|group| (group.mentions, group.everyone))
            .unwrap_or_default();
        self.group = Some(GroupDraft::fresh(mentions, everyone)?);
        Ok(())
    }
}

fn load_draft(db: &rusqlite::Connection, address: &str) -> Result<Option<Draft>> {
    let content: Option<String> = db
        .query_row(
            "SELECT content FROM drafts WHERE address=?",
            [address],
            |r| r.get(0),
        )
        .optional()?;
    content
        .map(|s| serde_json::from_str(&s).map_err(|_| Error::Content))
        .transpose()
}

impl Home {
    pub fn save_group_draft(
        &self,
        owner: &Credential,
        address: &str,
        prior: Option<Draft>,
        edit: GroupDraftEdit,
    ) -> Result<Option<Draft>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if !state.db.prepare_cached("SELECT 1 FROM ch_groups WHERE 'group:'||id=?")?.exists([address])? {
            return Err(Error::Missing);
        }
        let db = state.device(self)?;
        let current = load_draft(db, address)?;
        if let Some(old) = &current
            && let Some(group) = &old.group
            && old.text == edit.text
            && old.files == edit.files
            && group.mentions == edit.mentions
            && group.everyone == edit.everyone
        {
            return Ok(current);
        }
        if current != prior {
            return Err(Error::Stale);
        }
        let draft = Draft {
            text: edit.text,
            files: edit.files,
            group: Some(GroupDraft::fresh(edit.mentions, edit.everyone)?),
        };
        self.store_draft(db, address, draft)
    }

    pub fn draft(
        &self,
        owner: &Credential,
        address: &str,
        edit: Option<Draft>,
    ) -> Result<Option<Draft>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if address.is_empty() || address.len() > 512 || address.contains(char::is_control) {
            return Err(Error::Invalid);
        }
        crate::device::check_address(&state.db, address)?;
        let db = state.device(self)?;
        let Some(draft) = edit else {
            return load_draft(db, address);
        };
        if address.starts_with("group:") || draft.group.is_some() {
            return Err(Error::Invalid);
        }
        self.store_draft(db, address, draft)?;
        Ok(None)
    }

    fn store_draft(
        &self,
        db: &rusqlite::Connection,
        address: &str,
        draft: Draft,
    ) -> Result<Option<Draft>> {
        if draft.files.iter().any(|file| !file.valid()) {
            return Err(Error::Invalid);
        }
        let old = crate::device::staged(db, address, Some(""), true)?;
        let empty = draft.text.is_empty()
            && draft.files.is_empty()
            && !draft.group.as_ref().is_some_and(|g| g.everyone || !g.mentions.is_empty());
        if empty {
            db.execute("DELETE FROM drafts WHERE address=?", [address])?;
        } else {
            let content = serde_json::to_string(&draft).map_err(|_| Error::Invalid)?;
            db.execute("INSERT INTO drafts VALUES(?,?) ON CONFLICT(address) DO UPDATE SET content=excluded.content",params![address,content])?;
        }
        crate::device::release(self, db, old)?;
        Ok((!empty).then_some(draft))
    }

    pub fn inbox(&self, owner: &Credential) -> Result<Vec<Entry>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        rows(self, &mut state)
    }

    pub fn display(&self, owner: &Credential, address: &str, change: Change) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut entries = rows(self, &mut state)?;
        let current = entries
            .iter()
            .find(|r| r.address == address)
            .ok_or(Error::Missing)?;
        // A late frame is an observation, not a request to clear a newer badge.
        if let Change::Viewed { stamp } = change
            && (stamp == 0 || stamp != current.stamp || !current.unread)
        {
            return Ok(());
        }
        let tx = state.device(self)?.transaction()?;
        tx.execute(
            "INSERT OR IGNORE INTO chat_display(address) VALUES(?)",
            [address],
        )?;
        match change {
            Change::Pin { value } => {
                tx.execute(
                    "UPDATE chat_display SET pinned=?,hidden=NULL WHERE address=?",
                    params![value, address],
                )?;
            }
            Change::Mute { value } => {
                tx.execute(
                    "UPDATE chat_display SET muted=? WHERE address=?",
                    params![value, address],
                )?;
            }
            Change::Read { stamp } | Change::Viewed { stamp } => {
                if stamp != 0 && stamp != current.stamp {
                    return Err(Error::Stale);
                }
                tx.execute(
                    "UPDATE chat_display SET seen=? WHERE address=?",
                    params![stamp, address],
                )?;
            }
            Change::Hide { stamp } => {
                if stamp.is_some_and(|s| s != current.stamp) {
                    return Err(Error::Stale);
                }
                tx.execute(
                    "UPDATE chat_display SET hidden=? WHERE address=?",
                    params![stamp, address],
                )?;
            }
            Change::Move { up } => {
                entries.retain(|r| r.room.is_none());
                let i = entries
                    .iter()
                    .position(|r| r.address == address)
                    .ok_or(Error::Missing)?;
                let j = if up { i.checked_sub(1) } else { Some(i + 1) }
                    .filter(|n| *n < entries.len())
                    .ok_or(Error::Stale)?;
                entries.swap(i, j);
                for (position, r) in entries.iter().enumerate() {
                    tx.execute("INSERT INTO chat_display(address,position) VALUES(?,?) ON CONFLICT(address) DO UPDATE SET position=excluded.position",params![r.address,position as i64])?;
                }
            }
        }
        tx.commit()?;
        Ok(())
    }
}
