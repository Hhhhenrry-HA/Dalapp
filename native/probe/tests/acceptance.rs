use dalapp_kernel::{
    Credential, Error, Home, Model, ModelInput, ModelReply, Phase, Receipt, Result, Scope,
};
use dalapp_probe::{Lab, Sample, journey};
use std::{fs, sync::Barrier, thread};

#[test]
fn original_conversation_without_an_external_platform() -> Result<()> {
    journey(
        tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?.path(),
        false,
    )
}

#[test]
fn one_instruction_then_revoke_and_continue() -> Result<()> {
    journey(
        tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?.path(),
        true,
    )
}

#[test]
fn a_second_intent_is_not_a_retry_or_a_rebinding() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let home = &lab.home;
    let grant = home.bind(&lab.owner, &lab.target, Scope::Forward)?;
    let key = &grant.credential;
    assert_eq!(home.submit(key, &lab.submit)?, Receipt::Accepted);
    let first = home.lookup(&lab.owner, grant.id, &lab.submit.request)?;
    let mut changed = lab.submit.clone();
    changed.text.push('!');
    assert!(matches!(home.submit(key, &changed), Err(Error::Conflict)));
    let mut second = lab.submit.clone();
    second.request = "again".into();
    assert!(matches!(home.submit(key, &second), Err(Error::Busy)));
    assert!(matches!(home.stop(key, first), Err(Error::Denied)));
    assert_eq!(home.stop(&lab.owner, first)?, Phase::Stopped);
    home.submit(key, &second)?;
    let next = home.lookup(&lab.owner, grant.id, &second.request)?;
    assert_ne!(first, next);
    home.stop(&lab.owner, next)?;
    home.revoke(&lab.owner, grant.id)?;
    let replacement = home.bind(&lab.owner, &lab.target, Scope::Forward)?;
    assert_ne!(replacement.id, grant.id);
    assert!(matches!(home.submit(key, &lab.submit), Err(Error::Denied)));
    home.submit(&replacement.credential, &lab.submit)?;
    assert_ne!(
        home.lookup(&lab.owner, replacement.id, &lab.submit.request)?,
        first
    );
    assert_eq!(lab.service.count(), 0);
    Ok(())
}

#[test]
fn opposing_approvals_are_linearized_and_a_retry_never_writes_twice() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let home = &lab.home;
    let reviewer = home.bind(&lab.owner, &lab.target, Scope::Review)?;
    let run = lab.direct(&lab.submit)?;
    home.prepare(run, &lab.service)?;
    let ticket = home.preview(&lab.owner, run)?.ticket;
    let barrier = Barrier::new(2);
    let approve = |key: &Credential, approve: bool| -> Result<bool> {
        barrier.wait();
        match home.decide(key, &ticket, approve)? {
            Some(publication) => {
                publication.commit()?;
                Ok(true)
            }
            None => Ok(false),
        }
    };
    let (yes, no) = thread::scope(|s| {
        let yes = s.spawn(|| approve(&lab.owner, true));
        let no = approve(&reviewer.credential, false);
        (yes.join().unwrap(), no)
    });
    let approved = match (yes, no) {
        (Ok(true), Err(Error::Stale)) => true,
        (Err(Error::Stale), Ok(false)) => false,
        pair => panic!("invalid decisions: {pair:?}"),
    };
    assert_eq!(lab.direct(&lab.submit)?, run);
    assert!(matches!(
        home.decide(&lab.owner, &ticket, true),
        Err(Error::Stale)
    ));
    assert_eq!(lab.service.count(), 1);
    assert_eq!(
        fs::read_dir(dir.path().join("a/objects"))?.count(),
        usize::from(approved)
    );
    assert_eq!(
        home.status(&lab.owner, run)?.phase,
        if approved {
            Phase::Delivered
        } else {
            Phase::Rejected
        }
    );
    Ok(())
}

