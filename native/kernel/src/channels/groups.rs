use super::*;
use crate::chat::attachments::{self, Attachment};
use serde_json::json;
use std::collections::BTreeSet;

mod rounds;
pub use rounds::{GroupActivity, MemberActivity};
mod context;
pub use context::{GroupMeterDraft, GroupStamp};
pub(crate) use context::{checkpoint_marker, history, save_checkpoint};

/// Owner-only contact snapshot. Never a routing key, member or invitation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct FormerMember {
    pub id: String,
    pub name: String,
    pub device: String,
    pub server: String,
    pub assistant: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct Group {
    pub home: String,
    pub id: i64,
    pub revision: i64,
    pub title: String,
    pub announcement: String,
    pub members: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub former: Vec<FormerMember>,
    pub moderated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct GroupSnapshotMember {
    pub id: String,
    pub name: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct GroupSnapshot {
    pub members: Vec<GroupSnapshotMember>,
    pub title: String,
    pub announcement: String,
}

/// Only the approved text and author travel between paired rooms.
#[derive(Serialize, serde::Deserialize)]
pub struct PublicPost {
    pub id: i64,
    pub name: Option<String>,
    pub body: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, serde::Deserialize)]
pub struct GroupPost {
    pub id: i64,
    pub at: i64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub roster: Option<GroupSnapshot>,
    pub has_parts: bool,
    pub author: Option<String>,
    pub author_name: Option<String>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub mirrored: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub former: Vec<FormerMember>,
    pub profile: bool,
    pub body: String,
    pub mentions: Vec<String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub unavailable: Vec<String>,
    pub reply_to: Option<i64>,
    pub delivery_run: Option<i64>,
    pub released_run: Option<i64>,
    pub profile_snapshot: Option<GroupSnapshot>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub files: Vec<Attachment>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MemberWork {
    pub run: i64,
    pub phase: Phase,
    pub notes: Vec<String>,
    pub answer: Option<String>,
    pub publication: Option<i64>,
    pub rejected: bool,
}

#[derive(serde::Deserialize, serde::Serialize)]
#[serde(deny_unknown_fields)]
pub struct GroupInput {
    pub request: String,
    pub body: String,
    pub mentions: Vec<Target>,
    pub files: Vec<Attachment>,
}

fn load(db: &Connection, home: &str, room: i64) -> Result<Group> {
    let (revision, title, moderated, announcement) = db
        .query_row(
            "SELECT revision,title,moderated,announcement FROM ch_groups WHERE id=?",
            [room],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    let members = db
        .prepare("SELECT assistant FROM ch_members WHERE room=? ORDER BY assistant")?
        .query_map([room], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    let former = db
        .prepare_cached(
            "SELECT h.members FROM ch_posts p JOIN chat_group_history h ON h.post=p.id
         WHERE p.room=? AND p.profile=1 ORDER BY p.revision DESC LIMIT 1",
        )?
        .query_row([room], |row| row.get::<_, String>(0))
        .optional()?
        .as_deref()
        .map(decode)
        .transpose()?
        .unwrap_or_default();
    Ok(Group {
        home: home.into(),
        id: room,
        revision,
        title,
        announcement,
        members,
        former,
        moderated,
    })
}

fn current(db: &Connection, home: &str, group: &Group) -> Result<()> {
    if group.home != home {
        return Err(Error::Denied);
    }
    if load(db, home, group.id)? != *group {
        return Err(Error::Stale);
    }
    Ok(())
}

fn members(home: &Home, db: &Connection, input: &[Target]) -> Result<Vec<String>> {
    let mut ids = BTreeSet::new();
    for target in input {
        home.check_target(db, target)?;
        if !ids.insert(target.assistant.clone()) {
            return Err(Error::Invalid);
        }
    }
    Ok(ids.into_iter().collect())
}

fn check_mentions(db: &Connection, room: i64, author: Option<&str>, ids: &[String]) -> Result<()> {
    for id in ids {
        if Some(id.as_str()) == author
            || !db
                .prepare("SELECT 1 FROM ch_members WHERE room=? AND assistant=?")?
                .exists(params![room, id])?
        {
            return Err(Error::Denied);
        }
    }
    Ok(())
}

fn stop_rounds(db: &Connection, room: i64) -> Result<()> {
    db.execute("UPDATE ch_posts SET closed=1 WHERE room=?", [room])?;
    db.execute(
        "UPDATE ch_group_work SET decision='expired' WHERE decision IS NULL
        AND trigger_post IN (SELECT id FROM ch_posts WHERE room=?)",
        [room],
    )?;
    db.execute(
        "UPDATE runs SET phase=CASE WHEN phase=?1 THEN ?2 ELSE ?3 END
        WHERE phase IN (?1,?4) AND id IN (SELECT w.run FROM ch_group_work w
        JOIN ch_posts p ON p.id=w.trigger_post WHERE p.room=?5)",
        params![
            Phase::Requesting,
            Phase::Stopping,
            Phase::Stopped,
            Phase::Accepted,
            room
        ],
    )?;
    Ok(())
}

pub(crate) fn leave_all(db: &Connection, home: &str, who: &str) -> Result<()> {
    let rooms = db
        .prepare("SELECT room FROM ch_members WHERE assistant=?")?
        .query_map([who], |r| r.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    for room in rooms {
        // Removing a contact must not interrupt somebody else's reply.
        if !rounds::active(db, room)?.is_empty() || rounds::next(db, room)?.is_some() {
            return Err(Error::Busy);
        }
        stop_rounds(db, room)?;
        db.execute(
            "DELETE FROM ch_members WHERE room=? AND assistant=?",
            params![room, who],
        )?;
        db.execute(
            "UPDATE ch_groups SET revision=revision+1 WHERE id=?",
            [room],
        )?;
        let remaining = load(db, home, room)?.members;
        profile(db, home, room, &remaining)?;
    }
    Ok(())
}

fn profile(db: &Connection, home: &str, room: i64, ids: &[String]) -> Result<Group> {
    let mut names = Vec::new();
    for id in ids {
        let name: String =
            db.query_row("SELECT name FROM assistants WHERE id=?", [id], |r| r.get(0))?;
        names.push(GroupSnapshotMember { id:id.clone(), name });
    }
    let group = load(db, home, room)?;
    db.execute(
        "INSERT INTO ch_posts(room,revision,body,mentions,profile,closed)
        SELECT id,revision,?,'[]',1,1 FROM ch_groups WHERE id=?",
        params![
            json!(GroupSnapshot { members: names, title: group.title, announcement: group.announcement })
                .to_string(),
            room
        ],
    )?;
    let joined = db.last_insert_rowid();
    for id in ids {
        db.execute(
            "INSERT INTO ch_members(room,assistant,joined) VALUES(?,?,?)
            ON CONFLICT(room,assistant) DO NOTHING",
            params![room, id, joined],
        )?;
    }
    load(db, home, room)
}

const POST_FIELDS: &str = "p.id,p.author,p.author_name,p.body,p.mentions,p.reply_to,p.profile,
        (SELECT run FROM ch_group_work WHERE publication=p.id), p.created_ms,
        (SELECT a.body FROM ch_posts a WHERE a.room=p.room AND a.revision=p.revision AND a.profile=1 AND p.mentions<>'[]' LIMIT 1),
        EXISTS(SELECT 1 FROM ch_group_work w JOIN res_parts x ON x.run=w.run WHERE w.publication=p.id),
        CASE WHEN p.author IS NOT NULL AND p.anchor IS NOT NULL AND p.mentions<>'[]' THEN
          (SELECT json_group_array(j.value) FROM json_each(p.mentions) j WHERE NOT EXISTS(
            SELECT 1 FROM ch_group_work w WHERE w.trigger_post=p.id AND w.assistant=j.value AND w.reply_to IS NOT NULL))
          ELSE '[]' END,coalesce(p.request,'') LIKE 'bridge:%',
        CASE WHEN p.profile=1 OR p.author IS NOT NULL OR p.mentions<>'[]' THEN
          (SELECT h.members FROM ch_posts a JOIN chat_group_history h ON h.post=a.id
           WHERE a.room=p.room AND a.revision=p.revision AND a.profile=1 LIMIT 1)
        END";

fn posts(db: &Connection, room: i64, start: i64, end: i64) -> Result<Vec<GroupPost>> {
    let mut statement = db.prepare_cached(&format!(
        "SELECT {POST_FIELDS} FROM ch_posts p WHERE p.room=? AND p.id BETWEEN ? AND ? ORDER BY p.id"
    ))?;
    read_posts(db, statement.query(params![room, start, end])?)
}

fn read_posts(db: &Connection, mut rows: rusqlite::Rows<'_>) -> Result<Vec<GroupPost>> {
    let mut result = Vec::new();
    while let Some(row) = rows.next()? {
        let profile = row.get::<_, bool>(6)?;
        let body = row.get::<_, String>(3)?;
        let profile_snapshot = profile.then(|| decode(&body)).transpose()?;
        let delivery_run = row.get::<_, Option<i64>>(7)?;
        let has_parts = row.get::<_, bool>(10)?;
        result.push(GroupPost {
            id: row.get(0)?,
            author: row.get(1)?,
            author_name: row.get(2)?,
            body,
            mentions: decode(&row.get::<_, String>(4)?)?,
            reply_to: row.get(5)?,
            profile,
            delivery_run,
            released_run: delivery_run.filter(|_| has_parts),
            profile_snapshot,
            at: row.get(8)?,
            roster: row
                .get::<_, Option<String>>(9)?
                .as_deref()
                .map(decode)
                .transpose()?,
            has_parts,
            unavailable: decode(&row.get::<_, String>(11)?)?,
            mirrored: row.get(12)?,
            former: row
                .get::<_, Option<String>>(13)?
                .as_deref()
                .map(decode)
                .transpose()?
                .unwrap_or_default(),
            files: attachments::list_at(db, None, None, Some(row.get(0)?))?,
        });
    }
    Ok(result)
}

impl Home {
    /// Only published text on this roster. Mirrored posts never re-enter
    /// the outbound feed; member notes and unapproved replies are private.
    pub fn public_feed(
        &self,
        owner: &Credential,
        group: &Group,
        after: i64,
    ) -> Result<Vec<PublicPost>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        current(db, &self.id, group)?;
        let mut stmt = db.prepare(
            "SELECT id,author_name,body FROM ch_posts WHERE room=? AND revision=?
             AND id>? AND profile=0 AND body<>'' AND coalesce(request,'') NOT LIKE 'bridge:%'
             ORDER BY id LIMIT 8",
        )?;
        Ok(stmt.query_map(params![group.id,group.revision,after], |row| Ok(PublicPost {
            id: row.get(0)?, name: row.get(1)?, body: row.get(2)?,
        }))?.collect::<rusqlite::Result<_>>()?)
    }

    pub fn post_receipt(&self, owner: &Credential, room: i64, request: &str) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        state
            .db
            .query_row(
                "SELECT id FROM ch_posts WHERE room=? AND request=?",
                params![room, request],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(Error::Missing)
    }

    pub fn create_group(
        &self,
        owner: &Credential,
        title: &str,
        roster: &[Target],
        moderated: bool,
    ) -> Result<Group> {
        self.edit_group(owner, None, title, "", roster, moderated)
    }

    pub fn group(&self, owner: &Credential, room: i64) -> Result<Group> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        load(&state.db, &self.id, room)
    }

    /// Groups after `after`, in creation order, for the owner's group list.
    pub fn groups(&self, owner: &Credential, after: i64, limit: usize) -> Result<Vec<Group>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        if !(1..=256).contains(&limit) {
            return Err(Error::Invalid);
        }
        let ids = db
            .prepare("SELECT id FROM ch_groups WHERE id>? ORDER BY id LIMIT ?")?
            .query_map(params![after, limit as i64], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<i64>>>()?;
        ids.into_iter().map(|id| load(db, &self.id, id)).collect()
    }

    pub fn update_group(
        &self,
        owner: &Credential,
        previous: &Group,
        title: &str,
        roster: &[Target],
        moderated: bool,
    ) -> Result<Group> {
        self.edit_group(
            owner,
            Some(previous),
            title,
            &previous.announcement,
            roster,
            moderated,
        )
    }

    pub fn edit_group(
        &self,
        owner: &Credential,
        previous: Option<&Group>,
        title: &str,
        announcement: &str,
        roster: &[Target],
        moderated: bool,
    ) -> Result<Group> {
        self.save_group(
            owner,
            previous,
            (title, announcement),
            roster,
            moderated,
            None,
        )
    }

    /// An owner may have lost the acknowledgement of a new paired room.
    /// Keep the receipt on its original roster post so removing the room
    /// also removes the receipt. Never reconnect a different roster.
    pub fn paired_group(
        &self,
        owner: &Credential,
        request: &str,
        title: &str,
        announcement: &str,
        roster: &[Target],
    ) -> Result<Group> {
        if request.len() != 64 || !request.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err(Error::Invalid);
        }
        self.save_group(
            owner,
            None,
            (title, announcement),
            roster,
            false,
            Some(&format!("paired:{request}")),
        )
    }

    fn save_group(
        &self,
        owner: &Credential,
        previous: Option<&Group>,
        (title, announcement): (&str, &str),
        roster: &[Target],
        moderated: bool,
        receipt: Option<&str>,
    ) -> Result<Group> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        // A paired phone-side journal can have only VPS members. Do not
        // invent a local assistant or grant it visibility just to open it.
        if !valid(title, 512)
            || (roster.is_empty()
                && receipt.is_none()
                && !previous.is_some_and(|g| g.members.is_empty()))
            || announcement.len() > 65536
        {
            return Err(Error::Invalid);
        }
        let ids = members(self, &tx, roster)?;
        let Some(previous) = previous else {
            if let Some(request) = receipt
                && let Some(room) = tx
                    .query_row(
                        "SELECT room FROM ch_posts WHERE profile=1 AND request=?",
                        [request],
                        |r| r.get(0),
                    )
                    .optional()?
            {
                let existing = load(&tx, &self.id, room)?;
                if existing.revision != 1
                    || existing.title != title
                    || existing.announcement != announcement
                    || existing.members != ids
                    || existing.moderated != moderated
                {
                    return Err(Error::Stale);
                }
                return Ok(existing);
            }
            tx.execute(
                "INSERT INTO ch_groups(revision,title,moderated,announcement) VALUES(1,?,?,?)",
                params![title, moderated, announcement],
            )?;
            let group = profile(&tx, &self.id, tx.last_insert_rowid(), &ids)?;
            if let Some(request) = receipt {
                tx.execute(
                    "UPDATE ch_posts SET request=? WHERE room=? AND profile=1 AND revision=1",
                    params![request, group.id],
                )?;
            }
            tx.commit()?;
            return Ok(group);
        };
        current(&tx, &self.id, previous)?;
        if previous.title == title
            && previous.members == ids
            && previous.moderated == moderated
            && previous.announcement == announcement
        {
            return Ok(previous.clone());
        }
        let room = previous.id;
        stop_rounds(&tx, room)?;
        for old in previous.members.iter().filter(|id| !ids.contains(id)) {
            tx.execute(
                "DELETE FROM ch_members WHERE room=? AND assistant=?",
                params![room, old],
            )?;
        }
        tx.execute(
            "UPDATE ch_groups SET revision=revision+1,title=?,moderated=?,announcement=? WHERE id=?",
            params![title, moderated, announcement,room],
        )?;
        let group = profile(&tx, &self.id, room, &ids)?;
        tx.commit()?;
        Ok(group)
    }

    /// A post never invokes a model. Only an explicit, typed mention may be claimed.
    pub fn post_to_group(
        &self,
        owner: &Credential,
        group: &Group,
        request: &str,
        body: &str,
        mentions: &[Target],
    ) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, group)?;
        let input = GroupInput {
            request: request.into(),
            body: body.into(),
            mentions: mentions.to_vec(),
            files: vec![],
        };
        let (id, _) = self.store_post(&tx, group, &input)?;
        tx.commit()?;
        Ok(id)
    }
    fn store_post(
        &self,
        tx: &Connection,
        group: &Group,
        input: &GroupInput,
    ) -> Result<(i64, bool)> {
        let GroupInput {
            request,
            body,
            mentions,
            files,
        } = input;
        if !valid(request, 128)
            || body.len() > 65536
            || (body.trim().is_empty() && files.is_empty() && mentions.is_empty())
        {
            return Err(Error::Invalid);
        }
        let ids = members(self, tx, mentions)?;
        check_mentions(tx, group.id, None, &ids)?;
        let recipients = encode(&ids)?;
        if let Some((id, same)) = tx
            .query_row(
                "SELECT id,body=? AND mentions=? AND revision=?
            FROM ch_posts WHERE room=? AND request=?",
                params![body, recipients, group.revision, group.id, request],
                |r| Ok((r.get(0)?, r.get::<_, bool>(1)?)),
            )
            .optional()?
        {
            return if same && attachments::list_at(tx, None, None, Some(id))? == *files {
                Ok((id, false))
            } else {
                Err(Error::Conflict)
            };
        }
        tx.execute(
            "INSERT INTO ch_posts(room,revision,request,body,mentions) VALUES(?,?,?,?,?)",
            params![group.id, group.revision, request, body, recipients],
        )?;
        let id = tx.last_insert_rowid();
        attachments::store_at(self, tx, None, None, Some(id), files)?;
        Ok((id, true))
    }

    pub fn group_posts(&self, owner: &Credential, group: &Group) -> Result<Vec<GroupPost>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        current(&state.db, &self.id, group)?;
        posts(&state.db, group.id, 0, i64::MAX)
    }

    /// Only the owner sees the full public journal. Members build their own
    /// context from the join boundary and the frozen mention, never this view.
    pub fn group_page(
        &self,
        owner: &Credential,
        group: &Group,
        before: Option<i64>,
        search: &str,
        limit: usize,
    ) -> Result<Vec<GroupPost>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        current(db, &self.id, group)?;
        if !(1..=64).contains(&limit) {
            return Err(Error::Invalid);
        }
        let end = before.unwrap_or(i64::MAX);
        let mut page = if search.is_empty() {
            let mut stmt = db.prepare_cached(&format!(
                "SELECT {POST_FIELDS} FROM ch_posts p WHERE p.room=? AND p.id<? ORDER BY p.id DESC LIMIT ?"))?;
            read_posts(db, stmt.query(params![group.id, end, limit as i64])?)?
        } else {
            let mut stmt = db.prepare_cached(&format!(
                "SELECT {POST_FIELDS} FROM group_fts CROSS JOIN ch_posts p ON p.id=group_fts.rowid
                 WHERE group_fts MATCH ('scope : ' || hex(?1) || ' AND ' || ?4)
                 AND group_fts.rowid<?2 AND p.room=?1 AND p.profile=0 AND history_contains(p.body,?5)
                 ORDER BY group_fts.rowid DESC LIMIT ?3"))?;
            read_posts(
                db,
                stmt.query(params![
                    group.id,
                    end,
                    limit as i64,
                    crate::search::literal(search)?,
                    search
                ])?,
            )?
        };
        page.reverse();
        Ok(page)
    }

    pub fn locate_post(
        &self,
        owner: &Credential,
        room: i64,
        id: i64,
        limit: usize,
    ) -> Result<Vec<GroupPost>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        if !(1..=64).contains(&limit) {
            return Err(Error::Invalid);
        }
        let mut stmt = db.prepare_cached(&format!(
            "SELECT {POST_FIELDS} FROM ch_posts p WHERE p.room=?1 AND p.id<=(
                 SELECT max(id) FROM (SELECT id FROM ch_posts WHERE room=?1 AND id>=?2
                 ORDER BY id LIMIT ?3)) ORDER BY p.id DESC LIMIT ?4"
        ))?;
        let mut page = read_posts(
            db,
            stmt.query(params![room, id, limit.div_ceil(2) as i64, limit as i64])?,
        )?;
        if !page.iter().any(|post| post.id == id && !post.profile) {
            return Err(Error::Missing);
        }
        page.reverse();
        Ok(page)
    }

    pub fn group_work(
        &self,
        owner: &Credential,
        group: &Group,
        member: &Target,
    ) -> Result<Vec<MemberWork>> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        current(db, &self.id, group)?;
        self.check_target(db, member)?;
        check_mentions(db, group.id, None, std::slice::from_ref(&member.assistant))?;
        let mut query=db.prepare("SELECT w.run,r.phase,w.notes,coalesce(pub.body,c.answer),w.publication,w.decision IS 'denied'
            FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post
            JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
            JOIN ch_runs c ON c.run=w.run JOIN runs r ON r.id=w.run LEFT JOIN ch_posts pub ON pub.id=w.publication
            WHERE p.room=? AND w.assistant=? ORDER BY w.run")?;
        let mut rows = query.query(params![group.id, member.assistant])?;
        let mut work = Vec::new();
        while let Some(row) = rows.next()? {
            work.push(MemberWork {
                run: row.get(0)?,
                phase: row.get(1)?,
                notes: decode(&row.get::<_, String>(2)?)?,
                answer: row.get(3)?,
                publication: row.get(4)?,
                rejected: row.get(5)?,
            });
        }
        Ok(work)
    }

    /// The foreground composer posts and admits the explicitly selected peers
    /// in the same transaction. An unavailable peer leaves the original draft
    /// untouched. A replay only acknowledges the already committed post.
    pub fn send_group(&self, owner: &Credential, group: &Group, input: &GroupInput) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let choice = crate::chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        current(&tx, &self.id, group)?;
        let (post, fresh) = self.store_post(&tx, group, input)?;
        if fresh {
            for target in &input.mentions {
                self.admit_member(&tx, group, post, target, &choice)?;
            }
        }
        tx.commit()?;
        crate::device::finish_group_draft(self, state.device(self)?, group.id, &input.request)?;
        Ok(post)
    }
    pub fn group_attachment(
        &self,
        owner: &Credential,
        room: i64,
        post: i64,
        id: &str,
        offset: i64,
    ) -> Result<Vec<u8>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        state.db.query_row(
             "SELECT substr(a.bytes,?4+1,65536) FROM chat_attachments a JOIN ch_posts p ON p.id=a.post
              WHERE a.id=?1 AND p.room=?2 AND p.id=?3 AND ?4 BETWEEN 0 AND length(a.bytes)",
              params![id,room,post,offset],|r|r.get(0)).optional()?.ok_or(Error::Missing)
    }

    /// First admission freezes the visible public prefix for *all* peers in this round.
    pub fn claim_mention(
        &self,
        owner: &Credential,
        group: &Group,
        event: i64,
        target: &Target,
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let choice = crate::chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        current(&tx, &self.id, group)?;
        let run = self.admit_member(&tx, group, event, target, &choice)?;
        tx.commit()?;
        Ok(run)
    }
    fn admit_member(
        &self,
        tx: &Connection,
        group: &Group,
        event: i64,
        target: &Target,
        choice: &crate::chat::CompactionChoice,
    ) -> Result<i64> {
        self.check_target(tx, target)?;
        let who = &target.assistant;
        let (mentions, closed): (String, bool) = tx
            .query_row(
                "SELECT p.mentions,p.closed FROM ch_posts p
            JOIN ch_members m ON m.room=p.room AND m.assistant=? AND m.joined<=p.id
            WHERE p.room=? AND p.id=? AND p.revision=? AND p.profile=0 AND p.author IS NOT ?",
                params![who, group.id, event, group.revision, who],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(Error::Denied)?;
        if !decode::<Vec<String>>(&mentions)?.contains(who) {
            return Err(Error::Denied);
        }
        if let Some(run) = tx
            .query_row(
                "SELECT run FROM ch_group_work WHERE trigger_post=? AND assistant=? AND reply_to IS NOT NULL",
                params![event, who],
                |r| r.get(0),
            )
            .optional()?
        {
            return Ok(run);
        }
        if closed {
            return Err(Error::Stale);
        }
        if rounds::blocked(tx, group.id, event)? {
            return Err(Error::Busy);
        }
        tx.execute("UPDATE ch_posts SET anchor=(SELECT max(id) FROM ch_posts WHERE room=?) WHERE id=? AND anchor IS NULL",
            params![group.id,event])?;
        let question = context::question(event, who);
        let run = admit(tx, who, &format!("group:{event}:{who}"), &question)?;
        choice.bind(tx, run)?;
        tx.execute(
            "INSERT INTO ch_group_work(run,trigger_post,assistant,reply_to) VALUES(?,?,?,?)",
            params![run, event, who, event],
        )?;
        Ok(run)
    }

    /// The note belongs to the member journal, never to public search or a peer's history.
    pub fn member_note(&self, owner: &Credential, run: i64, note: &str) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        if !valid(note, 8192) {
            return Err(Error::Invalid);
        }
        draft(&tx, run)?;
        let text: String =
            tx.query_row("SELECT notes FROM ch_group_work WHERE run=?", [run], |r| {
                r.get(0)
            })?;
        let mut notes: Vec<String> = decode(&text)?;
        notes.push(note.into());
        tx.execute(
            "UPDATE ch_group_work SET notes=? WHERE run=?",
            params![encode(&notes)?, run],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn address_group_reply(
        &self,
        owner: &Credential,
        run: i64,
        mentions: &[Target],
        reply_to: i64,
    ) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        draft(&tx, run)?;
        let ids = members(self, &tx, mentions)?;
        address(&tx, run, &ids, reply_to)?;
        tx.commit()?;
        Ok(())
    }

    pub fn stop_group(&self, owner: &Credential, group: &Group) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, group)?;
        stop_rounds(&tx, group.id)?;
        tx.commit()?;
        Ok(())
    }

    pub fn delete_group(&self, owner: &Credential, group: &Group) -> Result<()> {
        self.erase_group(owner, group, true)
    }
    pub fn erase_group(&self, owner: &Credential, group: &Group, delete: bool) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, group)?;
        let runs=tx.prepare("SELECT w.run FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post WHERE p.room=?")?
            .query_map([group.id],|r| r.get(0))?.collect::<rusqlite::Result<Vec<i64>>>()?;
        forget_runs(&tx, &runs)?;
        if delete {
            tx.execute("DELETE FROM ch_groups WHERE id=?", [group.id])?;
        } else {
            tx.execute("DELETE FROM ch_members WHERE room=?", [group.id])?;
            tx.execute("DELETE FROM ch_posts WHERE room=?", [group.id])?;
            tx.execute(
                "UPDATE ch_groups SET revision=revision+1 WHERE id=?",
                [group.id],
            )?;
            profile(&tx, &self.id, group.id, &group.members)?;
        }
        tx.commit()?;
        let address = format!("group:{}", group.id);
        let db = state.device(self)?;
        if !delete {
            // Clearing the journal leaves the unsent editor and its files alone.
            db.execute(
                "UPDATE chat_display SET hidden=NULL,seen=0 WHERE address=?",
                [&address],
            )?;
            return Ok(());
        }
        let tx = db.transaction()?;
        let staged = crate::device::staged(&tx, &address, None, true)?;
        crate::device::forget(&tx, &address)?;
        tx.commit()?;
        crate::device::release(self, db, staged)?;
        crate::device::retire_photos(self, db)
    }
}

