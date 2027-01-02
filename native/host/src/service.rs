//! Only trusted local launchers choose a data root. A client can prove that it
//! reached the expected home, but cannot open the writer or change its path.
use super::{connections, http, local, resources};
use dalapp_kernel::{Credential, Error, Home, Result};
use dalapp_resident::{Connection, Intent, PROTOCOL, Ports, Resident};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{fs, path::Path};

const HOME: &str = "home";

pub fn create(root: &Path) -> Result<String> {
    let key = local::initialize(root)?;
    let home = Home::create_with_starters(&root.join(HOME), &key)?;
    Ok(home.identity(&key)?.to_owned())
}

/// A new local owner and a new home. Neither the old service nor its
/// credentials, bindings or registration are needed for recovery.
pub fn restore_copy(
    root: &Path,
    backup: dalapp_kernel::portable::PreparedBackup,
) -> Result<dalapp_kernel::portable::ImportSummary> {
    if root.try_exists()? {
        return Err(Error::Conflict);
    }
    // initialize exclusively creates the private root. Only after it succeeds
    // do we own this directory. A crash before publication has no "home".
    let key = local::initialize(root)?;
    let staged = root.join("partial");
    let publish = || -> Result<_> {
        let (copy, report) = backup.restore(&staged, &key)?;
        // The kernel has reopened and checked every record and file. Prove
        // that the credential persisted by this OS can open that same copy.
        if copy.identity(&local::unlock(root)?)? != report.imported_home {
            return Err(Error::Storage);
        }
        drop(copy);
        #[cfg(unix)]
        fs::File::open(&staged)?.sync_all()?;
        fs::rename(&staged, root.join(HOME))?;
        Ok(report)
    };
    let report = match publish() {
        Ok(value) => value,
        Err(error) => {
            fs::remove_dir_all(root)?;
            return Err(error);
        }
    };
    // A lost durability acknowledgement after publication must not erase a
    // readable home. The owner can check its identity and export it offline.
    #[cfg(unix)]
    for dir in [root, root.parent().ok_or(Error::Invalid)?] {
        fs::File::open(dir)
            .and_then(|f| f.sync_all())
            .map_err(|_| Error::Unconfirmed)?;
    }
    Ok(report)
}

/// Offline, exclusive access for a trusted platform's registration or export.
/// Never initialize a missing or damaged home on the reopen path.
pub fn open(root: &Path) -> Result<(Home, Credential)> {
    let key = local::unlock(root)?;
    #[cfg(target_os = "linux")]
    let home = Home::open_expected(
        &root.join(HOME),
        &key,
        super::linux::expected_home()?.as_deref(),
    )?;
    #[cfg(windows)]
    let home = Home::open(&root.join(HOME), &key)?;
    Ok((home, key))
}

/// The platform's view of itself for every start: place and zone database.
fn platform() -> Ports {
    #[cfg(windows)]
    {
        Ports::default()
            .with_place("the owner's Windows computer")
            .with_zones(super::zones::IcuZones)
    }
    #[cfg(target_os = "linux")]
    {
        Ports::default()
            .with_place("the owner's Linux machine")
            .with_zones(super::linux::zones())
    }
}

/// Normal start. Installs every saved connection and host resource binding
/// (Web, MCP, Retrieval, MediaGen, Commands) for their registered revisions.
pub fn serve(root: &Path) -> Result<()> {
    let (home, key) = open(root)?;
    let http = http::platform();
    let (mut ports, commands) = resources::startup(root, &home, &key, platform(), &http)?;
    connections::assemble(root, &home, &key, &mut ports, &http)?;
    launch(root, home, key, ports, commands)
}

/// Start that additionally routes one registered service to a same-account
/// local engine. It cannot create or edit a registered service, silently
/// substitute a model or move a binding to another home. Other services and
/// configured resources keep their saved connections.
pub fn serve_local_model(root: &Path, binding: local::model::Binding) -> Result<()> {
    let (home, key) = open(root)?;
    if home.identity(&key)? != binding.home {
        return Err(Error::Denied);
    }
    if !home
        .services(&key)?
        .iter()
        .any(|s| s.id == binding.service && s.revision == binding.revision)
    {
        return Err(Error::Stale);
    }
    let http = http::platform();
    let (mut ports, commands) = resources::startup(root, &home, &key, platform(), &http)?;
    binding.attach(root, &mut ports)?;
    connections::assemble(root, &home, &key, &mut ports, &http)?;
    launch(root, home, key, ports, commands)
}

