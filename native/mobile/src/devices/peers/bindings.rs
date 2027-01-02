//! Publish only individually confirmed services. Never return bindings
//! to Compose, a member login, or the synchronization ledger.
use super::contract::{BindingSource, BindingState, PublishedBinding};
use super::*;
use owner::{BindingProblem, BindingProgress, HostFailure};
use crate::assembly::{enabled, load_bytes, slot_key};
use dalapp_kernel::{Target, resources::Kind};
use dalapp_resident::{
    Connection, ServiceCatalog, ServiceEntry, Setting, ToolBinding,
    management::settings::{
        BindingCall, BindingIssue, BindingReceipt, BindingResult, ResourceRemoval, ResourceSetting, ResourceSpec,
        ServiceRevision,
    },
};
use jni::objects::{JByteArray, JValue};

// The model revision is chosen by the publisher. Only the receiving home can
// issue a tool's id and revision, so they cannot be part of the pending edit.
#[derive(Clone, Serialize, Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum Publication {
    Model(PublishedBinding),
    Tool {
        source: BindingSource,
        target: Target,
    },
}

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct PendingBinding {
    id: String,
    key: String,
    item: Option<Publication>,
}

fn sources(link: &mut Link<'_, '_, '_, '_>) -> Flow<BTreeMap<String, BindingSource>> {
    let catalog: ServiceCatalog = decode(&link.forward(false, Intent::ProviderCatalog {})?)?;
    let mut list = BTreeMap::new();
    for row in catalog.services {
        list.insert(
            format!("model:{}", row.id),
            BindingSource {
                name: row.id,
                revision: row.revision,
                model: true,
                id: None,
                kind: None,
            },
        );
    }
    let s = &link.settings;
    for item in super::super::local(s.handle, s.home, |r| r.service_items())? {
        if item.owner.is_some()
            || !enabled(&item)
            || super::super::managed(&item)
            || !matches!(
                item.kind,
                Kind::Web | Kind::Retrieval | Kind::Mcp | Kind::Image | Kind::Audio | Kind::Video
            )
        {
            continue;
        }
        list.insert(
            format!("tool:{}", item.id),
            BindingSource {
                name: item.name,
                id: Some(item.id),
                revision: item.revision,
                kind: Some(item.kind),
                model: false,
            },
        );
    }
    Ok(list)
}

fn model(s: &mut Settings<'_, '_, '_>, key: &str) -> Result<Connection> {
    let result = s.env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let slot = env.byte_array_from_slice(key.as_bytes())?;
        let value = env
            .call_method(s.vault, "modelSlot", "([B)[B", &[JValue::Object(&slot)])?
            .l()?;
        env.convert_byte_array(JByteArray::from(value))
    });
    if s.env.exception_check().unwrap_or(true) {
        let _ = s.env.exception_clear();
        return Err(Error::Storage);
    }
    serde_json::from_slice(&result.map_err(|_| Error::Storage)?).map_err(|_| Error::Storage)
}