struct View {
    room: i64,
    author: String,
    joined: i64,
    anchor: i64,
    moderated: bool,
    event: i64,
    manual: bool,
}
fn view(db: &Connection, run: i64) -> Result<View> {
    db.query_row("SELECT p.room,w.assistant,m.joined,CASE WHEN w.reply_to IS NULL THEN p.id ELSE p.anchor END,
        g.moderated,p.id,w.reply_to IS NULL FROM ch_group_work w
        JOIN ch_posts p ON p.id=w.trigger_post JOIN ch_groups g ON g.id=p.room AND g.revision=p.revision
        JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
        WHERE w.run=? AND w.decision IS NULL AND (w.reply_to IS NULL OR p.closed=0)",[run],|r| Ok(View {
            room:r.get(0)?,author:r.get(1)?,joined:r.get(2)?,anchor:r.get(3)?,moderated:r.get(4)?,
            event:r.get(5)?,manual:r.get(6)?,
        })).optional()?.ok_or(Error::Stale)
}
fn draft(db: &Connection, run: i64) -> Result<View> {
    check_run(db, run)?;
    if work::phase(db, run)? != Phase::Accepted {
        return Err(Error::Stale);
    }
    let v = view(db, run)?;
    if v.manual {
        return Err(Error::Denied);
    }
    Ok(v)
}

