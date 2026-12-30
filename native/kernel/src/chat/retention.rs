//! Only the original executor knows which outputs are read-only. It records
//! their positions, never a second copy of the response. Personal messages
//! need a committed memory cursor. Public groups have no memory collection.
use super::Message;
use crate::{Credential, Error, Grant, Home, Phase, Result};
use rusqlite::{Connection, params};
use serde_json::{Value, json};

const LARGE: usize = 64 * 1024;
const EDGE: usize = 2048;
const SCAN: i64 = 64;
const REDUCE: usize = 4;
pub(super) const WEEK_MS: i64 = 7 * 24 * 60 * 60 * 1000;

pub(super) fn clock(db: &Connection) -> Result<i64> {
    Ok(db.query_row(
        "SELECT CAST(unixepoch('subsec')*1000 AS INTEGER)",
        [],
        |r| r.get(0),
    )?)
}

fn output(value: &Value) -> std::borrow::Cow<'_, str> {
    match value {
        Value::String(s) => s.as_str().into(),
        other => other.to_string().into(),
    }
}

pub(super) fn track(
    db: &Connection,
    run: i64,
    batch: i64,
    messages: &[Message],
    reads: impl Iterator<Item = bool>,
    replay: Option<&str>,
) -> Result<()> {
    let mut parts = Vec::new();
    // Slot zero denotes the provider envelope, never the assistant message.
    if replay.is_some_and(|s| s.len() > LARGE) {
        parts.push(0)
    }
    for (index, (message, read)) in messages.iter().skip(1).zip(reads).enumerate() {
        if read
            && let Message::Tool { value, .. } = message
            && output(value).len() > LARGE
        {
            parts.push(index + 1);
        }
    }
    if !parts.is_empty()
        && db.execute(
            "INSERT INTO chat_large_parts(run,batch,question,assistant,parts)
         SELECT run,?2,seq,assistant,?3 FROM messages WHERE run=?1 AND reply=0",
            params![run, batch, json!(parts).to_string()],
        )? != 1
    {
        return Err(Error::Storage);
    }
    Ok(())
}

fn shorten(text: &str, now: i64) -> Result<Value> {
    if text.len() <= LARGE {
        return Err(Error::Storage);
    }
    let mut end = EDGE;
    while !text.is_char_boundary(end) {
        end -= 1;
    }
    let mut start = text.len() - EDGE;
    while !text.is_char_boundary(start) {
        start += 1;
    }
    let head = &text[..end];
    let tail = &text[start..];
    Ok(json!({"shortened_at_ms":now,"original_bytes":text.len(),"head":head,"tail":tail}))
}

impl Home {
    /// One small transaction per wake. Do not hold up the next admission to
    /// walk an archive, even after a long gap between wakes.
    pub fn reduce_history(&self, owner: &Credential) -> Result<usize> {
        let mut state = self.state()?;
        let after = state.large_after;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let now = clock(&tx)?;
        let (count, next) = sweep(&tx, now, after)?;
        tx.commit()?;
        state.large_after = next;
        Ok(count)
    }
}

