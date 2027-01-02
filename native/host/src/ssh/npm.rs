//! One SSH MCP request. The phone approves a particular registry digest and
//! binary name. Only Node speaks on the channel after the "start" receipt.
use crate::process::{self, Outcome};
use base64::{Engine as _, engine::general_purpose::STANDARD};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    fs::{self, File, OpenOptions, TryLockError},
    io::{self, Read, Write},
    os::unix::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
    process::Command,
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

type Result<T> = std::result::Result<T, &'static str>;
const PATH: &str = "/usr/local/bin:/usr/bin:/bin";
const REGISTRY: &str = "--registry=https://registry.npmjs.org/";
static HANGUP: AtomicBool = AtomicBool::new(false);

extern "C" fn interrupt(_: libc::c_int) {
    HANGUP.store(true, Ordering::Release);
}
fn interrupted() -> bool {
    HANGUP.load(Ordering::Acquire)
}

#[derive(Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum Operation {
    Inspect,
    Install,
    Verify,
    Start,
    Remove,
}

// Ignore the phone's account labels, pin and inspection UI metadata. None
// can select credentials, registry, working directory or executable here.
#[derive(Deserialize)]
struct Plan {
    op: Operation,
    package: String,
    version: String,
    #[serde(default)]
    arguments: Vec<String>,
    id: Option<String>,
    integrity: Option<String>,
    entry: Option<String>,
}

impl Plan {
    fn spec(&self) -> String {
        format!("{}@{}", self.package, self.version)
    }

    fn validate(&self) -> Result<()> {
        // Reuse the same package/version and argument grammar as the phone.
        let mut args = vec![self.spec()];
        args.extend_from_slice(&self.arguments);
        let source = json!({"command":"npx","args":args});
        let parsed = dalapp_resident::mcp_sources(&source.to_string()).map_err(|_| "invalid")?;
        if !matches!(parsed.as_slice(), [dalapp_resident::McpSource::Package { package, version, arguments, .. }]
                if *package == self.package && *version == self.version && *arguments == self.arguments)
            || (self.op != Operation::Inspect && self.version == "latest")
        {
            return Err("invalid");
        }
        Ok(())
    }
    fn key(&self) -> Result<&str> {
        self.id
            .as_deref()
            .filter(|id| {
                id.len() == 32
                    && id
                        .bytes()
                        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            })
            .ok_or("invalid")
    }
    fn installed_entry(&self) -> Result<&str> {
        self.entry.as_deref().ok_or("entry")
    }
}

// The launch command and its environment never come from npm metadata.
fn command(name: &str, cwd: &Path, home: &Path) -> Result<Command> {
    let path = std::env::split_paths(PATH)
        .map(|dir| dir.join(name))
        .find(|p| p.is_file())
        .ok_or("runtime")?;
    let mut cmd = Command::new(path);
    cmd.current_dir(cwd)
        .env_clear()
        .env("HOME", home)
        .env("PATH", PATH)
        .env("LANG", "C.UTF-8");
    if name == "npm" {
        cmd.env("npm_config_userconfig", "/dev/null")
            .env("npm_config_globalconfig", cwd.join(".empty-config"))
            .env("npm_config_cache", home.join(".cache/npm"))
            .env("npm_config_git", "/bin/false")
            .env("npm_config_update_notifier", "false");
    }
    Ok(cmd)
}

fn captured(cmd: &mut Command, seconds: u64, code: &'static str) -> Result<Vec<u8>> {
    let (outcome, output) = process::run_captured(
        cmd,
        Duration::from_secs(seconds),
        Duration::from_secs(2),
        &interrupted,
        1 << 20,
        &|_| true,
        None,
    )
    .map_err(|_| code)?;
    match (outcome, output) {
        (Outcome::Exited(status), Some(output)) if status.success() => Ok(output.stdout),
        (Outcome::Exited(_), _) => Err(code),
        (Outcome::Stopped, _) => Err("timeout"),
        (Outcome::Unknown, _) => Err("unconfirmed"),
    }
}

fn version(name: &str, min: u32, home: &Path) -> Result<String> {
    let bytes = captured(
        command(name, Path::new("/"), home)?.arg("--version"),
        6,
        "runtime",
    )?;
    let raw = std::str::from_utf8(&bytes)
        .map_err(|_| "runtime")?
        .trim()
        .trim_start_matches('v');
    if raw
        .split('.')
        .next()
        .and_then(|x| x.parse::<u32>().ok())
        .is_some_and(|n| n >= min)
    {
        Ok(raw.to_owned())
    } else {
        Err("runtime")
    }
}

fn valid_integrity(value: &str) -> bool {
    value
        .strip_prefix("sha512-")
        .and_then(|raw| STANDARD.decode(raw).ok())
        .is_some_and(|b| b.len() == 64)
}