pub(super) fn address(db: &Connection, run: i64, ids: &[String], reply_to: i64) -> Result<()> {
    let v = view(db, run)?;
    if ids.iter().collect::<BTreeSet<_>>().len() != ids.len() {
        return Err(Error::Invalid);
    }
    check_mentions(db, v.room, Some(&v.author), ids)?;
    if !db
        .prepare(
            "SELECT 1 FROM ch_posts WHERE id=? AND room=? AND profile=0 AND id BETWEEN ? AND ?",
        )?
        .exists(params![reply_to, v.room, v.joined, v.anchor])?
    {
        return Err(Error::Denied);
    }
    db.execute(
        "UPDATE ch_group_work SET mentions=?,reply_to=? WHERE run=?",
        params![encode(ids)?, reply_to, run],
    )?;
    Ok(())
}

pub(super) fn validate(db: &Connection, run: i64, who: &str) -> Result<()> {
    let v = view(db, run)?;
    if v.author != who {
        return Err(Error::Denied);
    }
    if v.manual {
        context::validate_manual(db, run, &v)?;
    }
    Ok(())
}

pub(crate) fn has_group_post(db: &Connection, run: i64) -> Result<bool> {
    Ok(db
        .prepare_cached("SELECT 1 FROM ch_group_work WHERE run=? AND reply_to IS NOT NULL")?
        .exists([run])?)
}

