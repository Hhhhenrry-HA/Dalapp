//! Invitation letter and signed-in member are different things. Only the
//! owner's explicit confirmation may install the public key on the host.
use super::*;
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use contract::GuestOperation;
use dalapp_resident::management::MemberRequest;
use std::time::Duration;

fn encode(value: &Value) -> String {
    URL_SAFE_NO_PAD.encode(value.to_string())
}
fn parse(value: &str) -> Result<Value> {
    let text = value.trim();
    if text.len() > 8192 {
        return Err(Error::Invalid);
    }
    serde_json::from_slice(&URL_SAFE_NO_PAD.decode(text).map_err(|_| Error::Invalid)?)
        .map_err(|_| Error::Invalid)
}

fn code(data: &Value) -> String {
    crate::fingerprint(&data.to_string())[..16]
        .as_bytes()
        .chunks(4)
        .map(|p| String::from_utf8_lossy(p).to_uppercase())
        .collect::<Vec<_>>()
        .join(" ")
}

pub(super) fn manage(
    link: &mut Link<'_, '_, '_, '_>,
    editor: &mut Editor,
    op: PeerOperation,
) -> Flow {
    let Destination::Ssh(account) = &link.destination else {
        return Err(Error::Denied.into());
    };
    if !account.member_login()
        && matches!(
            op,
            PeerOperation::Accept { .. } | PeerOperation::Invite { .. }
        )
    {
        return Err(issue("MEMBER_LOGIN_REQUIRED"));
    }
    // Only a transport endpoint belongs in an invitation. Never share a
    // local account label, workspace path or credential availability.
    let mut public =
        json!(Account::new("", &account.host, account.port, &account.user)?.endpoint());
    public["pin"] = json!(account.pin);
    match op {
        PeerOperation::Members => link.route(Method::Family, json!({"op":"list"}), true),
        PeerOperation::Remove { id } => {
            link.route(Method::Family, json!({"op":"remove","id":id}), false)
        }
        PeerOperation::Invite { target, name, send } => {
            let challenge = json!({"id":id()?,"home":link.grant().home,"account":public,
                "generation":link.seen.generation,"target":target,"name":name,"send":send});
            if challenge["target"]["home"] != link.grant().home {
                return Err(Error::Stale.into());
            }
            editor.invite = Some(Invite {
                expires: Instant::now() + Duration::from_secs(120),
                challenge: challenge.clone(),
            });
            Ok(json!(encode(&challenge)))
        }
        PeerOperation::Accept { ref reply, .. } | PeerOperation::InspectReply { ref reply } => {
            let reply = parse(reply)?;
            let pending = editor.invite.as_ref().ok_or_else(|| issue("EXPIRED"))?;
            let mut request = pending.challenge.clone();
            if pending.expires <= Instant::now()
                || reply["challenge"] != request
                || request["home"] != link.grant().home
                || request["account"] != public
                || request["generation"] != json!(link.seen.generation)
            {
                return Err(issue("EXPIRED"));
            }
            let hash = crate::fingerprint(&reply.to_string());
            let PeerOperation::Accept { hash: expected, .. } = op else {
                return Ok(json!(ReplyCheck {
                    code: code(&reply),
                    hash,
                    name: field(&reply, "name")?.into(),
                }));
            };
            if expected != hash {
                return Err(Error::Stale.into());
            }
            request["op"] = json!("accept");
            request["name"] = reply["name"].clone();
            request["key"] = reply["key"].clone();
            editor.invite = None;
            link.route(Method::Family, request, false)
        }
        _ => Err(Error::Invalid.into()),
    }
}

/// A member's reply letter, checked before the owner confirms it.
#[derive(Serialize)]
pub(crate) struct ReplyCheck {
    /// The code both people compare out loud.
    pub code: String,
    pub hash: String,
    pub name: String,
}

#[derive(Serialize, Deserialize)]
struct Guest {
    account: Account,
    reply: Value,
    pending: Option<String>,
}
type Guests = BTreeMap<String, Guest>;

#[derive(Deserialize)]
struct MemberKey {
    private: String,
    public: String,
}

