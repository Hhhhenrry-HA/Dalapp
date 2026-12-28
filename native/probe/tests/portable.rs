//! All data, receipts and credentials below are created in fresh, isolated probe roots.
use dalapp_kernel::{
    Error, Home, Phase, Receipt, Result, Scope, Submission, Target, Version,
    channels::{
        ApprovalMode, Effect, Repeat, Schedule, TaskAction, TaskBatch, TaskCall, TaskKind,
        TaskNotice, TaskReceipt, Timing, Zones,
    },
    chat::{Preset, Service},
    portable::{Restored, Seal, restore},
    resources::{Kind, ResourceHost, Resources},
};
use dalapp_probe::{Lab, Sample};
use serde_json::Value;
use std::{fs, path::Path};

fn temp() -> std::io::Result<tempfile::TempDir> {
    tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))
}
fn deliver(lab: &Lab, input: &Submission) -> Result<Version> {
    let run = lab.direct(input)?;
    lab.home.prepare(run, &lab.service)?;
    let ticket = lab.home.preview(&lab.owner, run)?.ticket;
    lab.home
        .decide(&lab.owner, &ticket, true)?
        .ok_or(Error::Stale)?
        .commit()
}
fn manifest(dir: &Path) -> Value {
    serde_json::from_slice(&fs::read(dir.join("manifest.json")).unwrap()).unwrap()
}
fn target(reader: &Restored, old: &Target) -> Result<Target> {
    reader
        .targets()?
        .into_iter()
        .find(|t| t.assistant == old.assistant)
        .ok_or(Error::Missing)
}
fn phase(reader: &Restored, run: i64) -> Result<i64> {
    reader
        .records("runs")?
        .iter()
        .find(|r| r["id"] == run)
        .and_then(|r| r["phase"].as_i64())
        .ok_or(Error::Missing)
}

#[test]
fn two_versions_survive_offline_without_the_live_home_model_or_sample() -> Result<()> {
    let original = temp()?;
    let output = temp()?;
    let sample = Sample::load();
    let lab = Lab::create(original.path(), &sample, 1)?;
    let home = &lab.home;
    let owner = &lab.owner;
    let old = lab.target.clone();
    let other = home.add_assistant(
        owner,
        &sample.assistant,
        std::slice::from_ref(&sample.other_history),
        &sample.other_minutes,
    )?;
    let first = deliver(&lab, &lab.submit)?;
    let edit = Submission {
        target: old.clone(),
        request: "edit".into(),
        text: sample.revision.clone(),
        base: Some(first.clone()),
    };
    let second = deliver(&lab, &edit)?;
    let readable = original.path().join("readable");
    let backup = original.path().join("sample");
    let reader = output.path().join("reader");
    home.export_readable(owner, &readable)?;
    let text = fs::read_to_string(readable.join("history.txt"))?;
    for expected in [
        &sample.history,
        &sample.request,
        &sample.expected,
        &sample.revision,
        &sample.expected_revision,
    ] {
        assert!(text.contains(expected));
    }
    let doc = manifest(&readable);
    assert_eq!(doc["source_home"], old.home);
    assert_eq!(doc["records"]["tables"]["runs"][1]["base_run"], first.run);
    assert_eq!(doc["records"]["tables"]["runs"][1]["object"], second.id);
    assert!(fs::metadata(readable.join("FORMAT.txt"))?.len() > 0);
    for (version, expected) in [
        (&first, &sample.expected),
        (&second, &sample.expected_revision),
    ] {
        let name = format!("delivery-{}.txt", version.id);
        assert_eq!(doc["files"][&name]["sha256"], version.digest);
        assert_eq!(fs::read(readable.join(name))?, expected.as_bytes());
    }
    let seal = home.recovery_sample(owner, &backup)?;
    assert_eq!(seal.source_home, old.home);
    assert_ne!(doc["kind"], manifest(&backup)["kind"]);
    assert!(restore(&readable, &seal, &reader).is_err());
    assert!(Restored::open(&backup, &seal).is_err());
    let restored = restore(&backup, &seal, &reader)?;
    assert_ne!(restored.identity(), old.home);
    assert!(restored.history(&old).is_err());
    assert!(Home::open(&reader, owner).is_err());
    assert!(Home::create(&reader, owner).is_err());
    assert!(Home::open(&backup, owner).is_err());
    assert!(!reader.join("home.sqlite").try_exists()?);
    assert_eq!(lab.fetch(&first)?, sample.expected.as_bytes());
    assert_eq!(lab.service.count(), 2);
    let target_a = target(&restored, &old)?;
    let target_b = target(&restored, &other)?;
    let sealed = serde_json::to_vec(restored.seal()).unwrap();
    drop(restored);
    drop(lab);
    original.close()?;
    let reopened = Restored::open(&reader, &serde_json::from_slice::<Seal>(&sealed).unwrap())?;
    let rows = reopened.history(&target_a)?;
    assert_eq!(rows.len(), 3);
    assert_eq!(rows[0].question, sample.history);
    assert_eq!(rows[1].file.as_ref(), Some(&first));
    assert_eq!(rows[2].file.as_ref(), Some(&second));
    assert_eq!(
        reopened.history(&target_b)?[0].question,
        sample.other_history
    );
    assert_eq!(reopened.source(&target_a)?, sample.minutes);
    assert_eq!(
        reopened.delivery(&target_a, &first)?,
        sample.expected.as_bytes()
    );
    assert_eq!(
        reopened.delivery(&target_a, &second)?,
        sample.expected_revision.as_bytes()
    );
    assert!(reopened.delivery(&target_b, &first).is_err());
    let mut wrong = second.clone();
    wrong.id = first.id.clone();
    assert!(reopened.delivery(&target_a, &wrong).is_err());
    let readable_again = output.path().join("new-export");
    reopened.export_readable(&readable_again)?;
    assert_eq!(
        fs::read_to_string(readable_again.join("history.txt"))?,
        text
    );
    Ok(())
}

