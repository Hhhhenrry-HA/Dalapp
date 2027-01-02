//! The member's public prefix and personal notes have one projection for
//! reading the ring, manual summarization and the next actual model request.
use super::*;
use crate::chat::{self, CompactionChoice, Message};
use serde::Deserialize;
use std::collections::BTreeMap;

#[derive(serde::Serialize, Default, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct GroupMeterDraft {
    body: String,
    mentions: Vec<String>,
    files: Vec<Attachment>,
    base: Option<GroupHistory>,
}

// Only the current editor echoes this value. It cannot authorize a
// compaction: computing a stamp always requires a fresh projection.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct GroupHistory {
    room: i64,
    revision: i64,
    head: i64,
    changes: u64,
    bytes: BTreeMap<String, usize>,
}

pub(super) fn question(event: i64, who: &str) -> String {
    json!({"respondTo":event,"self":who}).to_string()
}

fn owner_post(id: i64, body: &str, mentions: &[String], files: Vec<serde_json::Value>) -> Message {
    let mut value = json!({"id":id,"owner":true,"assistant":null,"name":null,
        "text":body,"replyTo":null,"mentions":mentions});
    if !files.is_empty() {
        value["files"] = json!(files);
    }
    message(false, value.to_string())
}

#[derive(Serialize, Deserialize, Debug, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct GroupStamp {
    member: String,
    head: i64,
    through: i64,
    selection: i64,
    policy: i64,
    pub service: String,
    pub revision: i64,
    choice: CompactionChoice,
}

fn head(db: &Connection, room: i64) -> Result<i64> {
    Ok(
        db.query_row("SELECT max(id) FROM ch_posts WHERE room=?", [room], |r| {
            r.get(0)
        })?,
    )
}

fn idle_member(db: &Connection, group: &Group, who: &str) -> Result<View> {
    let joined = db
        .prepare_cached("SELECT joined FROM ch_members WHERE room=? AND assistant=?")?
        .query_row(params![group.id, who], |r| r.get(0))
        .optional()?
        .ok_or(Error::Denied)?;
    let event = head(db, group.id)?;
    Ok(View {
        room: group.id,
        author: who.into(),
        joined,
        anchor: event,
        moderated: group.moderated,
        event,
        manual: true,
    })
}

