//! Offline resource probe for a single registered operation. No user-supplied
//! executable, path, environment or argv is ever given to the process launcher.
use dalapp_kernel::{
    Credential, Error, Result,
    resources::{Control, Decision, Item, Kind, Outcome, Request, ResourceHost, Review},
};
use std::{
    env,
    fs::{self, File, OpenOptions},
    io::{self, Read},
    path::{Path, PathBuf},
    process::{Child, Command, ExitStatus, Stdio},
    sync::{
        Mutex,
        atomic::{AtomicUsize, Ordering},
    },
    thread,
    time::{Duration, Instant},
};
use tempfile::TempDir;

pub const REGISTRATION: &str = "probe_text_statistics";
pub const ARGUMENT: &str = "text_stats";
const WORKER: &str = "registered_command_worker";
const MARKER: &str = "DALAPP_COMMAND_PROBE_CHILD";
const INPUT: &str = "input";
const STARTED: &str = "started";
const RELEASE: &str = "release";
const STDOUT: &str = "output";
const STDERR: &str = "diagnostic";
const MAX_INPUT: usize = 64 * 1024;
const MAX_OUTPUT: usize = 1024;
const INTERVAL: Duration = Duration::from_millis(10);

/// The fixture supplies its own fresh local scratch root and its test reviewer.
pub struct Probe<'a> {
    reviewer: &'a Credential,
    approve: bool,
    root: PathBuf,
    hold: bool,
    timeout: Duration,
    confirmation: Duration,
    spawned: AtomicUsize,
    started: AtomicUsize,
    outstanding: Mutex<Vec<Process>>,
}

impl<'a> Probe<'a> {
    pub fn new(root: &Path, reviewer: &'a Credential, approve: bool) -> Self {
        Self {
            reviewer,
            approve,
            root: root.to_owned(),
            hold: false,
            timeout: Duration::from_secs(15),
            confirmation: Duration::from_secs(5),
            spawned: 0.into(),
            started: 0.into(),
            outstanding: Mutex::default(),
        }
    }

    /// Hold the worker before computation, to observe cancellation and timeout with
    /// a real live process. A zero confirmation window cannot certify termination.
    pub fn hold(mut self, timeout: Duration, confirmation: Duration) -> Self {
        self.hold = true;
        self.timeout = timeout;
        self.confirmation = confirmation;
        self
    }

    pub fn spawned(&self) -> usize {
        self.spawned.load(Ordering::SeqCst)
    }
    pub fn started(&self) -> usize {
        self.started.load(Ordering::SeqCst)
    }

    /// Reap retained children during fixture cleanup. Cleanup does not update or
    /// release the resource action; the kernel still requires reconciliation.
    pub fn reap_unconfirmed(&self) -> Result<usize> {
        let mut processes = self.outstanding.lock().map_err(|_| Error::Poisoned)?;
        let count = processes.len();
        for process in processes.iter_mut() {
            process.reap()?;
        }
        processes.clear();
        Ok(count)
    }

    fn start(&self, bytes: &[u8], control: &Control<'_>) -> io::Result<Option<Process>> {
        let directory = tempfile::tempdir_in(&self.root)?;
        fs::write(directory.path().join(INPUT), bytes)?;
        if !self.hold {
            File::create_new(directory.path().join(RELEASE))?;
        }
        let mut command = Command::new(env::current_exe()?);
        command
            .args(["--exact", WORKER, "--ignored", "--test-threads=1"])
            .current_dir(directory.path())
            .env_clear()
            .env(MARKER, "1")
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null());
        if control.cancelled() {
            return Ok(None);
        }
        let child = command.spawn()?;
        self.spawned.fetch_add(1, Ordering::SeqCst);
        Ok(Some(Process { child, directory }))
    }

    fn run(&self, operation: &str, mut process: Process, control: &Control<'_>) -> Result<Outcome> {
        let elapsed = Instant::now();
        let mut noticed = false;
        loop {
            if !noticed && process.directory.path().join(STARTED).is_file() {
                noticed = true;
                self.started.fetch_add(1, Ordering::SeqCst);
            }
            if control.cancelled() || elapsed.elapsed() >= self.timeout {
                // A successful kill request is not evidence that the child exited.
                let _ = process.child.kill();
                match wait_within(&mut process.child, self.confirmation) {
                    Ok(Some(_)) => {
                        return Ok(Outcome::Stopped {
                            receipt: receipt(operation),
                        });
                    }
                    Ok(None) | Err(_) => return self.retain(process),
                }
            }
            match process.child.try_wait() {
                Ok(Some(status)) => {
                    return Ok(result(operation, &process.directory, status, control));
                }
                Ok(None) => thread::sleep(INTERVAL),
                Err(_) => return self.retain(process),
            }
        }
    }

    fn retain(&self, process: Process) -> Result<Outcome> {
        self.outstanding
            .lock()
            .map_err(|_| Error::Poisoned)?
            .push(process);
        Err(Error::Unconfirmed)
    }
}

