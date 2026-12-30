#![cfg(any(windows, target_os = "linux"))]

use dalapp_host::process::{Outcome, run};
use dalapp_kernel::resources::MAX_COMMAND_OUTPUT;
use std::{
    env, fs, io,
    io::Write,
    path::Path,
    process::{Command, Stdio},
    thread,
    time::{Duration, Instant},
};

#[path = "process/approval.rs"]
mod approval;

const MODE: &str = "DALAPP_HOST_PROCESS_TEST";
const PID: &str = "descendant.pid";
const CONFIRM: Duration = Duration::from_secs(3);
const OUTPUT_BLOCK: usize = 8192;
const NORMAL_WRITES: usize = 11;
const NORMAL_BYTES: usize = NORMAL_WRITES * OUTPUT_BLOCK;

fn worker(dir: &Path, mode: &str) -> io::Result<Command> {
    let mut command = Command::new(env::current_exe()?);
    command.current_dir(dir).env_clear().env(MODE, mode).args([
        "--exact",
        "registered_worker",
        "--ignored",
        "--test-threads=1",
    ]);
    Ok(command)
}

#[test]
#[ignore = "child entry used only by the real process-supervisor tests"]
fn registered_worker() -> io::Result<()> {
    let Ok(mode) = env::var(MODE) else {
        return Ok(());
    };
    #[cfg(target_os = "linux")]
    assert!(env::vars_os().all(|(name, _)| name == MODE));
    match mode.as_str() {
        "exit" => {
            fs::write("completed", b"yes")?;
        }
        "stdin_echo" => {
            use io::Read;
            fs::File::create_new("started")?;
            let mut buf = Vec::new();
            io::stdin().lock().read_to_end(&mut buf)?;
            let mut out = io::stdout().lock();
            out.write_all(b"ECHO:")?;
            out.write_all(&buf)?;
            out.flush()?;
        }
        "output" | "overflow" => {
            // Alternate both streams. Every assertable byte goes past stdio
            // buffering so a blocked pipe cannot look like successful output.
            let mut stdout = io::stdout().lock();
            let mut stderr = io::stderr().lock();
            let chunks = if mode == "output" {
                NORMAL_WRITES
            } else {
                MAX_COMMAND_OUTPUT / (2 * OUTPUT_BLOCK) + 1
            };
            for _ in 0..chunks {
                stdout.write_all(&[b'O'; OUTPUT_BLOCK])?;
                stdout.flush()?;
                stderr.write_all(&[b'E'; OUTPUT_BLOCK])?;
                stderr.flush()?;
            }
            fs::File::create_new("completed")?;
        }
        "live" => {
            fs::write(PID, std::process::id().to_string())?;
            io::stdout().write_all(b"stdout-ready\n")?;
            io::stdout().flush()?;
            io::stderr().write_all(b"stderr-ready\n")?;
            io::stderr().flush()?;
            thread::sleep(Duration::from_secs(12));
            fs::File::create_new("completed")?;
        }
        "parent" => {
            let mut child = worker(&env::current_dir()?, "descendant")?
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .spawn()?;
            child.wait()?;
        }
        "descendant" => {
            // Atomic readiness publication only after the descendant can run.
            fs::write("pre-pid", std::process::id().to_string())?;
            fs::rename("pre-pid", PID)?;
            thread::sleep(Duration::from_secs(12));
        }
        _ => {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "unknown fixture",
            ));
        }
    }
    Ok(())
}

#[test]
fn a_registered_child_finishes_and_a_cancelled_request_never_spawns() -> io::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let mut relative = Command::new("not-a-registered-program");
    relative.current_dir(dir.path());
    assert_eq!(
        run(&mut relative, CONFIRM, CONFIRM, &|| false)
            .unwrap_err()
            .kind(),
        io::ErrorKind::InvalidInput
    );
    let mut command = worker(dir.path(), "exit")?;
    assert!(matches!(
        run(&mut command, CONFIRM, CONFIRM, &|| true)?,
        Outcome::Stopped
    ));
    assert!(!dir.path().join("completed").exists());
    assert!(
        matches!(run(&mut command, CONFIRM, CONFIRM, &|| false)?, Outcome::Exited(s) if s.success())
    );
    assert!(dir.path().join("completed").exists());
    Ok(())
}

struct Observed {
    #[cfg(target_os = "linux")]
    pid: u32,
    #[cfg(windows)]
    process: std::os::windows::io::OwnedHandle,
}