fn sweep(db: &Connection, now: i64, after: i64) -> Result<(usize, i64)> {
    db.execute(
        "DELETE FROM res_memory_undo WHERE id IN (
           SELECT id FROM res_memory_undo WHERE created_ms<=? ORDER BY created_ms LIMIT ?)",
        [now - WEEK_MS, SCAN],
    )?;
    // Seek by the insertion index even when all older batches are still
    // pinned or waiting for a checkpoint. Keep the cursor out of storage.
    let (last, count): (i64, i64) = db
        .prepare_cached(
            "SELECT coalesce(max(id),0),count(*) FROM (
            SELECT rowid AS id FROM chat_large_parts WHERE rowid>? ORDER BY rowid LIMIT ?)",
        )?
        .query_row([after, SCAN], |r| Ok((r.get(0)?, r.get(1)?)))?;
    if count == 0 {
        return Ok((0, 0));
    }
    let rows=db.prepare_cached(
        "SELECT p.run,p.batch,p.parts,p.assistant,r.scope=0,p.rowid
         FROM chat_large_parts p CROSS JOIN chat_batches b ON p.run=b.run AND p.batch=b.batch
         CROSS JOIN messages m ON m.seq=p.question CROSS JOIN runs r ON m.run=r.id
         WHERE p.rowid>?3 AND p.rowid<=?4 AND (EXISTS (
              SELECT 1 FROM chat_memory_progress u
              WHERE u.assistant=p.assistant AND u.through_seq>=p.question AND u.lane=CASE
                  WHEN r.scope=0 AND EXISTS (SELECT 1 FROM grants WHERE id=r.origin AND scope='owner')
                  THEN 0 ELSE (SELECT thread FROM ch_work WHERE run=p.run) END
              ) OR EXISTS (
              SELECT 1 FROM ch_group_work w JOIN ch_posts e ON e.id=w.publication
              JOIN ch_members m ON m.room=e.room AND m.assistant=w.assistant AND m.joined<=w.trigger_post
              JOIN ch_group_checkpoints c ON c.room=e.room AND c.assistant=w.assistant
              WHERE w.run=p.run AND w.assistant=p.assistant AND w.decision='published'
              AND w.publication<=c.through_post))
           AND b.created_ms<?1 AND NOT m.pinned AND m.assistant=p.assistant AND m.run=p.run
           AND r.phase=?2
           AND NOT EXISTS(SELECT 1 FROM chat_operations o WHERE o.run=p.run AND o.outcome IN ('sent','unknown'))
           AND NOT EXISTS(SELECT 1 FROM res_actions a WHERE a.run=p.run AND a.state IN ('waiting','sent','stopping','unknown'))
         ORDER BY p.rowid LIMIT ?5")?
        .query_map(params![now-WEEK_MS,Phase::Answered,after,last,REDUCE as i64],|r| Ok((
            r.get::<_,i64>(0)?,r.get::<_,i64>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?,r.get::<_,bool>(4)?,r.get::<_,i64>(5)?
        )))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for (run, batch, parts, assistant, private, _) in &rows {
        let (messages, mut replay): (String, Option<String>) = db.query_row(
            "SELECT messages,replay FROM chat_batches WHERE run=? AND batch=?",
            params![run, batch],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )?;
        let mut messages: Vec<Message> =
            serde_json::from_str(&messages).map_err(|_| Error::Storage)?;
        for i in serde_json::from_str::<Vec<usize>>(parts).map_err(|_| Error::Storage)? {
            if i == 0 {
                replay = Some(shorten(replay.as_deref().ok_or(Error::Storage)?, now)?.to_string());
            } else if let Some(Message::Tool { value, .. }) = messages.get_mut(i) {
                *value = shorten(&output(value), now)?;
            } else {
                return Err(Error::Storage);
            }
        }
        db.execute(
            "UPDATE chat_batches SET messages=?,replay=? WHERE run=? AND batch=?",
            params![
                serde_json::to_string(&messages).map_err(|_| Error::Storage)?,
                replay,
                run,
                batch
            ],
        )?;
        db.execute(
            "DELETE FROM chat_large_parts WHERE run=? AND batch=?",
            params![run, batch],
        )?;
        if *private {
            super::invalidate(db, assistant)?;
        }
    }
    let next = if rows.len() == REDUCE {
        rows[REDUCE - 1].5
    } else if count == SCAN {
        last
    } else {
        0
    };
    Ok((rows.len(), next))
}

