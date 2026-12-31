//! Synthetic 37 SQLite projections, with no user files or provider calls.
//! The installed 37 application is checked separately in the device job.
use super::*;
use rusqlite::params;
use std::path::PathBuf;

struct Temp(PathBuf);
impl Temp {
    fn new() -> Result<Self> {
        let path = std::env::temp_dir().join(format!("dalapp-handover-{}", crate::unique()?));
        snapshot::private_dir(&path)?;
        Ok(Self(path))
    }
}
impl Drop for Temp {
    fn drop(&mut self) {
        fs::remove_dir_all(&self.0).expect("remove isolated migration fixture")
    }
}

const A: &str = "00112233-4455-4677-8899-aabbccddeeff";
const B: &str = "10112233-4455-4677-8899-aabbccddeeff";

#[test]
fn phone_reopens_two_namesakes_and_never_resubmits_or_imports_twice() -> Result<()> {
    let tmp = Temp::new()?;
    let root = &tmp.0;
    let install = root.join("dalapp-mobile");
    snapshot::private_dir(&install)?;
    let target = install.join("home");
    let owner = Credential::issue()?;
    let old = Connection::open(root.join("dalapp.db"))?;
    old.execute_batch("PRAGMA user_version=17;
        CREATE TABLE local_assistants(conversationId,identity,soul,memoryKey,expressionJson);
        CREATE TABLE conversations(id,title,presetId,journalHomeKey,createdAt);
        CREATE TABLE assistant_home(singleton,user);
        CREATE TABLE chat_drafts(owner,body,files);
        CREATE TABLE scheduled_tasks(id,specJson);
        CREATE TABLE messages(id,conversationId,position,role,content,createdAt,attachmentsJson,thoughtsJson,isError,requiresReview);")?;
    for id in [A, B] {
        old.execute(
            "INSERT INTO conversations VALUES(?,'同名',NULL,NULL,100)",
            [id],
        )?;
        old.execute(
            "INSERT INTO local_assistants VALUES(?1,?1,'',?1,NULL)",
            [id],
        )?;
        old.execute(
            "INSERT INTO messages VALUES(?1,?1,1,'USER',?1,100,'[]','[]',0,0)",
            [id],
        )?;
        let dir = root.join("assistants").join(id);
        for folder in ["workspace", "memory"] {
            fs::create_dir_all(dir.join(folder))?;
            fs::write(dir.join(folder).join("note.md"), id)?;
        }
    }
    old.execute(
        "INSERT INTO messages VALUES('3',?,2,'ASSISTANT','完成',102,'[]','[]',0,0)",
        [A],
    )?;
    old.execute(
        "INSERT INTO conversations VALUES(?,'旧群',NULL,NULL,103)",
        [format!("group:{B}")],
    )?;
    let remote = format!("host:{B}:{A}");
    let roster = serde_json::json!({"id":"roster","profile":{"title":"旧群","members":[{"id":A,"name":"同名"},
        {"id":"other:1","name":"同名"},{"id":remote,"name":"同名","device":"旧服务器"}]}});
    let post = serde_json::json!({"id":"open","text":"历史提问","mentions":[A,remote]});
    for (at, body) in [roster, post].into_iter().enumerate() {
        old.execute(
            "INSERT INTO messages VALUES('e',?,?, 'NOTICE',?,106,'[]','[]',0,0)",
            params![format!("group:{B}"), at as i64, body.to_string()],
        )?;
    }
    old.execute("INSERT INTO chat_drafts VALUES(?,'未发送','[]')", [B])?;
    let spec = serde_json::json!({"title":"核对","instruction":"检查目录","assistantId":A,"kind":"CHECK",
        "timing":{"start":"2026-12-31T12:00","zone":"Asia/Shanghai","repeat":"WEEKLY"}});
    old.execute(
        "INSERT INTO scheduled_tasks VALUES('1',?)",
        [spec.to_string()],
    )?;
    let attachment = serde_json::json!([{"id":B,"localPath":"/data/files/attachments/report.bin",
        "name":"报告","mimeType":"application/octet-stream","sizeBytes":3}]);
    old.execute(
        "UPDATE messages SET attachmentsJson=? WHERE id=?",
        params![attachment.to_string(), B],
    )?;
    old.execute_batch("ALTER TABLE messages ADD COLUMN compactionJson TEXT")?;
    old.execute(
        "INSERT INTO messages VALUES('4',?,3,'CHECKPOINT','已完成的旧摘要',103,
        '[]','[]',0,0,?)",
        params![A, r#"{"archivedThrough":2}"#],
    )?;
    old.execute(
        "INSERT INTO messages VALUES('5',?,4,'CHECKPOINT','失败',104,
        '[]','[]',0,0,?)",
        params![A, r#"{"archivedThrough":2,"skipped":true}"#],
    )?;
    old.execute_batch(
        "ALTER TABLE messages ADD COLUMN toolCallsJson TEXT NOT NULL DEFAULT '[]';
         ALTER TABLE messages ADD COLUMN toolCallId TEXT;
         ALTER TABLE messages ADD COLUMN toolName TEXT;
         ALTER TABLE messages ADD COLUMN toolStatus TEXT;
         ALTER TABLE messages ADD COLUMN translation TEXT;",
    )?;
    old.execute(
        "UPDATE messages SET translation='old question' WHERE id=?",
        [A],
    )?;
    old.execute("UPDATE messages SET translation='done' WHERE id='3'", [])?;
    for (position, calls) in [
        (2, r#"[{"id":"0","name":"read_file","argumentsJson":"{}"}]"#),
        (
            4,
            r#"[{"id":"0","name":"write_file","argumentsJson":"{}"}]"#,
        ),
    ] {
        old.execute(
            "INSERT INTO messages(id,conversationId,position,role,content,createdAt,attachmentsJson,thoughtsJson,isError,requiresReview,toolCallsJson)
             VALUES(?,?,?,'ASSISTANT','',105,'[]','[]',0,0,?)",
            params![format!("step-{position}"),B,position,calls],
        )?;
    }
    old.execute(
        "INSERT INTO messages(id,conversationId,position,role,content,createdAt,attachmentsJson,thoughtsJson,isError,requiresReview,toolCallId,toolName,toolStatus)
         VALUES('receipt',?,3,'TOOL','result',106,'[]','[]',0,0,'0','read_file','SUCCEEDED')", [B],
    )?;
    old.execute(
        "INSERT INTO messages(id,conversationId,position,role,content,createdAt,attachmentsJson,thoughtsJson,isError,requiresReview)
         VALUES('check',?,5,'NOTICE','verify the files',107,'[]','[]',1,1)", [B],
    )?;
    drop(old);
    let db = fs::read(root.join("dalapp.db"))?;
    let convert = || {
        let mut stage = |_: &str, _: &[u8], _: Vec<crate::chat::Preset>| Err(Error::Denied);
        migrate(
            Source::Android {
                databases: root,
                files: root,
                stage: &mut stage,
            },
            &target,
            &owner,
        )
    };
    assert!(convert().is_err());
    assert!(!target.exists());
    assert_eq!(db, fs::read(root.join("dalapp.db"))?);
    fs::create_dir(root.join("attachments"))?;
    fs::write(root.join("attachments/report.bin"), b"abc")?;
    let report = convert()?;
    assert_eq!(
        (
            report.assistants,
            report.memories,
            report.files,
            report.attachments
        ),
        (2, 2, 2, 1)
    );
    assert!(matches!(convert(), Err(Error::Conflict)));
    // Exercise a direct conversion, then simulate the records omitted by 38.
    {
        let fresh = Home::open(&target, &owner)?;
        let state = fresh.state()?;
        for table in [
            "chat_group_history",
            "chat_history_details",
            "chat_translations",
        ] {
            assert!(
                state
                    .db
                    .prepare(&format!("SELECT 1 FROM {table}"))?
                    .exists([])?
            );
        }
        state.db.execute_batch(
            "DELETE FROM chat_group_history;
             DELETE FROM chat_history_details;
             DELETE FROM chat_translations WHERE line='answer';
             UPDATE chat_translations SET translated='new question' WHERE line='question';",
        )?;
    }
    let ui = Connection::open(root.join("chat-presentation.db"))?;
    ui.execute_batch(
        "PRAGMA user_version=1;
        CREATE TABLE chat_presentation(key TEXT PRIMARY KEY,pinned,muted,nickname,avatar);
        INSERT INTO chat_presentation VALUES('self',0,0,'Me',NULL);",
    )?;
    ui.execute(
        "INSERT INTO chat_presentation VALUES(?1,1,0,'',?2)",
        params![B, format!("{A}.png")],
    )?;
    drop(ui);
    fs::create_dir(root.join("chat-avatars"))?;
    let photo = b"\x89PNG\r\n\x1a\n\0\0\0\rIHDR\0\0\0\x01\0\0\0\x01";
    fs::write(root.join("chat-avatars").join(format!("{A}.png")), photo)?;
    fs::create_dir(root.join("datastore"))?;
    let prefs=b"\x0a\x14\x0a\x0atheme_mode\x12\x06\x2a\x04DARK\x0a\x1a\x0a\x14auto_compact_percent\x12\x02\x18\x50\x0a\x13\x0a\x0afont_scale\x12\x05\x15\x00\x00\xa0\x3f";
    fs::write(
        root.join("datastore/dalapp_preferences.preferences_pb"),
        prefs,
    )?;
    // A locked speech profile must not delay the other channels. Clearing a
    // restored nickname before the next launch must be a lasting edit.
    fs::write(root.join("speech-config-v1"), "sealed")?;
    let pending = repair_phone(&target, &owner, root, root, |_, _, _, service| {
        if service.speech.is_some() {
            Err(Error::Denied)
        } else {
            Ok(())
        }
    })?;
    assert_eq!(pending.get("speech"), Some(&"locked"));
    {
        let first = Home::open(&target, &owner)?;
        assert_eq!(first.appearance(&owner)?.nickname, "Me");
        first.set_nickname(&owner, "")?;
    }
    let mut restored_speech = false;
    let remaining = repair_phone(&target, &owner, root, root, |_, _, _, service| {
        assert_eq!(service.speech.as_deref(), Some("sealed"));
        restored_speech = true;
        Ok(())
    })?;
    assert!(
        remaining.is_empty()
            && restored_speech
            && !install.join("handover-phone-progress").exists()
    );
    assert!(repair_phone(&target, &owner, root, root, |_, _, _, _| Err(Error::Denied))?.is_empty());
    assert_eq!(db, fs::read(root.join("dalapp.db"))?);
    let home = Home::open(&target, &owner)?;
    let display = home.appearance(&owner)?;
    assert!(display.nickname.is_empty());
    assert_eq!(display.avatars[&records::local_id(B)], A);
    assert!(!display.avatars.contains_key(&records::local_id(A)));
    assert_eq!(home.compression_preference(&owner)?.percent, 80);
    let ui = serde_json::to_value(home.display_settings(&owner)?).unwrap();
    assert_eq!(ui["themeMode"], "DARK");
    assert_eq!(ui["fontScale"], 1.25);
    assert_eq!(
        (report.groups, report.posts, report.drafts, report.tasks),
        (1, 1, 1, 1)
    );
    let plan = home.plans(&owner, 0, 1)?.pop().ok_or(Error::Missing)?;
    assert!(plan.paused && plan.due.is_none() && plan.needs_confirmation);
    assert_eq!(plan.target.assistant, records::local_id(A));
    assert_eq!(
        plan.timing.repeat,
        crate::channels::Repeat::Weekly { days: vec![4] }
    );
    let group = home.groups(&owner, 0, 1)?.pop().ok_or(Error::Missing)?;
    assert_eq!(group.members, vec![records::local_id(A)]);
    assert_eq!(group.former.len(), 1);
    assert_eq!(group.former[0].server, records::local_id(B));
    assert_eq!(group.former[0].assistant, records::local_id(A));
    let target_for = |assistant| crate::Target {
        home: group.home.clone(),
        assistant,
    };
    let timeline = home.timeline(&owner, &target_for(records::local_id(B)), "", None, 8)?;
    let details = timeline.turns[0]
        .history_details
        .as_ref()
        .ok_or(Error::Missing)?;
    assert_eq!(details[0]["result"], "result");
    assert_eq!(details[0]["outcome"], "confirmed");
    assert_eq!(details[1]["outcome"], "unknown");
    assert_eq!(details[2]["review"], true);
    let timeline = home.timeline(&owner, &target_for(records::local_id(A)), "", None, 8)?;
    let lines = serde_json::json!(timeline.turns[0].lines);
    assert_eq!(lines[0]["translation"]["text"], "new question");
    assert_eq!(lines[1]["translation"]["text"], "done");
    assert_eq!(
        home.draft(&owner, &records::local_id(B), None)?
            .ok_or(Error::Missing)?
            .text,
        "未发送"
    );
    let state = home.state()?;
    for table in ["chat_batches", "chat_operations"] {
        assert!(
            !state
                .db
                .prepare(&format!("SELECT 1 FROM {table}"))?
                .exists([])?
        );
    }
    assert!(
        !state
            .db
            .prepare("SELECT 1 FROM ch_posts WHERE closed=0")?
            .exists([])?
    );
    assert_eq!(
        state.db.query_row(
            "SELECT count(*) FROM chat_checkpoints c
        JOIN chat_memory_progress p ON p.assistant=c.assistant AND p.through_seq=c.through_seq
        WHERE c.assistant=? AND c.summary='已完成的旧摘要' AND p.lane=0 AND p.pending IS NULL",
            [records::local_id(A)],
            |r| r.get::<_, i64>(0)
        )?,
        1
    );
    let mut check=state.db.prepare("SELECT a.persona,j.question,j.answer,j.phase,m.body,f.bytes,t.bytes
        FROM assistants a JOIN chat_history j ON j.assistant=a.id
        JOIN res_items m ON m.owner=a.id AND m.kind='memory'
        JOIN res_items p ON p.owner=a.id AND p.kind='project'
        JOIN res_files f ON f.project=p.id LEFT JOIN chat_attachments t ON t.question=j.seq ORDER BY a.id")?;
    let mut rows = check.query([])?;
    for id in [A, B] {
        let row = rows.next()?.ok_or(Error::Missing)?;
        for column in [0, 1, 4] {
            assert_eq!(row.get::<_, String>(column)?, id)
        }
        assert_eq!(row.get::<_, Vec<u8>>(5)?, id.as_bytes());
        assert_eq!(
            row.get::<_, Option<String>>(2)?.as_deref(),
            (id == A).then_some("完成")
        );
        assert_eq!(
            row.get::<_, crate::Phase>(3)?,
            if id == A {
                crate::Phase::Answered
            } else {
                crate::Phase::Interrupted
            }
        );
        assert_eq!(
            row.get::<_, Option<Vec<u8>>>(6)?,
            (id == B).then(|| b"abc".to_vec())
        );
    }
    assert!(rows.next()?.is_none());
    Ok(())
}

#[test]
fn service_ignores_deleted_identity_and_rejects_unknown_schema() -> Result<()> {
    let temp = Temp::new()?;
    let source = temp.0.join("data");
    snapshot::private_dir(&source)?;
    // Match the launcher: an exclusive Windows lock stays live across
    // both snapshot passes and retry. No old data may be lost on failure.
    let writer = fs::File::create_new(source.join("server.lock"))?;
    writer.lock()?;
    let target = temp.0.join("home");
    let owner = Credential::issue()?;
    let path = source.join("server.sqlite");
    let old = Connection::open(&path)?;
    old.execute_batch(
        "PRAGMA application_id=0x44414c50; PRAGMA user_version=12;
        CREATE TABLE device(singleton,user);
        INSERT INTO device VALUES(1,'主人');
        CREATE TABLE assistants(id,profile);
        CREATE TABLE sharing(id,kind,payload);
        CREATE TABLE tasks(owner,id,spec);
        CREATE TABLE messages(id,owner,journal,seq,body);",
    )?;
    old.execute(
        "INSERT INTO assistants VALUES(?,?)",
        params![A, serde_json::json!({"name":"助手","id":A}).to_string()],
    )?;
    old.execute("INSERT INTO assistants VALUES(?,NULL)", [B])?;
    old.execute(
        "INSERT INTO messages VALUES('1',?,'',1,?)",
        params![
            A,
            serde_json::json!({"id":"1","role":"USER","createdAt":123,"content":"留下来"})
                .to_string()
        ],
    )?;
    drop(old);
    let migrate_once = || migrate(Source::Host(&source), &target, &owner);
    assert!(migrate_once().is_err());
    assert!(!target.exists());
    Connection::open(&path)?.execute_batch("PRAGMA user_version=13")?;
    let before = fs::read(&path)?;
    let report = migrate_once()?;
    assert_eq!(
        (report.assistants, report.questions, report.answers),
        (1, 1, 0)
    );
    assert_eq!(fs::read(path)?, before);
    assert_eq!(writer.metadata()?.len(), 0);
    let home = Home::open(&target, &owner)?;
    assert_eq!(home.contacts(&owner, "", 10)?.len(), 1);
    Ok(())
}
