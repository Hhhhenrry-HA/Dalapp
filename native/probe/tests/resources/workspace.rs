//! K6: entries a model can create, read, revise and delete, and project files it can
//! page, match, search, edit and remove. Every write passes the same review and base
//! check as file_write; refusal leaves originals untouched.
use super::{fixture, support::*};
use dalapp_kernel::{Error, Result, Scope, resources::*};
use dalapp_probe::Sample;
use serde_json::{Value, json};
use std::sync::atomic::Ordering;

fn names(value: &Value, key: &str) -> Vec<String> {
    value[key]
        .as_array()
        .unwrap()
        .iter()
        .map(|v| v["path"].as_str().unwrap().to_owned())
        .collect()
}

#[test]
fn model_entry_lifecycle_is_reviewed_and_scoped_to_its_own_assistant() -> Result<()> {
    for refuse in [true, false] {
        let (_dir, lab) = fixture()?;
        let t = &lab.target;
        let other = lab
            .home
            .add_assistant(&lab.owner, &Sample::load().assistant, &[], "other")?;
        let host = Restricted {
            deny: refuse,
            ..Restricted::new(&lab.owner)
        };
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let theirs = r.create(Kind::Memory, Some(&other), "格式", "OTHER")?;
        let shared = r.create(Kind::Skill, None, "周报", "SHARED_STEPS")?;
        r.grant(t, &shared.id, Access::Write)?;
        let run = lab.direct(&lab.submit)?;
        let create = call("new", "memory_create", json!({"name":"格式","body":"MINE"}));
        let created = invoke(&r, t, run, &create);
        assert_eq!(created.is_ok(), !refuse);
        assert_eq!(host.approvals.load(Ordering::SeqCst), 1);
        let mine = r.search(t, Kind::Memory, "")?;
        if refuse {
            assert!(mine.is_empty());
            assert_eq!(r.search(t, Kind::Skill, "")?, vec![shared]);
            continue;
        }
        // Same name, separate owners: neither assistant reads the other's entry.
        assert_eq!(mine.len(), 1);
        assert_eq!(mine[0].owner.as_deref(), Some(t.assistant.as_str()));
        assert_eq!(mine[0].body, "MINE");
        assert_eq!(r.search(&other, Kind::Memory, "")?, vec![theirs.clone()]);
        assert!(matches!(r.entry(t, &theirs.id), Err(Error::Missing)));

        // A skill is activated by an authorized read; an unknown or foreign id is refused.
        let read = invoke(
            &r,
            t,
            run,
            &call("read", "skill_read", json!({"id":shared.id})),
        )?;
        assert_eq!(read["instructions"], "SHARED_STEPS");
        assert!(
            invoke(
                &r,
                t,
                run,
                &call("steal", "skill_read", json!({"id":theirs.id}))
            )
            .is_err()
        );

        // An entry created in this run is not authority for this run: it was admitted before.
        let id = created?["id"].as_str().unwrap().to_owned();
        assert!(
            invoke(
                &r,
                t,
                run,
                &call("del0", "memory_delete", json!({"id":id,"revision":1}))
            )
            .is_err()
        );
        let next = run;
        assert!(
            invoke(
                &r,
                t,
                next,
                &call(
                    "del1",
                    "memory_delete",
                    json!({"id":theirs.id,"revision":1})
                )
            )
            .is_err()
        );
        assert!(
            invoke(
                &r,
                t,
                next,
                &call("del2", "skill_delete", json!({"id":shared.id,"revision":2}))
            )
            .is_err()
        );
        invoke(
            &r,
            t,
            next,
            &call("del3", "skill_delete", json!({"id":shared.id,"revision":1})),
        )?;
        assert!(r.search(t, Kind::Skill, "")?.is_empty());
        assert_eq!(r.search(&other, Kind::Memory, "")?, vec![theirs]);
    }
    Ok(())
}

