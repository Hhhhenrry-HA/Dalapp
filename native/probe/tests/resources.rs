//! Owner authorizations, durable effects and original bytes. All homes live inside
//! Cargo's dedicated temporary test root. No production paths or endpoints.
#[path = "resources/effects.rs"]
mod effects;
#[path = "resources/products.rs"]
mod products;
#[path = "resources/shell.rs"]
mod shell;
#[path = "formats/samples.rs"]
mod samples;
#[path = "resources/support.rs"]
mod support;
#[path = "resources/workspace.rs"]
mod workspace;

use dalapp_kernel::{
    Credential, Error, Home, Phase, Result, Scope,
    chat::{self, Tools},
    resources::*,
};
use dalapp_probe::{Lab, Sample};
use serde_json::json;
use std::sync::atomic::Ordering;
use support::*;

fn media(kind: Kind) -> Vec<u8> {
    match kind {
        Kind::Image => samples::png_bytes(),
        Kind::Audio => samples::wave_bytes(),
        Kind::Video => samples::mp4_bytes(),
        _ => panic!("unexpected media kind"),
    }
}

fn fixture() -> Result<(tempfile::TempDir, Lab)> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    Ok((dir, lab))
}

#[test]
fn a_file_picker_cannot_follow_revocation_or_rebind_a_project() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let a = &lab.target;
    let other = lab
        .home
        .create_assistant(&lab.owner, &Sample::load().assistant)?;
    let project = r.create(Kind::Project, Some(a), "project", "")?;
    let pick = || r.prepare_import(a, &project.id, "notes", None);
    let old = pick()?;
    assert!(matches!(
        r.prepare_import(&other, &project.id, "notes", None),
        Err(Error::Denied)
    ));
    r.grant(a, &project.id, Access::Read)?;
    assert!(matches!(r.import(&old, b"blocked"), Err(Error::Denied)));
    r.grant(a, &project.id, Access::Write)?;
    assert!(matches!(r.import(&old, b"stale"), Err(Error::Stale)));
    let renamed = pick()?;
    r.update(&project.id, 1, "renamed", "")?;
    assert!(matches!(r.import(&renamed, b"stale"), Err(Error::Stale)));
    let latest = pick()?;
    let actual = r.import(&latest, b"approved")?;
    assert_eq!(actual.revision, 1);
    assert!(matches!(r.import(&latest, b"second"), Err(Error::Stale)));
    assert_eq!(r.head(&project.id, "notes")?, Some(actual.clone()));
    assert!(matches!(
        r.project_files(&other, &project.id, ""),
        Err(Error::Denied)
    ));
    r.grant(a, &project.id, Access::Read)?;
    let view = r.project_files(a, &project.id, "not")?;
    assert!(!view.writable);
    assert_eq!(view.revision, 2);
    assert_eq!(view.files, [actual]);
    r.grant(a, &project.id, Access::None)?;
    assert!(matches!(
        r.project_files(a, &project.id, ""),
        Err(Error::Denied)
    ));
    Ok(())
}

#[test]
fn a_picker_rechecks_all_visible_names_before_saving_the_selected_bytes() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let a = &lab.target;
    let project = r.create(Kind::Project, Some(a), "Équipe", "")?;
    let shared = r.create(Kind::Project, None, "　éQUIPE　", "")?;
    let pick = || r.prepare_import(a, &project.id, "camera.jpg", None);
    let before = pick()?; // another project is not visible yet
    r.grant(a, &shared.id, Access::Read)?;
    assert!(matches!(pick(), Err(Error::Stale)));
    assert!(matches!(r.import(&before, b"blocked"), Err(Error::Stale)));
    for id in [&project.id, &shared.id] {
        assert!(r.head(id, "camera.jpg")?.is_none());
    }
    r.grant(a, &shared.id, Access::None)?;
    assert_eq!(r.import(&pick()?, b"selected")?.project, project.id);
    Ok(())
}