fn target_stamp(
    db: &Connection,
    v: &View,
    main: &chat::Selection,
    choice: &CompactionChoice,
    through: i64,
) -> Result<(GroupStamp, String)> {
    let summary = choice.resolve(db)?.target(db, main)?;
    // A selection revision changes on a switch. It is not the service revision.
    let revision = db
        .query_row(
            "SELECT revision FROM chat_services WHERE id=? AND presets IS NOT NULL",
            [&summary.service],
            |r| r.get(0),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    let policy = authority(db, &v.author)?.policy;
    let name = summary
        .model
        .record
        .map(|r| r.display_name)
        .filter(|s| !s.is_empty())
        .unwrap_or(summary.model.name);
    Ok((
        GroupStamp {
            member: v.author.clone(),
            head: v.anchor,
            through,
            selection: main.revision,
            policy,
            service: summary.service,
            revision,
            choice: choice.clone(),
        },
        name,
    ))
}

#[derive(Serialize)]
pub struct GroupPublicStats {
    messages: i64,
    characters: i64,
    images: i64,
    audio: i64,
    files: i64,
}

#[derive(Serialize)]
pub struct GroupMemberReading {
    assistant: String,
    tokens: Option<usize>,
    limit: Option<usize>,
    trigger: Option<usize>,
    summary: Option<String>,
    compactions: i32,
    cache: Option<f64>,
    seen: Option<GroupStamp>,
    model: Option<String>,
}

#[derive(Serialize)]
#[serde(tag = "state", rename_all = "snake_case")]
enum GroupRing {
    Unknown,
    Pending {
        assistant: String,
    },
    Estimate {
        assistant: String,
        percent: i32,
        single: bool,
        complete: bool,
    },
}

fn ring(rows: &[GroupMemberReading], mentions: &[String]) -> GroupRing {
    let mut total = 0;
    let mut known = 0;
    let mut last = None;
    let mut top: Option<(&str, f64)> = None;
    for row in rows {
        if !mentions.is_empty() && !mentions.contains(&row.assistant) {
            continue;
        }
        total += 1;
        last = Some(&row.assistant);
        if let (Some(tokens), Some(limit)) = (row.tokens, row.limit.filter(|n| *n > 0)) {
            known += 1;
            let ratio = tokens as f64 / limit as f64;
            if top.is_none_or(|(_, best)| ratio > best) {
                top = Some((&row.assistant, ratio));
            }
        }
    }
    match (top, last) {
        (Some((assistant, ratio)), _) => GroupRing::Estimate {
            assistant: assistant.to_owned(),
            percent: (ratio * 100.0) as i32,
            single: total == 1,
            complete: known == total,
        },
        (None, Some(assistant)) if total == 1 => GroupRing::Pending {
            assistant: assistant.clone(),
        },
        _ => GroupRing::Unknown,
    }
}

#[derive(Serialize)]
pub struct GroupUsage {
    ring: GroupRing,
    members: Vec<GroupMemberReading>,
    totals: Option<GroupPublicStats>,
    busy: bool,
    history: GroupHistory,
}

fn public_stats(db: &Connection, room: i64) -> Result<GroupPublicStats> {
    db.query_row("WITH files(kind) AS (
        SELECT CASE WHEN a.kind='IMAGE' THEN 'image' WHEN a.mime LIKE 'audio/%' THEN 'audio' ELSE 'file' END
        FROM ch_posts p JOIN chat_attachments a ON a.post=p.id WHERE p.room=?1
        UNION ALL SELECT f.kind FROM ch_posts p JOIN ch_group_work w ON w.publication=p.id
        JOIN res_parts x ON x.run=w.run JOIN res_files f ON f.id=x.file WHERE p.room=?1
    ) SELECT count(*),coalesce(sum(length(body)),0),
        (SELECT count(*) FROM files WHERE kind='image'),(SELECT count(*) FROM files WHERE kind='audio'),
        (SELECT count(*) FROM files WHERE kind NOT IN ('image','audio'))
        FROM ch_posts WHERE room=?1 AND profile=0",[room],|r| Ok(GroupPublicStats {
            messages: r.get(0)?, characters: r.get(1)?, images: r.get(2)?, audio: r.get(3)?, files: r.get(4)?,
        })).map_err(Into::into)
}

fn cache(db: &Connection, v: &View) -> Result<Option<f64>> {
    Ok(db
        .prepare_cached(
            "SELECT 1.0*sum(t.cached_tokens)/nullif(sum(t.input_tokens),0)
        FROM ch_posts p JOIN ch_group_work w ON w.trigger_post=p.id JOIN chat_turns t ON t.run=w.run
        WHERE p.room=? AND p.id>=? AND w.assistant=? AND t.usage_source='reported'
        AND t.input_tokens IS NOT NULL AND t.cached_tokens IS NOT NULL",
        )?
        .query_row(params![v.room, v.joined, v.author], |r| r.get(0))?)
}

