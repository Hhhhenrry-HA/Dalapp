//! A member has one pinned assistant and just the operations of that grant.
//! No guest-supplied command, target or raw intent reaches the owner API.
mod keys;
use super::*;
use dalapp_kernel::Target;
use dalapp_resident::{
    Intent,
    management::{
        AssignmentRequest, AssignmentStatus, MemberAccess, MemberPage, MemberRequest, Method,
        Snapshot,
    },
};
pub(super) use keys::{has_relay, relay};
use std::collections::BTreeMap;

const REGISTRY: &str = "members.json";
#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Member {
    hash: String,
    enabled: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    key: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    name: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    target: Option<Target>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    generation: Option<String>,
    #[serde(default)]
    send: bool,
    #[serde(default)]
    assignment: bool,
    #[serde(default)]
    receipts: BTreeMap<String, String>,
}
type Entries = BTreeMap<String, Member>;
fn registry(user: &Account) -> Result<Entries> {
    let path = user.base.join(REGISTRY);
    if !exists(&path)? {
        return Ok(Entries::default());
    }
    let entries: Entries = serde_json::from_slice(&read(&path, LIMIT, &[0o600])?)?;
    for (id, member) in &entries {
        require(hex(id, 32) && hex(&member.hash, 64), "MEMBER")?;
        if let Some(key) = &member.key {
            require(
                keys::fingerprint(key)? == member.hash
                    && member.target.is_some()
                    && member.name.is_some()
                    && member.generation.as_deref().is_some_and(|s| hex(s, 32))
                    && member
                        .receipts
                        .iter()
                        .all(|(k, v)| hex(k, 32) && hex(v, 64)),
                "MEMBER",
            )?;
        } else {
            require(!member.enabled, "MEMBER")?;
        }
    }
    Ok(entries)
}
fn save(user: &Account, entries: &Entries) -> Result<()> {
    let raw = encode(entries)?;
    require(raw.len() <= LIMIT, "MEMBER_LIMIT")?;
    write_atomic(&user.base, REGISTRY, &raw)
}
fn request(user: &Account, view: &Snapshot, intent: &Intent) -> Result<Value> {
    phone::run_host(user, view, Method::Request, serde_json::to_value(intent)?)
}
/// The revisions a new commission must have been composed against.
#[derive(Deserialize)]
struct Composed {
    revision: i64,
    policy: i64,
}
impl Member {
    fn pinned(&self) -> Result<Target> {
        self.target
            .clone()
            .ok_or_else(|| Failure::new("member", "MEMBER_REVOKED"))
    }
}
fn status(
    user: &Account,
    view: &Snapshot,
    member: &Member,
    request_id: &str,
    revoke: bool,
) -> Result<AssignmentStatus> {
    let intent = Intent::CommissionState {
        target: member.pinned()?,
        request: request_id.into(),
        revoke,
    };
    // Only a verified lookup with no matching commission means missing.
    // Missing targets, revoked grants and failed reads must stay errors.
    let found: Option<dalapp_resident::CommissionView> =
        serde_json::from_value(request(user, view, &intent)?)?;
    Ok(found.map_or(AssignmentStatus::Missing, AssignmentStatus::Commission))
}