#[test]
fn private_shared_and_regranted_entries_do_not_cross_assistants_or_runs() -> Result<()> {
    let (dir, lab) = fixture()?;
    let target = &lab.target;
    let other = lab
        .home
        .add_assistant(&lab.owner, &Sample::load().assistant, &[], "other")?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let private = r.create(Kind::Memory, Some(target), "格式", "第一页结论")?;
    let theirs = r.create(Kind::Memory, Some(&other), "格式", "不公开")?;
    let shared = r.create(Kind::Skill, None, "格式", "每页一句")?;
    assert!(r.search(target, Kind::Skill, "")?.is_empty());
    assert!(matches!(
        r.grant(target, &theirs.id, Access::Read),
        Err(Error::Denied)
    ));
    assert_eq!(r.search(&other, Kind::Memory, "")?, vec![theirs]);
    let epoch = r.grant(target, &shared.id, Access::Write)?;
    r.grant(&other, &shared.id, Access::Read)?;
    let run = lab.direct(&lab.submit)?;
    assert_eq!(r.grant(target, &shared.id, Access::Write)?, epoch);
    let result = invoke(
        &r,
        target,
        run,
        &call("read", "memory_search", json!({"query":"格式"})),
    )?;
    assert_eq!(result["items"], json!([private]));
    let edit = call(
        "skill",
        "skill_save",
        json!({"id":shared.id,"revision":1,"name":"格式","body":"每页两句"}),
    );
    assert_eq!(invoke(&r, target, run, &edit)?["revision"], 2);
    assert_eq!(r.search(&other, Kind::Skill, "")?[0].body, "每页两句");
    assert!(matches!(
        r.update(&shared.id, 1, "格式", "旧写入"),
        Err(Error::Stale)
    ));
    let revise = call(
        "save",
        "memory_save",
        json!({"id":private.id,"revision":1,"name":"格式","body":"第一页结果"}),
    );
    invoke(&r, target, run, &revise)?;
    let first = r.grant(target, &shared.id, Access::None)?;
    assert!(first > epoch);
    assert!(r.search(target, Kind::Skill, "")?.is_empty());
    assert!(r.grant(target, &shared.id, Access::Write)? > first);
    assert!(
        r.catalog(target, run)?
            .iter()
            .all(|s| s.name != "skill_search")
    );
    assert_eq!(
        invoke(
            &r,
            target,
            run,
            &call("old", "skill_search", json!({"query":""}))
        )?["items"],
        json!([])
    );
    assert!(invoke(&r, &other, run, &edit).is_err());
    let forward = lab.home.bind(&lab.owner, target, Scope::Forward)?;
    let bad = Resources::new(&lab.home, &forward.credential, &host);
    assert!(matches!(
        bad.search(target, Kind::Memory, ""),
        Err(Error::Denied)
    ));
    assert!(bad.catalog(target, run).is_err());
    drop(r);
    drop(lab.home);
    let home = Home::open(&dir.path().join("a"), &lab.owner)?;
    let r = Resources::new(&home, &lab.owner, &host);
    assert_eq!(r.search(target, Kind::Memory, "")?[0].body, "第一页结果");
    assert_eq!(r.search(target, Kind::Skill, "")?[0].revision, 2);
    r.delete(&shared.id, 2)?;
    assert!(r.search(&other, Kind::Skill, "")?.is_empty());
    Ok(())
}

