use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Result, Submission, Target,
    chat::{ToolCall, ToolResult, Tools},
    resources::{Access, Audience, Effect, Kind, Resources},
};
use dalapp_probe::command::{self, ARGUMENT, Probe, REGISTRATION};
use serde_json::{Value, json};
use std::{
    fs,
    path::Path,
    thread,
    time::{Duration, Instant},
};

struct Fixture {
    scratch: std::path::PathBuf,
    owner: Credential,
    home: Home,
    target: Target,
    // Drop last so Windows can remove the database after Home releases its handles.
    directory: tempfile::TempDir,
}

impl Fixture {
    fn new() -> Result<Self> {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let owner = Credential::issue()?;
        let home = Home::create(&dir.path().join("home"), &owner)?;
        let target = home.add_assistant(&owner, "command fixture", &[], "local fixture")?;
        let scratch = dir.path().join("isolated-command");
        fs::create_dir(&scratch)?;
        Ok(Self {
            scratch,
            owner,
            home,
            target,
            directory: dir,
        })
    }

    fn host(&self, approve: bool) -> Probe<'_> {
        Probe::new(&self.scratch, &self.owner, approve)
    }

    fn prepare(&self, resources: &Resources<'_>, bytes: &[u8]) -> Result<(i64, String, ToolCall)> {
        let project = resources.create(Kind::Project, None, "fixture project", "")?;
        let service = resources.create(Kind::Command, None, "fixture registry", REGISTRATION)?;
        resources.grant(&self.target, &project.id, Access::Write)?;
        resources.grant(&self.target, &service.id, Access::Write)?;
        let input = resources.upload(&project.id, "approved.txt", None, bytes)?;
        let Receipt::Admitted { run } = self.home.submit(
            &self.owner,
            &Submission {
                target: self.target.clone(),
                request: "fixture".into(),
                text: "local fixture".into(),
                base: None,
            },
        )?
        else {
            return Err(Error::Storage);
        };
        resources.route(&self.target, run, Audience::Private)?;
        Ok((
            run,
            project.id.clone(),
            ToolCall {
                id: "stats".into(),
                name: "command".into(),
                arguments: json!({"service":service.id,"project":project.id,"input":input.id,"arguments":[ARGUMENT]}),
            },
        ))
    }

    fn execute(&self, resources: &Resources<'_>, run: i64, call: &ToolCall) -> Result<ToolResult> {
        resources.execute(&call.id, &self.target, run, call, &|| false)
    }
}

#[test]
#[ignore = "worker of the isolated command integration tests"]
fn registered_command_worker() {
    let code = command::worker().expect("fixture worker failed");
    if code != 0 {
        std::process::exit(code);
    }
}

#[test]
fn rejected_approval_never_starts_a_process() -> Result<()> {
    let fixture = Fixture::new()?;
    let host = fixture.host(false);
    let resources = Resources::new(&fixture.home, &fixture.owner, &host);
    let (run, _, call) = fixture.prepare(&resources, b"approved snapshot")?;
    assert!(matches!(
        fixture.execute(&resources, run, &call),
        Err(Error::Denied)
    ));
    let action = resources.action(&call.id)?;
    assert_eq!(action.state, Effect::Rejected);
    assert!(action.receipt.is_none());
    assert_eq!(host.spawned(), 0);
    assert!(fs::read_dir(&fixture.scratch)?.next().is_none());
    let root = fixture.directory.path().to_owned();
    drop(resources);
    drop(host);
    drop(fixture);
    assert!(!root.exists());
    Ok(())
}