#[test]
fn refusal_resource_revocation_and_file_change_cannot_write() -> Result<()> {
    for case in ["deny", "file", "policy", "stop", "rebind"] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
        let home = &lab.home;
        let review = home.bind(&lab.owner, &lab.target, Scope::Review)?;
        let run = lab.direct(&lab.submit)?;
        home.prepare(run, &lab.service)?;
        let ticket = home.preview(&review.credential, run)?.ticket;
        let phase = match case {
            "deny" => {
                assert!(home.decide(&review.credential, &ticket, false)?.is_none());
                Phase::Rejected
            }
            "file" => {
                fs::write(
                    dir.path().join("a/sources").join(&lab.target.assistant),
                    b"revised",
                )?;
                Phase::Changed
            }
            "policy" => {
                home.allow_writes(&lab.owner, &lab.target, false)?;
                home.allow_writes(&lab.owner, &lab.target, true)?;
                Phase::Changed
            }
            "rebind" => {
                home.revoke(&lab.owner, review.id)?;
                let new = home.bind(&lab.owner, &lab.target, Scope::Review)?;
                assert!(matches!(
                    home.decide(&new.credential, &ticket, true),
                    Err(Error::Stale)
                ));
                Phase::AwaitingApproval
            }
            _ => home.stop(&lab.owner, run)?,
        };
        assert!(matches!(
            home.decide(&review.credential, &ticket, true),
            Err(Error::Stale | Error::Denied)
        ));
        let status = home.status(&lab.owner, run)?;
        assert_eq!(status.phase, phase);
        assert!(status.delivery.is_none());
        assert_eq!(fs::read_dir(dir.path().join("a/objects"))?.count(), 0);
    }
    Ok(())
}

#[test]
fn pointer_only_receipts_or_other_assistants_cannot_claim_a_version() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let sample = Sample::load();
    let lab = Lab::create(dir.path(), &sample, 1)?;
    let home = &lab.home;
    let run = lab.direct(&lab.submit)?;
    home.prepare(run, &lab.service)?;
    let ticket = home.preview(&lab.owner, run)?.ticket;
    let version = home.decide(&lab.owner, &ticket, true)?.unwrap().commit()?;
    let other = home.add_assistant(&lab.owner, &sample.assistant, &[], &sample.other_minutes)?;
    assert!(matches!(
        home.chunk(&lab.owner, &other, &version, 0),
        Err(Error::Missing)
    ));
    let mut edited = lab.submit.clone();
    edited.base = Some(version.clone());
    assert!(matches!(lab.direct(&edited), Err(Error::Conflict)));
    edited.request = "new".into();
    let edit_run = lab.direct(&edited)?;
    edited.base.as_mut().unwrap().digest.push('0');
    assert!(matches!(lab.direct(&edited), Err(Error::Conflict)));
    let copy = dir.path().join("a/objects").join(&version.id);
    fs::write(&copy, vec![b'x'; version.bytes])?;
    assert!(matches!(lab.fetch(&version), Err(Error::Content)));
    assert!(matches!(
        home.prepare(edit_run, &lab.service),
        Err(Error::Content)
    ));
    assert_eq!(lab.service.count(), 1);
    Ok(())
}

#[test]
fn a_revision_cannot_commit_if_its_approved_base_has_changed() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let sample = Sample::load();
    let lab = Lab::create(dir.path(), &sample, 1)?;
    let home = &lab.home;
    let run = lab.direct(&lab.submit)?;
    home.prepare(run, &lab.service)?;
    let ticket = home.preview(&lab.owner, run)?.ticket;
    let first = home.decide(&lab.owner, &ticket, true)?.unwrap().commit()?;
    let mut edit = lab.submit.clone();
    edit.base = Some(first.clone());
    edit.text = sample.revision;
    edit.request = "revise".into();
    let next = lab.direct(&edit)?;
    home.prepare(next, &lab.service)?;
    let approval = home.preview(&lab.owner, next)?.ticket;
    let copy = home.decide(&lab.owner, &approval, true)?.unwrap();
    let objects = dir.path().join("a/objects");
    fs::write(objects.join(&first.id), vec![b'x'; first.bytes])?;
    assert!(matches!(copy.commit(), Err(Error::Stale)));
    assert_eq!(home.status(&lab.owner, next)?.phase, Phase::Changed);
    assert_eq!(fs::read_dir(&objects)?.count(), 1);
    assert!(matches!(lab.fetch(&first), Err(Error::Content)));
    Ok(())
}

