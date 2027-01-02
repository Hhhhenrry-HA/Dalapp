//! Only a managed, restricted key may be edited. Other bytes in the account's
//! authorized_keys (including comments and non-UTF-8 data) survive unchanged.
use super::*;
use base64::{Engine as _, engine::general_purpose::STANDARD};

const FILE: &str = "authorized_keys";
const ALGORITHM: &str = "ecdsa-sha2-nistp256";

fn keys(user: &Account) -> Result<Vec<u8>> {
    let dir = user.home.join(".ssh");
    if !exists(&dir)? {
        return Ok(Vec::new());
    }
    private(&dir)?;
    let path = dir.join(FILE);
    if !exists(&path)? {
        return Ok(Vec::new());
    }
    read(&path, LIMIT, &[0o600, 0o644])
}
fn replace(user: &Account, previous: &[u8], updated: &[u8]) -> Result<()> {
    if previous == updated {
        return Ok(());
    }
    let dir = user.ensure(".ssh")?;
    private(&dir)?;
    require(
        updated.len() <= LIMIT && keys(user)? == previous,
        "MEMBER_KEYS",
    )?;
    write_atomic(&dir, FILE, updated)
}
fn append(lines: &mut Vec<u8>, line: &str) {
    if !lines.is_empty() && !lines.ends_with(b"\n") {
        lines.push(b'\n');
    }
    lines.extend_from_slice(line.as_bytes());
}
fn blob(key: &str) -> Result<Vec<u8>> {
    let decoded = STANDARD
        .decode(key)
        .map_err(|_| Failure::new("key", "MEMBER"))?;
    require(STANDARD.encode(&decoded) == key, "MEMBER")?;
    Ok(decoded)
}
pub(super) fn fingerprint(key: &str) -> Result<String> {
    let bytes = blob(key)?;
    require(
        bytes.len() == 104
            && bytes.starts_with(b"\0\0\0\x13ecdsa-sha2-nistp256\0\0\0\x08nistp256\0\0\0\x41\x04"),
        "MEMBER",
    )?;
    Ok(digest(&bytes))
}
fn login(key: &str, id: &str, token: &str) -> Result<String> {
    artifact::slot_pin(token)?;
    require(hex(id, 32), "MEMBER")?;
    fingerprint(key)?;
    Ok(format!(
        "restrict,command=\"{INSTALL}/slots/{token}/{PROGRAM} member {id}\" {ALGORITHM} {key} dalapp-{id}\n"
    ))
}
pub(super) fn present(user: &Account, token: &str, entries: &Entries) -> Result<Vec<String>> {
    let current = keys(user)?;
    let mut active = Vec::new();
    for (id, member) in entries {
        if let Some(key) = member.key.as_deref() {
            let expected = login(key, id, token)?;
            if current
                .split_inclusive(|b| *b == b'\n')
                .any(|line| line == expected.as_bytes())
            {
                active.push(id.clone());
            }
        }
    }
    Ok(active)
}
pub(super) fn add(user: &Account, id: &str, key: &str, token: &str) -> Result<()> {
    require(!user.isolated, "MEMBER_LOGIN_REQUIRED")?;
    let previous = keys(user)?;
    require(
        !previous.windows(key.len()).any(|w| w == key.as_bytes()),
        "MEMBER_KEYS",
    )?;
    let mut updated = previous.clone();
    append(&mut updated, &login(key, id, token)?);
    replace(user, &previous, &updated)
}

/// A switch changes only an existing restricted line whose public key and
/// token exactly match the registry. A manually removed key stays removed.
pub(super) fn update(
    user: &Account,
    entries: &Entries,
    ids: &[String],
    new_slot: Option<&str>,
) -> Result<()> {
    if ids.is_empty() {
        return Ok(());
    }
    let previous = keys(user)?;
    let mut updated = Vec::with_capacity(previous.len());
    for line in previous.split_inclusive(|b| *b == b'\n') {
        let id = std::str::from_utf8(line)
            .ok()
            .and_then(|s| s.strip_prefix("restrict,command=\""))
            .and_then(|s| s.strip_suffix('\n'))
            .and_then(|s| s.rsplit_once(" dalapp-"))
            .map(|(_, id)| id)
            .filter(|id| ids.iter().any(|s| s.as_str() == *id));
        if let Some(id) = id
            && let Some(entry) = entries.get(id)
            && let Some(key) = entry.key.as_deref()
            && line.ends_with(format!(" {id}\" {ALGORITHM} {key} dalapp-{id}\n").as_bytes())
        {
            if let Some(token) = new_slot
                && entry.enabled
                && !user.isolated
            {
                updated.extend_from_slice(login(key, id, token)?.as_bytes());
            }
            continue;
        }
        updated.extend_from_slice(line);
    }
    replace(user, &previous, &updated)
}

const PREFIX: &str = "restrict,port-forwarding,permitlisten=\"127.0.0.1:";
const RULE: &str = "\",permitopen=\"127.0.0.1:1\",command=\"/bin/false\" ssh-ed25519 ";
fn relay_key(key: &str) -> bool {
    key.len() == 68
        && blob(key)
            .is_ok_and(|raw| raw.len() == 51 && raw.starts_with(b"\0\0\0\x0bssh-ed25519\0\0\0 "))
}
fn relay_line(line: &[u8]) -> Option<(&str, u16)> {
    let body = std::str::from_utf8(line)
        .ok()?
        .strip_suffix('\n')?
        .strip_prefix(PREFIX)?;
    let (port, rest) = body.split_once(RULE)?;
    let (key, desktop) = rest.split_once(" dalapp-relay-")?;
    let number = port.parse::<u16>().ok()?;
    (port == number.to_string() && number >= 49152 && hex(desktop, 32) && relay_key(key))
        .then_some((desktop, number))
}
pub(in crate::management) fn has_relay(user: &Account) -> Result<bool> {
    Ok(keys(user)?
        .split_inclusive(|b| *b == b'\n')
        .any(|line| relay_line(line).is_some()))
}
pub(in crate::management) fn relay(user: &Account, data: &Value) -> Result<Value> {
    let desktop = field(data, "desktop")?;
    require(hex(desktop, 32), "INPUT")?;
    let operation = field(data, "op")?;
    require(matches!(operation, "add" | "remove"), "INPUT")?;
    let enabled = operation == "add";
    require(!enabled || !user.isolated, "MEMBER_LOGIN_REQUIRED")?;
    let previous = keys(user)?;
    let mut updated = Vec::with_capacity(previous.len());
    let port = data["port"].as_u64();
    for line in previous.split_inclusive(|b| *b == b'\n') {
        if let Some((home, number)) = relay_line(line) {
            if home == desktop {
                continue;
            }
            require(!enabled || Some(number as u64) != port, "RELAY_PORT")?;
        }
        updated.extend_from_slice(line);
    }
    if enabled {
        let key = field(data, "key")?;
        let port = port
            .filter(|n| (49152..=65535).contains(n))
            .ok_or_else(|| Failure::new("relay", "RELAY_PORT"))?;
        require(relay_key(key), "INPUT")?;
        require(
            !updated.windows(key.len()).any(|w| w == key.as_bytes()),
            "MEMBER_KEYS",
        )?;
        append(
            &mut updated,
            &format!("{PREFIX}{port}{RULE}{key} dalapp-relay-{desktop}\n"),
        );
    }
    replace(user, &previous, &updated)?;
    Ok(serde_json::to_value(
        dalapp_resident::management::RelayReceipt { desktop, enabled },
    )?)
}