fn keypair(s: &mut Settings<'_, '_, '_>) -> Result<MemberKey> {
    let result = s.env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let value = env.call_method(s.vault, "memberKey", "()[B", &[])?.l()?;
        env.convert_byte_array(jni::objects::JByteArray::from(value))
    });
    if s.env.exception_check().unwrap_or(true) {
        let _ = s.env.exception_clear();
        return Err(Error::Storage);
    }
    serde_json::from_slice(&result.map_err(|_| Error::Storage)?).map_err(|_| Error::Storage)
}

/// An invitation this phone accepted: which assistant on which server.
#[derive(Serialize)]
pub(crate) struct Invitation {
    pub token: String,
    /// The invited assistant's name on the inviting server.
    pub name: String,
    pub target: dalapp_kernel::Target,
    pub server: String,
    pub send: bool,
    /// The reply letter for the inviter, and the code both screens compare.
    pub reply: String,
    pub code: String,
}

/// A scanned invitation letter before the owner joins.
#[derive(Serialize)]
pub(crate) struct InvitationPreview {
    pub name: String,
    pub server: String,
    /// The server key fingerprint the owner compares before joining.
    pub pin: String,
    pub send: bool,
}

/// Everything this phone may open as a member or owner.
#[derive(Serialize)]
pub(crate) struct FamilyDirectory {
    pub guests: Vec<Invitation>,
    pub computers: Vec<super::super::reply::ComputerRow>,
    pub hosts: Vec<super::super::reply::ServerRow>,
}

fn profile(guest: &Guest) -> Result<Invitation> {
    let reply = &guest.reply;
    let invite = &reply["challenge"];
    Ok(Invitation {
        token: field(invite, "id")?.into(),
        name: field(invite, "name")?.into(),
        target: decode(&invite["target"])?,
        server: field(&invite["account"], "id")?.into(),
        send: decode(&invite["send"])?,
        reply: encode(reply),
        code: code(reply),
    })
}

fn store(s: &mut Settings<'_, '_, '_>, key: &str, entries: &Guests) -> Result<()> {
    super::super::local(s.handle, s.home, |_| {
        super::super::save(s.env, s.vault, key, entries)
    })
}

