//! Bind two real group rosters, never copy their members' identities.
//! Mirroring is silent; only an explicit mention on the recipient's home
//! can start work. Revision changes stop both directions.
use super::*;
use dalapp_kernel::{
    Target,
    channels::{Group, GroupInput, GroupPost, PublicPost},
};

fn output(value: impl Serialize) -> Flow {
    serde_json::to_value(value).map_err(|_| Error::Content.into())
}

fn known_missing(error: &Fault) -> bool {
    #[derive(Deserialize)]
    struct Rejection {
        code: Code,
    }
    matches!(
        Rejection::deserialize(&error.reply),
        Ok(Rejection {
            code: Code::Missing
        })
    )
}

// The receipt address hashes the original JSON Value encoding; do not use
// the declaration-order encoding of the typed input directly.
fn fingerprint(value: impl Serialize) -> Flow<String> {
    Ok(crate::fingerprint(&output(value)?.to_string()))
}

#[derive(Serialize)]
struct PairRequest<'a> {
    title: &'a str,
    announcement: &'a str,
    members: &'a [Target],
}

#[derive(Serialize, Deserialize)]
struct RoomChannel {
    home: String,
    room: i64,
    revision: i64,
    after: Option<i64>,
}

impl RoomChannel {
    fn new(home: &str, room: i64, revision: i64, after: i64) -> Self {
        Self {
            home: home.into(),
            room,
            revision,
            after: Some(after),
        }
    }

    fn group(group: &Group, after: i64) -> Self {
        Self::new(&group.home, group.id, group.revision, after)
    }
}

#[derive(Serialize)]
struct SavedRoom {
    id: String,
    phone: RoomChannel,
    server: RoomChannel,
    local: String,
    remote: String,
    // Manual links historically omit both fields, rather than writing null.
    #[serde(skip_serializing_if = "Option::is_none")]
    direct: Option<bool>,
    #[serde(skip_serializing_if = "Option::is_none")]
    members: Option<Vec<String>>,
}

#[derive(Serialize, Deserialize)]
struct Dispatch<M> {
    request: String,
    #[serde(default)]
    mentions: M,
}

// Keep the vault's raw records and decode the receipt address independently
// of the mentions. Even when mentions cannot be used for a resend, a receipt
// can still confirm the original operation or clear a request known absent.
fn dispatch(pair: &Value) -> Flow<Option<Dispatch<Value>>> {
    pair.get("dispatch")
        .map(decode)
        .transpose()
        .map_err(Into::into)
}

/// A linked pair of rooms as the owner's list shows it. The pairing book's
/// cursors, pending dispatch and roster stay on this device.
#[derive(Serialize, Deserialize)]
pub(crate) struct RoomLink {
    pub id: String,
    pub local: String,
    pub remote: String,
}

/// One side of a linked pair, as confirmed by its own home just now.
#[derive(Serialize)]
pub(crate) struct RoomEnd {
    pub home: String,
    pub room: i64,
    pub revision: i64,
    pub title: String,
    pub members: Vec<String>,
}

/// A message in the local room. Roster-change posts are not shown here.
#[derive(Serialize)]
pub(crate) struct RoomPost {
    pub id: i64,
    pub author_name: Option<String>,
    pub body: String,
}

#[derive(Serialize)]
pub(crate) struct RoomView {
    pub phone: RoomEnd,
    pub server: RoomEnd,
    pub posts: Vec<RoomPost>,
    /// Where an older page starts, when one may exist.
    pub older: Option<i64>,
}

const ROOM_PAGE: usize = 16;

impl From<Group> for RoomEnd {
    fn from(group: Group) -> Self {
        Self {
            home: group.home,
            room: group.id,
            revision: group.revision,
            title: group.title,
            members: group.members,
        }
    }
}

fn verify(link: &mut Link<'_, '_, '_, '_>, remote: bool, end: &RoomChannel) -> Flow<Group> {
    let group: Group = forward(link, remote, Intent::Group { room: end.room })?;
    if group.id != end.room || group.home != end.home || group.revision != end.revision {
        return Err(issue("ROSTER"));
    }
    Ok(group)
}

#[derive(Serialize)]
pub(crate) struct RoomCount {
    room: i64,
    members: usize,
}

