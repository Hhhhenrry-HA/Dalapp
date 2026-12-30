//! Contracts: an uncertain paid turn must not be repeated on reopen;
//! owner edits must survive stale undo; removing a checkpoint may only
//! rewind its own lane. Use real SQLite, with a local stand-in for transport.
use super::*;
use crate::chat::{Delta, Preset, Service, ToolCall, Turn};
use serde_json::json;

enum Provider {
    Unavailable,
    Unknown,
    Create,
    Edit,
    Forbidden,
}

impl ChatModel for Provider {
    fn generate(&self, op: &str, q: &Request, _: &mut dyn FnMut(Delta) -> bool) -> Result<Turn> {
        assert_eq!(
            q.tools.iter().map(|t| t.name.as_str()).collect::<Vec<_>>(),
            ["memory_search", "memory_create", "memory_save"]
        );
        let call = match (self, q.messages.last()) {
            (Self::Unavailable, _) => return Err(Error::Retryable),
            (Self::Unknown | Self::Create, Some(Message::User(original))) => {
                assert!(original.contains("#1") && original.contains("owner-record"));
                assert!(!original.contains("later-record") && !original.contains("summary-only"));
                Some((
                    "memory_create",
                    json!({"name":"preferences","body":if matches!(self, Self::Create) {"T1 [#2]"} else {"T1 [#1]"},"shared":true}),
                ))
            }
            (Self::Create, Some(Message::Tool { value, .. }))
                if value["error"] == "citation_required" =>
            {
                Some((
                    "memory_create",
                    json!({"name":"preferences","body":"T1 [#1]","shared":true}),
                ))
            }
            (Self::Edit, Some(Message::User(original))) => {
                assert!(
                    original.contains("#2")
                        && original.contains("later-record")
                        && !original.contains("owner-record")
                );
                Some(("memory_search", json!({"query":"preferences"})))
            }
            (Self::Edit, Some(Message::Tool { value, .. })) if value["items"].is_array() => {
                let entry = &value["items"][0];
                Some((
                    "memory_save",
                    json!({"id":entry["id"],"revision":entry["revision"],
                    "name":entry["name"],"body":"T2 [#2]"}),
                ))
            }
            (Self::Unknown, _) => return Err(Error::Unconfirmed),
            (Self::Forbidden, _) => Some(("memory_delete", json!({}))),
            _ => None,
        };
        Ok(Turn {
            text: "done".into(),
            reasoning: None,
            receipt: op.into(),
            calls: call
                .into_iter()
                .map(|(name, arguments)| ToolCall {
                    id: op.into(),
                    name: name.into(),
                    arguments,
                })
                .collect(),
        })
    }
}

fn queued_prefixes() -> Result<(std::path::PathBuf, Credential, Home, Target)> {
    let root = std::env::current_exe()?
        .parent()
        .ok_or(Error::Missing)?
        .join(format!("dalapp-memory-{}", crate::unique()?));
    let key = Credential::issue()?;
    let h = Home::create(&root, &key)?;
    let t = h.create_assistant(&key, "sample")?;
    h.register_service(
        &key,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "sim".into(),
                tools: true,
                window: 16384,
                reserve: 1024,
                ..Preset::default()
            }],
        },
    )?;
    h.select_model(&key, &t, 0, "local", "sim")?;
    {
        let state = h.state()?;
        let db = &state.db;
        db.execute(
            "INSERT INTO messages(assistant,content)
            VALUES(?1,'owner-record'),(?1,'later-record')",
            [&t.assistant],
        )?;
        db.execute(
            "INSERT INTO chat_checkpoints(assistant,through_seq,summary)
            VALUES(?1,1,'summary-only'),(?1,2,'')",
            [&t.assistant],
        )?;
    }
    Ok((root, key, h, t))
}

fn pending(h: &Home, key: &Credential) -> Result<MemoryJob> {
    h.memory_jobs(key)?.into_iter().next().ok_or(Error::Missing)
}

fn run(h: &Home, key: &Credential, model: &Provider) -> Result<usize> {
    let job = pending(h, key)?;
    let (service, revision) = h.memory_model(key, &job)?;
    h.consolidate(key, &job, &service, revision, model, &|| false)
}