fn publish(
    link: &mut Link<'_, '_, '_, '_>,
    key: &str,
    src: &BindingSource,
    target: Option<Target>,
    old: Option<&PublishedBinding>,
) -> Flow<()> {
    let revision = src.revision;
    let name = &src.name;
    if src.model {
        let query = || Intent::ServiceDefinition {
            service: name.clone(),
        };
        let local: ServiceEntry = decode(&link.forward(false, query())?)?;
        let remote: ServiceEntry = decode(&link.forward(true, query())?)?;
        if local.revision != revision
            || match old {
                None => remote.definition.is_some(),
                Some(prior) => remote.revision != prior.revision || remote.definition.is_none(),
            }
        {
            return Err(issue("CONFIG_CHANGED"));
        }
        let connection = model(link.settings, &slot_key(name, revision))?;
        if connection.revision != revision || connection.service != *name {
            return Err(Error::Stale.into());
        }
        let next = remote.revision.checked_add(1).ok_or(Error::Invalid)?;
        let setting = Setting {
            home: String::new(),
            service: connection.service,
            revision: next,
            models: local
                .definition
                .ok_or_else(|| issue("CONFIG_CHANGED"))?
                .models,
            protocol: connection.protocol,
            address: connection.address,
            credential: connection.credential,
            proxy: connection.proxy,
            auth: connection.auth,
        };
        let item = Publication::Model(PublishedBinding {
            source: src.clone(),
            target,
            revision: next,
            service: Some(name.clone()),
            id: None,
        });
        commit(link, key, Some(item), Edit::ConfigureService(setting))
    } else {
        let target = target
            .filter(|t| t.home == link.grant().home)
            .ok_or(Error::Denied)?;
        let s = &mut link.settings;
        let id = src.id.as_deref().ok_or(Error::Invalid)?;
        let bytes = load_bytes(s.env, s.vault, &slot_key(id, revision))?.ok_or(Error::Missing)?;
        let binding: ToolBinding = serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
        if Some(binding.kind) != src.kind || binding.id != id || binding.revision != revision {
            return Err(Error::Stale.into());
        }
        let data = ResourceSetting::private(
            target.clone(),
            old.and_then(|p| p.id.clone()),
            old.map(|p| p.revision),
            binding.kind,
            name.clone(),
            ResourceSpec::Tool(binding.config),
        );
        let item = Publication::Tool {
            source: src.clone(),
            target,
        };
        commit(link, key, Some(item), Edit::ConfigureResource(data))
    }
}

fn withdraw(link: &mut Link<'_, '_, '_, '_>, key: &str, item: &PublishedBinding) -> Flow<()> {
    let edit = if item.source.model {
        Edit::RemoveService(ServiceRevision {
            home: String::new(),
            service: item.service.clone().ok_or(Error::Content)?,
            revision: item.revision,
        })
    } else {
        Edit::RemoveResource(ResourceRemoval {
            home: String::new(),
            id: item.id.clone().ok_or(Error::Content)?,
            revision: item.revision,
        })
    };
    commit(link, key, None, edit)
}

pub(super) fn refresh(link: &mut Link<'_, '_, '_, '_>, changed: &mut usize) -> Flow<()> {
    recover(link)?;
    let saved = link.book().sync.services.clone();
    if saved.is_empty() {
        return Ok(());
    }
    let active = sources(link)?;
    for (key, old) in saved {
        match active.get(&key) {
            Some(src) if old.source == *src => continue,
            Some(src) => publish(link, &key, src, old.target.clone(), Some(&old))?,
            None => withdraw(link, &key, &old)?,
        }
        *changed += 1;
    }
    Ok(())
}

/// The server's model choices, plus the phone's services that could be
/// published for them.
#[derive(Serialize)]
pub(crate) struct PublishChoices {
    pub view: dalapp_resident::ModelChoices,
    pub sources: BTreeMap<String, BindingSource>,
    /// Why the phone's own services could not be listed; existing choices
    /// stay usable.
    pub failure: Option<HostFailure>,
}

// Existing models are usable even when the phone's service store needs attention.
pub(super) fn model_choices(
    link: &mut Link<'_, '_, '_, '_>,
    target: dalapp_kernel::Target,
) -> Flow {
    if target.home != link.grant().home {
        return Err(Error::Denied.into());
    }
    // Receipt lookup must not depend on the model runtime being available
    // after a service restart. Preserve the more specific binding failure.
    let recovery = recover(link);
    let view: dalapp_resident::ModelChoices = match link.forward(true, Intent::Models { target }) {
        Ok(value) => decode(&value)?,
        Err(fault) => return Err(recovery.err().unwrap_or(fault)),
    };
    let taken: std::collections::BTreeSet<_> = view
        .available
        .iter()
        .map(|entry| entry.id.as_str())
        .chain(view.faults.iter().map(|entry| entry.service.as_str()))
        .collect();
    let candidates = recovery.and_then(|_| sources(link));
    match candidates {
        Ok(mut models) => {
            let published = &link.book().sync.services;
            models.retain(|key, source| {
                source.model
                    && !published.contains_key(key)
                    && !taken.contains(source.name.as_str())
            });
            Ok(json!(PublishChoices {
                view,
                sources: models,
                failure: None,
            }))
        }
        Err(fault) => Ok(json!(PublishChoices {
            view,
            sources: BTreeMap::new(),
            failure: Some(fault.into_failure()),
        })),
    }
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, op: PeerOperation) -> Flow {
    recover(link)?;
    let saved = link.book().sync.services.clone();
    match op {
        PeerOperation::Sources => {
            let mut available = sources(link)?;
            available.retain(|key, _| !saved.contains_key(key));
            return Ok(json!(BindingState {
                published: saved,
                available
            }));
        }
        PeerOperation::Withdraw { key, seen } => {
            let old = saved
                .get(&key)
                .filter(|v| **v == seen)
                .ok_or(Error::Stale)?;
            withdraw(link, &key, old)?;
        }
        PeerOperation::Publish { key, seen, target } => {
            let active = sources(link)?;
            let src = active
                .get(&key)
                .filter(|v| **v == seen)
                .ok_or(Error::Stale)?;
            if saved.contains_key(&key) {
                return Err(Error::Conflict.into());
            }
            publish(link, &key, src, target, None)?;
        }
        _ => return Err(Error::Invalid.into()),
    }
    Ok(Value::Null)
}