pub(super) fn recoverable_phase(phase: Phase) -> bool {
    matches!(phase, Phase::Failed | Phase::Stopped | Phase::Interrupted)
}

/// Never recover a draft, sibling receipt or a reconciled unknown. The owner
/// must prepare a new decision; approval cannot restart the original run.
fn recovery_preview(db: &Connection, run: i64) -> Result<Action> {
    use crate::chat::Message;
    let (author, _) = check_run(db, run)?;
    crate::chat::check_resources(db, &author, run)?;
    if !recoverable_phase(work::phase(db,run)?) || db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND outcome IN ('unknown','sent','reconciled')")?.exists([run])? {
        return Err(Error::Stale);
    }
    let (room,reply_to)=db.query_row("SELECT p.room,p.id FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post
        JOIN ch_groups g ON g.id=p.room AND g.revision=p.revision
        JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
        WHERE w.run=? AND w.assistant=? AND w.publication IS NULL AND (w.decision IS NULL OR w.decision='expired')",
        params![run,author],|r|Ok((r.get(0)?,r.get(1)?))).optional()?.ok_or(Error::Stale)?;
    let mut parts = crate::resources::preview_parts(db, run)?;
    if !parts.iter().any(crate::resources::Part::is_file) {
        return Err(Error::Missing);
    }
    crate::resources::validate_release(db, run)?;
    let batches = crate::chat::batch_messages(db, run)?;
    let mut confirmed = false;
    for (index, message) in batches.iter().enumerate() {
        let Message::Assistant { calls, .. } = message else {
            continue;
        };
        for (i, call) in calls
            .iter()
            .enumerate()
            .filter(|(_, call)| call.name == "release_reply")
        {
            if let Some(Message::Tool { id, value }) = batches.get(index + 1 + i)
                && crate::chat::refused_pair(db, run, call, id, value)?
            {
                continue;
            }
            if confirmed || !matches!(batches.get(index+1+i),Some(Message::Tool{id,value})
                if id==&call.id && value["parts"].as_u64()==Some(parts.len() as u64))
                || !db.prepare("SELECT 1 FROM chat_operations WHERE run=? AND call_id=? AND kind='tool' AND outcome='confirmed' AND receipt=id")?
                .exists(params![run,call.id])? {return Err(Error::Content);}
            confirmed = true;
        }
    }
    if !confirmed {
        return Err(Error::Stale);
    }
    parts.retain(crate::resources::Part::is_file);
    Ok(Action::Publish {
        room,
        author,
        text: String::new(),
        mentions: vec![],
        reply_to,
        parts,
        recovered: true,
    })
}

