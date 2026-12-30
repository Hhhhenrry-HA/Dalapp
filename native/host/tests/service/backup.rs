//! Owner-only recovery must not depend on the old service, mutate an
//! existing destination, or bring a previous device's authority back.
use super::*;
use dalapp_kernel::{Scope, Target};
use std::fs;

#[test]
fn restore_detached_archive_into_a_fresh_account_and_reopen_it() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = dir.path().join("source");
    let id = host::create(&root)?;
    let (source, owner) = host::open(&root)?;
    let original = source.add_assistant(&owner, "小林", &["昨天".into(), "今天".into()], "原稿")?;
    let grant = source.bind(&owner, &original, Scope::Forward)?;
    let password = "offline-fixture-only";
    let request = json!({"home":id,"password":password});
    assert_eq!(run_once("backup", &root, &request)["error"], "locked");
    drop(source);

    let saved = run_once("backup", &root, &request)["ok"].clone();
    let receipt = &saved["receipt"];
    assert_eq!(receipt["source_home"], id);
    let file = dir.path().join("travel.dalappbk");
    fs::copy(saved["file"].as_str().unwrap(), &file)?;
    // Preserve the old data but make its original path unavailable.
    let offline = dir.path().join("offline");
    fs::rename(&root, &offline)?;
    assert_eq!(
        run_once("inspect-backup", &file, &json!({"password":password}))["ok"],
        *receipt
    );
    let restore = json!({"file":file,"password":password,"receipt":receipt});
    let target = dir.path().join("副本");
    let mut wrong = restore.clone();
    wrong["password"] = json!("wrong-password");
    assert_eq!(run_once("restore-copy", &target, &wrong)["error"], "denied");
    assert!(!target.exists());
    for field in ["source_home", "archive_sha256"] {
        let mut stale = restore.clone();
        stale["receipt"][field] = json!("0".repeat(receipt[field].as_str().unwrap().len()));
        assert_eq!(run_once("restore-copy", &target, &stale)["error"], "stale");
        assert!(!target.exists());
    }
    let restored = run_once("restore-copy", &target, &restore);
    let summary = &restored["ok"]["summary"];
    assert_eq!(summary["source_home"], id);
    assert_ne!(summary["imported_home"], id);
    assert_eq!(summary["imported_assistants"], json!([original.assistant]));
    assert_eq!(
        run_once("restore-copy", &target, &restore)["error"],
        "conflict"
    );
    assert_eq!(one("check-home", &target)["home"], summary["imported_home"]);
    let (copy, key) = host::open(&target)?;
    let local_target = Target {
        home: copy.identity(&key)?.to_owned(),
        assistant: original.assistant.clone(),
    };
    assert!(matches!(copy.identity(&owner), Err(Error::Denied)));
    assert!(copy.forwarders(&key, &local_target, 0)?.is_empty());
    drop(copy);
    let readable = target.join(one("export", &target)["directory"].as_str().unwrap());
    let history = fs::read_to_string(readable.join("history.txt"))?;
    assert!(history.find("昨天").unwrap() < history.find("今天").unwrap());
    assert_eq!(
        fs::read_to_string(readable.join(format!("source-{}.txt", original.assistant)))?,
        "原稿"
    );

    // Recovery into a new identity cannot revoke or overwrite the original.
    let (old, _) = host::open(&offline)?;
    assert_eq!(old.identity(&owner)?, id);
    assert_eq!(old.forwarders(&owner, &original, 0)?, [grant.id]);
    Ok(())
}