fn binaries(meta: &Value, package: &str) -> Result<BTreeMap<String, String>> {
    let names = if let Some(path) = meta["bin"].as_str() {
        BTreeMap::from([(
            package.rsplit('/').next().ok_or("entry")?.to_owned(),
            path.to_owned(),
        )])
    } else {
        serde_json::from_value(meta["bin"].clone()).map_err(|_| "entry")?
    };
    if !(1..=32).contains(&names.len())
        || names.iter().any(|(key, path)| {
            key.len() > 128
                || !key
                    .as_bytes()
                    .first()
                    .is_some_and(u8::is_ascii_alphanumeric)
                || !key
                    .bytes()
                    .all(|c| c.is_ascii_alphanumeric() || b"._-".contains(&c))
                || path.is_empty()
                || path.contains('\0')
                || Path::new(path).is_absolute()
        })
    {
        return Err("entry");
    }
    Ok(names)
}

struct Package {
    version: String,
    integrity: String,
    entries: Vec<String>,
    engine: String,
}
fn lookup(plan: &Plan, home: &Path) -> Result<Package> {
    let mut cmd = command("npm", Path::new("/"), home)?;
    cmd.args([
        "view",
        "--json",
        "--ignore-scripts",
        "--fetch-retries=0",
        "--fetch-timeout=15000",
        REGISTRY,
        "--",
    ])
    .arg(plan.spec());
    let metadata: Value =
        serde_json::from_slice(&captured(&mut cmd, 20, "registry")?).map_err(|_| "registry")?;
    let version = metadata["version"].as_str().ok_or("registry")?;
    let integrity = metadata["dist"]["integrity"]
        .as_str()
        .filter(|s| valid_integrity(s))
        .ok_or("registry")?;
    if metadata["name"] != plan.package || (plan.version != "latest" && plan.version != version) {
        return Err("registry");
    }
    Ok(Package {
        version: version.into(),
        integrity: integrity.into(),
        entries: binaries(&metadata, &plan.package)?.into_keys().collect(),
        engine: metadata["engines"]["node"]
            .as_str()
            .unwrap_or("")
            .chars()
            .take(100)
            .collect(),
    })
}

fn exists(path: &Path) -> Result<bool> {
    match path.symlink_metadata() {
        Ok(_) => Ok(true),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(_) => Err("folder"),
    }
}
fn directory(path: &Path, private: bool) -> Result<File> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_DIRECTORY)
        .open(path)
        .map_err(|_| "folder")?;
    let meta = file.metadata().map_err(|_| "folder")?;
    // SAFETY: scalar identity query, no pointers.
    if meta.uid() != unsafe { libc::geteuid() }
        || meta.mode() & (if private { 0o077 } else { 0o022 }) != 0
        || path.canonicalize().map_err(|_| "folder")? != path
    {
        return Err("folder");
    }
    Ok(file)
}
fn same(path: &Path, file: &File) -> Result<()> {
    let current = path.symlink_metadata().map_err(|_| "folder")?;
    let opened = file.metadata().map_err(|_| "folder")?;
    if (current.dev(), current.ino()) != (opened.dev(), opened.ino()) {
        return Err("folder");
    }
    Ok(())
}

fn read(path: &Path, limit: u64) -> Result<Vec<u8>> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)
        .map_err(|_| "folder")?;
    let meta = file.metadata().map_err(|_| "folder")?;
    // SAFETY: scalar identity query.
    if !meta.is_file()
        || meta.nlink() != 1
        || meta.uid() != unsafe { libc::geteuid() }
        || meta.len() > limit
    {
        return Err("folder");
    }
    let mut bytes = Vec::new();
    (&file)
        .take(limit + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "folder")?;
    if bytes.len() as u64 != meta.len() {
        return Err("folder");
    }
    same(path, &file)?;
    Ok(bytes)
}
fn write(path: &Path, content: &[u8]) -> Result<()> {
    let mut file = File::create_new(path).map_err(|_| "folder")?;
    file.write_all(content)
        .and_then(|_| file.sync_all())
        .map_err(|_| "folder")
}

