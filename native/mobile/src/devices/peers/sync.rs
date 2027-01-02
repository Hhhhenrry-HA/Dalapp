//! A common digest is a merge base, not a second copy of the content.
//! Concurrent edits and every propagated deletion require a decision.
use super::contract::SyncKind;
use super::*;

impl SyncKind {
    fn key(self) -> Result<String> {
        // Use the serialized name for both the record and its merge-base prefix.
        decode(&json!(self))
    }
}
use dalapp_kernel::{
    chat::{CompactionChoice, OwnerProfile},
    resources::{MemoryBook, MemoryDoc, MemoryEdit, MemoryPage, Skill},
};
use std::collections::BTreeSet;

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Ledger {
    scope: BTreeSet<SyncKind>,
    base: BTreeMap<String, String>,
    pub(super) services: BTreeMap<String, super::contract::PublishedBinding>,
    pub(super) pending: Option<super::bindings::PendingBinding>,
}

/// One side of a conflict, as the owner compares it.
#[derive(Serialize)]
#[serde(tag = "shape", rename_all = "snake_case")]
pub(crate) enum SyncCopy {
    /// Choosing this side deletes the other copy.
    Absent,
    Text {
        text: String,
    },
    Compression {
        percent: i32,
        record: Option<String>,
    },
}

#[derive(Serialize)]
pub(crate) struct SyncConflict {
    pub kind: SyncKind,
    pub name: String,
    pub version: String,
    pub phone: SyncCopy,
    pub server: SyncCopy,
    /// Only memory may be taken from the server; other kinds keep the phone's.
    pub server_choice: bool,
}

#[derive(Serialize)]
pub(crate) struct SyncState {
    pub scope: Vec<SyncKind>,
    pub binding_failure: Option<owner::HostFailure>,
    pub changed: usize,
    pub conflicts: Vec<SyncConflict>,
}

enum Item {
    Absent,
    Memory(MemoryDoc),
    Skill(Skill),
    Profile(OwnerProfile),
    Compression(CompactionChoice),
}

impl Item {
    fn preview(&self) -> SyncCopy {
        match self {
            Self::Absent => SyncCopy::Absent,
            Self::Memory(doc) => SyncCopy::Text {
                text: format!("{}\n{}", doc.description, doc.body),
            },
            Self::Skill(skill) => SyncCopy::Text {
                text: format!("{}\n{}", skill.draft.description, skill.draft.body),
            },
            Self::Profile(profile) => SyncCopy::Text {
                text: profile.body.clone(),
            },
            Self::Compression(choice) => SyncCopy::Compression {
                percent: choice.percent,
                record: choice.record.clone(),
            },
        }
    }

    // Keep the persisted merge-base encoding: home-specific versions never enter the digest.
    fn hash(&self) -> String {
        let content = match self {
            Self::Absent => Value::Null,
            Self::Memory(doc) => {
                json!({"path":doc.path,"description":doc.description,"body":doc.body})
            }
            Self::Skill(skill) => json!(skill.draft),
            Self::Profile(profile) => json!(profile.body),
            Self::Compression(choice) => json!(choice),
        };
        crate::fingerprint(&content.to_string())
    }

    fn version(&self) -> Value {
        match self {
            Self::Absent => Value::Null,
            Self::Memory(doc) => json!(doc.key),
            Self::Skill(skill) => json!(skill.source),
            Self::Profile(profile) => json!(profile.revision),
            Self::Compression(choice) => json!(choice),
        }
    }
}

type Items = BTreeMap<String, Item>;