fn revoke(user: &Account, entries: &mut Entries, ids: &[String]) -> Result<()> {
    // Deny established channels first. Keep the key and receipts on disk until
    // cancellation and the SSH key edit are both confirmed.
    for id in ids {
        let member = entries
            .get_mut(id)
            .filter(|v| v.key.is_some())
            .ok_or_else(|| Failure::new("member", "CHANGED"))?;
        member.enabled = false;
    }
    save(user, entries)?;
    for id in ids {
        let member = &entries[id];
        if member.assignment && !member.receipts.is_empty() {
            let view = phone::inspect(user, None, false)?;
            for receipt in member.receipts.keys() {
                let result = status(user, &view, member, &format!("link:{id}:{receipt}"), true)?;
                require(!result.active(), "STOPPING")?;
            }
        }
    }
    keys::update(user, entries, ids, None)?;
    for id in ids {
        if let Some(member) = entries.get_mut(id) {
            member.key = None;
            member.name = None;
            member.target = None;
            member.generation = None;
            member.send = false;
            member.assignment = false;
            member.receipts.clear();
        }
    }
    save(user, entries)
}
fn current(entries: &Entries) -> Vec<String> {
    entries
        .iter()
        .filter(|(_, m)| m.key.is_some())
        .map(|(id, _)| id.clone())
        .collect()
}
pub(super) fn clear(user: &Account) -> Result<()> {
    let mut entries = registry(user)?;
    let ids = current(&entries);
    if !ids.is_empty() {
        revoke(user, &mut entries, &ids)?;
    }
    Ok(())
}
pub(super) fn refresh(user: &Account, token: &str) -> Result<()> {
    let entries = registry(user)?;
    keys::update(user, &entries, &current(&entries), Some(token))
}
/// What a family member can currently do on this server.
#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub enum FamilyAccess {
    /// The grant no longer matches this login and should be withdrawn.
    Cleanup,
    /// The member may only hand jobs to one assistant.
    Assignment,
    Send,
    Read,
}

/// One accepted family member as the owner's phone lists them.
#[derive(Serialize)]
pub struct FamilyMember {
    pub id: String,
    pub name: Option<String>,
    pub target: Option<Target>,
    pub access: FamilyAccess,
}