impl Observed {
    // Capture the original process *before* asking the host to stop. Looking
    // up a PID after cancellation can attach the assertion to a reused PID.
    fn open(marker: &Path) -> io::Result<Self> {
        let pid = fs::read_to_string(marker)?
            .parse::<u32>()
            .map_err(io::Error::other)?;
        #[cfg(windows)]
        let process = {
            use std::os::windows::io::{FromRawHandle, OwnedHandle};
            use windows_sys::Win32::System::Threading::{OpenProcess, PROCESS_SYNCHRONIZE};
            let raw = unsafe { OpenProcess(PROCESS_SYNCHRONIZE, 0, pid) };
            if raw.is_null() {
                return Err(io::Error::last_os_error());
            }
            unsafe { OwnedHandle::from_raw_handle(raw) }
        };
        let watch = Self {
            #[cfg(target_os = "linux")]
            pid,
            #[cfg(windows)]
            process,
        };
        assert!(watch.running()?);
        Ok(watch)
    }

    #[cfg(target_os = "linux")]
    fn running(&self) -> io::Result<bool> {
        match fs::read_to_string(format!("/proc/{}/stat", self.pid)) {
            Ok(stat) => Ok(stat
                .rsplit_once(") ")
                .is_none_or(|(_, fields)| !fields.starts_with("Z "))),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
            Err(e) => Err(e),
        }
    }

    #[cfg(windows)]
    fn running(&self) -> io::Result<bool> {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::{
            Foundation::{WAIT_OBJECT_0, WAIT_TIMEOUT},
            System::Threading::WaitForSingleObject,
        };
        match unsafe { WaitForSingleObject(self.process.as_raw_handle(), 0) } {
            WAIT_OBJECT_0 => Ok(false),
            WAIT_TIMEOUT => Ok(true),
            _ => Err(io::Error::last_os_error()),
        }
    }
}

#[test]
fn cancellation_checks_the_real_descendant_not_just_the_leader() -> io::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let marker = dir.path().join(PID);
    let descendant = std::cell::OnceCell::new();
    let outcome = run(
        &mut worker(dir.path(), "parent")?,
        Duration::from_secs(8),
        CONFIRM,
        &|| {
            if !marker.is_file() {
                return false;
            }
            let _ = descendant.get_or_init(|| Observed::open(&marker));
            true
        },
    )?;
    let watch = descendant.into_inner().expect("descendant did not start")?;
    assert!(!watch.running()?, "descendant still live on {outcome:?}");
    if cfg!(windows) {
        assert!(matches!(outcome, Outcome::Stopped));
    } else {
        // The host cannot reap an orphaned grandchild. A container PID 1 can
        // leave its zombie in the group; that must not be certified as gone.
        assert!(matches!(outcome, Outcome::Stopped | Outcome::Unknown));
    }
    Ok(())
}

#[test]
fn timeout_stops_a_live_child() -> io::Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let marker = dir.path().join(PID);
    let observed = std::cell::OnceCell::new();
    let start = Instant::now();
    let outcome = run(
        &mut worker(dir.path(), "descendant")?,
        Duration::from_secs(2),
        CONFIRM,
        &|| {
            if marker.is_file() {
                let _ = observed.get_or_init(|| Observed::open(&marker));
            }
            false
        },
    )?;
    assert!(start.elapsed() >= Duration::from_secs(2));
    assert!(matches!(outcome, Outcome::Stopped));
    let watch = observed.into_inner().expect("child did not start")?;
    assert!(!watch.running()?);
    Ok(())
}