impl Home {
    /// The ring reads only the projection. Full public counts and cache
    /// accounting are requested explicitly by the group details page.
    pub fn group_usage(
        &self,
        owner: &Credential,
        group: &Group,
        details: bool,
        draft: GroupMeterDraft,
        inputs: &chat::ContextMeter<'_>,
    ) -> Result<GroupUsage> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        current(&state.db, &self.id, group)?;
        let choice = chat::preference(state.device(self)?)?;
        let db = &state.db;
        let mut readings = Vec::new();
        let mut pending = Vec::new();
        let busy = rounds::blocked(db, group.id, 0)? || rounds::next(db, group.id)?.is_some();
        let mut next = chat::NextRequest::new(db)?;
        let mut history = GroupHistory {
            room: group.id,
            revision: group.revision,
            head: head(db, group.id)?,
            changes: db.total_changes(),
            bytes: BTreeMap::new(),
        };
        let base = draft.base.filter(|b| {
            !details
                && !busy
                && b.room == group.id
                && b.revision == group.revision
                && b.head == history.head
                && b.changes == history.changes
        });
        let event: i64 = db.query_row(
            "SELECT coalesce((SELECT seq FROM sqlite_sequence WHERE name='ch_posts'),0)+1",
            [],
            |r| r.get(0),
        )?;
        let mut mentions = draft.mentions.clone();
        mentions.sort();
        let post = if mentions.is_empty() && draft.body.is_empty() && draft.files.is_empty() {
            0
        } else {
            chat::cost(&[owner_post(
                event,
                &draft.body,
                &mentions,
                attachments::reader::public_files(&draft.files),
            )])?
        };
        for who in &group.members {
            let v = idle_member(db, group, who)?;
            let (through, summary) = checkpoint(db, v.room, who)?;
            let mut reading = GroupMemberReading {
                assistant: who.clone(),
                tokens: None,
                limit: None,
                trigger: None,
                summary: None,
                compactions: 0,
                cache: None,
                seen: None,
                model: None,
            };
            if details {
                reading.compactions = db.query_row(
                    "SELECT count(*) FROM ch_group_checkpoints WHERE room=? AND assistant=?",
                    params![v.room, who],
                    |r| r.get(0),
                )?;
                reading.summary = summary.clone();
                reading.cache = cache(db, &v)?;
            }
            if let Some(main) = chat::selection(db, who)? {
                let (bytes, foldable) =
                    if let Some(&bytes) = base.as_ref().and_then(|b| b.bytes.get(who)) {
                        (bytes, false)
                    } else {
                        let projection = project(db, &v, i64::MAX, (through, summary))?;
                        (chat::cost(&projection.messages)?, projection.through > 0)
                    };
                history.bytes.insert(who.clone(), bytes);
                reading.limit = Some(main.model.window.saturating_sub(main.model.reserve));
                reading.trigger = chat::threshold(&main.model, choice.percent);
                if details {
                    match target_stamp(db, &v, &main, &choice, through) {
                        Ok((seen, name)) => {
                            reading.model = Some(name);
                            if foldable && !busy {
                                reading.seen = Some(seen);
                            }
                        }
                        Err(Error::Missing | Error::Stale | Error::Conflict) => (),
                        Err(e) => return Err(e),
                    }
                }
                pending.push((readings.len(), who, main.model, bytes));
            }
            readings.push(reading);
        }
        let totals = details.then(|| public_stats(db, group.id)).transpose()?;
        drop(state);
        let first = next.run;
        for (index, who, model, bytes) in pending {
            let target = Target {
                home: self.id.clone(),
                assistant: who.clone(),
            };
            // send_group admits in composer order, while public mentions
            // are stored sorted. Only the addressed members receive pixels.
            let position = draft.mentions.iter().position(|id| id == who);
            next.run = first + position.unwrap_or(0) as i64;
            let files = if position.is_some() {
                draft.files.as_slice()
            } else {
                &[]
            };
            if !model.vision && files.iter().any(Attachment::is_image) {
                continue;
            }
            // An expired or changed incoming file invalidates this editor
            // estimate only. Existing public history and compaction stamps
            // were read independently and remain usable.
            let current = match attachments::draft_items(self, &model, question(event, who), files)
            {
                Ok(current) => current,
                Err(Error::Content | Error::Storage | Error::Io(_)) if !files.is_empty() => {
                    continue;
                }
                Err(e) => return Err(e),
            };
            readings[index].tokens = Some(next.units(
                self,
                inputs,
                &target,
                crate::resources::Audience::Group(group.id),
                &model,
                !files.is_empty(),
                bytes.saturating_add(post).saturating_add(current),
            )?);
        }
        Ok(GroupUsage {
            ring: ring(&readings, &mentions),
            members: readings,
            totals,
            busy,
            history,
        })
    }

    pub fn compact_group(
        &self,
        owner: &Credential,
        group: &Group,
        target: &Target,
        request: &str,
        seen: &GroupStamp,
        installed: &[(&str, i64)],
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        if !valid(request, 128) {
            return Err(Error::Invalid);
        }
        let choice = chat::preference(state.device(self)?)?;
        let tx = state.db.transaction()?;
        current(&tx, &self.id, group)?;
        let who = &target.assistant;
        let key = format!("group_summary:{request}");
        let actor = Grant::for_assistant(&tx, owner, who)?;
        if let Some((run,same))=tx.prepare_cached(
            "SELECT r.id,r.assistant=?3 AND w.trigger_post=?4 AND t.manual_epoch=?5 AND p.room=?6
             FROM runs r JOIN chat_turns t ON t.run=r.id JOIN ch_group_work w ON w.run=r.id
             JOIN ch_posts p ON p.id=w.trigger_post WHERE r.scope=1 AND r.origin=?1 AND r.request=?2")?
            .query_row(params![actor.id,key,who,seen.head,seen.through,group.id],
                |r| Ok((r.get(0)?,r.get::<_,bool>(1)?))).optional()?{
            return if same{Ok(run)}else{Err(Error::Conflict)};
        }
        let v = idle_member(&tx, group, who)?;
        let stamp = authority(&tx, who)?;
        let main = chat::selection(&tx, who)?.ok_or(Error::Missing)?;
        if &target_stamp(&tx, &v, &main, &choice, checkpoint(&tx, v.room, who)?.0)?.0 != seen {
            return Err(Error::Stale);
        }
        if rounds::blocked(&tx, v.room, 0)? || rounds::next(&tx, v.room)?.is_some() {
            return Err(Error::Busy);
        }
        work::require_transport(&tx, who, installed)?;
        if !installed.contains(&(seen.service.as_str(), seen.revision)) {
            return Err(Error::Missing);
        }
        let run = work::reserve_run(&tx, who, actor.id, &key, None, true)?;
        chat::bind_turn(&tx, who, run, true)?;
        choice.bind(&tx, run)?;
        tx.execute(
            "UPDATE chat_turns SET manual_epoch=? WHERE run=?",
            params![seen.through, run],
        )?;
        register(&tx, run, stamp)?;
        tx.execute(
            "INSERT INTO ch_group_work(run,trigger_post,assistant) VALUES(?,?,?)",
            params![run, v.event, who],
        )?;
        tx.commit()?;
        Ok(run)
    }
}