pub(super) fn manage(user: &Account, view: &Snapshot, data: &Value) -> Result<Value> {
    let mut entries = registry(user)?;
    let op = field(data, "op")?;
    let token = view
        .slot
        .as_deref()
        .ok_or_else(|| Failure::new("member", "INACTIVE"))?;
    if op == "list" {
        let granted = keys::present(user, token, &entries)?;
        let rows: Vec<_> = entries
            .iter()
            .filter(|(_, m)| m.key.is_some())
            .map(|(id, m)| FamilyMember {
                id: id.clone(),
                name: m.name.clone(),
                target: m.target.clone(),
                access: if !(m.enabled
                    && m.generation == view.generation
                    && granted.contains(id)
                    && !user.isolated)
                {
                    FamilyAccess::Cleanup
                } else if m.assignment {
                    FamilyAccess::Assignment
                } else if m.send {
                    FamilyAccess::Send
                } else {
                    FamilyAccess::Read
                },
            })
            .collect();
        return Ok(json!(rows));
    }
    let id = field(data, "id")?;
    require(hex(id, 32), "MEMBER")?;
    if op == "remove" {
        revoke(user, &mut entries, &[id.to_owned()])?;
        return Ok(Value::Null);
    }
    require(!user.isolated, "MEMBER_LOGIN_REQUIRED")?;
    require(
        matches!(op, "accept" | "link") && !entries.contains_key(id),
        "MEMBER",
    )?;
    let key = field(data, "key")?;
    let hash = keys::fingerprint(key)?;
    require(!entries.values().any(|entry| entry.hash == hash), "MEMBER")?;
    let target: Target = serde_json::from_value(data["target"].clone())?;
    require(target.home == view.home, "CHANGED")?;
    let name = field(data, "name")?;
    require((1..=80).contains(&name.chars().count()), "MEMBER")?;
    let send = data["send"]
        .as_bool()
        .ok_or_else(|| Failure::new("member", "MEMBER"))?;
    request(
        user,
        view,
        &Intent::Profile {
            target: target.clone(),
        },
    )?;
    let member = Member {
        key: Some(key.into()),
        name: Some(name.into()),
        hash,
        enabled: false,
        target: Some(target),
        generation: view.generation.clone(),
        send,
        assignment: op == "link",
        receipts: BTreeMap::new(),
    };
    entries.insert(id.into(), member);
    save(user, &entries)?;
    keys::add(user, id, key, token)?;
    entries
        .get_mut(id)
        .ok_or_else(|| Failure::new("member", "CHANGED"))?
        .enabled = true;
    save(user, &entries)?;
    Ok(Value::Null)
}
fn assignment(
    user: &Account,
    view: &Snapshot,
    member: &Member,
    id: &str,
    req: AssignmentRequest,
) -> Result<Value> {
    let (request_id, instruction) = match req {
        AssignmentRequest::Submit { request, text, .. } => (request, Some(text)),
        AssignmentRequest::Status { request, .. } => (request, None),
        AssignmentRequest::Unknown => return Err(Failure::new("assignment", "AUTH")),
    };
    let receipt = request_id.as_str();
    require(hex(receipt, 32), "INPUT")?;
    let token = format!("link:{id}:{receipt}");
    if let Some(text) = instruction {
        require((1..=32000).contains(&text.len()), "INPUT")?;
        let hash = digest(text.as_bytes());
        if let Some(prior) = member.receipts.get(receipt) {
            require(prior == &hash, "CHANGED")?;
        } else {
            let mut entries = registry(user)?;
            entries
                .get_mut(id)
                .ok_or_else(|| Failure::new("member", "CHANGED"))?
                .receipts
                .insert(receipt.into(), hash);
            save(user, &entries)?;
            let target = member.pinned()?;
            let models = Intent::Models {
                target: target.clone(),
            };
            let composed: Composed = serde_json::from_value(request(user, view, &models)?)?;
            let commission = Intent::Commission {
                target,
                request: token.clone(),
                title: member
                    .name
                    .clone()
                    .ok_or_else(|| Failure::new("member", "MEMBER_REVOKED"))?,
                text,
                selection: composed.revision,
                policy: composed.policy,
            };
            request(user, view, &commission)?;
        }
    }
    Ok(serde_json::to_value(status(
        user, view, member, &token, false,
    )?)?)
}
pub(super) fn serve(args: &[OsString]) -> Result<Value> {
    crate::linux::prepare(false).map_err(|_| Failure::new("member", "USER"))?;
    let id = args
        .get(1)
        .and_then(|v| v.to_str())
        .filter(|id| hex(id, 32))
        .ok_or_else(|| Failure::new("member", "MEMBER"))?;
    require(args.len() == 2, "MEMBER")?;
    let (user, _) = Account::current(false, false)?;
    let req: Value = serde_json::from_slice(&phone::input(
        &mut io::stdin().lock(),
        dalapp_resident::management::MEMBER_FRAME_LIMIT,
    )?)?;
    let _lock = user.lock()?;
    let entries = registry(&user)?;
    let member = entries
        .get(id)
        .filter(|m| m.enabled)
        .ok_or_else(|| Failure::new("member", "MEMBER_REVOKED"))?;
    let view = phone::inspect(&user, None, false)?;
    require(
        view.generation == member.generation
            && view.linked
            && req["home"] == view.home
            && member.target.as_ref().is_some_and(|t| t.home == view.home),
        "MEMBER_REVOKED",
    )?;
    require(view.slot.is_some() && !view.pending, "INACTIVE")?;
    if member.assignment {
        return assignment(&user, &view, member, id, serde_json::from_value(req)?);
    }
    let target = member
        .target
        .clone()
        .ok_or_else(|| Failure::new("member", "MEMBER_REVOKED"))?;
    let receipt = |request: String| -> Result<String> {
        require(member.send, "AUTH")?;
        require(hex(&request, 32), "INPUT")?;
        Ok(format!("member:{id}:{request}"))
    };
    let intent = match serde_json::from_value::<MemberRequest>(req)? {
        MemberRequest::PeerDialog { after, .. } => {
            let query = Intent::PeerDialog {
                target: target.clone(),
                after,
                focus: None,
                owner_notes: false,
            };
            let page = serde_json::from_value(request(&user, &view, &query)?)?;
            return Ok(json!(MemberPage {
                page,
                access: MemberAccess {
                    target,
                    send: member.send
                }
            }));
        }
        MemberRequest::Send {
            target: selected,
            request,
            text,
            selection,
            policy,
            history,
            ..
        } => {
            require(selected == target, "AUTH")?;
            Intent::Send {
                request: receipt(request)?,
                target,
                text,
                selection,
                policy,
                history,
                base: None,
                file: None,
                compaction: None,
            }
        }
        MemberRequest::Lookup { request, .. } => Intent::Lookup {
            target,
            request: receipt(request)?,
            origin: None,
        },
    };
    request(&user, &view, &intent)?;
    Ok(Value::Bool(true))
}