#[test]
fn rebuild_preserves_revocations_and_an_approval_only_in_the_original_home() -> Result<()> {
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let owner = &lab.owner;
    let home = &lab.home;
    let grant = home.bind(owner, &lab.target, Scope::Forward)?;
    let review = home.bind(owner, &lab.target, Scope::Review)?;
    assert_eq!(
        home.submit(&grant.credential, &lab.submit)?,
        Receipt::Accepted
    );
    let run = home.lookup(owner, grant.id, &lab.submit.request)?;
    home.revoke(owner, grant.id)?;
    home.prepare(run, &lab.service)?;
    let pending = home.preview(&review.credential, run)?;
    let backup = dir.path().join("backup");
    assert!(matches!(
        home.recovery_sample(&review.credential, &backup),
        Err(Error::Denied)
    ));
    assert!(matches!(
        home.export_readable(&grant.credential, &backup),
        Err(Error::Denied)
    ));
    assert!(matches!(
        home.rebuild_indexes(&review.credential),
        Err(Error::Denied)
    ));
    assert!(!backup.try_exists()?);
    home.rebuild_indexes(owner)?;
    assert_eq!(home.lookup(owner, grant.id, &lab.submit.request)?, run);
    assert!(matches!(
        home.submit(&grant.credential, &lab.submit),
        Err(Error::Denied)
    ));
    let seal = home.recovery_sample(owner, &backup)?;
    let view = restore(&backup, &seal, &dir.path().join("view"))?;
    assert_eq!(phase(&view, run)?, Phase::Interrupted as i64);
    assert_eq!(view.records("runs")?[0]["origin"], grant.id);
    assert!(
        view.records("grants")?
            .iter()
            .all(|r| !r.contains_key("verifier"))
    );
    assert_eq!(view.records("assistants")?[0]["writable"], 0);
    assert_eq!(view.sequences()["grants"], review.id);
    assert_eq!(
        home.preview(&review.credential, run)?.ticket,
        pending.ticket
    );
    let publication = home
        .decide(&review.credential, &pending.ticket, true)?
        .unwrap();
    let staged = dir.path().join("staged");
    let receipt = home.recovery_sample(owner, &staged)?;
    let view = restore(&staged, &receipt, &dir.path().join("view-staged"))?;
    assert_eq!(phase(&view, run)?, Phase::Interrupted as i64);
    assert!(view.records("runs")?[0]["object"].is_null());
    assert_eq!(manifest(&staged)["files"].as_object().unwrap().len(), 1);
    let committed = publication.commit()?;
    assert_eq!(lab.fetch(&committed)?, pending.document.as_bytes());
    assert!(
        view.delivery(&target(&view, &lab.target)?, &committed)
            .is_err()
    );
    assert_eq!(lab.service.count(), 1);
    Ok(())
}