#[test]
fn a_revoked_entry_or_project_gives_no_access_to_an_old_run_or_approval() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let admin_host = Restricted::new(&lab.owner);
    let admin = Resources::new(&lab.home, &lab.owner, &admin_host);
    let memory = admin.create(Kind::Memory, Some(t), "约定", "BODY")?;
    let project = admin.create(Kind::Project, Some(t), "报告", "")?;
    let v = admin.upload(&project.id, "a.md", None, b"alpha\nbeta")?;
    let run = lab.direct(&lab.submit)?;
    let found = invoke(
        &admin,
        t,
        run,
        &call("q", "memory_search", json!({"query":"约定"})),
    )?;
    assert_eq!(found["items"][0]["id"], memory.id.as_str());
    // Revoke while the edit waits for review: the approval cannot commit.
    let revoke = |_: &Review| -> Result<()> {
        admin.grant(t, &memory.id, Access::None)?;
        admin.grant(t, &project.id, Access::None)?;
        Ok(())
    };
    let host = Restricted {
        review_hook: Some(&revoke),
        ..Restricted::new(&lab.owner)
    };
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let edit = call(
        "edit",
        "file_edit",
        json!({"project":project.id,"path":"a.md","base":v.id,"edits":[{"old":"beta","new":"gamma"}]}),
    );
    assert!(invoke(&r, t, run, &edit).is_err());
    assert_eq!(admin.head(&project.id, "a.md")?, Some(v.clone()));
    // Re-granting does not revive the old run's view of either resource.
    admin.grant(t, &memory.id, Access::Write)?;
    admin.grant(t, &project.id, Access::Write)?;
    let ids_from_old_search = json!({"id":memory.id,"revision":1});
    assert!(
        invoke(
            &admin,
            t,
            run,
            &call("old", "memory_delete", ids_from_old_search)
        )
        .is_err()
    );
    for (name, args) in [
        ("file_list", json!({"project":project.id,"query":""})),
        ("file_find", json!({"project":project.id,"pattern":"*.md"})),
        ("file_search", json!({"project":project.id,"text":"alpha"})),
    ] {
        assert!(invoke(&admin, t, run, &call(name, name, args)).is_err());
    }
    assert_eq!(admin.entry(t, &memory.id)?.body, "BODY");
    Ok(())
}

#[test]
fn project_files_page_match_and_search_without_crossing_same_named_projects() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let a = r.create(Kind::Project, Some(t), "同名", "")?;
    let b = r.create(Kind::Project, Some(t), "同名", "")?;
    for path in [
        "docs/plan.md",
        "docs/deep/notes.MD",
        "src/main.rs",
        "readme.txt",
    ] {
        r.upload(
            &a.id,
            path,
            None,
            format!("{path}\nNeedle here\n").as_bytes(),
        )?;
    }
    r.upload(&a.id, "bin/blob", None, &[0xff, 0xfe, b'n'])?;
    r.upload(&b.id, "docs/plan.md", None, b"needle in b")?;
    let run = lab.direct(&lab.submit)?;
    let page = invoke(
        &r,
        t,
        run,
        &call(
            "p",
            "file_list",
            json!({"project":a.id,"query":"","offset":1,"limit":2}),
        ),
    )?;
    assert_eq!(page["total"], 5);
    assert_eq!(
        names(&page, "files"),
        ["docs/deep/notes.MD", "docs/plan.md"]
    );
    let found = invoke(
        &r,
        t,
        run,
        &call("g", "file_find", json!({"project":a.id,"pattern":"*.md"})),
    )?;
    assert_eq!(
        names(&found, "files"),
        ["docs/deep/notes.MD", "docs/plan.md"]
    );
    let deep = invoke(
        &r,
        t,
        run,
        &call(
            "g2",
            "file_find",
            json!({"project":a.id,"pattern":"docs/**/*.md"}),
        ),
    )?;
    assert_eq!(deep["total"], 2);
    let shallow = invoke(
        &r,
        t,
        run,
        &call(
            "g3",
            "file_find",
            json!({"project":a.id,"pattern":"docs/*.md"}),
        ),
    )?;
    assert_eq!(names(&shallow, "files"), ["docs/plan.md"]);
    let hits = invoke(
        &r,
        t,
        run,
        &call(
            "s",
            "file_search",
            json!({"project":a.id,"text":"NEEDLE","prefix":"docs/"}),
        ),
    )?;
    assert_eq!(hits["total"], 2);
    assert!(
        hits["matches"]
            .as_array()
            .unwrap()
            .iter()
            .all(|m| m["line"] == 2)
    );
    let all = invoke(
        &r,
        t,
        run,
        &call("s2", "file_search", json!({"project":a.id,"text":"needle"})),
    )?;
    assert_eq!(all["total"], 4);
    assert_eq!(all["skipped"], json!(["bin/blob"]));
    // The owner view answers the same queries through its own entry.
    assert_eq!(r.find_files(t, &b.id, "*.md", 0, 10)?.total, 1);
    assert_eq!(r.search_files(t, &b.id, "needle", "", 0, 10)?.total, 1);
    assert!(matches!(
        r.find_files(t, &a.id, "*", 0, 0),
        Err(Error::Invalid)
    ));
    Ok(())
}

