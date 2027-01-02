//! Owner-only VPS management. Never exposed to an assistant or a shell grant.
use super::owner::{HostAction, HostCall};
use super::{
    Account, Pipe, Settings, field, local, local_permission, protocol::DeviceRoute, save, ssh,
};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::management::Method;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::fmt::Write;

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Grant {
    pub(super) secret: String,
    pub(super) home: String,
    #[serde(default)]
    pub(super) book: super::peers::Book,
}

impl Grant {
    pub(super) fn issue(home: &str) -> Result<Self> {
        let key = Credential::issue()?;
        let mut secret = String::with_capacity(64);
        for byte in key.key_bytes() {
            write!(secret, "{byte:02x}").expect("writing into String");
        }
        Ok(Self {
            secret,
            home: home.to_owned(),
            book: Default::default(),
        })
    }
}

pub(super) fn persist(s: &mut Settings<'_, '_, '_>, account: &Account) -> Result<()> {
    let id = account.id();
    let previous = s.accounts.insert(id.clone(), account.clone());
    if let Err(error) = local(s.handle, s.home, |_| {
        save(s.env, s.vault, &s.key, &s.accounts)
    }) {
        // The settings object can be saved again by a separate part of sync.
        // Do not let it publish a ledger transition that did not reach storage.
        if let Some(old) = previous {
            s.accounts.insert(id, old);
        } else {
            s.accounts.remove(&id);
        }
        return Err(error);
    }
    if let Some(old) = previous {
        super::peers::letters::retire(s, &old, account.management.as_ref())?;
    }
    Ok(())
}

fn exchange(
    s: &mut Settings<'_, '_, '_>,
    account: &Account,
    body: &Value,
    cancel: &dyn Fn() -> bool,
    read: bool,
) -> Result<Value> {
    ssh::deliver(
        &mut None,
        || Pipe::manager(s, account, cancel),
        body,
        dalapp_resident::management::owner_frame_limit(),
        cancel,
    )
    .finish(read)
}

pub(super) fn request(
    s: &mut Settings<'_, '_, '_>,
    route: DeviceRoute,
    input: HostAction,
    lan: bool,
    manifest: Option<&str>,
) -> Result<Value> {
    let mut account = s
        .account(&route.account, route.pin.as_deref().ok_or(Error::Stale)?)?
        .clone();
    if !lan && let Some(permission) = local_permission(&account.host) {
        return Ok(permission);
    }
    let previewed = route.seen.is_some();
    let seen = route.seen.unwrap_or_default();
    let home = seen.home.as_str();
    let HostCall {
        method,
        data,
        read,
        refresh_friends,
        tools,
    } = input.prepare(home)?;
    if matches!(method, Method::Install | Method::Upgrade)
        && manifest.ok_or(Error::Invalid)?.is_empty()
    {
        return Ok(json!({"status":"error","code":"PACKAGE"}));
    }
    if method == Method::Authorize || (method == Method::Install && home.is_empty()) {
        // Retain proof before sending: a lost acknowledgement is resolved by inspect.
        if !previewed
            || seen.authorized
            || account
                .management
                .as_ref()
                .is_some_and(|g| !g.home.is_empty())
        {
            // Never replace a paired mailbox from an old installation preview.
            return Err(Error::Stale);
        }
        // Until this exact secret is acknowledged it is only a recovery
        // proof. A pending attempt must not appear as a confirmed pairing.
        if account.management.is_none() {
            account.management = Some(Grant::issue("")?);
        }
        persist(s, &account)?;
    } else if !matches!(method, Method::Inspect | Method::ProtectLocal)
        && !account
            .management
            .as_ref()
            .is_some_and(|g| g.home == home && !home.is_empty())
    {
        return Err(Error::Denied);
    }
    let mut frame = seen.request(
        method,
        account.management.as_ref().map(|g| g.secret.clone()),
        data,
    );
    frame.manifest = manifest.map(str::to_owned);
    let body = serde_json::to_value(frame).map_err(|_| Error::Invalid)?;
    let network = s.devices.0.network.clone();
    let epoch = network.route_epoch().map_err(|_| Error::Denied)?;
    let vm = s.env.get_java_vm().map_err(|_| Error::Storage)?;
    let vault = s.vault;
    let cancel = || network.route_epoch().ok() != Some(epoch) || super::interrupted(&vm, vault);
    let mut waits = ssh::BACKOFF.into_iter();
    let mut reply = loop {
        let result = exchange(s, &account, &body, &cancel, read);
        let disconnected = match &result {
            Ok(value) => value["status"] == "connection",
            Err(Error::Io(_) | Error::Unconfirmed) => true,
            _ => false,
        };
        if read
            && disconnected
            && let Some(delay) = waits.next()
        {
            ssh::pause(delay, &cancel)?;
            continue;
        }
        match result {
            Ok(value) => break value,
            Err(_) if read && disconnected => return Ok(json!({"status":"connection"})),
            Err(e) => return Err(e),
        }
    };
    if reply["status"] == "ok" {
        if let Some(list) = tools {
            list.project(&mut reply["value"])?;
        }
        match method {
            Method::Request if refresh_friends => {
                let grant = account.management.as_mut().ok_or(Error::Denied)?;
                grant.book.refresh_friends = true;
                persist(s, &account)?;
            }
            Method::Uninstall | Method::Revoke => {
                account.management = None;
                persist(s, &account)?;
            }
            Method::Inspect | Method::Install | Method::Authorize => {
                let value = &mut reply["value"];
                // A preview of an empty account or a different installation
                // cannot establish that this phone's original access was revoked.
                let observed = field(value, "home")?;
                let authorized = value["authorized"].as_bool().ok_or(Error::Content)?;
                if let Some(grant) = account.management.as_mut() {
                    if !grant.home.is_empty() && observed != grant.home {
                        return Ok(json!({"status":"error","code":"IDENTITY"}));
                    }
                    if authorized {
                        if observed.is_empty()
                            || (!home.is_empty() && home != observed)
                            || value["linked"] != true
                            || !value["generation"]
                                .as_str()
                                .is_some_and(|id| !id.is_empty())
                        {
                            return Err(Error::Content);
                        }
                        if grant.home.is_empty() {
                            grant.home = observed.to_owned();
                            persist(s, &account)?;
                        }
                    } else if method == Method::Inspect && !grant.home.is_empty() {
                        // Only the same verified host can confirm revocation or
                        // transfer. An incomplete reply cannot erase local data.
                        match (value["linked"].as_bool(), value.get("generation")) {
                            (Some(false), Some(Value::Null)) => {}
                            (Some(true), Some(Value::String(id))) if !id.is_empty() => {}
                            _ => return Err(Error::Content),
                        }
                        account.management = None;
                        persist(s, &account)?;
                    }
                } else if authorized {
                    return Err(Error::Denied);
                }
                if method == Method::Inspect {
                    let pin = manifest.ok_or(Error::Invalid)?;
                    let snapshot: dalapp_resident::management::Snapshot =
                        serde_json::from_value(value.take()).map_err(|_| Error::Content)?;
                    if let Some(expected) = route.paired {
                        if !snapshot.authorized || snapshot.home != expected {
                            return Ok(json!({"status":"error","code":"AUTH"}));
                        }
                        if !snapshot.active {
                            return Ok(json!({"status":"error","code":"INACTIVE"}));
                        }
                    }
                    *value = json!(super::owner::HostPanel::linux(snapshot, pin));
                }
            }
            _ => {}
        }
    }
    Ok(reply)
}