impl ResourceHost for Probe<'_> {
    fn available(&self, service: &Item) -> bool {
        service.kind == Kind::Command && service.body == REGISTRATION
    }

    fn review(&self, _: &Review, cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        if cancelled() {
            return Err(Error::Stale);
        }
        Ok(if self.approve {
            Decision::Approve(self.reviewer)
        } else {
            Decision::Reject(self.reviewer)
        })
    }

    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Request::Command {
            input: Some(input),
            arguments,
            ..
        } = request
        else {
            return Ok(Outcome::NotSent);
        };
        if !self.available(service) || arguments != [ARGUMENT] || input.bytes.len() > MAX_INPUT {
            return Ok(Outcome::NotSent);
        }
        match self.start(&input.bytes, control) {
            Ok(Some(process)) => self.run(operation, process, control),
            Ok(None) | Err(_) => Ok(Outcome::NotSent),
        }
    }
}

struct Process {
    child: Child,
    directory: TempDir,
}

impl Process {
    fn reap(&mut self) -> io::Result<()> {
        if self.child.try_wait()?.is_none() {
            let _ = self.child.kill();
            self.child.wait()?;
        }
        Ok(())
    }
}

impl Drop for Process {
    fn drop(&mut self) {
        let _ = self.reap();
    }
}

fn wait_within(child: &mut Child, budget: Duration) -> io::Result<Option<ExitStatus>> {
    let started = Instant::now();
    while started.elapsed() < budget {
        if let Some(status) = child.try_wait()? {
            return Ok(Some(status));
        }
        thread::sleep(INTERVAL.min(budget.saturating_sub(started.elapsed())));
    }
    Ok(None)
}

fn receipt(operation: &str) -> String {
    format!("probe-exit:{operation}")
}

fn read_bounded(path: &Path, limit: usize) -> io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    File::open(path)?
        .take((limit + 1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.len() > limit {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(bytes)
}

fn result(
    operation: &str,
    directory: &TempDir,
    status: ExitStatus,
    control: &Control<'_>,
) -> Outcome {
    let receipt = receipt(operation);
    let Some(code) = status.code() else {
        return Outcome::Failed { receipt };
    };
    let path = directory.path();
    let output = match code {
        0 => read_bounded(&path.join(STDOUT), MAX_OUTPUT).map(|stdout| (stdout, Vec::new())),
        2 => read_bounded(&path.join(STDERR), MAX_OUTPUT).map(|stderr| (Vec::new(), stderr)),
        _ => return Outcome::Failed { receipt },
    };
    if control.cancelled() {
        return Outcome::Stopped { receipt };
    }
    match output {
        Ok((stdout, stderr))
            if control
                .output(if code == 0 { &stdout } else { &stderr })
                .is_ok() =>
        {
            Outcome::Exited {
                receipt,
                code,
                stdout,
                stderr,
            }
        }
        _ => Outcome::Failed { receipt },
    }
}

/// Entrypoint for the ignored integration-test helper. Never dispatches another
/// process and never reads model-controlled paths, including the snapshot name.
pub fn worker() -> Result<i32> {
    if env::var_os(MARKER).as_deref() != Some(std::ffi::OsStr::new("1")) {
        return Err(Error::Denied);
    }
    let root = env::current_dir()?;
    File::create_new(root.join(STARTED))?;
    let start = Instant::now();
    while !root.join(RELEASE).is_file() {
        // A crashed parent does not strand a worker indefinitely.
        if start.elapsed() >= Duration::from_secs(30) {
            return Err(Error::Stale);
        }
        thread::sleep(INTERVAL);
    }
    let input = read_bounded(&root.join(INPUT), MAX_INPUT)?;
    let Ok(text) = std::str::from_utf8(&input) else {
        use std::io::Write;
        OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(root.join(STDERR))?
            .write_all(b"invalid_utf8")?;
        return Ok(2);
    };
    let output = File::create_new(root.join(STDOUT))?;
    serde_json::to_writer(output, &serde_json::json!({"bytes":text.len(), "characters":text.chars().count(), "lines":text.lines().count()}))
        .map_err(|_| Error::Content)?;
    Ok(0)
}