#[test]
fn edit_and_delete_commit_only_against_the_reviewed_base() -> Result<()> {
    for case in ["refuse", "moved", "ok"] {
        let (_dir, lab) = fixture()?;
        let t = &lab.target;
        let admin_host = Restricted::new(&lab.owner);
        let admin = Resources::new(&lab.home, &lab.owner, &admin_host);
        let project = admin.create(Kind::Project, Some(t), "工作", "")?;
        let base = admin.upload(&project.id, "a.txt", None, b"one two three")?;
        let other = admin.upload(&project.id, "b.txt", None, b"keep")?;
        let run = lab.direct(&lab.submit)?;
        let moved = |_: &Review| -> Result<()> {
            if case == "moved" {
                admin.upload(&project.id, "a.txt", Some(&base.id), b"one two three!")?;
            }
            Ok(())
        };
        let host = Restricted {
            review_hook: Some(&moved),
            deny: case == "refuse",
            ..Restricted::new(&lab.owner)
        };
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let mut edit = call(
            "edit",
            "file_edit",
            json!({"project":project.id,"path":"a.txt","base":base.id,
                "edits":[{"old":"two","new":"2"},{"old":"three","new":"3"}]}),
        );
        let result = invoke(&r, t, run, &edit);
        assert_eq!(result.is_ok(), case == "ok");
        let head = r.head(&project.id, "a.txt")?.unwrap();
        match case {
            "refuse" => assert_eq!(head, base),
            "moved" => assert_eq!(r.file(t, &head)?, b"one two three!"),
            _ => {
                assert_eq!(head, version(result?));
                assert_eq!(head.source.as_ref(), Some(&base.id));
                assert_eq!(r.file(t, &head)?, b"one 2 3");
                assert_eq!(r.file(t, &base)?, b"one two three");
            }
        }
        assert_eq!(r.head(&project.id, "b.txt")?, Some(other.clone()));
        if case != "ok" {
            continue;
        }
        // A non-unique or missing fragment is refused before review.
        let approvals = host.approvals.load(Ordering::SeqCst);
        edit.id = "dup".into();
        edit.arguments["base"] = head.id.clone().into();
        edit.arguments["edits"] = json!([{"old":" ","new":"_"}]);
        assert!(matches!(invoke(&r, t, run, &edit), Err(Error::Invalid)));
        assert_eq!(host.approvals.load(Ordering::SeqCst), approvals);
        // Delete the exact head; the path disappears, earlier versions stay readable.
        let stale = call(
            "stale",
            "file_delete",
            json!({"project":project.id,"path":"a.txt","base":base.id}),
        );
        assert!(invoke(&r, t, run, &stale).is_err());
        let removal = invoke(
            &r,
            t,
            run,
            &call(
                "rm",
                "file_delete",
                json!({"project":project.id,"path":"a.txt","base":head.id}),
            ),
        )?;
        assert_eq!(removal["version"]["source"], head.id.as_str());
        assert!(r.head(&project.id, "a.txt")?.is_none());
        assert_eq!(r.file(t, &head)?, b"one 2 3");
        let listed = r.find_files(t, &project.id, "*", 0, 10)?;
        assert_eq!(listed.files, std::slice::from_ref(&other));
        // A new file at the removed path continues the version sequence.
        let again = r.upload(&project.id, "a.txt", None, b"new")?;
        assert_eq!(again.revision, 4);
        assert!(matches!(
            r.remove_file(&project.id, "a.txt", &head.id),
            Err(Error::Stale)
        ));
        r.remove_file(&project.id, "a.txt", &again.id)?;
        assert!(r.head(&project.id, "a.txt")?.is_none());
    }
    Ok(())
}

#[test]
fn a_named_project_that_is_no_longer_granted_is_not_replaced_by_another() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let gone = r.create(Kind::Project, Some(t), "报告", "")?;
    let kept = r.create(Kind::Project, Some(t), "默认", "")?;
    let v = r.upload(&gone.id, "a.txt", None, b"x")?;
    r.grant(t, &gone.id, Access::None)?;
    let run = lab.direct(&lab.submit)?;
    for c in [
        call(
            "w",
            "file_write",
            json!({"destination":{"project":gone.id,"path":"a.txt","base":v.id},"text":"y"}),
        ),
        call(
            "e",
            "file_edit",
            json!({"project":gone.id,"path":"a.txt","base":v.id,"edits":[{"old":"x","new":"y"}]}),
        ),
        call(
            "d",
            "file_delete",
            json!({"project":gone.id,"path":"a.txt","base":v.id}),
        ),
    ] {
        assert!(invoke(&r, t, run, &c).is_err());
    }
    assert_eq!(host.approvals.load(Ordering::SeqCst), 0);
    assert_eq!(r.head(&gone.id, "a.txt")?, Some(v));
    assert!(r.find_files(t, &kept.id, "*", 0, 10)?.files.is_empty());
    let review = lab.home.bind(&lab.owner, t, Scope::Forward)?;
    let forwarder = Resources::new(&lab.home, &review.credential, &host);
    assert!(matches!(
        forwarder.find_files(t, &kept.id, "*", 0, 10),
        Err(Error::Denied)
    ));
    Ok(())
}
