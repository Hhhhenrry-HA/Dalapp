//! Each crash point runs in a different OS process. `exit` intentionally skips all Drops.
//! The parent owns the only temporary tree; no application directory, network or UI is opened.
use crate::{Lab, Sample, Service, revise};
use dalapp_kernel::{
    Credential, Error, Home, Model, ModelInput, ModelReply, Phase, Receipt, Result, Scope, Target,
};
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
    process,
};

pub const EXIT: i32 = 73;
const POINTS: [(&str, Phase, usize); 5] = [
    ("admitted", Phase::Interrupted, 0),
    ("dispatched", Phase::Unconfirmed, 1),
    ("approval", Phase::Interrupted, 1),
    ("staged", Phase::Interrupted, 1),
    ("delivered", Phase::Delivered, 1),
];

struct Counter<'a> {
    file: &'a Path,
    lose_result: bool,
}
impl Model for Counter<'_> {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        _: &dyn Fn() -> bool,
    ) -> Result<ModelReply> {
        let mut file = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(self.file)?;
        writeln!(file, "{operation}")?;
        file.sync_all()?;
        if self.lose_result {
            process::exit(EXIT);
        }
        let reply = Service::default().generate(operation, input, &|| false)?;
        // The independent observer holds the receipt received by the caller, not a derived expectation.
        fs::write(self.file.with_file_name("receipt"), &reply.receipt)?;
        Ok(reply)
    }
}

/// Called only in a disposable test process. Exits before returning to the caller.
pub fn worker(root: &Path, index: usize) -> Result<()> {
    let (point, _, _) = *POINTS.get(index).ok_or(Error::Invalid)?;
    let sample = Sample::load();
    let lab = Lab::create(root, &sample, 1)?;
    let home = &lab.home;
    let entry = home.bind(&lab.owner, &lab.target, Scope::Forward)?;
    // Simulate independent clients retaining their own keys and a pending request across restart.
    fs::write(root.join("owner"), lab.owner.key_bytes())?;
    fs::write(root.join("channel"), entry.credential.key_bytes())?;
    fs::write(
        root.join("request"),
        serde_json::to_vec(&(lab.target, entry.id, lab.submit.request.clone())).unwrap(),
    )?;
    assert_eq!(
        home.submit(&entry.credential, &lab.submit)?,
        Receipt::Accepted
    );
    if point == "admitted" {
        process::exit(EXIT);
    }
    let run = home.lookup(&lab.owner, entry.id, &lab.submit.request)?;
    let service = Counter {
        file: &root.join("calls"),
        lose_result: point == "dispatched",
    };
    home.prepare(run, &service)?;
    let preview = home.preview(&lab.owner, run)?;
    assert_eq!(preview.document, sample.expected);
    if point == "approval" {
        fs::write(root.join("obsolete-approval"), preview.ticket.revision)?;
        process::exit(EXIT);
    }
    let staged = home.decide(&lab.owner, &preview.ticket, true)?.unwrap();
    if point == "staged" {
        process::exit(EXIT);
    }
    staged.commit()?;
    assert_eq!(point, "delivered");
    process::exit(EXIT);
}

fn restore(path: PathBuf) -> Credential {
    Credential::restore(fs::read(path).unwrap().try_into().unwrap())
}

/// Inspect the original files in a fresh OS process; do not repeat the external effect.
pub fn verify(root: &Path, index: usize) -> Result<()> {
    let (point, expected, expected_calls) = *POINTS.get(index).ok_or(Error::Invalid)?;
    let objects = root.join("a/objects");
    let has_staged = matches!(point, "staged" | "delivered");
    assert_eq!(fs::read_dir(&objects)?.count(), usize::from(has_staged));
    let owner = restore(root.join("owner"));
    let entry = restore(root.join("channel"));
    let (target, origin, request): (Target, i64, String) =
        serde_json::from_slice(&fs::read(root.join("request"))?).unwrap();
    let sample = Sample::load();
    let input = dalapp_kernel::Submission {
        target,
        request,
        text: sample.request.clone(),
        base: None,
    };
    let log = root.join("calls");
    let service = Counter {
        file: &log,
        lose_result: false,
    };
    let mut original = None;
    let mut delivered = None;
    for _ in 0..2 {
        let home = Home::open(&root.join("a"), &owner)?;
        let run = home.lookup(&owner, origin, &input.request)?;
        assert_eq!(run, *original.get_or_insert(run));
        assert_eq!(home.submit(&entry, &input)?, Receipt::Accepted);
        assert_eq!(home.latest(&owner, &input.target)?, run);
        assert!(matches!(home.prepare(run, &service), Err(Error::Stale)));
        let state = home.status(&owner, run)?;
        assert_eq!(state.phase, expected);
        if expected_calls != 0 {
            let actual = fs::read_to_string(&log)?;
            assert_eq!(state.operation.as_deref(), Some(actual.trim()));
            if expected == Phase::Unconfirmed {
                assert!(state.model_receipt.is_none());
            } else {
                assert_eq!(
                    state.model_receipt,
                    Some(fs::read_to_string(root.join("receipt"))?)
                );
            }
        } else {
            assert!(state.operation.is_none());
        }
        assert!(state.preview.is_none());
        if point == "approval" {
            let ticket = dalapp_kernel::Ticket {
                run,
                revision: fs::read_to_string(root.join("obsolete-approval"))?,
            };
            assert!(matches!(
                home.decide(&owner, &ticket, true),
                Err(Error::Stale)
            ));
        }
        assert_eq!(
            fs::read_dir(&objects)?.count(),
            usize::from(expected == Phase::Delivered)
        );
        if expected == Phase::Delivered {
            let version = state.delivery.unwrap();
            assert_eq!(
                home.chunk(&owner, &input.target, &version, 0)?,
                sample.expected.as_bytes()
            );
            assert_eq!(&version, delivered.get_or_insert_with(|| version.clone()));
        } else {
            assert!(state.delivery.is_none());
        }
        if expected == Phase::Unconfirmed {
            let mut different = input.clone();
            different.request = "fresh".into();
            assert!(matches!(home.submit(&entry, &different), Err(Error::Busy)));
        }
    }
    if expected_calls == 0 {
        assert!(!log.try_exists()?);
    } else {
        assert_eq!(fs::read_to_string(log)?.lines().count(), expected_calls);
    }
    if let Some(first) = delivered {
        revise(root, owner, input.target, first, &sample)?;
    }
    Ok(())
}