#[test]
fn only_committed_prefixes_survive_restart_and_undo_checks_versions() -> Result<()> {
    let (root, key, h, t) = queued_prefixes()?;
    h.allow_writes(&key, &t, false)?;
    assert!(h.memory_jobs(&key)?.is_empty());
    h.allow_writes(&key, &t, true)?;
    // A failed first request has no paid prefix to protect. It must leave
    // the very same originals eligible for a later wake.
    let initial = pending(&h, &key)?;
    assert!(matches!(
        run(&h, &key, &Provider::Unavailable),
        Err(Error::Retryable)
    ));
    assert_eq!(pending(&h, &key)?, initial);
    // A completed model request containing a forbidden tool did not
    // write anything but may be billable. Reject, pause and require consent.
    assert!(matches!(
        run(&h, &key, &Provider::Forbidden),
        Err(Error::Unconfirmed)
    ));
    assert!(h.memory_jobs(&key)?.is_empty());
    h.retry_memory(&key, &t, 1)?;
    assert!(matches!(h.retry_memory(&key, &t, 1), Err(Error::Stale)));
    assert!(matches!(
        run(&h, &key, &Provider::Unknown),
        Err(Error::Unconfirmed)
    ));
    drop(h);
    let h = Home::open(&root, &key)?;
    assert!(h.memory_jobs(&key)?.is_empty());
    let changes = json!(h.memory_changes(&key, &t, None)?);
    assert_eq!(changes["paused"], json!([1]));
    assert_eq!(changes["entries"], json!([]));

    h.retry_memory(&key, &t, 1)?;
    assert_eq!(run(&h, &key, &Provider::Create)?, 1);
    let change = |h: &Home| -> Result<i64> {
        let current = json!(h.memory_changes(&key, &t, None)?);
        assert_eq!(current["counts"]["shared"], 1);
        current["entries"][0]["id"].as_i64().ok_or(Error::Missing)
    };
    let creation = change(&h)?;
    drop(h);
    let h = Home::open(&root, &key)?;
    assert_eq!(pending(&h, &key)?.through, 2);
    assert_eq!(run(&h, &key, &Provider::Edit)?, 1);
    let edit = change(&h)?;
    let detail = json!(h.memory_change(&key, &t, edit)?);
    assert_eq!(detail["from"], 2);
    assert_eq!(detail["source"], "later-record");
    assert_eq!(detail["before"], "T1 [#1]");
    assert_eq!(detail["after"], "T2 [#2]");
    assert!(matches!(
        h.undo_memory(&key, &t, creation),
        Err(Error::Stale)
    ));
    h.undo_memory(&key, &t, edit)?;
    assert!(h.memory_jobs(&key)?.is_empty());
    assert_eq!(
        h.state()?
            .db
            .query_row("SELECT body FROM res_items WHERE kind='memory'", [], |r| {
                r.get::<_, String>(0)
            })?,
        "T1 [#1]"
    );
    h.state()?
        .db
        .execute("DELETE FROM chat_checkpoints WHERE through_seq=2", [])?;
    assert_eq!(
        h.state()?
            .db
            .query_row("SELECT through_seq FROM chat_memory_progress", [], |r| r
                .get::<_, i64>(0))?,
        1
    );
    h.state()?.db.execute("DELETE FROM chat_checkpoints", [])?;
    assert!(
        !h.state()?
            .db
            .prepare("SELECT 1 FROM chat_memory_progress")?
            .exists([])?
    );
    drop(h);
    crate::home::clean_sample(&root)
}

// Stale views must not overwrite a later owner edit or expose an expired
// before-image, even before the next housekeeping pass after restart.
#[test]
fn stale_undo_preserves_the_current_shared_note_and_retires_the_old_body() -> Result<()> {
    use crate::resources::{MemoryBook, MemoryEdit, ResourceHost, Resources};
    struct Local;
    impl ResourceHost for Local {}
    for expired in [false, true] {
        let (root, key, h, t) = queued_prefixes()?;
        for model in [Provider::Create, Provider::Edit] {
            assert_eq!(run(&h, &key, &model)?, 1);
        }
        let notice = json!(h.memory_changes(&key, &t, None)?)["entries"][0]["id"]
            .as_i64()
            .ok_or(Error::Missing)?;
        let book = MemoryBook::Shared;
        let current = {
            let resources = Resources::new(&h, &key, &Local);
            let entry = resources.memories(&book, "", None)?.entries.remove(0);
            if expired {
                h.state()?.db.execute(
                    "UPDATE res_memory_undo SET created_ms=created_ms-? WHERE id=?",
                    params![super::super::retention::WEEK_MS, notice],
                )?;
                resources.memory(&book, &entry.key)?
            } else {
                resources.save_memory(
                    &book,
                    &MemoryEdit {
                        key: Some(entry.key),
                        path: entry.path,
                        description: String::new(),
                        body: "owner's new wording".into(),
                    },
                )?
            }
        };
        drop(h);
        let h = Home::open(&root, &key)?;
        assert_eq!(
            json!(h.memory_changes(&key, &t, None)?)["entries"],
            json!([])
        );
        assert!(matches!(
            h.memory_change(&key, &t, notice),
            Err(Error::Stale)
        ));
        assert!(matches!(h.undo_memory(&key, &t, notice), Err(Error::Stale)));
        h.reduce_history(&key)?;
        assert!(
            !h.state()?
                .db
                .prepare("SELECT 1 FROM res_memory_undo")?
                .exists([])?
        );
        assert_eq!(
            Resources::new(&h, &key, &Local)
                .memory(&book, &current.key)?
                .body,
            current.body
        );
        assert!(h.memory_jobs(&key)?.is_empty());
        drop(h);
        crate::home::clean_sample(&root)?;
    }
    Ok(())
}