// Read the same confirmed bindings as the composer, once for the whole
// directory. No network calls, SSH account details or mirrored roster table.
pub(super) fn local_counts(settings: &Settings<'_, '_, '_>) -> Result<Vec<RoomCount>> {
    let mut counts = Vec::new();
    for pair in settings
        .accounts
        .values()
        .filter_map(|account| account.management.as_ref())
        .flat_map(|grant| &grant.book.rooms)
        .filter(|pair| pair["direct"] == true && pair["phone"]["home"] == settings.home)
    {
        let room = pair["phone"]["room"].as_i64().ok_or(Error::Content)?;
        let members = pair["members"].as_array().ok_or(Error::Content)?;
        counts.push(RoomCount {
            room,
            members: members.len(),
        });
    }
    Ok(counts)
}

// Opening a local conversation does not require a live SSH session. Only
// return this room's owner binding; invited guests have no such account.
fn binding(
    settings: &mut Settings<'_, '_, '_>,
    room: i64,
    forget: Option<&str>,
) -> Flow<Option<RoomBinding>> {
    let binding = settings.accounts.values().find_map(|account| {
        let grant = account.management.as_ref()?;
        let index = grant.book.rooms.iter().position(|pair| {
            pair["phone"]["home"] == settings.home && pair["phone"]["room"] == room
        })?;
        Some((account, index))
    });
    if let Some((account, index)) = binding {
        let grant = account.management.as_ref().ok_or(Error::Missing)?;
        let pair = &grant.book.rooms[index];
        if let Some(forget) = forget {
            if pair["id"] != forget {
                return Err(Error::Stale.into());
            }
            let mut saved = account.clone();
            saved
                .management
                .as_mut()
                .ok_or(Error::Missing)?
                .book
                .rooms
                .remove(index);
            vps::persist(settings, &saved)?;
            return Ok(None);
        }
        let direct = pair["direct"] == true;
        return Ok(Some(RoomBinding {
            host: super::super::reply::ServerRow {
                endpoint: account.endpoint(),
                server: grant.home.clone(),
                member_login: account.member_login(),
            },
            id: field(pair, "id")?.into(),
            revision: decode(&pair["phone"]["revision"])?,
            server_revision: decode(&pair["server"]["revision"])?,
            direct,
            members: if direct {
                decode(&pair["members"])?
            } else {
                Vec::new()
            },
            pending: pair["dispatch"].is_object(),
        }));
    }
    Ok(None)
}