fn checkpoint(db: &Connection, room: i64, who: &str) -> Result<(i64, Option<String>)> {
    Ok(db
        .prepare_cached(
            "SELECT through_post,summary FROM ch_group_checkpoints
        WHERE room=? AND assistant=? ORDER BY through_post DESC LIMIT 1",
        )?
        .query_row(params![room, who], |r| Ok((r.get(0)?, Some(r.get(1)?))))
        .optional()?
        .unwrap_or_default())
}

fn profile_message(text: &str, who: &str) -> Result<Message> {
    Ok(Message::User(
        json!({"group":decode::<serde_json::Value>(text)?,"self":who}).to_string(),
    ))
}

fn profile_at(db: &Connection, v: &View, at: i64) -> Result<Message> {
    let text:String=db.prepare_cached(
        "SELECT body FROM ch_posts WHERE room=? AND profile=1 AND id BETWEEN ? AND ? ORDER BY id DESC LIMIT 1")?
        .query_row(params![v.room,v.joined,at],|r|r.get(0))?;
    profile_message(&text, &v.author)
}

pub(crate) fn checkpoint_marker(
    db: &Connection,
    run: i64,
    through: i64,
    text: &str,
) -> Result<Vec<Message>> {
    let v = view(db, run)?;
    Ok(vec![profile_at(db, &v, through)?, chat::framed(text)])
}