#[test]
fn stdin_input_is_piped_when_enabled_and_rejected_when_disabled() -> dalapp_kernel::Result<()> {
    use dalapp_host::commands::Commands;
    use dalapp_kernel::{
        Credential, Home, Phase, Receipt, Submission,
        chat::{ChatModel, Delta, Preset, Runtime, Service, ToolCall, Turn},
        resources::{
            Audience, Control, Decision, Effect, Item, Kind, Outcome, Request, ResourceHost,
            Resources, Review,
        },
    };
    use serde_json::json;

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let work = dir.path().join("work");
    fs::create_dir(&work)?;
    let key = Credential::issue()?;
    let home = Home::create(&dir.path().join("h"), &key)?;
    let target = home.create_assistant(&key, "A")?;
    home.allow_writes(&key, &target, true)?;
    home.register_service(
        &key,
        &Service {
            id: "svc".into(),
            revision: 1,
            models: vec![Preset {
                name: "m".into(),
                tools: true,
                reasoning: false,
                window: 262_144,
                reserve: 256,
                ..Default::default()
            }],
        },
    )?;
    home.select_model(&key, &target, 0, "svc", "m")?;

    let mut commands = Commands::default();
    let raw = Resources::new(&home, &key, &commands);
    let project = raw.create(Kind::Project, Some(&target), "Proj", "")?;
    let choice = raw.prepare_import(&target, &project.id, "payload.txt", None)?;
    let file = raw.import(&choice, b"immutable-file-snapshot-42")?;
    let cmd_in = raw.create(Kind::Command, Some(&target), "echo_in", "with_input")?;
    let cmd_no = raw.create(Kind::Command, Some(&target), "no_in", "no_input")?;
    drop(raw);

    commands.register_with_input(
        cmd_in.clone(),
        &project,
        worker(&work, "stdin_echo")?,
        Duration::from_secs(6),
    )?;
    let disabled = dir.path().join("disabled");
    fs::create_dir(&disabled)?;
    commands.register(
        cmd_no.clone(),
        &project,
        worker(&disabled, "stdin_echo")?,
        Duration::from_secs(6),
    )?;

    struct Approve<'a>(&'a Commands, &'a Credential);
    impl ResourceHost for Approve<'_> {
        fn available(&self, s: &Item) -> bool {
            self.0.available(s)
        }
        fn review(&self, _: &Review, _: &dyn Fn() -> bool) -> dalapp_kernel::Result<Decision<'_>> {
            Ok(Decision::Approve(self.1))
        }
        fn invoke(
            &self,
            op: &str,
            s: &Item,
            req: Request<'_>,
            c: &Control<'_>,
        ) -> dalapp_kernel::Result<Outcome> {
            self.0.invoke(op, s, req, c)
        }
    }
    struct EchoModel(
        std::sync::Mutex<Vec<Turn>>,
        std::sync::Mutex<Option<serde_json::Value>>,
    );
    impl ChatModel for EchoModel {
        fn generate(
            &self,
            _: &str,
            req: &dalapp_kernel::chat::Request,
            _: &mut dyn FnMut(Delta) -> bool,
        ) -> dalapp_kernel::Result<Turn> {
            if let Some(dalapp_kernel::chat::Message::Tool { value, .. }) = req.messages.last() {
                *self.1.lock().unwrap() = Some(value.clone());
            }
            Ok(self.0.lock().unwrap().remove(0))
        }
    }

    let approve = Approve(&commands, &key);
    let resources = Resources::new(&home, &key, &approve);

    // 1. Command registered WITH input receives exact file bytes on stdin!
    let Receipt::Admitted { run } = home.submit(
        &key,
        &Submission {
            target: target.clone(),
            request: "stdin-1".into(),
            text: "pipe payload".into(),
            base: None,
        },
    )?
    else {
        panic!("expected admission");
    };
    resources.route(&target, run, Audience::Private)?;
    let model = EchoModel(
        std::sync::Mutex::new(vec![
            Turn {
                receipt: "t1".into(),
                text: String::new(),
                reasoning: None,
                calls: vec![ToolCall {
                    id: "c1".into(),
                    name: "command".into(),
                    arguments: json!({
                        "service": cmd_in.id,
                        "project": project.id,
                        "input": file.id,
                        "arguments": []
                    }),
                }],
            },
            Turn {
                receipt: "t2".into(),
                text: "done".into(),
                reasoning: None,
                calls: vec![],
            },
        ]),
        std::sync::Mutex::new(None),
    );
    assert_eq!(
        home.converse(run, &Runtime::new("svc", &model).with_tools(&resources))?,
        Phase::Answered
    );
    assert!(
        model
            .1
            .lock()
            .unwrap()
            .as_ref()
            .and_then(|v| v["stdout"].as_str())
            .is_some_and(|out| out.contains("ECHO:immutable-file-snapshot-42"))
    );
    assert!(work.join("started").is_file());

    // 2. Command registered WITHOUT input returns NotSent (refused, never spawns) when input is passed!
    let Receipt::Admitted { run: run2 } = home.submit(
        &key,
        &Submission {
            target: target.clone(),
            request: "stdin-2".into(),
            text: "try pipe on disabled".into(),
            base: None,
        },
    )?
    else {
        panic!("expected admission");
    };
    resources.route(&target, run2, Audience::Private)?;
    let model2 = EchoModel(
        std::sync::Mutex::new(vec![
            Turn {
                receipt: "t3".into(),
                text: String::new(),
                reasoning: None,
                calls: vec![ToolCall {
                    id: "c2".into(),
                    name: "command".into(),
                    arguments: json!({
                        "service": cmd_no.id,
                        "project": project.id,
                        "input": file.id,
                        "arguments": []
                    }),
                }],
            },
            Turn {
                receipt: "t4".into(),
                text: "not sent".into(),
                reasoning: None,
                calls: vec![],
            },
        ]),
        std::sync::Mutex::new(None),
    );
    assert_eq!(
        home.converse(run2, &Runtime::new("svc", &model2).with_tools(&resources))?,
        Phase::Answered
    );
    assert!(!disabled.join("started").exists());
    assert_eq!(
        *model2.1.lock().unwrap(),
        Some(json!({"ok":false,"error":"tool_not_sent","sent":false}))
    );
    let ops = home.operations(&key, run2)?;
    assert_eq!(ops.len(), 3);
    let rejected = resources.action(&ops[1].id)?;
    assert_eq!(rejected.state, Effect::Failed);
    assert!(rejected.receipt.is_none());
    Ok(())
}
