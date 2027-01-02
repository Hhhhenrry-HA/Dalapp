//! The host's saved service connections: address, protocol, credential and
//! proxy for one registered service revision. One file per service under the
//! private data root, never in the home database or a log. Windows wraps each
//! file with the user's DPAPI key, like `owner.key`; Linux keeps it 0600 in
//! the 0700 root, like `owner.key`. The home's registration stays the
//! authority: a file only takes effect for the exact revision it was saved for.
use crate::vault::Vault;
use dalapp_kernel::{Credential, Home, Result, chat::Service};
use dalapp_resident::{Connection, Http, Ports, Saved, Setting};
use std::{path::Path, sync::Arc};

#[cfg(target_os = "linux")]
pub(crate) mod linux;
#[cfg(windows)]
pub(crate) mod windows;
#[cfg(target_os = "linux")]
pub(crate) use linux as platform;
#[cfg(windows)]
pub(crate) use windows as platform;

const STORE: Vault = Vault {
    directory: "connections",
    limit: 64 << 10,
};

fn load(root: &Path, service: &str, revision: i64) -> Saved {
    match STORE.load(root, service, revision) {
        Ok(Some(c)) => Saved::Found(c),
        Ok(None) => Saved::Absent,
        Err(_) => Saved::Unreadable,
    }
}

fn slots(services: &[Service]) -> impl Iterator<Item = (&str, i64)> {
    services.iter().map(|s| (s.id.as_str(), s.revision))
}

fn retain(root: &Path, services: &[Service]) -> Result<()> {
    STORE.retain(root, slots(services))
}

#[cfg(windows)]
pub(crate) fn publish(
    root: &Path,
    host: &dalapp_resident::Resident,
    setting: Setting,
) -> Result<Result<()>> {
    host.save_service_committed(setting, crate::http::platform(), |c| {
        STORE.stage(root, &c.service, c.revision, c)
    })
}

#[cfg(windows)]
pub(crate) fn cleanup(root: &Path, host: &dalapp_resident::Resident) -> Result<()> {
    let dalapp_resident::Response::Ok(catalog) = host.accept(dalapp_resident::Envelope {
        home: Some(host.identity().into()),
        protocol: dalapp_resident::PROTOCOL,
        intent: dalapp_resident::Intent::ProviderCatalog {},
    }) else {
        return Err(dalapp_kernel::Error::Storage);
    };
    let current = catalog["services"]
        .as_array()
        .ok_or(dalapp_kernel::Error::Content)?
        .iter()
        .map(|s| Some((s["id"].as_str()?, s["revision"].as_i64()?)))
        .collect::<Option<Vec<_>>>()
        .ok_or(dalapp_kernel::Error::Content)?;
    STORE.retain(root, current.into_iter())
}

pub fn configure(root: &Path, home: &Home, owner: &Credential, setting: Setting) -> Result<()> {
    configure_committed(root, home, owner, setting)?;
    cleanup_stopped(root, home, owner)
}

pub fn cleanup_stopped(root: &Path, home: &Home, owner: &Credential) -> Result<()> {
    retain(root, &home.services(owner)?)
}

pub fn configure_committed(
    root: &Path,
    home: &Home,
    owner: &Credential,
    setting: Setting,
) -> Result<()> {
    cleanup_stopped(root, home, owner)?;
    dalapp_resident::configure(
        home,
        owner,
        setting,
        |id, rev| Ok(load(root, id, rev)),
        |c: &Connection| STORE.stage(root, &c.service, c.revision, c),
    )
}

/// A metadata-only registration must not activate a credential left over
/// from a previous, interrupted attempt to publish this revision.
pub fn register(root: &Path, home: &Home, owner: &Credential, service: &Service) -> Result<()> {
    retain(root, &home.services(owner)?)?;
    home.register_service(owner, service)?;
    retain(root, &home.services(owner)?)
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
    cleanup_stopped(root, home, owner)
}

/// Every start: install only the active slot of each registered service.
pub fn assemble(
    root: &Path,
    home: &Home,
    owner: &Credential,
    ports: &mut Ports,
    http: &Arc<dyn Http>,
) -> Result<()> {
    let services = home.services(owner)?;
    STORE.recover(root, slots(&services))?;
    for service in &services {
        ports.install(
            std::slice::from_ref(service),
            |id| Ok(load(root, id, service.revision)),
            http,
        )?;
    }
    Ok(())
}
