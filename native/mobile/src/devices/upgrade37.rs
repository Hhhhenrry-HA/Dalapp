//! Offline only, at the 37 handover. Never import old tool or assistant grants.
mod installations;
mod services;
use super::*;
use dalapp_kernel::{
    Credential, Home,
    resources::upgrade37::{Services37, Ssh37, SshBatch},
};

// Only the pending 35–37 directory, never a modern grant or a login secret.
// Retire on confirmed handover or removal of the originating SSH profile.
#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Roster {
    pub(super) server: String,
    pub(super) people: Vec<String>,
}

pub(super) fn restore_rosters(s: &mut Settings<'_, '_, '_>, req: &Value) -> Result<Value> {
    let rows = req["rows"].as_array().ok_or(Error::Content)?;
    for row in rows {
        let id = field(row, "id")?;
        let pin = field(row, "pin")?;
        let Some(account) = s
            .accounts
            .values_mut()
            .find(|a| a.profile_key() == Some(id))
        else {
            continue;
        };
        if account.management.is_some() || account.pin != pin || !account.valid_pin() {
            continue;
        }
        let roster: Roster = serde_json::from_value(row.clone()).map_err(|_| Error::Content)?;
        if roster.server.is_empty() || roster.people.iter().any(|name| name.trim().is_empty()) {
            return Err(Error::Content);
        }
        account.profile.as_mut().ok_or(Error::Storage)?.handover = Some(roster);
    }
    save(s.env, s.vault, &s.key, &s.accounts)?;
    Ok(json!({"status":"ok"}))
}

pub(crate) fn restore(
    env: &mut JNIEnv,
    vault: &JObject,
    unlock: &JObject,
    home: &Home,
    owner: &Credential,
    rows: Option<&mut SshBatch>,
    old: Services37,
) -> Result<()> {
    let mut partial = false;
    if let Some(rows) = rows {
        retain_valid(
            &mut partial,
            restore_ssh(env, vault, unlock, home.identity(owner)?, rows),
        )?;
    }
    if !old.is_empty() {
        retain_valid(
            &mut partial,
            crate::speech::restore37(env, vault, unlock, old.speech.as_deref(), old.rate),
        )?;
        services::restore(env, vault, unlock, home, owner, old, &mut partial)?;
    }
    if partial { Err(Error::Content) } else { Ok(()) }
}

// A malformed or locked old entry must not stop other channels. Storage
// failures are different: never mark the handover complete after one.
fn retain_valid(partial: &mut bool, result: Result<()>) -> Result<()> {
    match result {
        Err(Error::Content | Error::Invalid | Error::Budget) => {
            *partial = true;
            Ok(())
        }
        other => other,
    }
}

fn restore_ssh(
    env: &mut JNIEnv,
    vault: &JObject,
    unlock: &JObject,
    home: &str,
    batch: &mut SshBatch,
) -> Result<()> {
    let key = accounts_key(home);
    let mut accounts = load_accounts(env, vault, &key)?;
    let mut pending = None;
    let rows = std::mem::take(&mut batch.rows);
    let ids: std::collections::BTreeSet<_> = rows.iter().map(|r| r.id.clone()).collect();
    let changed = merge_pending(&mut accounts, rows, &batch.restored, |data| {
        Ok(secret(load_bytes(env, unlock, data)?, &mut pending))
    })?;
    if changed {
        save(env, vault, &key, &accounts)?;
        let reopened = load_accounts(env, vault, &key)?;
        if serde_json::to_vec(&reopened).map_err(|_| Error::Storage)?
            != serde_json::to_vec(&accounts).map_err(|_| Error::Storage)?
        {
            return Err(Error::Storage);
        }
    }
    batch.restored.extend(
        accounts
            .values()
            .filter_map(Account::profile_key)
            .filter(|id| ids.contains(*id))
            .map(str::to_owned),
    );
    // Commit the readable rows before reporting the SSH group as retryable.
    pending.map_or(Ok(()), Err)
}

fn secret(bytes: Option<Vec<u8>>, pending: &mut Option<Error>) -> Option<String> {
    let Some(bytes) = bytes else {
        *pending = Some(Error::Locked);
        return None;
    };
    match String::from_utf8(bytes) {
        Ok(text) if !text.is_empty() => Some(text),
        _ => {
            pending.get_or_insert(Error::Content);
            None
        }
    }
}

#[cfg(test)]
fn merge(
    accounts: &mut Accounts,
    rows: Vec<Ssh37>,
    open: impl FnMut(&str) -> Result<Option<String>>,
) -> Result<bool> {
    merge_pending(accounts, rows, &Default::default(), open)
}