#[test]
fn reduction_requires_an_old_covered_settled_read_and_preserves_write_receipts() -> Result<()> {
    let reduce = |db: &Connection, now: i64| sweep(db, now, 0).map(|(count, _)| count);
    let db = Connection::open_in_memory()?;
    db.pragma_update(None, "foreign_keys", true)?;
    crate::home::install_schema(&db)?;
    crate::search::home(&db)?;
    db.execute_batch(
        "INSERT INTO assistants(id,name,has_source) VALUES('a','A',0);
        INSERT INTO grants(scope) VALUES('owner');",
    )?;
    db.execute(
        "INSERT INTO runs(id,assistant,origin,request,policy,phase) VALUES(1,'a',1,'q',1,?)",
        [Phase::Answered],
    )?;
    db.execute_batch(
        "INSERT INTO messages(seq,assistant,run,content) VALUES(1,'a',1,'查天气');
        INSERT INTO chat_turns(run,root,selection,service,model) VALUES(1,1,1,'service','model');
        INSERT INTO chat_operations(id,run,kind,outcome) VALUES('c',1,'model','confirmed');",
    )?;
    let large = format!("开头{}仅中段{}结尾", "晴".repeat(12500), "雨".repeat(12500));
    let calls = ["read", "write"].map(|id| super::ToolCall {
        id: id.into(),
        name: id.into(),
        arguments: json!({}),
    });
    let messages = vec![
        Message::Assistant {
            text: "经过".into(),
            reasoning: None,
            calls: calls.to_vec(),
        },
        Message::Tool {
            id: "read".into(),
            value: json!(large),
        },
        Message::Tool {
            id: "write".into(),
            value: json!("写入".repeat(15000)),
        },
    ];
    let saved = json!(messages).to_string();
    let replay = json!({"native":large}).to_string();
    db.execute(
        "INSERT INTO chat_batches(run,batch,created_ms,messages,replay) VALUES(1,0,100,?,?)",
        params![saved, replay],
    )?;
    db.execute(
        "INSERT INTO chat_answers(run,text,reasoning) VALUES(1,'正文','内部思考')",
        [],
    )?;
    let indexed = |needle: &str| -> Result<bool> {
        Ok(db
            .prepare("SELECT 1 FROM private_fts WHERE private_fts MATCH ?")?
            .exists([crate::search::literal(needle)?])?)
    };
    assert!(indexed("仅中段")? && !indexed("内部思考")? && !indexed("native")?);
    track(
        &db,
        1,
        0,
        &messages,
        [true, false].into_iter(),
        Some(&replay),
    )?;
    let now = 101 + WEEK_MS;
    assert_eq!(reduce(&db, now)?, 0);
    db.execute(
        "INSERT INTO chat_checkpoints(assistant,through_seq,summary) VALUES ('a',1,'摘要')",
        [],
    )?;
    assert_eq!(reduce(&db, now)?, 0);
    db.execute("UPDATE chat_memory_progress SET through_seq=pending,pending=NULL WHERE assistant='a' AND lane=0", [])?;
    assert_eq!(reduce(&db, now - 1)?, 0);
    db.execute("UPDATE chat_operations SET outcome='unknown'", [])?;
    assert_eq!(reduce(&db, now)?, 0);
    let read = || {
        db.query_row("SELECT messages,replay FROM chat_batches", [], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })
    };
    assert_eq!(read()?, (saved, replay.clone()));
    db.execute(
        "UPDATE chat_operations SET outcome='reconciled',receipt='verified'",
        [],
    )?;
    db.execute("UPDATE messages SET pinned=1 WHERE seq=1", [])?;
    assert_eq!(reduce(&db, now)?, 0);
    assert!(indexed("仅中段")?);
    db.execute("UPDATE messages SET pinned=0 WHERE seq=1", [])?;
    assert_eq!(reduce(&db, now)?, 1);
    assert!(!indexed("仅中段")? && indexed("开头")? && indexed("结尾")? && indexed("写入")?);
    crate::search::rebuild_home(&db)?;
    assert!(!indexed("仅中段")?);
    assert_eq!(reduce(&db, now + 1)?, 0);
    let (trace, provider) = read()?;
    let items = serde_json::from_str::<Vec<Message>>(&trace).unwrap();
    assert_eq!(items[0], messages[0]);
    assert_eq!(items[2], messages[2]);
    let Message::Tool { value, .. } = &items[1] else {
        panic!()
    };
    assert_eq!(value["original_bytes"], large.len());
    assert_eq!(value["shortened_at_ms"], now);
    assert!(value["head"].as_str().unwrap().starts_with("开头"));
    assert!(value["tail"].as_str().unwrap().ends_with("结尾"));
    assert_eq!(
        serde_json::from_str::<Value>(&provider).unwrap()["original_bytes"],
        replay.len()
    );
    // A checkpoint in a different room or a later thread of the same
    // assistant must not destroy an unreviewed original.
    for run in 2..=4 {
        db.execute(
            "INSERT INTO runs(id,assistant,origin,request,policy,phase,scope)
            VALUES(?1,'a',1,'work'||?1,1,?2,1)",
            params![run, Phase::Answered],
        )?;
        db.execute(
            "INSERT INTO messages(seq,assistant,run,content) VALUES(?1,'a',?1,'question')",
            [run],
        )?;
        db.execute(
            "INSERT INTO ch_runs(run,selection,mode_revision) VALUES(?,1,1)",
            [run],
        )?;
        db.execute("INSERT INTO chat_turns(run,root,selection,service,model) VALUES(?1,?1,1,'service','model')",[run])?;
        db.execute(
            "INSERT INTO chat_batches(run,batch,created_ms,messages,replay) VALUES(?,0,100,?,?)",
            params![run, json!(messages).to_string(), replay],
        )?;
        track(
            &db,
            run,
            0,
            &messages,
            [true, false].into_iter(),
            Some(&replay),
        )?;
    }
    db.execute_batch("INSERT INTO ch_work VALUES(2,2,'first'),(3,3,'second');
        INSERT INTO chat_checkpoints(assistant,thread,through_seq,summary) VALUES('a',2,2,'first'),('a',3,3,'second');
        INSERT INTO ch_groups VALUES(1,1,'room','',0);
        INSERT INTO ch_members VALUES(1,'a',1);
        INSERT INTO ch_posts(room,revision,body,mentions) VALUES(1,1,'ask','[]'),(1,1,'answer','[]');
        INSERT INTO ch_group_work(run,trigger_post,assistant,reply_to,publication,decision) VALUES(4,1,'a',1,2,'published');
        INSERT INTO ch_group_checkpoints VALUES(1,'a',2,'public');")?;
    let version = || {
        db.query_row(
            "SELECT history_epoch FROM assistants WHERE id='a'",
            [],
            |r| r.get::<_, i64>(0),
        )
    };
    let before = version()?;
    // Published group replies qualify without a private memory cursor.
    assert_eq!(reduce(&db, now)?, 1);
    assert!(
        !db.prepare("SELECT 1 FROM chat_large_parts WHERE run=4")?
            .exists([])?
    );
    db.execute("UPDATE chat_memory_progress SET through_seq=pending,pending=NULL WHERE assistant='a' AND lane=3", [])?;
    assert_eq!(reduce(&db, now)?, 1);
    db.execute("DELETE FROM ch_members", [])?;
    assert_eq!(reduce(&db, now)?, 0);
    assert_eq!(version()?, before);
    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM chat_batches WHERE replay=?",
            [&replay],
            |r| r.get::<_, i64>(0)
        )?,
        1
    );
    Ok(())
}