impl Home {
    pub fn prepare_group_recovery(&self, owner: &Credential, run: i64) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        live(&tx)?;
        recovery_preview(&tx, run)?;
        if !tx
            .prepare("SELECT 1 FROM ch_approvals WHERE subject=? AND item=?")?
            .exists(params![approvals::PUBLISH, run])?
        {
            approvals::issue(&tx, run, approvals::PUBLISH, run)?;
        }
        tx.commit()?;
        Ok(())
    }
}

pub(super) fn preview(db: &Connection, run: i64) -> Result<Action> {
    if recoverable_phase(work::phase(db, run)?) {
        return recovery_preview(db, run);
    }
    let (author, _) = check_run(db, run)?;
    crate::chat::check_resources(db, &author, run)?;
    let v = view(db, run)?;
    let (text, mentions, reply_to): (String, String, i64) = db.query_row(
        "SELECT c.answer,w.mentions,w.reply_to
        FROM ch_runs c JOIN ch_group_work w ON w.run=c.run WHERE c.run=?",
        [run],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )?;
    let mentions = decode::<Vec<String>>(&mentions)?;
    check_mentions(db, v.room, Some(&v.author), &mentions)?;
    let parts = crate::resources::preview_parts(db, run)?;
    if text.trim().is_empty() && parts.is_empty() {
        return Err(Error::Stale);
    }
    if !parts.is_empty() {
        crate::resources::validate_release(db, run)?;
    }
    Ok(Action::Publish {
        room: v.room,
        author: v.author,
        text,
        mentions,
        reply_to,
        parts,
        recovered: false,
    })
}

