//! Linux account management. Only an SSH account or its local owner can
//! launch this entry. It has no listener and is not a resident intent.
mod access;
mod account;
mod archive;
mod artifact;
mod phone;
mod service;
mod switch;

use dalapp_resident::PROTOCOL;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    ffi::OsString,
    fs::{self, File, OpenOptions},
    io::{self, BufRead, Read, Write},
    os::unix::{
        fs::{DirBuilderExt, MetadataExt, OpenOptionsExt, PermissionsExt},
        process::CommandExt,
    },
    path::{Path, PathBuf},
    process::{Command, ExitCode},
    time::Duration,
};

use account::{Account, exists, private, read, sync, write_atomic};
use artifact::{ARCH, Package, slot};
use service::{running, unit_token};

const INSTALL: &str = ".local/share/dalapp-host-candidate";
const UNIT_DIR: &str = ".config/systemd/user";
const UNIT: &str = "dalapp-host-candidate.service";
const PROGRAM: &str = "dalapp-host";
const MANIFEST: &str = "manifest.json";
const IDENTITY: &str = "DALAPP_EXPECTED_HOME";
const RECORD: &str = "phone.json";
const PLAN: &str = "switch.json";
const LIMIT: usize = 1 << 20;
const SMALL: usize = 4096;

#[derive(Debug)]
struct Failure {
    step: &'static str,
    code: String,
}

impl Failure {
    fn new(step: &'static str, code: &str) -> Self {
        Self { step, code: code.into() }
    }
}
impl From<io::Error> for Failure {
    fn from(_: io::Error) -> Self {
        Self::new("storage", "UNCONFIRMED")
    }
}
impl From<serde_json::Error> for Failure {
    fn from(_: serde_json::Error) -> Self {
        Self::new("decode", "INPUT")
    }
}
type Result<T> = std::result::Result<T, Failure>;

fn require(pass: bool, code: &'static str) -> Result<()> {
    if pass {
        Ok(())
    } else {
        Err(Failure::new("manager", code))
    }
}
fn field<'a>(v: &'a Value, k: &str) -> Result<&'a str> {
    v[k].as_str().ok_or_else(|| Failure::new("decode", "INPUT"))
}
fn hex(s: &str, n: usize) -> bool {
    s.len() == n
        && s.bytes()
            .all(|c| c.is_ascii_digit() || (b'a'..=b'f').contains(&c))
}
fn digest(raw: &[u8]) -> String {
    crate::hex_digest(&Sha256::digest(raw))
}
fn nonce() -> Result<String> {
    let mut bytes = [0u8; 16];
    getrandom::fill(&mut bytes).map_err(|_| Failure::new("random", "UNCONFIRMED"))?;
    Ok(crate::hex_digest(&bytes))
}
fn encode(value: &impl Serialize) -> Result<Vec<u8>> {
    let mut bytes = serde_json::to_vec(value)?;
    bytes.push(b'\n');
    Ok(bytes)
}

fn command(program: impl AsRef<Path>) -> Command {
    let mut cmd = Command::new(program.as_ref());
    cmd.env_clear()
        .current_dir("/")
        .env("PATH", "/usr/bin:/bin")
        .env("LC_ALL", "C")
        .env("XDG_RUNTIME_DIR", format!("/run/user/{}", account::uid()));
    cmd
}
fn invoke(
    step: &'static str,
    command: &mut Command,
    seconds: u64,
    allowed: &[i32],
    payload: Option<&[u8]>,
) -> Result<(i32, Vec<u8>)> {
    use crate::process::{self, Outcome};
    let (status, output) = process::run_captured(
        command,
        Duration::from_secs(seconds),
        Duration::from_secs(2),
        &|| false,
        16 << 20,
        &|_| true,
        payload,
    )
    .map_err(|_| Failure::new(step, "EXEC"))?;
    let (Outcome::Exited(status), Some(output)) = (status, output) else {
        return Err(Failure::new(step, "UNCONFIRMED"));
    };
    let code = status
        .code()
        .ok_or_else(|| Failure::new(step, "UNCONFIRMED"))?;
    if !allowed.contains(&code) {
        return Err(Failure::new(step, "COMMAND"));
    }
    Ok((code, output.stdout))
}
fn system(cmd: &mut Command, step: &'static str) -> Result<Vec<u8>> {
    invoke(step, cmd, 15, &[0], None).map(|(_, output)| output)
}

/// Forward only a fixed host operation, with a verified home and absolute
/// program. Never treat a lost response as a refusal or trigger a second call.
fn host(
    program: &Path,
    action: &'static str,
    root: &Path,
    home: Option<&str>,
    body: Option<Value>,
) -> Result<Value> {
    host_phase(program, action, root, home, body, None)
}

/// Private argument shared by the Linux manager and its pinned host binary.
pub enum BindingHostPhase {
    Edit,
    Cleanup,
}

impl BindingHostPhase {
    pub const EDIT: &str = "--binding-edit";
    pub const CLEANUP: &str = "--binding-cleanup";

    fn argument(self) -> &'static str {
        match self {
            Self::Edit => Self::EDIT,
            Self::Cleanup => Self::CLEANUP,
        }
    }
}

