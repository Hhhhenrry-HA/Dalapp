//! Offline only, at the 37 handover. Never import old tool or assistant grants.
use super::*;
use dalapp_kernel::resources::upgrade37::Ssh37;

pub(crate) fn restore(
    env: &mut JNIEnv,
    vault: &JObject,
    unlock: &JObject,
    home: &str,
    rows: Vec<Ssh37>,
) -> Result<()> {
    let key = accounts_key(home);
    let mut accounts = load_accounts(env, vault, &key)?;
    let prior = accounts.len();
    merge(&mut accounts, rows, |data| {
        if data.is_empty() {
            return Ok(Some(String::new()));
        }
        load_bytes(env, unlock, data)?
            .map(|bytes| String::from_utf8(bytes).map_err(|_| Error::Content))
            .transpose()
    })?;
    if accounts.len() != prior {
        save(env, vault, &key, &accounts)?;
        let reopened = load_accounts(env, vault, &key)?;
        if serde_json::to_vec(&reopened).map_err(|_| Error::Storage)?
            != serde_json::to_vec(&accounts).map_err(|_| Error::Storage)?
        {
            return Err(Error::Storage);
        }
    }
    Ok(())
}

fn merge(
    accounts: &mut Accounts,
    rows: Vec<Ssh37>,
    mut open: impl FnMut(&str) -> Result<Option<String>>,
) -> Result<()> {
    for row in rows {
        let mut account = Account::new(&row.name, &row.host, row.port, &row.user)?;
        let id = account.id();
        if accounts.contains_key(&id) {
            continue;
        }
        account.pin = row.pin;
        if !account.valid_pin()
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
            if let Some(pem) = open(&row.key)?
                && !pem.trim().is_empty()
                && let Some(phrase) = open(&row.phrase)?
            {
                account.key = pem;
                account.password = phrase;
            }
        } else if let Some(password) = open(&row.password)? {
            account.password = password;
        }
        accounts.insert(id, account);
    }
    Ok(())
}

#[cfg(test)]
#[test]
fn old_logins_are_owner_only_and_cannot_overwrite_current_credentials() -> Result<()> {
    let row = |user: &str, private_key| Ssh37 {
        name: "Work".into(),
        host: "guest.invalid".into(),
        port: 2222,
        user: user.into(),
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
    assert!(!accounts["locked@guest.invalid:2222"].has_secret());
    Ok(())
}