fn install(plan: &Plan, base: &Path) -> Result<()> {
    write(&base.join("package.json"), br#"{"private":true}"#)?;
    let mut cmd = command("npm", base, base)?;
    cmd.args(["install", "--prefix"])
        .arg(base)
        .args([
            "--ignore-scripts",
            "--save-exact",
            "--no-audit",
            "--no-fund",
            "--workspaces=false",
            "--engine-strict",
            "--omit=dev",
            "--fetch-retries=0",
            "--fetch-timeout=25000",
            REGISTRY,
            "--",
        ])
        .arg(plan.spec());
    match process::run(
        &mut cmd,
        Duration::from_secs(90),
        Duration::from_secs(2),
        &interrupted,
    )
    .map_err(|_| "install")?
    {
        Outcome::Exited(status) if status.success() => Ok(()),
        Outcome::Exited(_) => Err("install"),
        Outcome::Stopped => Err("timeout"),
        Outcome::Unknown => Err("unconfirmed"),
    }
}

fn verify(plan: &Plan, base: &Path, integrity: &str) -> Result<PathBuf> {
    let lock: Value = serde_json::from_slice(&read(&base.join("package-lock.json"), 16 << 20)?)
        .map_err(|_| "mismatch")?;
    let relative = format!("node_modules/{}", plan.package);
    if !valid_integrity(integrity) || lock["packages"][relative.as_str()]["integrity"] != integrity
    {
        return Err("mismatch");
    }
    let module = base.join(&relative);
    directory(&module, false)?;
    let info: Value = serde_json::from_slice(&read(&module.join("package.json"), 1 << 20)?)
        .map_err(|_| "mismatch")?;
    if info["name"] != plan.package || info["version"] != plan.version {
        return Err("mismatch");
    }
    let names = binaries(&info, &plan.package)?;
    let path = names.get(plan.installed_entry()?).ok_or("entry")?;
    let entry = module.join(path).canonicalize().map_err(|_| "entry")?;
    if !entry.starts_with(&module) || !entry.is_file() {
        return Err("entry");
    }
    Ok(entry)
}

fn respond(value: Value) -> Result<()> {
    let mut stdout = io::stdout().lock();
    writeln!(stdout, "{value}")
        .and_then(|_| stdout.flush())
        .map_err(|_| "closed")
}

pub(super) fn run(plan: Value) -> Result<()> {
    let plan: Plan = serde_json::from_value(plan).map_err(|_| "invalid")?;
    // No other worker threads exist in this one-request process. A caught
    // signal resets to the default on exec. The supervisor reaps the group.
    unsafe {
        for signal in [libc::SIGTERM, libc::SIGHUP] {
            if libc::signal(signal, interrupt as *const () as libc::sighandler_t) == libc::SIG_ERR {
                return Err("operation");
            }
        }
    }
    let home = std::env::var_os("HOME")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute() && p.parent().is_some())
        .ok_or("folder")?;
    directory(&home, false)?;
    if plan.op != Operation::Remove {
        plan.validate()?
    }
    if plan.op == Operation::Inspect {
        let node = version("node", 18, &home)?;
        let npm = version("npm", 8, &home)?;
        let info = lookup(&plan, &home)?;
        return respond(
            json!({"status":"ok","node":node,"npm":npm,"version":info.version,
            "engine":info.engine,"entries":info.entries,"integrity":info.integrity}),
        );
    }

    let id = plan.key()?;
    let root = home.join(".dalapp-mcp");
    let base = root.join(id);
    let marker = base.join(".owner");
    if plan.op == Operation::Install {
        let details = lookup(&plan, &home)?;
        if plan.integrity.as_deref() != Some(details.integrity.as_str())
            || !details
                .entries
                .iter()
                .any(|e| Some(e.as_str()) == plan.entry.as_deref())
        {
            return Err("mismatch");
        }
        if !exists(&root)? {
            fs::create_dir(&root).map_err(|_| "folder")?
        }
    } else if plan.op == Operation::Remove && !exists(&root)? {
        return respond(json!({"status":"ok"}));
    }
    let parent = directory(&root, true)?;
    if plan.op == Operation::Install {
        fs::create_dir(&base).map_err(|_| "folder")?;
    } else if plan.op == Operation::Remove && !exists(&base)? {
        return respond(json!({"status":"ok"}));
    }

    let lease = directory(&base, true)?;
    lease.try_lock().map_err(|e| match e {
        TryLockError::WouldBlock => "busy",
        TryLockError::Error(_) => "folder",
    })?;
    same(&root, &parent)?;
    same(&base, &lease)?;
    if plan.op == Operation::Install {
        // The phone registered the id before SSH. Retain this ownership
        // marker even on interruption so explicit removal remains possible.
        write(&marker, id.as_bytes())?;
        install(&plan, &base)?;
    }
    if read(&marker, 32)? != id.as_bytes() {
        return Err("folder");
    }
    if plan.op == Operation::Remove {
        same(&root, &parent)?;
        same(&base, &lease)?;
        fs::remove_dir_all(&base).map_err(|_| "folder")?;
        return respond(json!({"status":"ok"}));
    }
    if plan.op == Operation::Verify {
        let info = lookup(&plan, &home)?;
        if !info
            .entries
            .iter()
            .any(|e| Some(e.as_str()) == plan.entry.as_deref())
        {
            return Err("entry");
        }
        verify(&plan, &base, &info.integrity)?;
        return respond(json!({"status":"ok","integrity":info.integrity}));
    }
    let entry = verify(&plan, &base, plan.integrity.as_deref().ok_or("mismatch")?)?;
    if plan.op == Operation::Install {
        return respond(json!({"status":"ok"}));
    }
    let mut cmd = command("node", &base, &home)?;
    cmd.arg("--").arg(entry).args(&plan.arguments);
    same(&root, &parent)?;
    same(&base, &lease)?;
    respond(json!({"status":"ok"}))?;
    match process::run_stdio(&mut cmd, Duration::from_secs(60), &interrupted) {
        Ok(Outcome::Exited(exit)) if exit.success() => Ok(()),
        _ => Err("closed"),
    }
}