fn host_phase(
    program: &Path,
    action: &'static str,
    root: &Path,
    home: Option<&str>,
    body: Option<Value>,
    phase: Option<BindingHostPhase>,
) -> Result<Value> {
    let mut cmd = command(program);
    cmd.arg(action).arg(root);
    if let Some(phase) = phase {
        cmd.arg(phase.argument());
    }
    if let Some(id) = home {
        cmd.env(IDENTITY, id);
    }
    let input = body.map(|b| serde_json::to_vec(&b)).transpose()?;
    let (code, bytes) = invoke(action, &mut cmd, 90, &[0, 1], input.as_deref())?;
    let reply: Value =
        serde_json::from_slice(&bytes).map_err(|_| Failure::new(action, "UNCONFIRMED"))?;
    if let Some(error) = reply["error"].as_str() {
        return Err(Failure::new(action, error));
    }
    require(code == 0, "UNCONFIRMED")?;
    reply
        .get("ok")
        .cloned()
        .ok_or_else(|| Failure::new(action, "UNCONFIRMED"))
}

fn line(reader: &mut impl BufRead, limit: usize) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    reader
        .take((limit + 1) as u64)
        .read_until(b'\n', &mut bytes)?;
    require(
        bytes.last() == Some(&b'\n') && bytes.len() <= limit,
        "INPUT",
    )?;
    Ok(bytes)
}
fn send(value: &impl Serialize) -> Result<()> {
    let mut writer = io::stdout().lock();
    writer.write_all(&encode(value)?)?;
    writer.flush()?;
    Ok(())
}

fn local(args: &[OsString]) -> Result<Value> {
    let operation = args
        .first()
        .and_then(|a| a.to_str())
        .ok_or_else(|| Failure::new("manage", "INPUT"))?;
    let (user, _) = Account::current(false, args.len() == 1 && operation == "protect-local")?;
    if operation == "protect-local" && args.len() == 1 {
        return Ok(json!({"protected":true}));
    }
    if operation == "archive" {
        return archive::run(&user, &args[1..]);
    }
    if operation == "install" {
        require(
            args.len() == 3 || args.len() == 4 && args[3] == "--init",
            "INPUT",
        )?;
        let source = fs::canonicalize(&args[1])?;
        let pin = args[2]
            .to_str()
            .ok_or_else(|| Failure::new("install", "MANIFEST_PIN"))?;
        let package = Package::load(&source, pin)?;
        user.ensure(INSTALL)?;
        let _lock = user.lock()?;
        return switch::install(&user, package, args.len() == 4);
    }
    let lock = user.lock()?;
    if operation == "owner" {
        require(args.len() == 2, "INPUT")?;
        let action = args[1]
            .to_str()
            .ok_or_else(|| Failure::new("owner", "INPUT"))?;
        let offline = matches!(
            action,
            "configure-service"
                | "remove-service"
                | "configure-resource"
                | "remove-resource"
                | "import-copy"
                | "write-original"
                | "check-home"
                | "export"
                | "backup"
                | "sample"
                | "rebuild-indexes"
        );
        require(
            offline || matches!(action, "request" | "discover-models"),
            "INPUT",
        )?;
        let token = unit_token(&user)?;
        let program = slot(&user, &token)?;
        let home = user.identity()?;
        let state = service::state(&user)?;
        if offline {
            require(!exists(&user.base.join(PLAN))?, "PENDING_SWITCH")?;
            require(state.stopped(), "STOP_REQUIRED")?;
            // Retain the directory lock across exec for private maintenance.
            use std::os::fd::AsRawFd;
            // SAFETY: the owned, open directory descriptor lives through exec.
            if unsafe { libc::fcntl(lock.as_raw_fd(), libc::F_SETFD, 0) } == -1 {
                return Err(io::Error::last_os_error().into());
            }
        } else if action == "request" {
            running(&user, &program, &home)?;
        }
        return Err(command(program)
            .env("HOME", &user.home)
            .env(IDENTITY, home)
            .arg(action)
            .arg(&user.root)
            .exec()
            .into());
    }
    require(args.len() == 1, "INPUT")?;
    if matches!(operation, "resume" | "rollback") {
        let plan = switch::pending(&user)?.ok_or_else(|| Failure::new("switch", "CHANGED"))?;
        switch::finish(&user, &plan, operation == "rollback")?;
        return service::manage(&user, "status");
    }
    if operation == "revoke-phone" {
        return phone::revoke(&user);
    }
    if !matches!(operation, "stop" | "disable" | "status" | "check") {
        require(!exists(&user.base.join(PLAN))?, "PENDING_SWITCH")?;
    }
    service::manage(&user, operation)
}

pub fn dispatch(args: &[OsString]) -> Option<ExitCode> {
    let entry = args.first()?.to_str()?;
    if !matches!(entry, "manage" | "phone" | "member") {
        return None;
    }
    // SAFETY: dispatch runs before any threads or other open resources.
    unsafe {
        libc::umask(0o077);
        libc::signal(libc::SIGHUP, libc::SIG_IGN);
    }
    if entry == "phone" {
        return Some(phone::serve(args));
    }
    if entry == "member" {
        let result = access::serve(args);
        return Some(if phone::reply(result).is_ok() {
            ExitCode::SUCCESS
        } else {
            ExitCode::FAILURE
        });
    }
    let result = crate::linux::prepare(false)
        .map_err(|_| Failure::new("manage", "USER"))
        .and_then(|()| local(&args[1..]));
    Some(match result {
        Ok(value) if send(&json!({"ok":value})).is_ok() => ExitCode::SUCCESS,
        Ok(_) => ExitCode::FAILURE,
        Err(err) => {
            eprintln!("{}", json!({"error":err.code,"step":err.step}));
            ExitCode::FAILURE
        }
    })
}