pub(crate) fn save_checkpoint(db: &Connection, run: i64, through: i64, text: &str) -> Result<()> {
    let v = view(db, run)?;
    if db.execute(
        "INSERT INTO ch_group_checkpoints(room,assistant,through_post,summary)
        SELECT room,?1,id,?2 FROM ch_posts WHERE room=?3 AND id=?4 AND profile=0
        AND id>=?5 AND id<?6 AND NOT EXISTS(SELECT 1 FROM ch_group_checkpoints
        WHERE room=?3 AND assistant=?1 AND through_post>=?4)",
        params![v.author, text, v.room, through, v.joined, v.event],
    )? != 1
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn validate_manual(db: &Connection, run: i64, v: &View) -> Result<()> {
    if head(db, v.room)? != v.event
        || !db
            .prepare_cached(
                "SELECT 1 FROM chat_turns WHERE run=? AND manual_epoch=coalesce(
        (SELECT max(through_post) FROM ch_group_checkpoints WHERE room=? AND assistant=?),0)",
            )?
            .exists(params![run, v.room, v.author])?
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(crate) fn history(db: &Connection, run: i64) -> Result<Projection> {
    let v = view(db, run)?;
    project(db, &v, run, checkpoint(db, v.room, &v.author)?)
}

fn project(
    db: &Connection,
    v: &View,
    run: i64,
    (from, summary): (i64, Option<String>),
) -> Result<Projection> {
    let who = &v.author;
    let start = from.max(v.joined);
    let mut projection = Projection {
        messages: vec![profile_at(db, v, start)?],
        addressed: (!v.manual).then_some(v.event),
        ..Projection::default()
    };
    if let Some(text) = summary {
        projection.messages.push(chat::framed(&text));
    }
    // A private note follows the actual frozen head, not the earlier
    // trigger that may have waited for other members to finish.
    let mut notes = std::collections::BTreeMap::<i64, Vec<String>>::new();
    let mut own = db.prepare_cached(
        "SELECT p.anchor,w.notes FROM ch_posts p JOIN ch_group_work w ON p.id=w.trigger_post
         WHERE p.room=? AND p.anchor>? AND p.anchor<=? AND p.id>=? AND w.assistant=?
         AND w.run<=? AND w.notes<>'[]' ORDER BY p.anchor,w.run",
    )?;
    let mut rows = own.query(params![v.room, start, v.anchor, v.joined, who, run])?;
    while let Some(row) = rows.next()? {
        notes
            .entry(row.get(0)?)
            .or_default()
            .extend(decode::<Vec<String>>(&row.get::<_, String>(1)?)?);
    }
    let mut public = db.prepare_cached(
        "SELECT id,profile,body,author,author_name,reply_to,mentions
         FROM ch_posts WHERE room=? AND id>? AND id<=? ORDER BY id",
    )?;
    let mut rows = public.query(params![v.room, start, v.anchor])?;
    while let Some(row) = rows.next()? {
        let id: i64 = row.get(0)?;
        let profile: bool = row.get(1)?;
        let body: String = row.get(2)?;
        if profile {
            projection.messages.push(profile_message(&body, who)?);
        } else {
            let author: Option<String> = row.get(3)?;
            let mentions = decode::<Vec<String>>(&row.get::<_, String>(6)?)?;
            projection.messages.push(if let Some(author) = author {
                let value = json!({"id":id,"owner":false,"assistant":author,"name":row.get::<_,Option<String>>(4)?,
                    "text":body,"replyTo":row.get::<_,Option<i64>>(5)?,"mentions":mentions});
                message(&author == who, value.to_string())
            } else {
                owner_post(id, &body, &mentions, attachments::reader::at_post(db, id)?)
            });
        }
        for note in notes.remove(&id).unwrap_or_default() {
            projection
                .messages
                .push(message(true, json!({"privateWork":note}).to_string()));
        }
        // The addressed post, later replies in its frozen snapshot and all
        // current work are never entrusted to the summarizer.
        if id < v.event && !profile {
            projection.through = id;
            projection.fold = projection.messages.len();
        }
    }
    Ok(projection)
}