/// Add or change a service while the home is stopped (exclusive writer).
pub fn configure(root: &Path, setting: dalapp_resident::Setting) -> Result<()> {
    let (home, key) = open(root)?;
    connections::configure(root, &home, &key, setting)
}

/// Delete a service while the home is stopped.
pub fn remove(root: &Path, expected: &str, service: &str, revision: i64) -> Result<()> {
    let (home, key) = open(root)?;
    if home.identity(&key)? != expected {
        return Err(Error::Denied);
    }
    connections::remove(root, &home, &key, service, revision)
}

/// Add or update an external tool or command resource while the home is stopped.
pub fn configure_resource(
    root: &Path,
    setting: resources::ResourceSetting,
) -> Result<dalapp_kernel::resources::Item> {
    let (home, key) = open(root)?;
    resources::configure(root, &home, &key, setting)
}

/// Delete a resource item and its protected host binding while the home is stopped.
pub fn remove_resource(root: &Path, expected: &str, id: &str, revision: i64) -> Result<()> {
    let (home, key) = open(root)?;
    resources::remove(root, &home, &key, expected, id, revision)
}

/// Discover models from a configured provider connection using the platform HTTP port.
pub fn discover_models(connection: &Connection) -> Result<Vec<String>> {
    let http = http::platform();
    let cancel = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
    dalapp_resident::discover_models(connection, &*http, cancel)
}

fn launch(
    root: &Path,
    home: Home,
    key: Credential,
    ports: Ports,
    commands: crate::commands::Commands,
) -> Result<()> {
    let listeners = local::Listeners::bind(root, commands)?;
    #[cfg(windows)]
    let ports = ports.with_remote_jobs(listeners.jobs());
    #[cfg(target_os = "linux")]
    if super::linux::terminating() {
        return Ok(());
    }
    let resident = Resident::start(home, key, ports)?;
    let served = listeners.serve(&resident);
    resident.close()?;
    served
}

/// Which home a host command reached, and (for `wait-ready`) its writer.
#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct HostReceipt {
    pub home: String,
    pub protocol: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pid: Option<i32>,
}
impl HostReceipt {
    pub fn new(home: String, pid: Option<i32>) -> Self {
        Self {
            home,
            protocol: PROTOCOL,
            pid,
        }
    }
}

fn control(home: Option<&str>, intent: Intent) -> Vec<u8> {
    json!({"protocol":PROTOCOL,"home":home,"intent":intent})
        .to_string()
        .into_bytes()
}

fn accepted(reply: &[u8]) -> Result<Value> {
    let value: Value = serde_json::from_slice(reply).map_err(|_| Error::Invalid)?;
    value.get("ok").cloned().ok_or(Error::Denied)
}

pub fn identify(root: &Path) -> Result<String> {
    identity(&local::request(root, &control(None, Intent::Identify {}))?)
}

#[cfg(target_os = "linux")]
pub(crate) fn identify_with_peer(root: &Path) -> Result<(String, i32)> {
    let (reply, pid) = local::request_with_peer(root, &control(None, Intent::Identify {}))?;
    Ok((identity(&reply)?, pid))
}

fn identity(bytes: &[u8]) -> Result<String> {
    let reply: HostReceipt =
        serde_json::from_value(accepted(bytes)?).map_err(|_| Error::Invalid)?;
    if reply.protocol != PROTOCOL {
        return Err(Error::Invalid);
    }
    Ok(reply.home)
}

/// Acknowledgement means stop was accepted, not that the process has exited.
pub fn shutdown(root: &Path) -> Result<()> {
    let identity = identify(root)?;
    if !accepted(&local::request(
        root,
        &control(Some(&identity), Intent::Shutdown {}),
    )?)?
    .is_null()
    {
        return Err(Error::Invalid);
    }
    Ok(())
}
