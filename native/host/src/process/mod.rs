//! Supervise one command registered by trusted host code. The runner is not a
//! shell, path sandbox, or endpoint. Callers must supply a trusted executable,
//! arguments, environment, and directory. On Linux a command must also honor
//! the registration contract not to leave its private process group.

mod capture;

#[cfg(windows)]
#[path = "windows.rs"]
mod platform;
#[cfg(target_os = "linux")]
#[path = "linux.rs"]
mod platform;

use capture::{Capture, Output};
use std::{
    io,
    path::Path,
    process::{Child, Command, ExitStatus, Stdio},
    time::Duration,
};
#[cfg(windows)]
use std::{
    io::Write,
    process::ChildStdin,
    thread::{self, JoinHandle},
};

#[derive(Debug)]
pub enum Outcome {
    Exited(ExitStatus),
    Stopped,
    Unknown,
}

const POLL: Duration = Duration::from_millis(10);

/// After an SSH MCP handshake only the selected Node process may speak
/// JSON-RPC on the channel. Keep stderr separate and reap its process group.
#[cfg(target_os = "linux")]
pub(crate) fn run_stdio(
    command: &mut Command,
    timeout: Duration,
    cancelled: &dyn Fn() -> bool,
) -> io::Result<Outcome> {
    if !prepare(command, cancelled)? {
        return Ok(Outcome::Stopped);
    }
    command.stdin(Stdio::inherit()).stdout(Stdio::inherit());
    platform::run(
        command,
        timeout,
        Duration::from_secs(2),
        cancelled,
        None,
        None,
    )
}

#[cfg(target_os = "linux")]
pub(crate) fn run_streaming(
    command: &mut Command,
    timeout: Duration,
    cancelled: &dyn Fn() -> bool,
    sink: &dyn Fn(bool, &[u8]),
) -> io::Result<Outcome> {
    if !prepare(command, cancelled)? {
        return Ok(Outcome::Stopped);
    }
    let mut capture = Capture::streaming(command, sink)?;
    let outcome = platform::run(
        command,
        timeout,
        Duration::from_secs(2),
        cancelled,
        Some(&mut capture),
        None,
    )?;
    if capture.finish().is_none() {
        return Ok(Outcome::Unknown);
    }
    Ok(outcome)
}

/// A reliable spawn failure is an I/O error. Once a command can have run, an
/// inability to confirm its exit is `Unknown`, never a reason to send again.
/// The registered program and working directory must be absolute. Only explicit
/// `Command::env` values are passed; host settings and terminal streams are not inherited.
pub fn run(
    command: &mut Command,
    timeout: Duration,
    confirmation: Duration,
    cancelled: &dyn Fn() -> bool,
) -> io::Result<Outcome> {
    if !prepare(command, cancelled)? {
        return Ok(Outcome::Stopped);
    }
    platform::run(command, timeout, confirmation, cancelled, None, None)
}

/// Capture a complete result only after confirmed exit, while publishing output
/// from both streams as it arrives. `None` means stopped, unknown or incomplete
/// (including over-limit); an I/O error still means the operation did not run.
pub(crate) fn run_captured(
    command: &mut Command,
    timeout: Duration,
    confirmation: Duration,
    cancelled: &dyn Fn() -> bool,
    limit: usize,
    publish: &dyn Fn(&[u8]) -> bool,
    input: Option<&[u8]>,
) -> io::Result<(Outcome, Option<Output>)> {
    if !prepare(command, cancelled)? {
        return Ok((Outcome::Stopped, None));
    }
    #[cfg(windows)]
    if input.is_some() {
        command.stdin(Stdio::piped());
    }
    let mut capture = Capture::new(command, limit, publish)?;
    let outcome = platform::run(
        command,
        timeout,
        confirmation,
        cancelled,
        Some(&mut capture),
        input,
    );
    // Command owns the pipe writers until spawn (or until this pre-spawn cleanup).
    command
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    let outcome = outcome?;
    let output = matches!(outcome, Outcome::Exited(_))
        .then(|| capture.finish())
        .flatten();
    Ok((outcome, output))
}

#[cfg(windows)]
fn feed_stdin(stdin: Option<ChildStdin>, input: Option<&[u8]>) -> Option<JoinHandle<()>> {
    let (mut pipe, bytes) = (stdin?, input?.to_vec());
    thread::Builder::new()
        .name("dalapp-cmd-stdin".into())
        .spawn(move || {
            let _ = pipe.write_all(&bytes);
            let _ = pipe.flush();
            drop(pipe);
        })
        .ok()
}

pub(crate) fn absolute_paths(command: &Command) -> bool {
    Path::new(command.get_program()).is_absolute()
        && command.get_current_dir().is_some_and(Path::is_absolute)
}

fn prepare(command: &mut Command, cancelled: &dyn Fn() -> bool) -> io::Result<bool> {
    if cancelled() {
        return Ok(false);
    }
    if !absolute_paths(command) {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "registered executable and directory must be absolute",
        ));
    }
    let environment: Vec<_> = command
        .get_envs()
        .filter_map(|(key, value)| Some((key.to_owned(), value?.to_owned())))
        .collect();
    command
        .env_clear()
        .envs(environment)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    Ok(true)
}

fn spawn(command: &mut Command, captured: bool) -> io::Result<Child> {
    let child = command.spawn();
    if captured {
        // Drop the parent's copies immediately: EOF must only reflect child writers.
        command.stdout(Stdio::null()).stderr(Stdio::null());
    }
    child
}