#[test]
fn approval_binds_version_resource_epoch_and_reviewer_not_model_text() -> Result<()> {
    for case in [
        "refuse",
        "change",
        "regrant",
        "revoke_reviewer",
        "stop",
        "ok",
    ] {
        let (_dir, lab) = fixture()?;
        let target = &lab.target;
        let review = lab.home.bind(&lab.owner, target, Scope::Review)?;
        let local = Restricted::new(&lab.owner);
        let admin = Resources::new(&lab.home, &lab.owner, &local);
        let project = admin.create(Kind::Project, Some(target), "记录", "")?;
        let original = admin.upload(&project.id, "notes/a", None, b"first")?;
        let run = lab.direct(&lab.submit)?;
        let before = |preview: &Review| -> Result<()> {
            assert_eq!(preview.previous.as_ref(), Some(&original));
            match case {
                "change" => {
                    admin.upload(&project.id, "notes/a", Some(&original.id), b"external")?;
                }
                "regrant" => {
                    admin.grant(target, &project.id, Access::None)?;
                    admin.grant(target, &project.id, Access::Write)?;
                }
                "revoke_reviewer" => lab.home.revoke(&lab.owner, review.id)?,
                "stop" => {
                    admin.stop(&preview.operation)?;
                }
                _ => (),
            }
            Ok(())
        };
        let host = Restricted {
            review_hook: Some(&before),
            deny: case == "refuse",
            ..Restricted::new(&review.credential)
        };
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let mut edit = call(
            "write",
            "file_write",
            json!({"destination":{"project":project.id,"path":"notes/a","base":original.id},"text":"second"}),
        );
        let mut forged = edit.clone();
        forged.arguments["approved"] = true.into();
        assert!(matches!(
            invoke(&r, target, run, &forged),
            Err(Error::Invalid)
        ));
        assert_eq!(host.approvals.load(Ordering::SeqCst), 0);
        let result = invoke(&r, target, run, &edit);
        let head = r.head(&project.id, "notes/a")?.unwrap();
        assert_eq!(result.is_ok(), case == "ok");
        match case {
            "change" => assert_eq!(r.file(target, &head)?, b"external"),
            "ok" => {
                assert_eq!(head.source.as_ref(), Some(&original.id));
                assert_eq!(r.file(target, &head)?, b"second");
                assert_eq!(r.file(target, &original)?, b"first");
                let read = invoke(
                    &r,
                    target,
                    run,
                    &call(
                        "read",
                        "file_read",
                        json!({"project":project.id,"version":original.id}),
                    ),
                )?;
                assert_eq!(read["text"], "first");
                let files = invoke(
                    &r,
                    target,
                    run,
                    &call(
                        "list",
                        "file_list",
                        json!({"project":project.id,"query":"notes"}),
                    ),
                )?;
                assert_eq!(files["files"], json!([head]));
            }
            _ => assert_eq!(head, original),
        }
        assert!(invoke(&r, target, run, &edit).is_err());
        edit.arguments["text"] = "conflict".into();
        assert!(matches!(
            invoke(&r, target, run, &edit),
            Err(Error::Conflict)
        ));
        assert_eq!(host.approvals.load(Ordering::SeqCst), 1);
        for path in [
            "../bad",
            "/outside",
            "C:/bad",
            "symlink\\file",
            "empty//name",
        ] {
            assert!(matches!(
                admin.upload(&project.id, path, None, b"no"),
                Err(Error::Invalid)
            ));
        }
    }
    Ok(())
}

const OWNER_TOOLS: &[&str] = &[
    "history_search",
    "history_read",
    "memory_create",
    "update_profile",
    "skill_save",
];

#[test]
fn a_full_mcp_service_cannot_crowd_out_another_domains_fixed_tools() -> Result<()> {
    use dalapp_kernel::channels::ChannelTools;
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let home = &lab.home;
    config(home, &lab.owner, t, true)?;
    let host = Restricted::new(&lab.owner);
    let tools = Resources::new(home, &lab.owner, &host);
    let channel = ChannelTools::new(home, &lab.owner);
    tools.create(Kind::Mcp, Some(t), "full", "full")?;
    let run = lab.direct(&lab.submit)?;
    assert_eq!(tools.catalog(t, run)?.len(), chat::MAX_TOOLS);
    let model = Script(|req: &chat::Request| {
        let names: Vec<_> = req.tools.iter().map(|s| s.name.as_str()).collect();
        assert!(names.iter().all(|n| !n.starts_with("mcp_")));
        for fixed in OWNER_TOOLS.iter().copied().chain(["delegation_status"]) {
            assert!(names.contains(&fixed));
        }
        vec![]
    });
    let runtime = chat::Runtime::new("lab", &model)
        .with_tools(&tools)
        .with_tools(&channel);
    assert_eq!(home.converse(run, &runtime)?, Phase::Answered);
    assert_eq!(host.count(), 0);
    Ok(())
}

