//! Isolated exercise host. This crate is not linked into any shipping application.
#[cfg(feature = "gemini")]
pub use dalapp_adapters::gemini;
pub use dalapp_adapters::{anthropic, formats, mcp, openai, search};
pub mod command;
#[cfg(feature = "forwarding")]
pub mod forwarding;
pub mod recovery;
mod service;
pub use service::Service;

use dalapp_kernel::{
    Credential, Error, Home, Model, ModelInput, ModelReply, Phase, Receipt, Result, Scope,
    Submission, Target, Version,
};
use serde::Deserialize;
use std::{fs, path::Path};

#[derive(Deserialize)]
pub struct Sample {
    pub assistant: String,
    pub history: String,
    pub minutes: String,
    pub other_history: String,
    pub other_minutes: String,
    pub draft: String,
    pub request: String,
    pub revision: String,
    pub expected: String,
    pub expected_revision: String,
}

impl Sample {
    pub fn history(&self, size: usize) -> Vec<String> {
        let mut messages = vec![self.history.clone()];
        messages.extend((1..size).map(|i| format!("{i:04}")));
        messages
    }

    pub fn load() -> Self {
        serde_json::from_str(include_str!("../fixtures/week.json")).expect("valid fixture")
    }
}

pub struct Lab {
    pub home: Home,
    pub owner: Credential,
    pub target: Target,
    pub submit: Submission,
    pub service: Service,
}

impl Lab {
    pub fn create(parent: &Path, sample: &Sample, history_size: usize) -> Result<Self> {
        let owner = Credential::issue()?;
        let home = Home::create(&parent.join("a"), &owner)?;
        let history = sample.history(history_size);
        let target = home.add_assistant(&owner, &sample.assistant, &history, &sample.minutes)?;
        let submit = Submission {
            target: target.clone(),
            request: "one".into(),
            text: sample.request.clone(),
            base: None,
        };
        Ok(Self {
            home,
            owner,
            target,
            submit,
            service: Service::default(),
        })
    }

    pub fn direct(&self, submission: &Submission) -> Result<i64> {
        match self.home.submit(&self.owner, submission)? {
            Receipt::Admitted { run } => Ok(run),
            _ => Err(Error::Invalid),
        }
    }

    pub fn fetch(&self, version: &Version) -> Result<Vec<u8>> {
        let mut bytes = Vec::new();
        while bytes.len() < version.bytes {
            bytes.extend(
                self.home
                    .chunk(&self.owner, &self.target, version, bytes.len())?,
            );
        }
        Ok(bytes)
    }
}

/// Check every input field before the independent protocol service sees it. In particular,
/// an extra draft or another assistant's message must fail even if rendering ignores it.
struct Inspect<'a> {
    sample: &'a Sample,
    service: &'a Service,
    revision: bool,
}

impl Model for Inspect<'_> {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ModelReply> {
        let s = self.sample;
        let mut expected = vec![(false, s.history.clone())];
        if self.revision {
            expected.extend([(false, s.request.clone()), (true, s.expected.clone())]);
            assert_eq!(input.question, s.revision);
            assert_eq!(input.previous.as_ref(), Some(&s.expected));
        } else {
            assert_eq!(input.question, s.request);
            assert!(input.previous.is_none());
        }
        assert_eq!(input.history, expected);
        assert_eq!(input.source, s.minutes);
        self.service.generate(operation, input, cancelled)
    }
}