enum Edit {
    ConfigureService(Setting),
    ConfigureResource(ResourceSetting),
    RemoveService(ServiceRevision),
    RemoveResource(ResourceRemoval),
}

impl Edit {
    fn request(self, id: &str) -> Result<Value> {
        let (method, input) = match self {
            Self::ConfigureService(v) => (Method::ConfigureService, serde_json::to_value(v)),
            Self::ConfigureResource(v) => (Method::ConfigureResource, serde_json::to_value(v)),
            Self::RemoveService(v) => (Method::RemoveService, serde_json::to_value(v)),
            Self::RemoveResource(v) => (Method::RemoveResource, serde_json::to_value(v)),
        };
        serde_json::to_value(BindingCall {
            id: id.to_owned(),
            method: Some(method),
            input: input.map_err(|_| Error::Invalid)?,
        })
        .map_err(|_| Error::Invalid)
    }
}

fn commit(
    link: &mut Link<'_, '_, '_, '_>,
    key: &str,
    item: Option<Publication>,
    edit: Edit,
) -> Flow<()> {
    let pending = PendingBinding {
        id: id()?,
        key: key.to_owned(),
        item,
    };
    let call = edit.request(&pending.id)?;
    save_ledger(link, |ledger| ledger.pending = Some(pending.clone()))
        .map_err(|fault| problem(fault, &pending.id, BindingProgress::NotSent))?;
    match link.route(Method::Binding, call, false) {
        Ok(reply) => finish(link, pending, reply),
        Err(fault) if fault.unsent => {
            // Only the transport can say the original write never started.
            // A failed *lookup* has no such authority.
            Err(declined(link, &pending.id, fault, BindingProgress::NotSent, Vec::new()))
        }
        Err(fault) => {
            // Neither an error code nor a lost connection proves the edit's
            // outcome. Only the authenticated receipt can confirm it.
            if matches!(fault.code(), "unconfirmed" | "UNCONFIRMED" | "connection") && !(link.cancel)() {
                return recover(link);
            }
            Err(problem(fault, &pending.id, BindingProgress::Pending))
        }
    }
}

fn problem(fault: Fault, operation: &str, progress: BindingProgress) -> Fault {
    details(fault, operation, progress, Vec::new(), None)
}

fn details(mut fault: Fault, operation: &str, progress: BindingProgress, issues: Vec<BindingIssue>, clear_error: Option<String>) -> Fault {
    fault.binding = Some(BindingProblem { operation: operation.to_owned(), progress, issues, clear_error });
    fault
}

fn declined(link: &mut Link<'_, '_, '_, '_>, operation: &str, fault: Fault, progress: BindingProgress, issues: Vec<BindingIssue>) -> Fault {
    let clear_error = save_ledger(link, |ledger| ledger.pending = None)
        .err().map(|local| local.code().to_owned());
    details(fault, operation, progress, issues, clear_error)
}