pub(super) fn guest(
    s: &mut Settings<'_, '_, '_>,
    op: GuestOperation,
    lan: bool,
    cancel: &dyn Fn() -> bool,
) -> Flow {
    use GuestOperation::*;
    let slot = format!("members:{}", s.home);
    let mut entries: Guests = match super::super::load_bytes(s.env, s.vault, &slot)? {
        Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?,
        None => Guests::new(),
    };
    let token = match &op {
        List => {
            return Ok(json!(FamilyDirectory {
                guests: entries.values().map(profile).collect::<Result<_>>()?,
                computers: pc::list(s)?,
                hosts: s
                    .accounts
                    .values()
                    .filter(|a| a.verified(&a.id()))
                    .filter_map(|a| a.destination())
                    .collect(),
            }));
        }
        Preview { token } | Join { token, .. } => {
            let invitation = parse(token)?;
            let endpoint = &invitation["account"];
            let token = field(&invitation, "id")?;
            let home = field(&invitation, "home")?;
            if field(&invitation, "name")?.trim().is_empty()
                || !invitation["send"].is_boolean()
                || home.len() != 32
                || !home.bytes().all(|b| b.is_ascii_hexdigit())
                || field(&invitation["target"], "assistant")?.trim().is_empty()
            {
                return Err(Error::Invalid.into());
            }
            let mut account = Account {
                profile: None,
                name: String::new(),
                root: String::new(),
                host: field(endpoint, "host")?.to_owned(),
                user: field(endpoint, "user")?.to_owned(),
                pin: field(endpoint, "pin")?.to_owned(),
                port: serde_json::from_value(endpoint["port"].clone())
                    .map_err(|_| Error::Invalid)?,
                password: String::new(),
                key: String::new(),
                management: None,
            };

            if token.len() != 32
                || !token.bytes().all(|c| c.is_ascii_hexdigit())
                || account.port == 0
                || json!(account.endpoint()) != *endpoint
                || invitation["home"] != invitation["target"]["home"]
                || url::Host::parse(&account.host)
                    .map_or(true, |parsed| parsed.to_string() != account.host)
                || account.user.len() > 128
                || account.user.is_empty()
                || account
                    .user
                    .chars()
                    .any(|c| c.is_control() || c.is_whitespace() || c == '@')
            {
                return Err(Error::Invalid.into());
            }
            let Join { name, .. } = &op else {
                return Ok(json!(InvitationPreview {
                    name: field(&invitation, "name")?.into(),
                    server: field(endpoint, "id")?.into(),
                    pin: account.pin,
                    send: decode(&invitation["send"])?,
                }));
            };
            if entries.contains_key(token) {
                return Err(Error::Conflict.into());
            }
            let keys = keypair(s)?;
            account.key = keys.private;
            if !account.verified(field(endpoint, "id")?) {
                return Err(Error::Invalid.into());
            }
            let reply = json!({"challenge":invitation,"key":keys.public,"name":name});
            let entry = Guest {
                account,
                reply,
                pending: None,
            };
            let value = json!(profile(&entry)?);
            entries.insert(token.to_owned(), entry);
            store(s, &slot, &entries)?;
            return Ok(value);
        }
        Forget { id } => {
            entries.remove(id).ok_or(Error::Missing)?;
            store(s, &slot, &entries)?;
            return Ok(Value::Null);
        }
        Dismiss { id, request } => {
            let member = entries.get_mut(id).ok_or(Error::Missing)?;
            if member.pending.as_ref() != Some(request) {
                return Err(Error::Stale.into());
            }
            member.pending = None;
            store(s, &slot, &entries)?;
            return Ok(Value::Null);
        }
        Read { id, .. } | Receipt { id } | Send { id, .. } => id.clone(),
    };
    let member = entries.get_mut(&token).ok_or(Error::Missing)?;
    let account = member.account.clone();
    if !lan && let Some(permission) = local_permission(&account.host) {
        return Err(Fault::reply(permission));
    }
    let invitation = &member.reply["challenge"];
    let home = field(invitation, "home")?.to_owned();
    let receipt = matches!(op, Receipt { .. });
    let write = matches!(op, Send { .. });
    let frame = match op {
        Read { after, .. } => MemberRequest::PeerDialog { home, after },
        Receipt { .. } => {
            let Some(request) = &member.pending else {
                return dispatch_value(PeerDispatch::None);
            };
            MemberRequest::Lookup {
                home,
                request: request.clone(),
            }
        }
        Send { input, .. } => {
            if member.pending.is_some() {
                return Err(issue("RECEIPT"));
            }
            if json!(input.target()) != invitation["target"] || invitation["send"] != true {
                return Err(Error::Denied.into());
            }
            let request = id()?;
            let frame = input.member(home, request.clone());
            member.pending = Some(request);
            store(s, &slot, &entries)?;
            frame
        }
        _ => return Err(Error::Invalid.into()),
    };
    let frame = serde_json::to_value(frame).map_err(|_| Error::Invalid)?;
    let result = exchange(!write, cancel, || {
        ssh::deliver(
            &mut None,
            || Pipe::connect(&s.devices.0.network, &account, Some("/bin/false"), cancel),
            &frame,
            dalapp_resident::management::MEMBER_FRAME_LIMIT,
            cancel,
        )
    });
    if receipt && matches!(&result, Err(e) if e.reply["code"] == "missing") {
        let request = entries[&token].pending.clone().ok_or(Error::Missing)?;
        return dispatch_value(PeerDispatch::Pending { request });
    }
    // A member is granted confirmation only, never the owner's run ID.
    // An invalid acknowledgement must leave the original request in the vault.
    if (write || receipt)
        && result
            .as_ref()
            .is_ok_and(|value| value != &Value::Bool(true))
    {
        return Err(issue("RECEIPT"));
    }
    if (write || receipt) && result.is_ok() || write && result.as_ref().is_err_and(|e| e.refused())
    {
        entries.get_mut(&token).ok_or(Error::Missing)?.pending = None;
        store(s, &slot, &entries)?;
    }
    if receipt {
        result?;
        return dispatch_value(PeerDispatch::Found);
    }
    result
}
