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
    let target = root.join("home");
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
    let roster = serde_json::json!({"id":"roster","profile":{"title":"旧群","members":[{"id":A,"name":"同名"},{"id":"other:1","name":"同名"}]}});
    let post = serde_json::json!({"id":"open","text":"历史提问","mentions":[A]});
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
    repair_phone(&target, &owner, root, root, |_, _| Err(Error::Denied))?;
    repair_phone(&target, &owner, root, root, |_, _| Err(Error::Denied))?;
    assert_eq!(db, fs::read(root.join("dalapp.db"))?);
    let home = Home::open(&target, &owner)?;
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
    assert_eq!(
        home.draft(&owner, &records::local_id(B), None)?
            .ok_or(Error::Missing)?
            .text,
        "未发送"
    );
    let state = home.state()?;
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
    let home = Home::open(&target, &owner)?;
    assert_eq!(home.contacts(&owner, "", 10)?.len(), 1);
    Ok(())
}