#[test]
fn snapshot_during_dispatch_is_unconfirmed_not_a_new_request() -> Result<()> {
    struct DuringCall<'a> {
        lab: &'a Lab,
        root: &'a Path,
        run: i64,
    }
    impl dalapp_kernel::Model for DuringCall<'_> {
        fn generate(
            &self,
            operation: &str,
            _: dalapp_kernel::ModelInput,
            cancelled: &dyn Fn() -> bool,
        ) -> Result<dalapp_kernel::ModelReply> {
            let sample = self.root.join("in-flight");
            let receipt = self.lab.home.recovery_sample(&self.lab.owner, &sample)?;
            let reader = restore(&sample, &receipt, &self.root.join("reader"))?;
            assert_eq!(phase(&reader, self.run)?, Phase::Unconfirmed as i64);
            let row = &reader.records("runs")?[0];
            assert_eq!(row["operation"], operation);
            assert!(row["model_receipt"].is_null());
            assert!(!cancelled());
            Ok(dalapp_kernel::ModelReply {
                document: "稍后才返回的结果".into(),
                receipt: "confirmed-after-snapshot".into(),
            })
        }
    }
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let run = lab.direct(&lab.submit)?;
    let model = DuringCall {
        lab: &lab,
        root: dir.path(),
        run,
    };
    assert_eq!(lab.home.prepare(run, &model)?, Phase::AwaitingApproval);
    assert_eq!(lab.direct(&lab.submit)?, run);
    assert_eq!(
        lab.home.status(&lab.owner, run)?.model_receipt.as_deref(),
        Some("confirmed-after-snapshot")
    );
    Ok(())
}

struct Offline;
impl ResourceHost for Offline {}

#[test]
fn even_a_matching_checksum_cannot_authorize_unknown_format_rebinding_or_traversal() -> Result<()> {
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let home = &lab.home;
    let run = lab.direct(&lab.submit)?;
    let store = Resources::new(home, &lab.owner, &Offline);
    let audience = dalapp_kernel::resources::Audience::Private;
    store.route(&lab.target, run, audience)?;
    home.stop(&lab.owner, run)?;
    let other = home.add_assistant(&lab.owner, "同名", &[], "独立原料")?;
    let backup = dir.path().join("backup");
    let seal = home.recovery_sample(&lab.owner, &backup)?;
    let meta = backup.join("manifest.json");
    let original = fs::read_to_string(&meta)?;
    let output = dir.path().join("output");
    let protected = dir.path().join("outside.txt");
    fs::write(&protected, "原文件")?;
    // Use the probe's existing offline byte-version receipts as an independent
    // source of SHA-256. No extra dependency, package re-sealing API or live DB edits.
    let project = store.create(Kind::Project, None, "核对输入字节", "")?;
    let pin = |index: usize, bytes: &str| -> Result<Seal> {
        let file = store.upload(
            &project.id,
            &format!("case-{index}"),
            None,
            bytes.as_bytes(),
        )?;
        Ok(Seal {
            source_home: lab.target.home.clone(),
            manifest_sha256: file.digest,
        })
    };
    assert_eq!(pin(0, &original)?, seal);
    // These are machine-protocol mutations. Preserve canonical JSON ordering so
    // failure cannot come solely from pretty-printing or an obsolete checksum.
    let id = &lab.target.assistant;
    let unknown = manifest(&backup)["format_version"].as_u64().unwrap();
    let encoded_route = |value: dalapp_kernel::resources::Audience| {
        serde_json::to_string(&serde_json::to_string(&value).unwrap()).unwrap()
    };
    let cases = [
        original.replace(
            &encoded_route(audience),
            &encoded_route(dalapp_kernel::resources::Audience::Group(1)),
        ),
        original.replace(
            &format!("\"format_version\": {unknown}"),
            "\"format_version\": 9999",
        ),
        original.replace("\"chat_services\":", "\"unexpected_table\":"),
        original.replace(&format!("\"runs\": {run}"), "\"runs\": 0"),
        original.replace("\"writable\": 0", "\"writable\": 1"),
        original.replacen(
            &format!("\"assistant\": \"{id}\""),
            &format!("\"assistant\": \"{}\"", other.assistant),
            2,
        ),
        original.replace(&format!("source-{id}.txt"), "../outside.txt"),
    ];
    for (i, payload) in cases.iter().enumerate() {
        assert_ne!(&original, payload);
        fs::write(&meta, payload)?;
        let receipt = pin(i + 1, payload)?;
        assert!(restore(&backup, &receipt, &output).is_err(), "case {i}");
        assert!(!output.try_exists()?);
        assert_eq!(fs::read_to_string(&protected)?, "原文件");
    }
    fs::write(&meta, &original)?;
    let reader = restore(&backup, &seal, &output)?;
    assert_eq!(phase(&reader, run)?, Phase::Stopped as i64);
    Ok(())
}

