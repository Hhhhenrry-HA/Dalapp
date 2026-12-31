use super::*;
use dalapp_kernel::{Receipt, chat::Runtime};
use std::{
    env, fs,
    path::Path,
    process::Command,
    sync::{Mutex, mpsc},
    thread,
    time::Duration,
};

#[test]
fn command_only_accepts_registered_inputs_and_a_forwarder_cannot_start_one() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let p = r.create(Kind::Project, Some(t), "项目", "")?;
    let command = r.create(Kind::Command, Some(t), "统计", "local")?;
    let input = r.upload(&p.id, "sample", None, b"0123456789")?;
    let count = call(
        "count",
        "command",
        json!({"service":command.id,"project":p.id,"input":input.id,"arguments":["size"]}),
    );
    let run = lab.direct(&lab.submit)?;
    let output = invoke(&r, t, run, &count)?;
    assert_eq!(output, json!({"code":0,"stdout":"10","stderr":""}));
    let mut injected = count.clone();
    injected.arguments["command"] = "arbitrary".into();
    assert!(matches!(invoke(&r, t, run, &injected), Err(Error::Invalid)));
    lab.home.stop(&lab.owner, run)?;
    let forward = lab.home.bind(&lab.owner, t, Scope::Forward)?;
    assert_eq!(
        lab.home.submit(&forward.credential, &lab.submit)?,
        Receipt::Accepted
    );
    let run = lab
        .home
        .lookup(&lab.owner, forward.id, &lab.submit.request)?;
    assert!(r.catalog(t, run)?.iter().all(|s| s.name != "command"));
    let mut forwarded = count;
    forwarded.id = "forwarded".into();
    assert!(matches!(invoke(&r, t, run, &forwarded), Err(Error::Denied)));
    assert_eq!(host.count(), 1);
    Ok(())
}

#[test]
fn a_live_command_fences_the_whole_project_until_termination_is_confirmed() -> Result<()> {
    for case in ["stop", "whole_run", "withdraw", "lost"] {
        let (_dir, lab) = fixture()?;
        let t = &lab.target;
        let (notice, started) = mpsc::channel();
        let (go, wait) = mpsc::channel();
        let wait = Mutex::new(wait);
        let hook = |_: &str, control: &Control<'_>| -> Result<()> {
            control.output(&vec![b'x'; 9000])?;
            control.output(b"final")?;
            notice.send(()).unwrap();
            wait.lock()
                .unwrap()
                .recv_timeout(Duration::from_secs(15))
                .unwrap();
            assert!(control.cancelled());
            if case == "lost" {
                return Err(Error::Unconfirmed);
            }
            Ok(())
        };
        let host = Restricted {
            invoke_hook: Some(&hook),
            ..Restricted::new(&lab.owner)
        };
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let p = r.create(Kind::Project, None, "项目", "")?;
        r.grant(t, &p.id, Access::Write)?;
        let other = lab.home.add_assistant(&lab.owner, "other", &[], "other")?;
        r.grant(&other, &p.id, Access::Write)?;
        let command = r.create(Kind::Command, Some(t), "统计", "local")?;
        let run = lab.direct(&lab.submit)?;
        let mut second = lab.submit.clone();
        second.target = other.clone();
        second.request = "parallel".into();
        let peer = lab.direct(&second)?;
        r.route(t, run, Audience::Private)?;
        let cmd = call(
            "cmd",
            "command",
            json!({"service":command.id,"project":p.id,"arguments":["size"]}),
        );
        let write = call(
            "write",
            "file_write",
            json!({"destination":{"project":p.id,"path":"result"},"text":"x"}),
        );
        let release = call("reply", "release_reply", json!({"parts":[{"text":"done"}]}));
        let result = thread::scope(|s| -> Result<_> {
            let worker = s.spawn(|| invoke(&r, t, run, &cmd));
            started.recv_timeout(Duration::from_secs(15)).unwrap();
            let tail = r.tail("cmd")?;
            assert_eq!(tail.total, 9005);
            assert_eq!(tail.bytes.len(), 8192);
            assert!(tail.bytes.ends_with(b"final"));
            assert!(matches!(invoke(&r, &other, peer, &write), Err(Error::Busy)));
            assert!(invoke(&r, t, run, &release).is_err());
            match case {
                "whole_run" => assert_eq!(lab.home.stop(&lab.owner, run)?, Phase::Stopping),
                "withdraw" => {
                    r.grant(t, &command.id, Access::None)?;
                }
                _ => assert_eq!(r.stop("cmd")?, Effect::Stopping),
            }
            assert!(matches!(
                r.upload(&p.id, "blocked", None, b"x"),
                Err(Error::Busy)
            ));
            assert!(invoke(&r, t, run, &release).is_err());
            go.send(()).unwrap();
            Ok(worker.join().unwrap())
        })?;
        assert!(result.is_err());
        assert!(r.tail("cmd").is_err());
        if case == "lost" {
            assert!(matches!(result, Err(Error::Unconfirmed)));
            assert_eq!(r.action("cmd")?.state, Effect::Unknown);
            assert_eq!(lab.home.status(&lab.owner, run)?.phase, Phase::Unconfirmed);
            assert!(invoke(&r, &other, peer, &write).is_err());
            assert!(r.resolve("cmd", "").is_err());
            r.resolve("cmd", "verified-exit")?;
            assert_eq!(r.action("cmd")?.state, Effect::Reconciled);
        } else {
            assert_eq!(r.action("cmd")?.state, Effect::Stopped);
            if case == "whole_run" {
                assert_eq!(lab.home.status(&lab.owner, run)?.phase, Phase::Stopped);
            }
        }
        invoke(&r, &other, peer, &write)?;
        assert_eq!(host.count(), 1);
    }
    Ok(())
}

