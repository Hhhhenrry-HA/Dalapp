use super::*;
use serde_json::json;
use std::collections::BTreeSet;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Group {
    pub home: String,
    pub id: i64,
    pub revision: i64,
    pub title: String,
    pub members: Vec<String>,
    pub moderated: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct Post {
    pub id: i64,
    pub author: Option<String>,
    pub author_name: Option<String>,
    pub profile: bool,
    pub body: String,
    pub mentions: Vec<String>,
    pub reply_to: Option<i64>,
    pub delivery_run: Option<i64>,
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

fn load(db: &Connection, home: &str, room: i64) -> Result<Group> {
    let (revision, title, moderated) = db
        .query_row(
            "SELECT revision,title,moderated FROM ch_groups WHERE id=?",
            [room],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    let members = db
        .prepare("SELECT assistant FROM ch_members WHERE room=? ORDER BY assistant")?
        .query_map([room], |r| r.get(0))?
        .collect::<rusqlite::Result<_>>()?;
    Ok(Group {
        home: home.into(),
        id: room,
        revision,
        title,
        members,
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

fn profile(db: &Connection, home: &str, room: i64, ids: &[String]) -> Result<Group> {
    let mut names = Vec::new();
    for id in ids {
        let name: String =
            db.query_row("SELECT name FROM assistants WHERE id=?", [id], |r| r.get(0))?;
        names.push(json!({"id":id,"name":name}));
    }
    db.execute(
        "INSERT INTO ch_posts(room,revision,body,mentions,profile,closed)
        SELECT id,revision,?,'[]',1,1 FROM ch_groups WHERE id=?",
        params![
            json!({"members":names,"title":load(db,home,room)?.title}).to_string(),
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

fn posts(db: &Connection, room: i64, start: i64, end: i64) -> Result<Vec<Post>> {
    let mut statement = db.prepare(
        "SELECT id,author,author_name,body,mentions,reply_to,profile,
        (SELECT run FROM ch_group_work WHERE publication=ch_posts.id)
        FROM ch_posts WHERE room=? AND id BETWEEN ? AND ? ORDER BY id",
    )?;
    let mut rows = statement.query(params![room, start, end])?;
    let mut result = Vec::new();
    while let Some(row) = rows.next()? {
        result.push(Post {
            id: row.get(0)?,
            author: row.get(1)?,
            author_name: row.get(2)?,
            body: row.get(3)?,
            mentions: decode(&row.get::<_, String>(4)?)?,
            reply_to: row.get(5)?,
            profile: row.get(6)?,
            delivery_run: row.get(7)?,
        });
    }
    Ok(result)
}

impl Home {
    pub fn create_group(
        &self,
        owner: &Credential,
        title: &str,
        roster: &[Target],
        moderated: bool,
    ) -> Result<Group> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        if !valid(title, 512) || roster.is_empty() {
            return Err(Error::Invalid);
        }
        let ids = members(self, &tx, roster)?;
        tx.execute(
            "INSERT INTO ch_groups(revision,title,moderated) VALUES(1,?,?)",
            params![title, moderated],
        )?;
        let group = profile(&tx, &self.id, tx.last_insert_rowid(), &ids)?;
        tx.commit()?;
        Ok(group)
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
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, previous)?;
        if !valid(title, 512) || roster.is_empty() {
            return Err(Error::Invalid);
        }
        let ids = members(self, &tx, roster)?;
        if previous.title == title && previous.members == ids && previous.moderated == moderated {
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
            "UPDATE ch_groups SET revision=revision+1,title=?,moderated=? WHERE id=?",
            params![title, moderated, room],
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
        if !valid(request, 128) || !valid(body, 65536) {
            return Err(Error::Invalid);
        }
        let ids = members(self, &tx, mentions)?;
        check_mentions(&tx, group.id, None, &ids)?;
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
            return if same { Ok(id) } else { Err(Error::Conflict) };
        }
        tx.execute(
            "INSERT INTO ch_posts(room,revision,request,body,mentions) VALUES(?,?,?,?,?)",
            params![group.id, group.revision, request, body, recipients],
        )?;
        let id = tx.last_insert_rowid();
        tx.commit()?;
        Ok(id)
    }

    pub fn group_posts(&self, owner: &Credential, group: &Group) -> Result<Vec<Post>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        current(&state.db, &self.id, group)?;
        posts(&state.db, group.id, 0, i64::MAX)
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

    /// First admission freezes the visible public prefix for *all* peers in this round.
    pub fn claim_mention(
        &self,
        owner: &Credential,
        group: &Group,
        event: i64,
        target: &Target,
    ) -> Result<i64> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, group)?;
        self.check_target(&tx, target)?;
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
                "SELECT run FROM ch_group_work WHERE trigger_post=? AND assistant=?",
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
        if tx.prepare("SELECT 1 FROM ch_group_work w JOIN runs r ON r.id=w.run JOIN ch_posts p ON p.id=w.trigger_post
            WHERE p.room=? AND p.id<>? AND w.decision IS NULL AND r.phase IN (?,?,?,?)")?
            .exists(params![group.id,event,Phase::Accepted,Phase::Requesting,Phase::Stopping,Phase::Answered])? {return Err(Error::Busy);}
        tx.execute("UPDATE ch_posts SET anchor=(SELECT max(id) FROM ch_posts WHERE room=?) WHERE id=? AND anchor IS NULL",
            params![group.id,event])?;
        let question = json!({"respondTo":event,"self":who}).to_string();
        let run = admit(&tx, who, &format!("group:{event}:{who}"), &question)?;
        tx.execute(
            "INSERT INTO ch_group_work(run,trigger_post,assistant,reply_to) VALUES(?,?,?,?)",
            params![run, event, who, event],
        )?;
        tx.commit()?;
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
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        current(&tx, &self.id, group)?;
        let runs=tx.prepare("SELECT w.run FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post WHERE p.room=?")?
            .query_map([group.id],|r| r.get(0))?.collect::<rusqlite::Result<Vec<i64>>>()?;
        forget_runs(&tx, &runs)?;
        tx.execute("DELETE FROM ch_groups WHERE id=?", [group.id])?;
        tx.commit()?;
        Ok(())
    }
}

struct View {
    room: i64,
    author: String,
    joined: i64,
    anchor: i64,
    moderated: bool,
}
fn view(db: &Connection, run: i64) -> Result<View> {
    db.query_row("SELECT p.room,w.assistant,m.joined,p.anchor,g.moderated FROM ch_group_work w
        JOIN ch_posts p ON p.id=w.trigger_post JOIN ch_groups g ON g.id=p.room AND g.revision=p.revision
        JOIN ch_members m ON m.room=p.room AND m.assistant=w.assistant AND m.joined<=p.id
        WHERE w.run=? AND w.decision IS NULL AND p.closed=0",[run],|r| Ok(View {
            room:r.get(0)?,author:r.get(1)?,joined:r.get(2)?,anchor:r.get(3)?,moderated:r.get(4)?,
        })).optional()?.ok_or(Error::Stale)
}
fn draft(db: &Connection, run: i64) -> Result<View> {
    check_run(db, run)?;
    if work::phase(db, run)? != Phase::Accepted {
        return Err(Error::Stale);
    }
    view(db, run)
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
    if view(db, run)?.author != who {
        return Err(Error::Denied);
    }
    Ok(())
}

pub(super) fn history(db: &Connection, run: i64, who: &str) -> Result<History> {
    let v = view(db, run)?;
    if v.author != who {
        return Err(Error::Denied);
    }
    let mut result = Vec::new();
    let mut own = db.prepare(
        "SELECT w.notes FROM ch_group_work w JOIN ch_posts p ON p.id=w.trigger_post
        WHERE w.assistant=? AND p.room=? AND p.id>=? AND p.anchor=? AND w.run<=? ORDER BY w.run",
    )?;
    for post in posts(db, v.room, v.joined, v.anchor)? {
        let mine = post.author.as_deref() == Some(who);
        let value = if post.profile {
            json!({"group":decode::<serde_json::Value>(&post.body)?,"self":who})
        } else {
            json!({"id":post.id,"owner":post.author.is_none(),"assistant":post.author,"name":post.author_name,
                "text":post.body,"replyTo":post.reply_to,"mentions":post.mentions})
        };
        result.push((mine, value.to_string()));
        for row in own.query_map(params![who, v.room, v.joined, post.id, run], |r| {
            r.get::<_, String>(0)
        })? {
            for note in decode::<Vec<String>>(&row?)? {
                result.push((true, json!({"privateWork":note}).to_string()));
            }
        }
    }
    Ok(result)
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
    let parts = crate::resources::preview_parts(db, run)?;
    if !parts
        .iter()
        .any(|p| matches!(p, crate::resources::Part::File(_)))
    {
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