#[test]
fn project_bytes_versions_and_memory_survive_but_grants_and_deleted_items_do_not() -> Result<()> {
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let resources = Resources::new(&lab.home, &lab.owner, &Offline);
    let private = Some(&lab.target);
    let memory = resources.create(Kind::Memory, private, "周会", "周四上午十点")?;
    let erased = resources.create(Kind::Memory, private, "旧规则", "不应恢复的旧记忆")?;
    resources.delete(&erased.id, erased.revision)?;
    let project = resources.create(Kind::Project, private, "记录", "")?;
    let first = resources.upload(&project.id, "报告/数据.bin", None, &[0, 1, 255, 2])?;
    let second = resources.upload(&project.id, &first.path, Some(&first.id), &[0, 2, 254, 3])?;
    let backup = dir.path().join("backup");
    let seal = lab.home.recovery_sample(&lab.owner, &backup)?;
    let view = restore(&backup, &seal, &dir.path().join("view"))?;
    assert!(
        view.records("res_items")?
            .iter()
            .any(|r| r["id"] == memory.id && r["body"] == memory.body)
    );
    assert!(
        view.records("res_items")?
            .iter()
            .all(|r| r["id"] != erased.id)
    );
    assert!(view.records("res_grants")?.iter().all(|r| r["access"] == 0));
    let listed = view.resource_versions()?;
    assert_eq!(listed, [first.clone(), second.clone()]);
    assert_eq!(view.resource_file(&listed[0])?, [0, 1, 255, 2]);
    assert_eq!(view.resource_file(&listed[1])?, [0, 2, 254, 3]);
    let mut wrong = first.clone();
    wrong.revision = second.revision;
    assert!(view.resource_file(&wrong).is_err());
    let export = dir.path().join("export");
    view.export_readable(&export)?;
    let doc = manifest(&export);
    let key = doc["records"]["tables"]["res_files"][0]["bytes"]["file"]
        .as_str()
        .unwrap();
    assert_eq!(fs::read(export.join(key))?, [0, 1, 255, 2]);
    assert_eq!(resources.file(&lab.target, &second)?, [0, 2, 254, 3]);
    Ok(())
}

fn register(lab: &Lab) -> Result<()> {
    lab.home.register_service(
        &lab.owner,
        &Service {
            id: "local".into(),
            revision: 1,
            models: vec![Preset {
                name: "fixture".into(),
                window: 65536,
                reserve: 512,
                tools: false,
                reasoning: false,
                ..Preset::default()
            }],
        },
    )?;
    lab.home
        .select_model(&lab.owner, &lab.target, 0, "local", "fixture")?;
    Ok(())
}