#[test]
fn lost_charged_call_is_reconciled_by_its_original_operation_without_resend() -> Result<()> {
    let (dir, lab) = fixture()?;
    let t = &lab.target;
    config(&lab.home, &lab.owner, t, true)?;
    let lost = |_: &str, _: &Control<'_>| Err(Error::Unconfirmed);
    let host = Restricted {
        invoke_hook: Some(&lost),
        ..Restricted::new(&lab.owner)
    };
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let p = r.create(Kind::Project, Some(t), "项目", "")?;
    let image = r.create(Kind::Image, Some(t), "图", "local")?;
    let run = lab.direct(&lab.submit)?;
    r.route(t, run, Audience::Private)?;
    let model = Script(|_: &chat::Request| {
        vec![product("generate", "image", &image.id, &p.id, "test.png")]
    });
    assert!(matches!(
        lab.home
            .converse(run, &Runtime::new("lab", &model).with_tools(&r)),
        Err(Error::Unconfirmed)
    ));
    let op = lab.home.operations(&lab.owner, run)?.pop().unwrap();
    assert_eq!(op.outcome, chat::Outcome::Unknown);
    assert_eq!(r.action(&op.id)?.state, Effect::Unknown);
    assert!(
        lab.home
            .end_unconfirmed_model(&lab.owner, run, &op.id)
            .is_err()
    );
    assert_eq!(lab.home.status(&lab.owner, run)?.phase, Phase::Unconfirmed);
    assert!(r.resolve(&op.id, "wrong-route").is_err());
    drop(r);
    drop(lab.home);
    let home = Home::open(&dir.path().join("a"), &lab.owner)?;
    let r = Resources::new(&home, &lab.owner, &host);
    assert_eq!(r.action(&op.id)?.state, Effect::Unknown);
    assert!(
        home.converse(run, &Runtime::new("lab", &model).with_tools(&r))
            .is_err()
    );
    assert!(
        home.reconcile_operation(&lab.owner, run, "other", "proof")
            .is_err()
    );
    home.reconcile_operation(&lab.owner, run, &op.id, "original-service-receipt")?;
    assert_eq!(r.action(&op.id)?.state, Effect::Reconciled);
    assert_eq!(home.status(&lab.owner, run)?.phase, Phase::Interrupted);
    assert!(r.head(&p.id, "test.png")?.is_none());
    assert!(r.reply(t, run, Audience::Private).is_err());
    assert_eq!(host.count(), 1);
    Ok(())
}

const CRASH: &str = "DALAPP_RESOURCE_CRASH_ROOT";
const POINT: &str = "DALAPP_RESOURCE_CRASH_POINT";
const EXIT: i32 = 65;

// The same integration-test executable exits inside the actual host callback. The
// parent reopens the on-disk home, not a fixture reconstructed from test values.
fn worker(root: &Path, point: &str) -> Result<()> {
    let lab = Lab::create(root, &Sample::load(), 1)?;
    fs::write(root.join("key"), lab.owner.key_bytes())?;
    config(&lab.home, &lab.owner, &lab.target, true)?;
    let before = |_: &Review| -> Result<()> {
        if point == "review" {
            std::process::exit(EXIT)
        }
        Ok(())
    };
    let after = |_: &str, _: &Control<'_>| -> Result<()> {
        fs::File::create_new(root.join("sent"))?.sync_all()?;
        std::process::exit(EXIT)
    };
    let host = Restricted {
        review_hook: Some(&before),
        invoke_hook: Some(&after),
        ..Restricted::new(&lab.owner)
    };
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let p = r.create(Kind::Project, Some(&lab.target), "项目", "")?;
    let image = r.create(Kind::Image, Some(&lab.target), "图", "local")?;
    let run = lab.direct(&lab.submit)?;
    fs::write(root.join("run"), run.to_le_bytes())?;
    r.route(&lab.target, run, Audience::Private)?;
    let model = Script(|_: &chat::Request| {
        vec![product("generate", "image", &image.id, &p.id, "test.png")]
    });
    lab.home
        .converse(run, &Runtime::new("lab", &model).with_tools(&r))?;
    panic!("missing fault point")
}

#[test]
fn process_exit_separates_unapproved_from_sent_operations() -> Result<()> {
    if let Some(root) = env::var_os(CRASH) {
        return worker(Path::new(&root), &env::var(POINT).unwrap());
    }
    for point in ["review", "sent"] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let root = dir.path();
        let status = Command::new(env::current_exe()?)
            .args(["--exact", thread::current().name().unwrap()])
            .env(CRASH, root)
            .env(POINT, point)
            .status()?;
        assert_eq!(status.code(), Some(EXIT));
        let owner = Credential::restore(fs::read(root.join("key"))?.try_into().unwrap());
        let run = i64::from_le_bytes(fs::read(root.join("run"))?.try_into().unwrap());
        let home = Home::open(&root.join("a"), &owner)?;
        let host = Restricted::new(&owner);
        let r = Resources::new(&home, &owner, &host);
        let op = home.operations(&owner, run)?.pop().unwrap();
        let state = r.action(&op.id)?;
        assert_eq!(root.join("sent").exists(), point == "sent");
        if point == "review" {
            assert_eq!(state.state, Effect::Stopped);
            assert_eq!(op.outcome, chat::Outcome::Failed);
            assert_eq!(home.status(&owner, run)?.phase, Phase::Interrupted);
        } else {
            assert_eq!(state.state, Effect::Unknown);
            assert_eq!(op.outcome, chat::Outcome::Unknown);
            assert_eq!(home.status(&owner, run)?.phase, Phase::Unconfirmed);
            home.reconcile_operation(&owner, run, &op.id, "verified")?;
        }
        assert_eq!(host.count(), 0);
    }
    Ok(())
}
