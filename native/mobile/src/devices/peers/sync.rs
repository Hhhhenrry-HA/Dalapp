//! A common digest is a merge base, not a second copy of the content.
//! Concurrent edits and every propagated deletion require a decision.
use super::*;
use std::collections::BTreeSet;

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Ledger {
    scope: BTreeSet<String>,
    base: BTreeMap<String, String>,
    pub(super) services: BTreeMap<String, Value>,
    pub(super) pending: Option<Value>,
}

struct Item {
    value: Value,
    version: Value,
}
impl Item {
    fn hash(&self) -> String {
        crate::fingerprint(&self.value.to_string())
    }
    fn absent() -> Self {
        Self {
            value: Value::Null,
            version: Value::Null,
        }
    }
}
type Items = BTreeMap<String, Item>;

fn collect(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
    kind: &str,
    blocked: &mut BTreeSet<String>,
) -> Flow<Items> {
    let mut items = Items::new();
    match kind {
        "memory" => {
            let mut after = Value::Null;
            loop {
                let page = link.call(
                    remote,
                    json!({"action":"memories","book":{"kind":"paired"},"query":"","after":after}),
                )?;
                for summary in page["entries"].as_array().ok_or(Error::Content)? {
                    let name = field(summary, "path")?.to_owned();
                    if summary["individual"] == true {
                        blocked.insert(name);
                        continue;
                    }
                    let mut doc = link.call(
                        remote,
                        json!({"action":"memory","book":{"kind":"paired"},"key":summary["key"]}),
                    )?;
                    let version = doc
                        .as_object_mut()
                        .and_then(|v| v.remove("key"))
                        .ok_or(Error::Content)?;
                    items.insert(
                        name,
                        Item {
                            value: doc,
                            version,
                        },
                    );
                }
                after = page["next"].clone();
                if after.is_null() {
                    break;
                }
            }
        }
        "skills" => {
            let library = link.call(remote, json!({"action":"skills"}))?;
            for skill in library["entries"].as_array().ok_or(Error::Content)? {
                let name = field(skill, "id")?.to_owned();
                if skill["enabled"] != true {
                    blocked.insert(name);
                    continue;
                }
                let mut value = skill.clone();
                let version = value
                    .as_object_mut()
                    .and_then(|v| v.remove("source"))
                    .ok_or(Error::Content)?;
                items.insert(name, Item { value, version });
            }
        }
        "profile" => {
            let entry = link.call(remote, json!({"action":"owner_profile"}))?;
            items.insert(
                kind.into(),
                Item {
                    version: entry["revision"].clone(),
                    value: entry["body"].clone(),
                },
            );
        }
        "compression" => {
            let value = link.call(remote, json!({"action":"compression_preference"}))?;
            items.insert(
                kind.into(),
                Item {
                    version: value.clone(),
                    value,
                },
            );
        }
        _ => return Err(Error::Invalid.into()),
    }
    Ok(items)
}

fn write(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
    kind: &str,
    from: &Item,
    to: &Item,
) -> Flow<()> {
    let data = match kind {
        "memory" if from.value.is_null() => {
            json!({"action":"delete_memory","book":{"kind":"paired"},"key":to.version})
        }
        "memory" => {
            let mut edit = from.value.clone();
            edit["key"] = to.version.clone();
            json!({"action":"save_memory","book":{"kind":"paired"},"edit":edit})
        }
        "profile" => json!({"action":"set_owner_profile","revision":to.version,"body":from.value}),
        "compression" => {
            json!({"action":"set_compression_preference","seen":to.version,"choice":from.value})
        }
        "skills" if from.value.is_null() => json!({"action":"delete_skill","source":to.version}),
        "skills" => json!({"action":"save_skill","source":to.version,"draft":from.value}),
        _ => return Err(Error::Invalid.into()),
    };
    link.call(remote, data)?;
    Ok(())
}

fn merge(
    link: &mut Link<'_, '_, '_, '_>,
    kind: &str,
    data: &Value,
    conflicts: &mut Vec<Value>,
) -> Flow<usize> {
    let mut blocked = BTreeSet::new();
    let mut phone = collect(link, false, kind, &mut blocked)?;
    let mut server = collect(link, true, kind, &mut blocked)?;
    let prefix = format!("{kind}:");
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
        let left = phone.remove(&name).unwrap_or_else(Item::absent);
        let right = server.remove(&name).unwrap_or_else(Item::absent);
        let base = link.book().sync.base.get(&key).cloned();
        let hash = left.hash();
        let other = right.hash();
        let version =
            crate::fingerprint(&json!([key, left.version, right.version, hash, other]).to_string());
        if data["op"] == "resolve" && data["version"] != version {
            continue;
        }
        let to_server = if hash == other {
            true
        } else if data["op"] == "resolve" {
            if kind != "memory" && data["phone"] != true {
                return Err(Error::Denied.into());
            }
            data["phone"] == true
        } else if base.is_none()
            && (right.value.is_null() || (kind == "profile" && right.value == ""))
        {
            true
        } else if base.is_none() && left.value.is_null() && kind == "memory" {
            false
        } else if base.is_none() && left.value.is_null() {
            continue;
        } else if !left.value.is_null() && base.as_ref() == Some(&other) {
            true
        } else if !right.value.is_null() && kind == "memory" && base.as_ref() == Some(&hash) {
            false
        } else {
            conflicts.push(json!({"kind":kind,"name":name,"version":version,
                    "phone":left.value,"server":right.value}));
            continue;
        };

        let (from, to) = if to_server {
            (&left, &right)
        } else {
            (&right, &left)
        };
        if hash != other {
            write(link, to_server, kind, from, to)?;
            changed += 1;
        }
        let ledger = &mut link.book().sync;
        if from.value.is_null() {
            ledger.base.remove(&key);
        } else {
            ledger.base.insert(key, from.hash());
        }
    }
    link.save()?;
    Ok(changed)
}

pub(super) fn manage(link: &mut Link<'_, '_, '_, '_>, data: &Value) -> Flow {
    let op = field(data, "op")?;
    if op == "scope" {
        let kind = field(data, "kind")?;
        if !matches!(kind, "memory" | "profile" | "compression" | "skills") {
            return Err(Error::Invalid.into());
        }
        let ledger = &mut link.book().sync;
        if data["enabled"] == true {
            ledger.scope.insert(kind.into());
        } else {
            ledger.scope.remove(kind);
            ledger
                .base
                .retain(|key, _| !key.starts_with(&format!("{kind}:")));
        }
        link.save()?;
    }
    let scope = link.book().sync.scope.clone();
    let mut conflicts = Vec::new();
    let mut changed = 0;
    if matches!(op, "sync" | "resolve") {
        if op == "sync" {
            changed += super::bindings::refresh(link)?;
        }
        for kind in &scope {
            if op == "resolve" && data["kind"] != *kind {
                continue;
            }
            changed += merge(link, kind, data, &mut conflicts)?;
        }
        if op == "resolve" && changed == 0 {
            return Err(Error::Stale.into());
        }
    }
    Ok(
        json!({"scope":scope,"changed":changed,"conflicts":conflicts,"services":link.book().sync.services}),
    )
}
