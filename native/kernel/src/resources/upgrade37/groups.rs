//! Replay only the phone's public ledger. Closed posts carry no queue
//! intent. A remote or departed speaker is historical, never a new grant.
use super::{Connection, Error, Report, Result, history, parse};
use rusqlite::params;
use serde::Deserialize;
use serde_json::json;
use std::{collections::HashMap, path::Path};

#[derive(Deserialize)]
struct Member {
    id: String,
    name: String,
}
#[derive(Deserialize)]
struct Profile {
    title: String,
    #[serde(default)]
    announcement: String,
    members: Vec<Member>,
}
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Event {
    id: String,
    profile: Option<Profile>,
    sender: Option<Member>,
    #[serde(default)]
    text: String,
    #[serde(default)]
    mentions: Vec<String>,
    reply_to: Option<String>,
}

fn key(id: &str) -> String {
    if crate::chat::attachments::valid_id(id) {
        super::records::local_id(id)
    } else {
        format!("former:{}", crate::digest(id.as_bytes()))
    }
}

pub(super) fn import(
    old: &Connection,
    db: &Connection,
    root: &Path,
    report: &mut Report,
) -> Result<HashMap<String, i64>> {
    let mut rooms = HashMap::new();
    let mut ids = old.prepare("SELECT id FROM conversations WHERE id GLOB 'group:*' AND journalHomeKey IS NULL ORDER BY createdAt,id")?;
    let mut events = old.prepare("SELECT content,createdAt,attachmentsJson FROM messages WHERE conversationId=? ORDER BY position")?;
    for row in ids.query_map([], |row| row.get::<_, String>(0))? {
        let journal = row?;
        let mut posts = HashMap::<String, i64>::new();
        let mut rows = events.query([&journal])?;
        let mut revision = 0i64;
        let mut room = 0i64;
        while let Some(row) = rows.next()? {
            let event: Event = parse(&row.get::<_, String>(0)?)?;
            let at: i64 = row.get(1)?;
            if let Some(profile) = event.profile {
                revision += 1;
                if revision == 1 {
                    db.execute("INSERT INTO ch_groups(title,announcement,revision,moderated) VALUES(?,?,1,1)",
                       params![profile.title,profile.announcement])?;
                    room = db.last_insert_rowid();
                } else {
                    db.execute(
                        "UPDATE ch_groups SET title=?,announcement=?,revision=? WHERE id=?",
                        params![profile.title, profile.announcement, revision, room],
                    )?;
                }
                let members = profile
                    .members
                    .iter()
                    .map(|m| json!({"id":key(&m.id),"name":m.name}))
                    .collect::<Vec<_>>();
                let body = json!({"title":profile.title,"announcement":profile.announcement,"members":members});
                db.execute("INSERT INTO ch_posts(room,revision,body,mentions,profile,closed,created_ms) VALUES(?,?,?,'[]',1,1,?)",
                    params![room,revision,body.to_string(),at])?;
                let post = db.last_insert_rowid();
                db.execute("DELETE FROM ch_members WHERE room=? AND assistant NOT IN (SELECT value->>'id' FROM json_each(?,'$.members'))",
                    params![room,body.to_string()])?;
                for member in profile.members {
                    db.execute("INSERT INTO ch_members(room,assistant,joined) SELECT ?,id,? FROM assistants WHERE id=?
                        ON CONFLICT(room,assistant) DO NOTHING",params![room,post,key(&member.id)])?;
                }
                if posts.insert(event.id, post).is_some() {
                    return Err(Error::Conflict);
                }
            } else {
                if revision == 0 {
                    return Err(Error::Content);
                }
                let author = event.sender.as_ref().map(|m| key(&m.id));
                let name = event.sender.map(|m| m.name);
                let mentions = event.mentions.iter().map(|id| key(id)).collect::<Vec<_>>();
                let reply = event
                    .reply_to
                    .as_ref()
                    .and_then(|parent| posts.get(parent).copied());
                db.execute("INSERT INTO ch_posts(room,revision,author,author_name,body,mentions,reply_to,created_ms,closed) VALUES(?,?,?,?,?,?,?,?,1)",
                   params![room,revision,author,name,event.text,json!(mentions).to_string(),reply,at])?;
                let post = db.last_insert_rowid();
                if posts.insert(event.id, post).is_some() {
                    return Err(Error::Conflict);
                }
                history::post_files(db, root, report, post, &row.get::<_, String>(2)?)?;
                report.posts += 1;
            }
        }
        if revision == 0 {
            return Err(Error::Content);
        }
        report.groups += 1;
        rooms.insert(journal, room);
    }
    Ok(rooms)
}

pub(super) fn drafts(
    old: &Connection,
    home: &crate::Home,
    owner: &crate::Credential,
    root: &Path,
    rooms: &HashMap<String, i64>,
) -> Result<Vec<(String, serde_json::Value)>> {
    use crate::inbox::{Draft, GroupDraft};
    let mut saved = Vec::new();
    let mut save = |address: String, draft: Draft| -> Result<()> {
        let value = serde_json::to_value(&draft).map_err(|_| Error::Content)?;
        home.draft(owner, &address, Some(draft))?;
        saved.push((address, value));
        Ok(())
    };
    let mut stmt = old.prepare("SELECT d.owner,d.body,d.files FROM chat_drafts d JOIN local_assistants a ON a.conversationId=d.owner WHERE d.body<>'' OR d.files<>'[]'")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let address = key(&row.get::<_, String>(0)?);
        save(
            address,
            Draft {
                text: row.get(1)?,
                files: history::draft_files(home, root, &row.get::<_, String>(2)?)?,
                group: None,
            },
        )?;
    }
    let mut stmt = old.prepare("SELECT conversationId,content,attachmentsJson FROM messages WHERE conversationId GLOB 'group-draft:*' AND id=conversationId")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let source = row
            .get::<_, String>(0)?
            .replacen("group-draft:", "group:", 1);
        let Some(room) = rooms.get(&source) else {
            continue;
        };
        let value: serde_json::Value = parse(&row.get::<_, String>(1)?)?;
        let mut mentions = Vec::new();
        if let Some(ids) = value["mentions"].as_array() {
            let state = home.state()?;
            for id in ids {
                let id = key(id.as_str().ok_or(Error::Content)?);
                if state
                    .db
                    .prepare_cached("SELECT 1 FROM ch_members WHERE room=? AND assistant=?")?
                    .exists(params![room, id])?
                {
                    mentions.push(id)
                }
            }
        }
        let text = value["text"].as_str().unwrap_or_default().to_string();
        let files = history::draft_files(home, root, &row.get::<_, String>(2)?)?;
        let everyone = value["everyone"] == true;
        if text.is_empty() && files.is_empty() && mentions.is_empty() && !everyone {
            continue;
        }
        save(
            format!("group:{room}"),
            Draft {
                text,
                files,
                group: Some(GroupDraft {
                    request: crate::unique()?,
                    mentions,
                    everyone,
                }),
            },
        )?;
    }
    Ok(saved)
}