fn collect(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
    kind: SyncKind,
    blocked: &mut BTreeSet<String>,
) -> Flow<Items> {
    let mut items = Items::new();
    let mut names = BTreeSet::new();
    match kind {
        SyncKind::Memory => {
            let mut after = None;
            loop {
                let page: MemoryPage = forward(
                    link,
                    remote,
                    Intent::Memories {
                        book: MemoryBook::Paired,
                        query: String::new(),
                        after: after.clone(),
                    },
                )?;
                if page.next.is_some() && page.next != page.entries.last().map(|row| row.cursor()) {
                    return Err(Error::Content.into());
                }
                for row in page.entries {
                    let cursor = row.cursor();
                    if after.as_ref().is_some_and(|prev| prev >= &cursor)
                        || !names.insert(row.path.clone())
                    {
                        return Err(Error::Content.into());
                    }
                    after = Some(cursor);
                    if row.individual {
                        blocked.insert(row.path);
                        continue;
                    }
                    let doc: MemoryDoc = forward(
                        link,
                        remote,
                        Intent::Memory {
                            book: MemoryBook::Paired,
                            key: row.key.clone(),
                        },
                    )?;
                    if doc.path != row.path || doc.key != row.key {
                        return Err(Error::Stale.into());
                    }
                    items.insert(row.path, Item::Memory(doc));
                }
                if page.next.is_none() {
                    break;
                }
            }
        }
        SyncKind::Skills => {
            #[derive(Deserialize)]
            struct Library {
                entries: Vec<Skill>,
            }
            let library: Library = forward(
                link,
                remote,
                Intent::Skills {
                    target: None,
                    thread: None,
                },
            )?;
            for skill in library.entries {
                let name = skill.draft.id.clone();
                if !names.insert(name.clone()) {
                    return Err(Error::Content.into());
                }
                if !skill.draft.enabled {
                    blocked.insert(name);
                    continue;
                }
                items.insert(name, Item::Skill(skill));
            }
        }
        SyncKind::Profile => {
            items.insert(
                kind.key()?,
                Item::Profile(forward(link, remote, Intent::OwnerProfile {})?),
            );
        }
        SyncKind::Compression => {
            items.insert(
                kind.key()?,
                Item::Compression(forward(link, remote, Intent::CompressionPreference {})?),
            );
        }
    }
    Ok(items)
}

fn write(link: &mut Link<'_, '_, '_, '_>, remote: bool, from: &Item, to: &Item) -> Flow<()> {
    use Item::*;
    match (from, to) {
        (Absent, Memory(old)) => forward::<()>(
            link,
            remote,
            Intent::DeleteMemory {
                book: MemoryBook::Paired,
                key: old.key.clone(),
            },
        )?,
        (Memory(doc), Memory(_) | Absent) => {
            let key = match to {
                Memory(old) => Some(old.key.clone()),
                _ => None,
            };
            let saved: MemoryDoc = forward(
                link,
                remote,
                Intent::SaveMemory {
                    book: MemoryBook::Paired,
                    edit: MemoryEdit {
                        key,
                        path: doc.path.clone(),
                        description: doc.description.clone(),
                        body: doc.body.clone(),
                    },
                },
            )?;
            if matches!(to, Memory(old) if saved.key.id != old.key.id || saved.key.revision <= old.key.revision)
                || saved.path != doc.path
                || saved.description != doc.description
                || saved.body != doc.body
            {
                return Err(issue("UNCONFIRMED"));
            }
        }
        (Profile(profile), Profile(old)) => {
            let saved: OwnerProfile = forward(
                link,
                remote,
                Intent::SetOwnerProfile {
                    revision: old.revision,
                    body: profile.body.clone(),
                },
            )?;
            if saved.body != profile.body || saved.revision <= old.revision {
                return Err(issue("UNCONFIRMED"));
            }
        }
        (Compression(choice), Compression(old)) => forward::<()>(
            link,
            remote,
            Intent::SetCompressionPreference {
                seen: old.clone(),
                choice: choice.clone(),
            },
        )?,
        (Absent, Skill(old)) => forward::<()>(
            link,
            remote,
            Intent::DeleteSkill {
                source: old.source.clone(),
            },
        )?,
        (Skill(skill), Skill(_) | Absent) => {
            let source = match to {
                Skill(old) => Some(old.source.clone()),
                _ => None,
            };
            let saved: dalapp_kernel::resources::Skill = forward(
                link,
                remote,
                Intent::SaveSkill {
                    source,
                    draft: skill.draft.clone(),
                },
            )?;
            if saved.draft != skill.draft
                || matches!(to, Skill(old) if saved.source.item != old.source.item || saved.source.revision <= old.source.revision)
            {
                return Err(issue("UNCONFIRMED"));
            }
        }
        _ => return Err(Error::Content.into()),
    }
    Ok(())
}