#[test]
fn only_registered_arguments_launch_and_real_exit_codes_are_preserved() -> Result<()> {
    for (data, expected_code) in [("雪山\na\n".as_bytes(), 0), (&[0xff][..], 2)] {
        let fixture = Fixture::new()?;
        let host = fixture.host(true);
        let resources = Resources::new(&fixture.home, &fixture.owner, &host);
        let (run, _, call) = fixture.prepare(&resources, data)?;
        let mut wrong = call.clone();
        wrong.id = "wrong-arguments".into();
        wrong.arguments["arguments"] = json!(["..", "another executable"]);
        assert!(matches!(
            fixture.execute(&resources, run, &wrong),
            Err(Error::Denied)
        ));
        assert_eq!(host.spawned(), 0);
        let result = fixture.execute(&resources, run, &call)?;
        let status = resources.action(&call.id)?;
        assert_eq!(status.state, Effect::Done);
        assert_eq!(status.receipt.as_ref(), Some(&result.receipt));
        assert_eq!(result.value["code"], expected_code);
        if expected_code == 0 {
            assert_eq!(
                serde_json::from_str::<Value>(result.value["stdout"].as_str().unwrap()).unwrap(),
                json!({"bytes":9,"characters":5,"lines":2})
            );
            assert_eq!(result.value["stderr"], "");
        } else {
            assert_eq!(result.value["stdout"], "");
            assert_eq!(result.value["stderr"], "invalid_utf8");
        }
        assert_eq!(host.spawned(), 1);
        assert!(fs::read_dir(&fixture.scratch)?.next().is_none());
    }
    Ok(())
}

fn wait_started(host: &Probe<'_>) {
    let time = Instant::now();
    while host.started() == 0 {
        assert!(time.elapsed() < Duration::from_secs(12));
        thread::sleep(Duration::from_millis(10));
    }
}

#[test]
fn stop_is_confirmed_only_when_the_real_child_exit_is_observed() -> Result<()> {
    for confirm in [Duration::from_secs(5), Duration::ZERO] {
        let fixture = Fixture::new()?;
        let host = fixture.host(true).hold(Duration::from_secs(15), confirm);
        let resources = Resources::new(&fixture.home, &fixture.owner, &host);
        let (run, project, call) = fixture.prepare(&resources, b"do not hand this back")?;
        let result = thread::scope(|scope| -> Result<_> {
            let worker = scope.spawn(|| fixture.execute(&resources, run, &call));
            wait_started(&host);
            assert_eq!(resources.action(&call.id)?.state, Effect::Sent);
            assert_eq!(resources.stop(&call.id)?, Effect::Stopping);
            Ok(worker.join().unwrap())
        })?;
        let action = resources.action(&call.id)?;
        if confirm.is_zero() {
            assert!(matches!(result, Err(Error::Unconfirmed)));
            assert_eq!(action.state, Effect::Unknown);
            assert!(action.receipt.is_none());
            assert_eq!(
                fixture.home.status(&fixture.owner, run)?.phase,
                Phase::Unconfirmed
            );
            assert!(matches!(
                resources.upload(&project, "blocked.txt", None, b"outside action"),
                Err(Error::Busy)
            ));
            assert_eq!(host.reap_unconfirmed()?, 1);
            // Later cleanup is not substituted for the missing in-band receipt.
            assert_eq!(resources.action(&call.id)?.state, Effect::Unknown);
            assert!(
                resources
                    .reply(&fixture.target, run, Audience::Private)
                    .is_err()
            );
        } else {
            assert!(matches!(result, Err(Error::Stale)));
            assert_eq!(action.state, Effect::Stopped);
            assert!(action.receipt.is_some());
            assert_eq!(host.reap_unconfirmed()?, 0);
        }
        assert_eq!(host.spawned(), 1);
        assert!(resources.tail(&call.id).is_err());
        assert!(fs::read_dir(&fixture.scratch)?.next().is_none());
    }
    Ok(())
}

#[test]
fn timeout_stops_the_real_child_without_a_command_result() -> Result<()> {
    let fixture = Fixture::new()?;
    let host = fixture
        .host(true)
        .hold(Duration::from_millis(300), Duration::from_secs(5));
    let resources = Resources::new(&fixture.home, &fixture.owner, &host);
    let (run, _, call) = fixture.prepare(&resources, b"later")?;
    assert!(matches!(
        fixture.execute(&resources, run, &call),
        Err(Error::Stale)
    ));
    assert_eq!(host.spawned(), 1);
    let action = resources.action(&call.id)?;
    assert_eq!(action.state, Effect::Stopped);
    assert!(action.receipt.is_some());
    assert!(
        resources
            .reply(&fixture.target, run, Audience::Private)
            .is_err()
    );
    assert!(fs::read_dir(Path::new(&fixture.scratch))?.next().is_none());
    Ok(())
}