// An unrelated profile merge can persist this same book later in the request.
// It must not publish an in-memory transition that failed to reach the vault.
fn save_ledger(
    link: &mut Link<'_, '_, '_, '_>,
    update: impl FnOnce(&mut sync::Ledger),
) -> Flow<()> {
    let before = link.book().sync.clone();
    update(&mut link.book().sync);
    if let Err(fault) = link.save() {
        link.book().sync = before;
        return Err(fault);
    }
    Ok(())
}

fn recover(link: &mut Link<'_, '_, '_, '_>) -> Flow<()> {
    let Some(pending) = link.book().sync.pending.clone() else { return Ok(()) };
    let call = BindingCall {
        id: pending.id.clone(),
        method: None,
        input: Value::Null,
    };
    let reply = link.route(Method::Binding, json!(call), true)
        .map_err(|fault| problem(fault, &pending.id, BindingProgress::Pending))?;
    finish(link, pending, reply)
}

fn finish(
    link: &mut Link<'_, '_, '_, '_>,
    pending: PendingBinding,
    reply: Value,
) -> Flow<()> {
    let unresolved = |code| problem(issue(code), &pending.id, BindingProgress::Pending);
    // A null *lookup* means no matching receipt. Only {id, result:null}
    // is a confirmation, and only for a method which returns no object.
    if reply.is_null() {
        return Err(unresolved("BINDING_MISSING"));
    }
    let receipt: BindingReceipt = decode(&reply).map_err(|_| unresolved("BINDING_RECEIPT"))?;
    if receipt.id() != pending.id {
        return Err(unresolved("BINDING_RECEIPT"));
    }
    let (result, issues) = match receipt {
        BindingReceipt::Pending { .. } => return Err(unresolved("BINDING_PENDING")),
        BindingReceipt::Rejected { error, issues, .. } => {
            return Err(declined(link, &pending.id, issue(&error), BindingProgress::Rejected, issues));
        }
        BindingReceipt::Applied { result, issues, .. } => (result, issues),
    };
    // Do not collapse the host's durable response. Project it only here,
    // after matching the operation, and keep the phone ledger free of secrets.
    let desktop = matches!(&link.destination, Destination::Desktop(_));
    let published = match (pending.item, result) {
        (None, BindingResult::Done(())) => None,
        (Some(Publication::Model(item)), BindingResult::Done(())) if desktop => Some(item),
        (Some(Publication::Model(item)), BindingResult::Service(service))
            if !desktop && service.home == link.grant().home
                && item.service.as_deref() == Some(service.service.as_str())
                && item.revision == service.revision =>
        {
            Some(item)
        }
        (Some(Publication::Tool { source, target }), result) => {
            let (id, revision) = match result {
                BindingResult::Registered(item) if !desktop
                    && item.owner.as_deref() == Some(target.assistant.as_str())
                    && Some(item.kind) == source.kind => (item.id, item.revision),
                BindingResult::Resource(item) if desktop => (item.id, item.revision),
                _ => return Err(unresolved("BINDING_RECEIPT")),
            };
            let matches_revision = match link.book().sync.services.get(&pending.key) {
                Some(old) => old.id.as_deref() == Some(id.as_str())
                    && old.revision.checked_add(1) == Some(revision),
                None => !id.is_empty() && revision == 1,
            };
            if !matches_revision || target.home != link.grant().home {
                return Err(unresolved("BINDING_RECEIPT"));
            }
            Some(PublishedBinding {
                source,
                target: Some(target),
                id: Some(id),
                revision,
                service: None,
            })
        }
        _ => return Err(unresolved("BINDING_RECEIPT")),
    };
    if let Err(fault) = save_ledger(link, |ledger| {
        if let Some(item) = published {
            ledger.services.insert(pending.key, item);
        } else {
            ledger.services.remove(&pending.key);
        }
        ledger.pending = None;
    }) {
        return Err(details(fault, &pending.id, BindingProgress::SaveReceipt, issues, None));
    }
    // Even a failed reload or cleanup does not undo the committed edit. Move
    // the ledger forward before reporting all outstanding work to the owner.
    if let Some(first) = issues.first() {
        let fault = issue(first.code.as_deref().unwrap_or("UNCONFIRMED"));
        return Err(details(fault, &pending.id, BindingProgress::Applied, issues, None));
    }
    Ok(())
}