#[test]
fn task_batches_are_evidence_not_cursors_and_deleted_groups_do_not_reappear() -> Result<()> {
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    register(&lab)?;
    let home = &lab.home;
    let owner = &lab.owner;
    let roster = std::slice::from_ref(&lab.target);
    let room = home.create_group(owner, "离线项目", roster, true)?;
    let post = home.post_to_group(owner, &room, "1", "仅群里可见", roster)?;
    let run = home.claim_mention(owner, &room, post, &lab.target)?;
    home.stop_group(owner, &room)?;
    home.delete_group(owner, &room)?;
    home.set_channel_mode(owner, &lab.target, ApprovalMode::Automatic)?;
    struct Utc;
    impl Zones for Utc {
        fn offset_ms(&self, zone: &str, _: i64) -> Result<i64> {
            (zone == "UTC").then_some(0).ok_or(Error::Invalid)
        }
    }
    let timing = Timing {
        start: "1970-01-01T00:00".into(),
        zone: "UTC".into(),
        repeat: Repeat::Interval { ms: 15 * 60_000 },
    };
    let plan = home.schedule(
        owner,
        &lab.target,
        &Schedule {
            instruction: "任务专属工作".into(),
            kind: TaskKind::Work,
            timing: timing.clone(),
            mode: ApprovalMode::Automatic,
            notice: TaskNotice::All,
        },
        &Utc,
        0,
    )?;
    let task = home.claim_due(owner, &plan, 500, &Utc)?.run;
    Resources::new(home, owner, &Offline).route(
        &lab.target,
        task,
        dalapp_kernel::resources::Audience::Scheduled(plan.id),
    )?;
    let batch = TaskBatch {
        number: 1,
        calls: vec![TaskCall {
            id: "read".into(),
            wire: "t1".into(),
            action: TaskAction::Read,
        }],
        receipts: vec![TaskReceipt {
            call: "read".into(),
            effect: Effect::Confirmed("record-1".into()),
        }],
    };
    home.record_task_batch(owner, task, &batch)?;
    let cursor = home.suspend_task(owner, task)?;
    let backup = dir.path().join("backup");
    let seal = home.recovery_sample(owner, &backup)?;
    let view = restore(&backup, &seal, &dir.path().join("view"))?;
    assert_eq!(view.history(&target(&view, &lab.target)?)?.len(), 1);
    assert_eq!(phase(&view, run)?, Phase::Removed as i64);
    assert_eq!(phase(&view, task)?, Phase::Interrupted as i64);
    assert!(view.records("ch_groups")?.is_empty());
    assert!(view.records("ch_posts")?.is_empty());
    assert_eq!(view.sequences()["ch_groups"], room.id);
    assert_eq!(view.sequences()["ch_posts"], post);
    assert_eq!(view.sequences()["runs"], task);
    assert_eq!(view.records("ch_plans")?[0]["paused"], 1);
    assert_eq!(view.records("ch_plans")?[0]["automatic"], 0);
    assert!(view.records("ch_plans")?[0]["due"].is_null());
    // The calendar survives the copy; only its live due point is disarmed.
    assert_eq!(
        serde_json::from_str::<Timing>(view.records("ch_plans")?[0]["timing"].as_str().unwrap())
            .unwrap(),
        timing
    );
    assert!(view.records("ch_occurrences")?[0]["cursor"].is_null());
    assert_eq!(
        serde_json::from_str::<TaskBatch>(view.records("ch_batches")?[0]["body"].as_str().unwrap())
            .unwrap(),
        batch
    );
    assert!(view.records("ch_approvals").is_err());
    assert!(view.records("chat_selection")?[0]["service"].is_null());
    assert!(view.records("chat_services")?[0]["presets"].is_null());
    assert_eq!(home.resume_task(owner, &cursor)?, task);
    assert_eq!(home.plan(owner, plan.id)?.due, Some(15 * 60_000));
    Ok(())
}