/// Each invocation starts a fresh copy of the same scenario. No UI or platform is required.
pub fn journey(root: &Path, forwarded: bool) -> Result<()> {
    let sample = Sample::load();
    let lab = Lab::create(root, &sample, 1)?;
    let draft = root.join("client-draft");
    fs::write(&draft, &sample.draft)?;
    let second_owner = Credential::issue()?;
    let other = Home::create(&root.join("b"), &second_owner)?;
    let second = other.add_assistant(
        &second_owner,
        &sample.assistant,
        std::slice::from_ref(&sample.other_history),
        &sample.other_minutes,
    )?;
    let home = &lab.home;
    let owner = &lab.owner;
    let review = home.bind(owner, &lab.target, Scope::Review)?;
    let forward = if forwarded {
        Some(home.bind(owner, &lab.target, Scope::Forward)?)
    } else {
        None
    };
    let run = if let Some(g) = &forward {
        let mut wrong = lab.submit.clone();
        wrong.target = second.clone();
        assert!(matches!(
            other.submit(&g.credential, &wrong),
            Err(Error::Denied)
        ));
        assert!(matches!(
            home.submit(&g.credential, &wrong),
            Err(Error::Denied)
        ));
        for _ in 0..2 {
            assert_eq!(home.submit(&g.credential, &lab.submit)?, Receipt::Accepted);
        }
        home.lookup(owner, g.id, &lab.submit.request)?
    } else {
        let first = lab.direct(&lab.submit)?;
        assert_eq!(lab.direct(&lab.submit)?, first);
        first
    };
    assert_eq!(
        home.prepare(
            run,
            &Inspect {
                sample: &sample,
                service: &lab.service,
                revision: false
            }
        )?,
        Phase::AwaitingApproval
    );
    let pending = home.status(owner, run)?;
    assert_eq!(pending.question, sample.request);
    if let Some(g) = &forward {
        assert_eq!(pending.origin, g.id);
        assert!(matches!(
            home.status(&g.credential, run),
            Err(Error::Denied)
        ));
        assert!(matches!(
            home.preview(&g.credential, run),
            Err(Error::Denied)
        ));
        home.revoke(owner, g.id)?;
        assert!(matches!(
            home.submit(&g.credential, &lab.submit),
            Err(Error::Denied)
        ));
        assert!(matches!(
            home.status(&g.credential, run),
            Err(Error::Denied)
        ));
        assert_eq!(home.lookup(owner, g.id, &lab.submit.request)?, run);
        assert_eq!(home.latest(owner, &lab.target)?, run);
    }
    let preview = home.preview(&review.credential, run)?;
    assert_eq!(preview.document, sample.expected);
    let first = home
        .decide(&review.credential, &preview.ticket, true)?
        .ok_or(Error::Stale)?
        .commit()?;
    if let Some(g) = forward {
        assert!(matches!(
            home.chunk(&g.credential, &lab.target, &first, 0),
            Err(Error::Denied)
        ));
    }
    assert_eq!(lab.fetch(&first)?, sample.expected.as_bytes());
    assert_eq!(lab.service.count(), 1);
    let Lab {
        owner,
        target,
        home,
        ..
    } = lab;
    drop(home);
    revise(root, owner, target, first, &sample)?;
    assert_eq!(fs::read(draft)?, sample.draft.as_bytes());
    assert!(matches!(
        other.latest(&second_owner, &second),
        Err(Error::Missing)
    ));
    Ok(())
}

// This client retains only its key, target and first receipt. The previous exchange
// must be recovered from the home, never from the model service's in-memory state.
fn revise(
    root: &Path,
    owner: Credential,
    target: Target,
    first: Version,
    sample: &Sample,
) -> Result<()> {
    let home = Home::open(&root.join("a"), &owner)?;
    let edit = Submission {
        target: target.clone(),
        request: "two".into(),
        text: sample.revision.clone(),
        base: Some(first.clone()),
    };
    let lab = Lab {
        owner,
        home,
        service: Service::default(),
        target,
        submit: edit,
    };
    let next = lab.direct(&lab.submit)?;
    assert_eq!(
        lab.home.prepare(
            next,
            &Inspect {
                sample,
                service: &lab.service,
                revision: true
            }
        )?,
        Phase::AwaitingApproval
    );
    let proposal = lab.home.preview(&lab.owner, next)?;
    let second_version = lab
        .home
        .decide(&lab.owner, &proposal.ticket, true)?
        .ok_or(Error::Stale)?
        .commit()?;
    assert_ne!(first.id, second_version.id);
    assert_eq!(
        lab.fetch(&second_version)?,
        sample.expected_revision.as_bytes()
    );
    assert_eq!(lab.fetch(&first)?, sample.expected.as_bytes());
    assert_eq!(lab.service.count(), 1);
    assert_eq!(
        fs::read(root.join("a/sources").join(&lab.target.assistant))?,
        sample.minutes.as_bytes()
    );
    assert_eq!(fs::read_dir(root.join("a/objects"))?.count(), 2);
    Ok(())
}
