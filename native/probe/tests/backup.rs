//! K10: Selective passphrase-encrypted backup, tamper/wrong-passphrase rejection,
//! isolated writable import, fresh credentials, plus readable/recovery/reindex checks.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Submission,
    chat::{ChatModel, Delta, Preset, ReasoningEffort, Runtime, Service, Temperature, Turn},
    portable::{self, BackupSelection},
    resources::{Kind, ResourceHost, Resources},
};
use std::fs;

struct Inert;
impl ResourceHost for Inert {}

struct Fixed(&'static str);
impl ChatModel for Fixed {
    fn generate(
        &self,
        _: &str,
        _: &dalapp_kernel::chat::Request,
        emit: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<Turn> {
        let _ = emit(Delta::Text(self.0.into()));
        Ok(Turn {
            text: self.0.into(),
            reasoning: None,
            calls: Vec::new(),
            receipt: format!("rcpt-{}", self.0),
        })
    }
}

#[test]
fn k10_selective_encrypted_backup_tamper_resistance_and_isolated_import()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let src_dir = dir.path().join("source-home");
    let old_key = Credential::issue()?;
    let home = Home::create(&src_dir, &old_key)?;
    let alice = home.create_assistant(&old_key, "alice")?;
    let bob = home.create_assistant(&old_key, "bob")?;
    home.allow_writes(&old_key, &alice, true)?;
    home.allow_writes(&old_key, &bob, true)?;
    home.register_service(
        &old_key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                record: None,
                token_budget: false,
                name: "m-pro".into(),
                window: 1 << 20,
                reserve: 128,
                tools: true,
                vision: true,
                reasoning: true,
                temperature: Some(Temperature::from_hundredths(50).unwrap()),
                max_output: Some(1024),
                reasoning_effort: Some(ReasoningEffort::Medium),
            }],
        },
    )?;
    for target in [&alice, &bob] {
        let (rev, _) = home.model_selection(&old_key, target)?;
        home.select_model(&old_key, target, rev, "svc", "m-pro")?;
    }

    // Seed private chat history, memories, project files, and a group chat.
    let Receipt::Admitted { run: r_a } = home.submit_chat(
        &old_key,
        &Submission {
            target: alice.clone(),
            request: "a-1".into(),
            text: "ALICE_PRIVATE_Q".into(),
            base: None,
        },
        &[("svc", 1)],
    )?
    else {
        panic!("expected admitted alice run");
    };
    assert_eq!(
        home.converse(r_a, &Runtime::new("svc", &Fixed("ALICE_PRIVATE_ANS")))?,
        Phase::Answered
    );
    let Receipt::Admitted { run: r_b } = home.submit_chat(
        &old_key,
        &Submission {
            target: bob.clone(),
            request: "b-1".into(),
            text: "BOB_EXCLUDED_Q".into(),
            base: None,
        },
        &[("svc", 1)],
    )?
    else {
        panic!("expected admitted bob run");
    };
    assert_eq!(
        home.converse(r_b, &Runtime::new("svc", &Fixed("BOB_EXCLUDED_ANS")))?,
        Phase::Answered
    );
    let res = Resources::new(&home, &old_key, &Inert);
    let mem_a = res.create(Kind::Memory, Some(&alice), "PrefA", "ALICE_MEMORY_SECRET")?;
    let _mem_b = res.create(Kind::Memory, Some(&bob), "PrefB", "BOB_MEMORY_SECRET")?;
    let proj_a = res.create(Kind::Project, Some(&alice), "NotesA", "")?;
    let file_a = res.upload(&proj_a.id, "plan.txt", None, b"ALICE_PROJECT_BYTES")?;
    let _group = home.create_group(&old_key, "Team", &[alice.clone(), bob.clone()], false)?;

    // Also verify readable export, recovery_sample/restore, and rebuild_indexes with new schema columns.
    home.rebuild_indexes(&old_key)?;
    home.export_readable(&old_key, &dir.path().join("readable"))?;
    let seal = home.recovery_sample(&old_key, &dir.path().join("sample"))?;
    let restored = portable::restore(&dir.path().join("sample"), &seal, &dir.path().join("ro"))?;
    assert_eq!(restored.targets()?.len(), 2);
    assert!(matches!(
        restored.records("request_log"),
        Err(Error::Missing)
    ));
    drop(res);
    drop(home);
    let home = Home::open(&src_dir, &old_key)?;
    assert!(
        !home.diagnostics(&old_key)?["logs"]
            .as_array()
            .unwrap()
            .is_empty()
    );

    // 1. Short passphrase must be rejected.
    let backup_path = dir.path().join("alice-only.dalappbk");
    let sel = BackupSelection {
        assistants: Some(vec![alice.assistant.clone()]),
        include_resources: true,
        include_channels: false,
    };
    assert!(matches!(
        home.export_backup(&old_key, &sel, "short", &backup_path),
        Err(Error::Invalid)
    ));
    assert!(!backup_path.exists());

    // 2. Selective encrypted export for Alice only (no Bob, no channels).
    let receipt = home.export_backup(&old_key, &sel, "strong-passphrase-2026", &backup_path)?;
    assert_eq!(receipt.assistant_count, 1);
    assert!(receipt.ciphertext_bytes > 0);
    // Ciphertext must NEVER contain plaintext strings!
    let raw_bytes = fs::read(&backup_path)?;
    let raw_lossy = String::from_utf8_lossy(&raw_bytes);
    assert!(!raw_lossy.contains("ALICE_PRIVATE_ANS"));
    assert!(!raw_lossy.contains("ALICE_MEMORY_SECRET"));
    assert!(!raw_lossy.contains("ALICE_PROJECT_BYTES"));
    assert!(!raw_lossy.contains("BOB_EXCLUDED_ANS"));

    // 3. Wrong passphrase fails closed WITHOUT creating destination directory!
    let bad_dir = dir.path().join("bad-pass-home");
    let new_key = Credential::issue()?;
    assert!(matches!(
        portable::import_backup(&backup_path, "wrong-passphrase-2026", &bad_dir, &new_key),
        Err(Error::Denied)
    ));
    assert!(!bad_dir.exists());

    // 4. 1-bit tamper in ciphertext fails closed WITHOUT creating destination directory!
    let tampered_path = dir.path().join("tampered.dalappbk");
    let mut tampered = raw_bytes.clone();
    let last = tampered.len() - 1;
    tampered[last] ^= 0x01;
    fs::write(&tampered_path, &tampered)?;
    let tamper_dir = dir.path().join("tamper-home");
    assert!(matches!(
        portable::import_backup(
            &tampered_path,
            "strong-passphrase-2026",
            &tamper_dir,
            &new_key
        ),
        Err(Error::Denied)
    ));
    assert!(!tamper_dir.exists());

    // 5. Valid import creates brand-new isolated writable home owned ONLY by `new_key`!
    let imported_dir = dir.path().join("imported-home");
    let (imported, summary) = portable::import_backup(
        &backup_path,
        "strong-passphrase-2026",
        &imported_dir,
        &new_key,
    )?;
    assert_eq!(summary.source_home, receipt.source_home);
    assert_ne!(summary.imported_home, summary.source_home);
    assert_eq!(summary.imported_assistants, vec![alice.assistant.clone()]);
    drop(imported);
    let imported = Home::open(&imported_dir, &new_key)?;
    assert!(
        imported.diagnostics(&new_key)?["logs"]
            .as_array()
            .unwrap()
            .is_empty()
    );

    // Old credential must NOT work on imported home!
    assert!(matches!(imported.identity(&old_key), Err(Error::Denied)));

    // Imported target uses the brand-new home identity!
    let imported_alice = dalapp_kernel::Target {
        home: summary.imported_home.clone(),
        assistant: alice.assistant.clone(),
    };
    let hist = imported.history(&new_key, &imported_alice, "", None, 10)?;
    assert_eq!(hist.records.len(), 1);
    assert_eq!(hist.records[0].question, "ALICE_PRIVATE_Q");
    assert_eq!(hist.records[0].answer.as_deref(), Some("ALICE_PRIVATE_ANS"));

    // Imported resources are disarmed by default until the new owner explicitly re-grants access!
    let imp_res = Resources::new(&imported, &new_key, &Inert);
    assert!(matches!(
        imp_res.entry(&imported_alice, &mem_a.id),
        Err(Error::Missing | Error::Denied)
    ));
    imp_res.grant(
        &imported_alice,
        &mem_a.id,
        dalapp_kernel::resources::Access::Read,
    )?;
    imp_res.grant(
        &imported_alice,
        &proj_a.id,
        dalapp_kernel::resources::Access::Read,
    )?;
    assert_eq!(
        imp_res.entry(&imported_alice, &mem_a.id)?.body,
        "ALICE_MEMORY_SECRET"
    );
    let loaded = imp_res.file(&imported_alice, &file_a)?;
    assert_eq!(loaded, b"ALICE_PROJECT_BYTES");
    assert!(imported.groups(&new_key, 0, 10)?.is_empty());

    // Original home remains completely intact with both Alice and Bob!
    assert_eq!(home.history(&old_key, &bob, "", None, 10)?.records.len(), 1);
    Ok(())
}