#[test]
fn mcp_qualified_routing_discovery_failures_and_fixed_search_channels() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let t = &lab.target;
    let a = r.create(Kind::Mcp, Some(t), "同名", "local")?;
    let b = r.create(Kind::Mcp, Some(t), "同名", "other")?;
    for key in ["large", "offline", "missing", "full"] {
        r.create(Kind::Mcp, Some(t), "同名", key)?;
    }
    let web = r.create(Kind::Web, Some(t), "受限网页", "local")?;
    let index = r.create(Kind::Retrieval, Some(t), "本地索引", "local")?;
    let run = lab.direct(&lab.submit)?;
    let tools = r.catalog(t, run)?;
    let names: Vec<_> = tools
        .iter()
        .filter(|s| s.name.starts_with("mcp_"))
        .map(|s| s.name.as_str())
        .collect();
    assert_eq!(names.len(), 2);
    assert_ne!(names[0], names[1]);
    assert_eq!(host.discoveries.load(Ordering::SeqCst), 5);
    let mut seen = Vec::new();
    for (n, name) in names.iter().enumerate() {
        let result = invoke(
            &r,
            t,
            run,
            &call(&format!("mcp{n}"), name, json!({"text":"中文"})),
        )?;
        assert_eq!(result["size"], 6);
        seen.push(result["server"].as_str().unwrap().to_owned());
    }
    assert!(seen.contains(&a.id) && seen.contains(&b.id));
    r.grant(t, &seen[0], Access::None)?;
    r.grant(t, &seen[0], Access::Write)?;
    assert!(invoke(&r, t, run, &call("stale", names[0], json!({"text":"x"}))).is_err());
    for (tool, service, kind) in [
        ("retrieve", &index, "retrieval"),
        ("web_search", &web, "web"),
    ] {
        let result = invoke(
            &r,
            t,
            run,
            &call(tool, tool, json!({"service":service.id,"query":"定稿"})),
        )?;
        assert_eq!(result["channel"], kind);
        assert_eq!(result["hits"], json!([{"source":"a","body":"定稿：周三"}]));
    }
    assert!(
        invoke(
            &r,
            t,
            run,
            &call("wrong", "retrieve", json!({"service":web.id,"query":"x"}))
        )
        .is_err()
    );
    assert_eq!(host.count(), 4);
    Ok(())
}

#[test]
fn office_sources_are_immutable_and_each_new_document_is_reopened() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let project = r.create(Kind::Project, Some(t), "项目", "")?;
    let codec = r.create(Kind::Office, Some(t), "文档", "local")?;
    let run = lab.direct(&lab.submit)?;
    for (format, spec, field) in [
        ("docx", json!({"paragraphs":["周报"]}), "paragraphs"),
        (
            "pptx",
            json!({"slides":[{"title":"周报","body":"四月"}]}),
            "slides",
        ),
        ("xlsx", json!({"rows":[["计划",10]]}), "rows"),
    ] {
        let mut make = call(
            format,
            "render_office",
            json!({"service":codec.id,"destination":{"project":project.id,"path":format},"format":format,"spec":spec}),
        );
        let base = version(invoke(&r, t, run, &make)?);
        let bytes = r.file(t, &base)?;
        assert!(bytes.starts_with(b"PK"));
        make.id = format!("edit-{format}");
        make.arguments["source"] = base.id.clone().into();
        make.arguments["destination"]["base"] = base.id.clone().into();
        let revised = version(invoke(&r, t, run, &make)?);
        assert_eq!(revised.source.as_ref(), Some(&base.id));
        assert_eq!(r.file(t, &base)?, bytes);
        let inspect = call(
            "inspect",
            "file_inspect",
            json!({"service":codec.id,"project":project.id,"format":format,"version":revised.id}),
        );
        let info = invoke(&r, t, run, &inspect)?;
        assert_eq!(info[field], json!([spec[field][0], spec[field][0]]));
    }
    let bad = r.upload(&project.id, "bad.docx", None, b"zip?")?;
    assert!(invoke(&r,t,run,&call("bad","render_office",json!({"service":codec.id,"format":"docx","source":bad.id,"spec":{"paragraphs":["x"]},"destination":{"project":project.id,"path":"out"}}))).is_err());
    assert!(r.head(&project.id, "out")?.is_none());
    Ok(())
}