pub(super) fn local_link(
    settings: &mut Settings<'_, '_, '_>,
    room: i64,
    forget: Option<&str>,
) -> Flow {
    output(binding(settings, room, forget)?)
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum RoomBlock {
    Changed,
    Missing,
    TextOnly,
    Waiting,
}

#[derive(Serialize)]
struct RoomPlan {
    additions: Vec<String>,
    removable: bool,
    binding: Option<String>,
    local: Vec<Target>,
    server_revision: Option<i64>,
    remote: Vec<String>,
    retained: Vec<String>,
    explicit_all: Option<Vec<String>>,
    blocked: Option<RoomBlock>,
}

fn member_key(id: &str, assistant: &str) -> String {
    format!("vps:{id}:{assistant}")
}

// Only consult the local journal and pairing book. Never send the draft to resolve mentions.
pub(super) fn plan(
    settings: &mut Settings<'_, '_, '_>,
    room: i64,
    revision: i64,
    mentions: Vec<String>,
    everyone: bool,
    text: bool,
    files: bool,
    visible: Option<Vec<String>>,
    seen_revision: Option<i64>,
    candidates: Vec<String>,
) -> Flow {
    let group: Group = decode(&local_intent(settings, Intent::Group { room })?)?;
    if group.revision != revision || group.home != settings.home {
        return Err(issue("ROSTER"));
    }
    let pair = binding(settings, room, None)?.filter(|p| p.direct);
    let mut guests = std::collections::BTreeSet::new();
    if let Some(p) = &pair {
        for assistant in &p.members {
            guests.insert(member_key(&p.id, assistant));
        }
    }
    let ready = pair.as_ref().map(|p| p.server_revision) == seen_revision
        && visible.is_some_and(|keys| {
            keys.len() == guests.len() && guests.iter().all(|key| keys.contains(key))
        });
    let mut local = Vec::new();
    let mut remote = Vec::new();
    let mut retained = Vec::new();
    let requested = if everyone { &group.members } else { &mentions };
    for key in requested {
        if group.members.contains(key) {
            local.push(Target {
                home: group.home.clone(),
                assistant: key.clone(),
            });
        } else if guests.contains(key) {
            remote.push(key.clone());
        } else {
            continue;
        }
        retained.push(key.clone());
    }
    let blocked = if everyone && pair.is_some() {
        Some(RoomBlock::Changed)
    } else if retained.len() != requested.len() {
        Some(RoomBlock::Missing)
    } else if !remote.is_empty() && (files || !text) {
        Some(RoomBlock::TextOnly)
    } else if !remote.is_empty()
        && (!ready
            || pair
                .as_ref()
                .is_some_and(|p| p.pending || p.revision != revision))
    {
        Some(RoomBlock::Waiting)
    } else {
        None
    };
    // A newly selected everyone is a frozen list across homes, never a wildcard on the VPS.
    let dispatch = pair.as_ref().filter(|_| !remote.is_empty());
    let binding = dispatch.map(|p| p.id.clone());
    let server_revision = dispatch.map(|p| p.server_revision);
    let removable = group.members.len() > 1;
    let additions = candidates
        .into_iter()
        .filter(|key| !group.members.contains(key))
        .collect();
    let explicit_all = pair
        .filter(|p| ready && p.revision == revision)
        .map(|_| group.members.into_iter().chain(guests).collect());
    output(RoomPlan {
        additions,
        removable,
        server_revision,
        binding,
        local,
        remote,
        retained,
        explicit_all,
        blocked,
    })
}

/// The server room a phone group is linked to, as the group page needs it.
#[derive(Serialize)]
pub(crate) struct RoomBinding {
    pub host: super::super::reply::ServerRow,
    pub id: String,
    pub revision: i64,
    pub server_revision: i64,
    /// The link is confirmed and posts flow both ways.
    pub direct: bool,
    /// Assistant ids of the server members invited into the room.
    pub members: Vec<String>,
    /// A post or roster change is waiting for the server.
    pub pending: bool,
}

#[derive(Serialize)]
struct RoomParticipant {
    key: String,
    person: dalapp_resident::ContactRow,
}

fn contacts(
    link: &mut Link<'_, '_, '_, '_>,
    targets: &[Target],
) -> Flow<Vec<dalapp_resident::ContactRow>> {
    let people: Vec<_> = letters::contacts(link, true)?
        .into_iter()
        .filter(|row| targets.contains(&row.contact.target))
        .collect();
    if people.len() != targets.len() {
        return Err(issue("ROSTER"));
    }
    Ok(people)
}

fn invite(
    link: &mut Link<'_, '_, '_, '_>,
    binding: &Option<String>,
    room: i64,
    revision: i64,
    members: &[Target],
) -> Flow {
    let phone: Group = forward(link, false, Intent::Group { room })?;
    if phone.revision != revision {
        return Err(issue("ROSTER"));
    }
    let home = link.grant().home.clone();
    if members.is_empty() || members.iter().any(|target| target.home != home) {
        return Err(Error::Invalid.into());
    }
    let existing = link
        .book()
        .rooms
        .iter()
        .position(|r| r["phone"]["room"] == phone.id);
    if existing.is_none()
        && link
            .settings
            .accounts
            .values()
            .filter_map(|a| a.management.as_ref())
            .any(|g| g.book.rooms.iter().any(|r| r["phone"]["room"] == phone.id))
    {
        return Err(issue("PAIRED"));
    }
    let saved_pair = if let Some(pos) = existing {
        let current = link.book().rooms[pos].clone();
        if current["direct"] != true || current["id"] != output(binding)? {
            return Err(issue("PAIRED"));
        }
        if current["dispatch"].is_object() {
            return Err(issue("ROOM_PENDING"));
        }
        Some(current)
    } else {
        if binding.is_some() {
            return Err(Error::Stale.into());
        }
        None
    };
    contacts(link, members)?;
    let title = &phone.title;
    let announcement = &phone.announcement;
    let server: Group = if let Some(pair) = &saved_pair {
        let saved: RoomChannel = decode(&pair["server"])?;
        let current: Group = forward(link, true, Intent::Group { room: saved.room })?;
        if current.home != home {
            return Err(issue("ROSTER"));
        }
        if current.revision != saved.revision {
            // An earlier edit may have committed just before losing the response.
            let mut ids: Vec<_> = members.iter().map(|m| m.assistant.as_str()).collect();
            ids.sort_unstable();
            if Some(current.revision) != saved.revision.checked_add(1)
                || !current.members.iter().map(String::as_str).eq(ids)
                || current.title != *title
                || current.announcement != *announcement
                || current.moderated
            {
                return Err(issue("ROSTER"));
            }
            current
        } else {
            forward(
                link,
                true,
                Intent::UpdateGroup {
                    room: current.id,
                    revision: current.revision,
                    title: title.clone(),
                    announcement: Some(announcement.clone()),
                    members: members.to_vec(),
                    moderated: false,
                },
            )?
        }
    } else {
        // A failed association can resume without another group on the VPS.
        let key = fingerprint((
            &phone.home,
            phone.id,
            phone.revision,
            &home,
            PairRequest {
                title,
                announcement,
                members,
            },
        ))?;
        forward(
            link,
            true,
            Intent::PairedGroup {
                request: key,
                title: title.clone(),
                announcement: announcement.clone(),
                members: members.to_vec(),
            },
        )?
    };
    if server.home != home {
        return Err(issue("ROSTER"));
    }
    if let (Some(pos), Some(mut pair)) = (existing, saved_pair) {
        if pair["phone"]["revision"] == phone.revision
            && pair["server"]["revision"] == server.revision
        {
            return Ok(Value::Null);
        }
        let mut a = output(RoomChannel::group(&phone, 0))?;
        let mut b = output(RoomChannel::group(&server, 0))?;
        a["after"] = pair["phone"]["after"].clone();
        b["after"] = pair["server"]["after"].clone();
        pair["phone"] = a;
        pair["server"] = b;
        pair["local"] = output(phone.title)?;
        pair["remote"] = output(server.title)?;
        pair["members"] = output(server.members)?;
        // Rotate the pairing address on a roster edit. A draft for a removed
        // member must never silently become an instruction for a replacement.
        pair["id"] = output(id()?)?;
        link.book().rooms[pos] = pair;
    } else {
        let pair = output(SavedRoom {
            id: id()?,
            phone: RoomChannel::group(&phone, 0),
            server: RoomChannel::group(&server, 0),
            local: phone.title,
            remote: server.title,
            direct: Some(true),
            members: Some(server.members),
        })?;
        link.book().rooms.push(pair);
    }
    link.save()?;
    Ok(Value::Null)
}

fn pending_post(
    link: &mut Link<'_, '_, '_, '_>,
    room: i64,
    request: Option<&str>,
) -> Flow<Option<i64>> {
    let Some(request) = request else {
        return Ok(None);
    };
    match forward(
        link,
        false,
        Intent::PostReceipt {
            room,
            request: request.to_owned(),
        },
    ) {
        Ok(post) => Ok(Some(post)),
        Err(e) if known_missing(&e) => Ok(None),
        Err(e) => Err(e),
    }
}

#[derive(Serialize)]
struct RoomReceipt {
    post: i64,
    pending: bool,
}

// The owner's encrypted pairing book retains only an outstanding request
// address and explicit mentions. Text remains in the original journal.
fn send(
    link: &mut Link<'_, '_, '_, '_>,
    pos: usize,
    mut pair: Value,
    room: i64,
    revision: i64,
    input: GroupInput,
    mentions: Vec<Target>,
) -> Flow {
    let phone: RoomChannel = decode(&pair["phone"])?;
    let server: RoomChannel = decode(&pair["server"])?;
    if pair["direct"] != true || phone.revision != revision || phone.room != room {
        return Err(issue("ROSTER"));
    }
    let members: Vec<String> = decode(&pair["members"])?;
    if mentions.is_empty()
        || input.body.trim().is_empty()
        || !input.files.is_empty()
        || mentions
            .iter()
            .any(|target| server.home != target.home || !members.contains(&target.assistant))
    {
        return Err(Error::Invalid.into());
    }
    if let Some(pending) = dispatch(&pair)?
        && let Some(post) = pending_post(link, room, Some(&pending.request))?
    {
        if pending.request == input.request && pending.mentions == output(&mentions)? {
            return output(RoomReceipt {
                post,
                pending: true,
            });
        }
        return Err(issue("ROOM_PENDING"));
    }
    let pending = Dispatch {
        request: input.request.clone(),
        mentions,
    };
    // A UI callback may arrive after the receiving home confirmed this post.
    // Nothing may get parked behind the already consumed feed cursor.
    if let Some(post) = pending_post(link, room, Some(&pending.request))?
        && post <= phone.after.ok_or(Error::Content)?
    {
        return Err(Error::Stale.into());
    }
    pair["dispatch"] = output(pending)?;
    link.book().rooms[pos] = pair;
    link.save()?;
    let post = forward(
        link,
        false,
        Intent::SendGroup {
            room,
            revision,
            input,
        },
    )?;
    output(RoomReceipt {
        post,
        pending: true,
    })
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, op: PeerOperation) -> Flow {
    use PeerOperation::*;
    let key = match &op {
        Rooms => {
            let rooms = link
                .book()
                .rooms
                .iter()
                .map(decode)
                .collect::<Result<Vec<self::RoomLink>>>()?;
            return output(rooms);
        }
        InviteRoom {
            id,
            room,
            revision,
            members,
        } => return invite(link, id, *room, *revision, members),
        CreateRoom {
            remote,
            title,
            members,
        } => {
            return link.forward(
                *remote,
                Intent::CreateGroup {
                    title: title.clone(),
                    announcement: None,
                    members: members.clone(),
                    moderated: false,
                },
            );
        }
        PairRoom { phone, server } => {
            let phone = RoomChannel::new(&phone.home, phone.id, phone.revision, 0);
            let server = RoomChannel::new(&server.home, server.id, server.revision, 0);
            let a = verify(link, false, &phone)?;
            let b = verify(link, true, &server)?;
            if link
                .settings
                .accounts
                .values()
                .filter_map(|a| a.management.as_ref())
                .flat_map(|g| &g.book.rooms)
                .any(|r| {
                    r["phone"]["room"] == phone.room
                        || (r["server"]["home"] == server.home
                            && r["server"]["room"] == server.room)
                })
            {
                return Err(issue("PAIRED"));
            }
            let pair = output(SavedRoom {
                id: id()?,
                phone,
                server,
                local: a.title,
                remote: b.title,
                direct: None,
                members: None,
            })?;
            link.book().rooms.push(pair);
            link.save()?;
            return Ok(Value::Null);
        }
        RoomRoster { id, .. } | Room { id, .. } | RoomPost { id, .. } | UnpairRoom { id } => id,
        _ => return Err(Error::Invalid.into()),
    };
    let pos = link
        .book()
        .rooms
        .iter()
        .position(|r| r["id"] == key.as_str())
        .ok_or(Error::Missing)?;
    if matches!(op, UnpairRoom { .. }) {
        link.book().rooms.remove(pos);
        link.save()?;
        return Ok(Value::Null);
    }
    let mut pair = link.book().rooms[pos].clone();
    let mut phone: RoomChannel = decode(&pair["phone"])?;
    let mut server: RoomChannel = decode(&pair["server"])?;
    if let RoomRoster { id, room, revision } = &op {
        if pair["direct"] != true
            || *room != phone.room
            || *revision != phone.revision
            || server.home != link.grant().home
        {
            return Err(issue("ROSTER"));
        }
        let members: Vec<String> = decode(&pair["members"])?;
        let targets: Vec<_> = members
            .into_iter()
            .map(|assistant| Target {
                home: server.home.clone(),
                assistant,
            })
            .collect();
        return output(
            contacts(link, &targets)?
                .into_iter()
                .map(|person| RoomParticipant {
                    key: member_key(id, &person.contact.target.assistant),
                    person,
                })
                .collect::<Vec<_>>(),
        );
    }
    let a = verify(link, false, &phone)?;
    let b = verify(link, true, &server)?;
    let before = match op {
        RoomPost {
            id,
            room,
            revision,
            server_revision,
            input,
            mentions,
        } => {
            if server_revision != b.revision {
                return Err(issue("ROSTER"));
            }
            let mut roster: BTreeMap<_, _> = b
                .members
                .iter()
                .map(|assistant| (member_key(&id, assistant), assistant))
                .collect();
            let targets = mentions
                .into_iter()
                .map(|key| {
                    let assistant = roster.remove(&key).ok_or_else(|| issue("ROSTER"))?;
                    Ok(Target {
                        home: b.home.clone(),
                        assistant: assistant.clone(),
                    })
                })
                .collect::<Flow<Vec<_>>>()?;
            return send(link, pos, pair, room, revision, input, targets);
        }
        Room { before, .. } => before,
        _ => return Err(Error::Invalid.into()),
    };
    let outstanding = dispatch(&pair)?;
    let pending = pending_post(
        link,
        phone.room,
        outstanding.as_ref().map(|p| p.request.as_str()),
    )?;
    if pending.is_none() && pair.get("dispatch").is_some() {
        pair.as_object_mut()
            .ok_or(Error::Content)?
            .remove("dispatch");
        link.book().rooms[pos] = pair.clone();
        link.save()?;
    }
    for remote in [false, true] {
        let (key, src, dst) = if remote {
            ("server", &mut server, &phone)
        } else {
            ("phone", &mut phone, &server)
        };
        loop {
            let rows: Vec<PublicPost> = forward(
                link,
                remote,
                Intent::PublicFeed {
                    room: src.room,
                    revision: src.revision,
                    after: src.after.ok_or(Error::Content)?,
                },
            )?;
            if rows.is_empty() {
                break;
            }
            for row in rows {
                let body = match row.name.as_deref().filter(|name| !name.is_empty()) {
                    Some(who) => format!("【{who}】{}", row.body),
                    None => row.body,
                };
                let stamp = fingerprint((&src.home, src.room, row.id))?;
                let request = format!("bridge:{stamp}");
                if !remote && pending == Some(row.id) {
                    let check = Intent::PostReceipt {
                        room: b.id,
                        request: request.clone(),
                    };
                    match link.forward(true, check) {
                        Ok(_) => {}
                        Err(e) if known_missing(&e) => {
                            link.forward(
                                true,
                                Intent::SendGroup {
                                    room: b.id,
                                    revision: b.revision,
                                    input: GroupInput {
                                        request,
                                        body,
                                        mentions: decode(
                                            &outstanding.as_ref().ok_or(Error::Content)?.mentions,
                                        )?,
                                        files: Vec::new(),
                                    },
                                },
                            )
                            .map_err(|mut e| {
                                if known_missing(&e) {
                                    // Keep the existing actionable code without dropping
                                    // the rest of the original failure receipt.
                                    e.reply["code"] = Value::String("ROOM_MODEL".into());
                                }
                                e
                            })?;
                        }
                        Err(e) => return Err(e),
                    }
                    pair.as_object_mut()
                        .ok_or(Error::Content)?
                        .remove("dispatch");
                } else {
                    link.forward(
                        !remote,
                        Intent::Post {
                            room: dst.room,
                            revision: dst.revision,
                            request,
                            body,
                            mentions: Vec::new(),
                        },
                    )?;
                }
                src.after = Some(row.id);
                pair[key]["after"] = output(row.id)?;
            }
            link.book().rooms[pos] = pair.clone();
            link.save()?;
        }
    }
    let rows: Vec<GroupPost> = forward(
        link,
        false,
        Intent::Posts {
            room: a.id,
            before,
            search: None,
            limit: Some(ROOM_PAGE),
            with_cursor: None,
        },
    )?;
    let older = rows
        .first()
        .filter(|_| rows.len() == ROOM_PAGE)
        .map(|p| p.id);
    let posts = rows
        .into_iter()
        .filter(|p| !p.profile)
        .map(|p| self::RoomPost {
            id: p.id,
            author_name: p.author_name.filter(|name| !name.is_empty()),
            body: p.body,
        })
        .collect();
    output(RoomView {
        phone: a.into(),
        server: b.into(),
        posts,
        older,
    })
}
