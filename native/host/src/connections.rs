//! The host's saved service connections: address, protocol, credential and
//! proxy for one registered service revision. One file per service under the
//! private data root, never in the home database or a log. Windows wraps each
//! file with the user's DPAPI key, like `owner.key`; Linux keeps it 0600 in
//! the 0700 root, like `owner.key`. The home's registration stays the
//! authority: a file only takes effect for the exact revision it was saved for.
use dalapp_kernel::{Credential, Error, Home, Result, chat::Service};
use dalapp_resident::{Connection, Http, Ports, Saved, Setting};
use sha2::{Digest, Sha256};
use std::{
    fmt::Write as _,
    fs,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    sync::Arc,
};

#[cfg(target_os = "linux")]
pub(crate) mod linux;
#[cfg(windows)]
pub(crate) mod windows;
#[cfg(target_os = "linux")]
pub(crate) use linux as platform;
#[cfg(windows)]
pub(crate) use windows as platform;

const DIRECTORY: &str = "connections";
const LIMIT: u64 = 64 << 10;

fn directory(root: &Path) -> PathBuf {
    root.join(DIRECTORY)
}

fn file(root: &Path, service: &str) -> PathBuf {
    let digest = Sha256::digest(service.as_bytes());
    let mut name = String::with_capacity(64);
    for byte in digest {
        let _ = write!(name, "{byte:02x}");
    }
    directory(root).join(name)
}

fn load(root: &Path, service: &str) -> Result<Saved> {
    let mut bytes = Vec::new();
    match fs::File::open(file(root, service)) {
        Ok(f) => f.take(LIMIT + 1).read_to_end(&mut bytes)?,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(Saved::Absent),
        Err(e) => return Err(e.into()),
    };
    if bytes.len() as u64 > LIMIT {
        return Ok(Saved::Unreadable);
    }
    let Ok(clear) = platform::unprotect(&mut bytes) else {
        return Ok(Saved::Unreadable);
    };
    Ok(match serde_json::from_slice::<Connection>(&clear) {
        Ok(c) => Saved::Found(c),
        Err(_) => Saved::Unreadable,
    })
}

fn save(root: &Path, connection: &Connection) -> Result<()> {
    let dir = directory(root);
    platform::create_dir(&dir)?;
    let mut clear = serde_json::to_vec(connection).map_err(|_| Error::Invalid)?;
    let sealed = platform::protect(&mut clear);
    clear.fill(0);
    let sealed = sealed?;
    let target = file(root, &connection.service);
    let staging = target.with_extension("new");
    {
        let mut out = platform::create_file(&staging)?;
        out.write_all(&sealed)?;
        out.sync_all()?;
    }
    fs::rename(&staging, &target)?;
    Ok(())
}

fn forget(root: &Path, service: &str) -> Result<()> {
    match fs::remove_file(file(root, service)) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e.into()),
        _ => Ok(()),
    }
}

/// Add or change a service. Registration first: a refused revision changes
/// nothing. The connection is replaced only after the home accepted it.
pub fn configure(root: &Path, home: &Home, owner: &Credential, setting: Setting) -> Result<()> {
    if let Some(connection) = dalapp_resident::configure(home, owner, setting, |id| load(root, id))?
    {
        save(root, &connection)?;
    }
    Ok(())
}

/// Delete a service. Retiring it in the home clears every selection of it, so
/// no new request can use it; the saved credential is erased afterwards.
pub fn remove(
    root: &Path,
    home: &Home,
    owner: &Credential,
    service: &str,
    revision: i64,
) -> Result<()> {
    home.retire_service(owner, service, revision)?;
    forget(root, service)
}

/// Every start: install saved connections for their registered revisions.
pub fn assemble(
    root: &Path,
    home: &Home,
    owner: &Credential,
    ports: &mut Ports,
    http: &Arc<dyn Http>,
) -> Result<()> {
    let services = home.services(owner)?;
    ports.install(&services, |id| load(root, id), http)?;
    prune(root, &services)
}

/// A retired service's credential does not outlive an interrupted removal.
fn prune(root: &Path, services: &[Service]) -> Result<()> {
    let entries = match fs::read_dir(directory(root)) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e.into()),
    };
    let keep: Vec<_> = services.iter().map(|s| file(root, &s.id)).collect();
    for entry in entries {
        let path = entry?.path();
        if !keep.contains(&path) {
            fs::remove_file(&path)?;
        }
    }
    Ok(())
}