// A partial roster cannot export a shared conversation (privacy). Excluded
// project data must not prevent a small export, and the last participant
// leaving must never destroy the owner's group history (data loss).
#[test]
fn selected_archive_keeps_departed_group_history_without_unselected_blobs()
-> dalapp_kernel::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("original"), &key)?;
    let kept = home.create_assistant(&key, "A")?;
    let other = home.create_assistant(&key, "B")?;
    let group = home.create_group(&key, "notes", std::slice::from_ref(&other), false)?;
    let post = home.post_to_group(&key, &group, "one", "saved before departure", &[])?;
    let selection = BackupSelection {
        assistants: Some(vec![kept.assistant.clone()]),
        include_resources: false,
        include_channels: true,
    };
    let file = dir.path().join("notes.dalappbk");
    let password = "only-this-snapshot";
    assert!(matches!(
        home.export_backup(&key, &selection, password, &file),
        Err(Error::Stale)
    ));
    assert!(!file.exists());
    home.delete_contact(
        &key,
        &other,
        "B",
        home.composer(&key, &other)?.history_epoch,
    )?;
    {
        let resources = Resources::new(&home, &key, &Inert);
        let project = resources.create(Kind::Project, Some(&kept), "Large", "")?;
        // 17 versions of 8 MiB exceed the aggregate source budget; keep only
        // one version in memory. None of them were requested for this copy.
        let mut bytes = vec![0; 8 * 1024 * 1024];
        let mut previous = None;
        for version in 0..17 {
            bytes[0] = version;
            let saved = resources.upload(&project.id, "data.bin", previous.as_deref(), &bytes)?;
            previous = Some(saved.id);
        }
    }
    let receipt = home.export_backup(&key, &selection, password, &file)?;
    assert_eq!(receipt.file_count, 0);
    let fresh = Credential::issue()?;
    let path = dir.path().join("restored");
    let (loaded, report) = portable::import_backup(&file, password, &path, &fresh)?;
    drop(loaded);
    let restored = Home::open(&path, &fresh)?;
    assert_eq!(report.imported_assistants, vec![kept.assistant]);
    let room = restored.group(&fresh, group.id)?;
    assert!(room.members.is_empty());
    assert!(
        restored
            .group_posts(&fresh, &room)?
            .iter()
            .any(|row| row.id == post && row.body == "saved before departure")
    );
    assert_eq!(restored.archive_author(&fresh, &other.assistant)?, "B");
    Ok(())
}