fn merge_pending(
    accounts: &mut Accounts,
    rows: Vec<Ssh37>,
    restored: &std::collections::BTreeSet<String>,
    mut open: impl FnMut(&str) -> Result<Option<String>>,
) -> Result<bool> {
    let mut changed = false;
    let mut retained = BTreeMap::new();
    // 37 wrote an empty field for an absent secret. A nonempty ciphertext
    // that the phone cannot open must not claim the profile's identity.
    let mut read = |cipher: &str| {
        if cipher.is_empty() {
            Ok(Some(String::new()))
        } else {
            open(cipher)
        }
    };
    for row in rows {
        let mut account = Account::new(&row.name, &row.host, row.port, &row.user)?;
        let login = account.login_id();
        // 39 retained the newest row per login in this exact SQL order.
        // Do not restore a deleted login or import a profile twice on retry.
        let first = !retained.contains_key(&login);
        let keep = *retained.entry(login.clone()).or_insert_with(|| {
            !row.directories_only
                || accounts
                    .get(&login)
                    .is_some_and(|current| current.profile_key().is_none_or(|key| key == row.id))
        });
        if !keep
            || restored.contains(&row.id)
            || accounts
                .values()
                .any(|a| a.profile_key() == Some(row.id.as_str()))
        {
            continue;
        }
        // An unsupported old path must remain editable but must never
        // silently open the home folder, or block another account's import.
        let root = files::root(&row.root);
        let needs_edit = root.is_none();
        account.root = root.unwrap_or(row.root);
        account.pin = row.pin;
        if needs_edit
            || !account.valid_pin()
            || accounts.values().any(|old| {
                old.host == account.host
                    && old.port == account.port
                    && !old.pin.is_empty()
                    && old.pin != account.pin
            })
        {
            account.pin.clear();
        }
        if row.private_key {
            let Some(pem) = read(&row.key)? else { continue };
            if !pem.trim().is_empty() {
                let Some(phrase) = read(&row.phrase)? else {
                    continue;
                };
                account.key = pem;
                account.password = phrase;
            }
        } else {
            let Some(password) = read(&row.password)? else {
                continue;
            };
            account.password = password;
        }
        if row.directories_only && first && account.root.is_empty() {
            // 39 could leave a login without its locked secret. Fill only
            // that untouched empty slot; never restore trust or replace an edit.
            if let Some(current) = accounts.get_mut(&login)
                && current.profile.is_none()
            {
                if !current.has_secret()
                    && current.management.is_none()
                    && current.name == account.name
                    && (current.pin.is_empty() || current.pin == account.pin)
                {
                    current.key.clone_from(&account.key);
                    current.password.clone_from(&account.password);
                }
                if current.key != account.key || current.password != account.password {
                    continue;
                }
                current.profile = Some(Profile {
                    key: row.id,
                    number: 1,
                    handover: None,
                });
                changed = true;
            }
            continue;
        }
        account.assign_profile(accounts, None, Some(row.id))?;
        accounts.insert(account.id(), account);
        changed = true;
    }
    Ok(changed)
}