struct Answer(&'static str);
impl dalapp_kernel::chat::ChatModel for Answer {
    fn generate(
        &self,
        operation: &str,
        _: &dalapp_kernel::chat::Request,
        _: &mut dyn FnMut(dalapp_kernel::chat::Delta) -> bool,
    ) -> Result<dalapp_kernel::chat::Turn> {
        Ok(dalapp_kernel::chat::Turn {
            text: self.0.into(),
            reasoning: None,
            calls: vec![],
            receipt: operation.into(),
        })
    }
}

#[test]
fn only_a_successful_edit_archives_the_wording_of_an_unanswered_question() -> Result<()> {
    use dalapp_kernel::chat::Runtime;
    for edit in [None, Some("second wording")] {
        let dir = temp()?;
        let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
        register(&lab)?;
        let (h, k, t) = (&lab.home, &lab.owner, &lab.target);
        let root = lab.direct(&Submission {
            text: "original wording".into(),
            ..lab.submit.clone()
        })?;
        h.stop(k, root)?;
        let stopped = h.replace_question(k, t, root, "aborted", Some("abandoned"))?;
        h.stop(k, stopped)?;
        assert!(h.answer_versions(k, t, root)?.is_empty());
        let run = h.replace_question(k, t, root, "new", edit)?;
        h.converse(run, &Runtime::new("local", &Answer("new answer")))?;
        let versions = h.answer_versions(k, t, root)?;
        assert_eq!(versions.len(), 1 + usize::from(edit.is_some()));
        if edit.is_some() {
            assert_eq!(versions[0].run, root);
            assert_eq!(versions[0].question, "original wording");
            assert_eq!(versions[0].answer, None);
            assert!(!versions[0].current);
            assert!(h.choose_answer(k, t, run, root).is_err());
        }
        let sample = dir.path().join("sample");
        let seal = h.recovery_sample(k, &sample)?;
        let view = restore(&sample, &seal, &dir.path().join("copy"))?;
        let out = dir.path().join("export");
        view.export_readable(&out)?;
        let text = fs::read_to_string(out.join("history.txt"))?;
        assert_eq!(text.matches("original wording").count(), 1);
        assert!(!text.contains("abandoned"));
        assert_eq!(text.contains("second wording"), edit.is_some());
    }
    Ok(())
}

#[test]
fn removing_adapter_and_forwarder_keeps_selected_answer_versions_and_request_tombstones()
-> Result<()> {
    use dalapp_kernel::chat::Runtime;
    let dir = temp()?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    register(&lab)?;
    let home = &lab.home;
    let owner = &lab.owner;
    let discarded = lab.direct(&lab.submit)?;
    home.converse(discarded, &Runtime::new("local", &Answer("已删除的答复")))?;
    home.forget_question(owner, &lab.target, discarded)?;
    let grant = home.bind(owner, &lab.target, Scope::Forward)?;
    // Same external request label, but a separate origin and a fresh intent.
    assert_eq!(
        home.submit(&grant.credential, &lab.submit)?,
        Receipt::Accepted
    );
    let forwarded = home.lookup(owner, grant.id, &lab.submit.request)?;
    assert_ne!(discarded, forwarded);
    home.converse(forwarded, &Runtime::new("local", &Answer("转达答复")))?;
    assert!(matches!(
        home.replace_question(owner, &lab.target, forwarded, "not-mine", None),
        Err(Error::Stale | Error::Denied)
    ));
    let root = lab.direct(&Submission {
        request: "owner-edit".into(),
        text: "主人单独提问".into(),
        ..lab.submit.clone()
    })?;
    home.converse(root, &Runtime::new("local", &Answer("原答复")))?;
    let edit =
        home.replace_question(owner, &lab.target, root, "corrected", Some("修订后的问题"))?;
    home.converse(edit, &Runtime::new("local", &Answer("所选答复")))?;
    home.revoke(owner, grant.id)?;
    home.retire_service(owner, "local", 1)?;
    home.rebuild_indexes(owner)?;
    assert!(home.services(owner)?.is_empty());
    assert!(matches!(
        home.submit(&grant.credential, &lab.submit),
        Err(Error::Denied)
    ));
    assert!(matches!(lab.direct(&lab.submit), Err(Error::Conflict)));
    let live = home.history(owner, &lab.target, "", None, 100)?;
    assert_eq!(live.records[0].answer.as_deref(), Some("所选答复"));
    let backup = dir.path().join("backup");
    let seal = home.recovery_sample(owner, &backup)?;
    let view = restore(&backup, &seal, &dir.path().join("view"))?;
    let records = view.history(&target(&view, &lab.target)?)?;
    assert_eq!(records, live.records.into_iter().rev().collect::<Vec<_>>());
    assert_eq!(records.last().unwrap().version, Some(edit));
    assert_eq!(records.last().unwrap().root, Some(root));
    let forwarded_record = records
        .iter()
        .find(|r| r.root == Some(forwarded))
        .ok_or(Error::Missing)?;
    assert_eq!(forwarded_record.origin, Some(grant.id));
    assert_eq!(forwarded_record.answer.as_deref(), Some("转达答复"));
    let versions = view.records("chat_answers")?;
    assert_eq!(versions.len(), 3);
    assert!(
        versions
            .iter()
            .any(|r| r["run"] == root && r["text"] == "原答复")
    );
    assert!(
        versions
            .iter()
            .any(|r| r["run"] == edit && r["text"] == "所选答复")
    );
    assert_eq!(phase(&view, discarded)?, Phase::Removed as i64);
    assert!(
        !view
            .records("messages")?
            .iter()
            .any(|m| m["run"] == discarded)
    );
    assert!(
        !view
            .records("chat_operations")?
            .iter()
            .any(|m| m["run"] == discarded)
    );
    assert!(view.records("unregistered").is_err());
    let export = dir.path().join("after-retirement");
    view.export_readable(&export)?;
    let text = fs::read_to_string(export.join("history.txt"))?;
    assert!(text.contains("原答复") && text.contains("所选答复"));
    assert!(!text.contains("已删除的答复"));
    Ok(())
}

#[test]
fn reject_missing_sources_damaged_versions_untrusted_roots_and_foreign_content() -> Result<()> {
    let dir = temp()?;
    let base = dir.path();
    let sample = Sample::load();
    let lab = Lab::create(base, &sample, 1)?;
    let version = deliver(&lab, &lab.submit)?;
    let backup = base.join("backup");
    let output = base.join("output");
    let seal = lab.home.recovery_sample(&lab.owner, &backup)?;
    let mut wrong = seal.clone();
    wrong.source_home = "0".repeat(32);
    assert!(matches!(
        restore(&backup, &wrong, &output),
        Err(Error::Denied)
    ));
    assert!(restore(&backup, &seal, &base.join("a/objects/nested")).is_err());
    assert!(restore(&backup, &seal, &backup.join("nested")).is_err());
    assert!(restore(&backup, &seal, &backup.join("../output")).is_err());
    assert!(
        lab.home
            .export_readable(&lab.owner, &base.join("a/sources/nested"))
            .is_err()
    );
    assert!(!base.join("a/sources/nested").exists());
    assert!(restore(&backup, &seal, &base.join("a")).is_err());
    assert!(restore(&backup, &seal, &backup).is_err());
    assert!(lab.home.recovery_sample(&lab.owner, &backup).is_err());
    let bytes = fs::read(backup.join("manifest.json"))?;
    fs::write(backup.join("manifest.json"), b"SQLite format 3\0")?;
    assert!(restore(&backup, &seal, &output).is_err());
    fs::write(backup.join("manifest.json"), bytes)?;
    let key = format!("delivery-{}.txt", version.id);
    let view_dir = base.join("view");
    let view = restore(&backup, &seal, &view_dir)?;
    let copy = target(&view, &lab.target)?;
    fs::write(view_dir.join(&key), vec![0; version.bytes])?;
    assert!(matches!(
        view.delivery(&copy, &version),
        Err(Error::Content)
    ));
    assert!(Restored::open(&view_dir, view.seal()).is_err());
    assert!(view.export_readable(&output).is_err());
    let object = backup.join(&key);
    fs::write(&object, vec![0; version.bytes])?;
    assert!(matches!(
        restore(&backup, &seal, &output),
        Err(Error::Content)
    ));
    fs::remove_file(&object)?;
    assert!(matches!(
        restore(&backup, &seal, &output),
        Err(Error::Content)
    ));
    fs::write(&object, &sample.expected)?;
    fs::write(backup.join("home.sqlite"), b"SQLite format 3\0")?;
    assert!(matches!(
        restore(&backup, &seal, &output),
        Err(Error::Storage)
    ));
    assert_eq!(lab.fetch(&version)?, sample.expected.as_bytes());
    fs::write(
        base.join("a/objects").join(version.id),
        vec![0; version.bytes],
    )?;
    assert!(matches!(
        lab.home.recovery_sample(&lab.owner, &output),
        Err(Error::Content)
    ));
    fs::remove_file(base.join("a/sources").join(&lab.target.assistant))?;
    assert!(matches!(
        lab.home.export_readable(&lab.owner, &output),
        Err(Error::Content)
    ));
    assert!(!output.try_exists()?);
    Ok(())
}