struct InFlight<'a>(&'a Barrier);
impl Model for InFlight<'_> {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ModelReply> {
        self.0.wait();
        self.0.wait();
        assert!(cancelled());
        Ok(ModelReply {
            document: input.source,
            receipt: operation.to_owned(),
        })
    }
}

#[test]
fn service_wait_does_not_block_another_lane_or_stop() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    let home = &lab.home;
    let run = lab.direct(&lab.submit)?;
    let barrier = Barrier::new(2);
    thread::scope(|scope| -> Result<()> {
        let worker = scope.spawn(|| home.prepare(run, &InFlight(&barrier)));
        barrier.wait();
        let mut second = lab.submit.clone();
        second.target = home.add_assistant(&lab.owner, "B", &[], "other")?;
        second.request = "other".into();
        let other_run = lab.direct(&second)?;
        assert_eq!(home.stop(&lab.owner, other_run)?, Phase::Stopped);
        assert_eq!(home.stop(&lab.owner, run)?, Phase::Stopping);
        barrier.wait();
        assert_eq!(worker.join().unwrap()?, Phase::Stopped);
        assert!(home.status(&lab.owner, run)?.delivery.is_none());
        Ok(())
    })
}

#[test]
fn approval_does_not_promote_a_stopped_or_invalidated_copy() -> Result<()> {
    for reason in ["stop", "policy", "input", "review", "staged"] {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
        let home = &lab.home;
        let reviewer = home.bind(&lab.owner, &lab.target, Scope::Review)?;
        let run = lab.direct(&lab.submit)?;
        home.prepare(run, &lab.service)?;
        let preview = home.preview(&reviewer.credential, run)?;
        let publication = home
            .decide(&reviewer.credential, &preview.ticket, true)?
            .unwrap();
        assert!(home.status(&lab.owner, run)?.delivery.is_none());
        match reason {
            "review" => home.revoke(&lab.owner, reviewer.id)?,
            "staged" => {
                let file = fs::read_dir(dir.path().join("a/objects"))?
                    .next()
                    .unwrap()?
                    .path();
                fs::write(file, vec![b'x'; preview.document.len()])?;
            }
            "stop" => assert_eq!(home.stop(&lab.owner, run)?, Phase::Stopped),
            "policy" => home.allow_writes(&lab.owner, &lab.target, false)?,
            _ => fs::write(
                dir.path().join("a/sources").join(&lab.target.assistant),
                b"new",
            )?,
        }
        assert!(matches!(publication.commit(), Err(Error::Stale)));
        assert!(home.status(&lab.owner, run)?.delivery.is_none());
        assert_eq!(fs::read_dir(dir.path().join("a/objects"))?.count(), 0);
    }
    Ok(())
}

#[test]
fn refuse_a_second_writer_wrong_key_unknown_database_or_incomplete_root() -> Result<()> {
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = temp.path().join("home");
    let owner = Credential::issue()?;
    let first = Home::create(&root, &owner)?;
    assert!(matches!(Home::open(&root, &owner), Err(Error::Locked)));
    drop(first);
    let db = root.join("home.sqlite");
    let before = fs::read(&db)?;
    assert!(matches!(
        Home::open(&root, &Credential::issue()?),
        Err(Error::Denied)
    ));
    assert_eq!(fs::read(&db)?, before);
    let mut unknown = before.clone();
    unknown[60..64].copy_from_slice(&88u32.to_be_bytes());
    fs::write(&db, &unknown)?;
    assert!(matches!(Home::open(&root, &owner), Err(Error::Storage)));
    assert_eq!(fs::read(&db)?, unknown);
    fs::write(&db, &before)?;
    fs::remove_dir(root.join("objects"))?;
    assert!(matches!(Home::open(&root, &owner), Err(Error::Storage)));
    assert!(!root.join("objects").try_exists()?);
    assert_eq!(fs::read(&db)?, before);
    assert!(Home::create(&root, &owner).is_err());
    Ok(())
}