pub(super) fn complete(db: &Connection, run: i64, automatic: bool) -> Result<()> {
    let v = view(db, run)?;
    let asks_peer: bool = db.query_row(
        "SELECT mentions<>'[]' FROM ch_group_work WHERE run=?",
        [run],
        |r| r.get(0),
    )?;
    if v.moderated || (asks_peer && !automatic) {
        approvals::issue(db, run, approvals::PUBLISH, run)
    } else {
        decide(db, run, true)
    }
}

pub(super) fn decide(db: &Connection, run: i64, accept: bool) -> Result<()> {
    let Action::Publish {
        room,
        author,
        text,
        mentions,
        reply_to,
        ..
    } = preview(db, run)?
    else {
        return Err(Error::Storage);
    };
    if accept {
        db.execute("INSERT INTO ch_posts(room,revision,author,author_name,body,mentions,reply_to)
            SELECT g.id,g.revision,a.id,a.name,?,?,? FROM ch_groups g JOIN assistants a ON a.id=? WHERE g.id=?",
            params![text,encode(&mentions)?,reply_to,author,room])?;
        db.execute(
            "UPDATE ch_group_work SET decision='published',publication=? WHERE run=?",
            params![db.last_insert_rowid(), run],
        )?;
        // The public record is now the authoritative copy of this text.
        db.execute("UPDATE ch_runs SET answer=NULL WHERE run=?", [run])?;
    } else {
        db.execute(
            "UPDATE ch_group_work SET decision='denied' WHERE run=?",
            [run],
        )?;
    }
    Ok(())
}