fn merge(
    link: &mut Link<'_, '_, '_, '_>,
    kind: SyncKind,
    resolution: Option<(&str, bool)>,
    conflicts: &mut Vec<SyncConflict>,
) -> Flow<usize> {
    let mut blocked = BTreeSet::new();
    let mut phone = collect(link, false, kind, &mut blocked)?;
    let mut server = collect(link, true, kind, &mut blocked)?;
    let prefix = format!("{}:", kind.key()?);
    let mut names: BTreeSet<_> = phone.keys().chain(server.keys()).cloned().collect();
    names.extend(
        link.book()
            .sync
            .base
            .keys()
            .filter_map(|k| k.strip_prefix(&prefix).map(String::from)),
    );
    let mut changed = 0;
    for name in names {
        let key = format!("{prefix}{name}");
        if blocked.contains(&name) {
            continue;
        }
        let left = phone.remove(&name).unwrap_or(Item::Absent);
        let right = server.remove(&name).unwrap_or(Item::Absent);
        let base = link.book().sync.base.get(&key).cloned();
        let hash = left.hash();
        let other = right.hash();
        let version = crate::fingerprint(
            &json!([key, left.version(), right.version(), hash, other]).to_string(),
        );
        if resolution.is_some_and(|(seen, _)| seen != version) {
            continue;
        }
        let to_server = if hash == other {
            true
        } else if let Some((_, phone)) = resolution {
            if kind != SyncKind::Memory && !phone {
                return Err(Error::Denied.into());
            }
            phone
        } else if base.is_none()
            && (matches!(right, Item::Absent)
                || matches!(&right, Item::Profile(p) if p.body.is_empty()))
        {
            true
        } else if base.is_none() && matches!(left, Item::Absent) && kind == SyncKind::Memory {
            false
        } else if base.is_none() && matches!(left, Item::Absent) {
            continue;
        } else if !matches!(left, Item::Absent) && base.as_ref() == Some(&other) {
            true
        } else if !matches!(right, Item::Absent)
            && kind == SyncKind::Memory
            && base.as_ref() == Some(&hash)
        {
            false
        } else {
            conflicts.push(SyncConflict {
                kind,
                name,
                version,
                phone: left.preview(),
                server: right.preview(),
                server_choice: kind == SyncKind::Memory,
            });
            continue;
        };

        let (from, to) = if to_server {
            (&left, &right)
        } else {
            (&right, &left)
        };
        if hash != other {
            write(link, to_server, from, to)?;
            changed += 1;
        }
        let ledger = &mut link.book().sync;
        if matches!(from, Item::Absent) {
            ledger.base.remove(&key);
        } else {
            ledger.base.insert(key, from.hash());
        }
    }
    link.save()?;
    Ok(changed)
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, op: PeerOperation) -> Flow {
    let mut conflicts = Vec::new();
    let mut changed = 0;
    let mut binding_failure = None;
    match op {
        PeerOperation::Scope { kind, enabled } => {
            let ledger = &mut link.book().sync;
            if enabled {
                ledger.scope.insert(kind);
            } else {
                ledger.scope.remove(&kind);
                let prefix = format!("{}:", kind.key()?);
                ledger.base.retain(|key, _| !key.starts_with(&prefix));
            }
            link.save()?;
        }
        PeerOperation::Sync => {
            // An uncertain service edit only blocks further service edits.
            // Synchronize the selected books even when its receipt is absent.
            for kind in link.book().sync.scope.clone() {
                if (link.cancel)() {
                    return Err(Error::Stale.into());
                }
                changed += merge(link, kind, None, &mut conflicts)?;
            }
            if (link.cancel)() {
                return Err(Error::Stale.into());
            }
            binding_failure = bindings::refresh(link, &mut changed)
                .err()
                .map(Fault::into_failure);
        }
        PeerOperation::Resolve {
            kind,
            version,
            phone,
        } => {
            if !link.book().sync.scope.contains(&kind) {
                return Err(Error::Stale.into());
            }
            changed = merge(link, kind, Some((&version, phone)), &mut conflicts)?;
            if changed == 0 {
                return Err(Error::Stale.into());
            }
        }
        PeerOperation::Settings => {}
        _ => return Err(Error::Invalid.into()),
    }
    let scope = link.book().sync.scope.iter().cloned().collect();
    Ok(json!(SyncState {
        scope,
        binding_failure,
        changed,
        conflicts,
    }))
}