#[cfg(test)]
#[test]
fn old_logins_are_owner_only_and_cannot_overwrite_current_credentials() -> Result<()> {
    let row = |user: &str, private_key| Ssh37 {
        id: user.into(),
        name: "Work".into(),
        host: "guest.invalid".into(),
        port: 2222,
        user: user.into(),
        root: String::new(),
        directories_only: false,
        pin: format!("SHA256:{}", "A".repeat(43)),
        private_key,
        key: "sealed-key".into(),
        password: "sealed-password".into(),
        phrase: "sealed-phrase".into(),
    };
    let mut accounts = Accounts::new();
    let mut current = Account::new("Current", "guest.invalid", 2222, "ubuntu")?;
    current.password = "keep".into();
    accounts.insert(current.id(), current);
    let mut pending = row("guest", false);
    pending.pin.clear();
    let mut missing = row("locked", true);
    missing.phrase = "missing".into();
    merge(
        &mut accounts,
        vec![row("ubuntu", false), row("key", true), pending, missing],
        |cipher| Ok(cipher.strip_prefix("sealed-").map(str::to_owned)),
    )?;
    assert_eq!(accounts["ubuntu@guest.invalid:2222"].password, "keep");
    let key = &accounts["key@guest.invalid:2222"];
    assert!(key.verified(&key.id()) && key.management.is_none());
    assert_eq!(key.key, "key");
    assert_eq!(key.password, "phrase");
    assert!(key.public().get("password").is_none() && key.public().get("key").is_none());
    let guest = &accounts["guest@guest.invalid:2222"];
    assert!(guest.has_secret() && !guest.verified(&guest.id()));
    assert!(!accounts.contains_key("locked@guest.invalid:2222"));
    // 不同目录合并会把主人的写入送错位置，用户已删的登录不得重新出现。
    let directory = |user: &str, root: &str| Ssh37 {
        id: format!("{user}:{root}"),
        directories_only: true,
        root: root.into(),
        ..row(user, false)
    };
    merge(
        &mut accounts,
        vec![
            directory("ubuntu", "/srv/a"),
            directory("ubuntu", "/srv/b"),
            directory("gone", "/srv/a"),
        ],
        |_| Ok(Some("old".into())),
    )?;
    assert_eq!(accounts["ubuntu@guest.invalid:2222"].password, "keep");
    assert_eq!(
        accounts["ubuntu@guest.invalid:2222 · /srv/a"].root,
        "/srv/a"
    );
    assert_eq!(
        accounts["ubuntu@guest.invalid:2222 · /srv/b"].root,
        "/srv/b"
    );
    assert!(!accounts.values().any(|v| v.user == "gone"));
    // 39 的旧登录已经改过密码，同目录被折叠的其他私钥仍需恢复；重试不能重复导入。
    let profiles = || {
        vec![
            Ssh37 {
                id: "latest".into(),
                ..directory("ubuntu", "")
            },
            Ssh37 {
                id: "older".into(),
                private_key: true,
                ..directory("ubuntu", "~")
            },
        ]
    };
    let mut upgraded = Accounts::new();
    let mut changed = Account::new("Current", "guest.invalid", 2222, "ubuntu")?;
    changed.password = "new".into();
    upgraded.insert(changed.id(), changed);
    merge(&mut upgraded, profiles(), |cipher| Ok(Some(cipher.into())))?;
    assert!(!merge(&mut upgraded, profiles(), |cipher| Ok(Some(
        cipher.into()
    )))?);
    assert_eq!(upgraded.len(), 2);
    assert_eq!(upgraded["ubuntu@guest.invalid:2222"].password, "new");
    let other = upgraded
        .values()
        .find(|a| a.profile_key() == Some("older"))
        .unwrap();
    assert_eq!(other.key, "sealed-key");
    assert!(other.management.is_none());
    Ok(())
}

// 旧密钥暂时不可用时应先恢复其他连接；恢复后不得覆盖新密码、恢复撤权或吞掉重试。
#[cfg(test)]
#[test]
fn locked_secrets_wait_without_consuming_a_profile_or_restoring_trust() -> Result<()> {
    let row = |user: &str| Ssh37 {
        id: user.into(),
        name: "Work".into(),
        host: "guest.invalid".into(),
        port: 22,
        user: user.into(),
        root: String::new(),
        directories_only: false,
        pin: format!("SHA256:{}", "A".repeat(43)),
        password: "password".into(),
        private_key: false,
        key: String::new(),
        phrase: String::new(),
    };
    let rows = || {
        vec![
            row("password"),
            Ssh37 {
                private_key: true,
                key: "key".into(),
                phrase: "phrase".into(),
                ..row("key")
            },
            Ssh37 {
                password: String::new(),
                ..row("manual")
            },
            Ssh37 {
                directories_only: true,
                ..row("upgraded")
            },
            Ssh37 {
                directories_only: true,
                ..row("removed")
            },
        ]
    };
    let mut accounts = Accounts::new();
    let upgraded = Account::new("Work", "guest.invalid", 22, "upgraded")?;
    let login = upgraded.id();
    accounts.insert(login.clone(), upgraded);
    let mut pending = None;
    assert!(merge(&mut accounts, rows(), |cipher| {
        assert!(!cipher.is_empty());
        Ok(secret(
            (cipher == "key").then(|| b"key".to_vec()),
            &mut pending,
        ))
    })?);
    assert!(matches!(pending, Some(Error::Locked)));
    assert_eq!(accounts.len(), 2);
    assert_eq!(accounts[&login].profile_key(), None);
    assert!(!accounts["manual@guest.invalid:22"].has_secret());
    assert!(merge(&mut accounts, rows(), |cipher| Ok(Some(
        cipher.into()
    )))?);
    assert_eq!(accounts.len(), 4);
    assert_eq!(accounts[&login].password, "password");
    assert!(accounts[&login].pin.is_empty() && accounts[&login].management.is_none());
    assert_eq!(accounts["key@guest.invalid:22"].password, "phrase");
    assert_eq!(accounts["password@guest.invalid:22"].password, "password");
    assert!(!accounts.contains_key("removed@guest.invalid:22"));
    assert!(!merge(&mut accounts, rows(), |_| panic!(
        "already restored"
    ))?);
    // A login deliberately removed while another key was locked stays gone.
    accounts.remove("manual@guest.invalid:22");
    let done = std::collections::BTreeSet::from(["manual".to_owned()]);
    assert!(!merge_pending(&mut accounts, rows(), &done, |_| panic!(
        "already restored"
    ))?);
    assert!(!accounts.contains_key("manual@guest.invalid:22"));
    Ok(())
}
