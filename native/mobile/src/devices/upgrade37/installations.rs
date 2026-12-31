//! v37 retained only a remote directory handle, not an executable grant
//! or the package digest. The owner must verify it before any test start.
use super::{Account, Accounts, Credential, Error, Home, Result, Services37, load_bytes, save};
use dalapp_resident::mcp_sources;
use jni::{JNIEnv, objects::JObject};
use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Deserialize)]
struct Target37 {
    id: String,
    host: String,
    port: u16,
    username: String,
    fingerprint: String,
}

#[derive(Deserialize)]
struct Install37 {
    id: String,
    target: Target37,
    pkg: String,
    version: String,
    entry: String,
    args: Vec<String>,
}

impl Install37 {
    fn plan(self, old: &Services37, accounts: &Accounts) -> Result<Value> {
        let target = self.target;
        let mut account = Account::new("", &target.host, target.port, &target.username)?;
        account.pin = target.fingerprint;
        if let Some(root) = old.roots.get(&target.id) {
            account.root = super::files::root(root).ok_or(Error::Content)?;
        }
        // The same SSH endpoint and pin can legitimately have several
        // credentials. Never bind an installation to a neighbouring profile.
        account.profile = accounts
            .values()
            .find(|a| a.profile_key() == Some(target.id.as_str()))
            .and_then(|a| a.profile.clone());
        if !account.valid_pin()
            || self.version == "latest"
            || self.entry.is_empty()
            || self.entry.len() > 128
            || !self
                .entry
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
        {
            return Err(Error::Content);
        }
        let mut args = self.args;
        args.insert(0, format!("{}@{}", self.pkg, self.version));
        let mut plan = mcp_sources(&json!({"command":"npx","args":args}).to_string())?
            .into_iter()
            .next()
            .ok_or(Error::Content)?;
        if plan["package"] != self.pkg || plan["version"] != self.version {
            return Err(Error::Content);
        }
        plan["id"] = json!(self.id);
        plan["entry"] = json!(self.entry);
        plan["op"] = json!("start");
        plan["account"] = json!(account.id());
        plan["profile"] = json!(crate::fingerprint(&target.id));
        plan["pin"] = json!(account.pin);
        Ok(plan)
    }
}

pub(super) fn register(
    env: &mut JNIEnv,
    vault: &JObject,
    home: &Home,
    owner: &Credential,
    old: &Services37,
    accounts: &Accounts,
    row: Value,
) -> Result<()> {
    let entry: Install37 = serde_json::from_value(row).map_err(|_| Error::Content)?;
    let plan = entry.plan(old, accounts)?;
    let id = super::field(&plan, "id")?;
    let name = super::field(&plan, "package")?
        .chars()
        .take(160)
        .collect::<String>();
    Services37::register_installation(home, owner, id, &name, super::LABEL, |item| {
        if load_bytes(env, vault, &item.id)?.is_none() {
            save(env, vault, &item.id, &plan)?;
        }
        let data = load_bytes(env, vault, &item.id)?.ok_or(Error::Storage)?;
        if serde_json::from_slice::<Value>(&data).map_err(|_| Error::Storage)? != plan {
            return Err(Error::Storage);
        }
        Ok(())
    })
}

// 同一账号和目录的多把私钥必须各自找回原工具；串用会向另一身份发送命令。
#[cfg(test)]
#[test]
fn restored_tools_stay_with_their_original_login_even_after_reopen_and_replacement() -> Result<()> {
    use super::{Ssh37, installed_account, merge};
    let pin = format!("SHA256:{}", "A".repeat(43));
    let row = |id: &str, key: &str| Ssh37 {
        id: id.into(),
        name: "Work".into(),
        host: "guest.invalid".into(),
        port: 22,
        user: "me".into(),
        root: "/srv".into(),
        directories_only: false,
        pin: pin.clone(),
        password: String::new(),
        key: key.into(),
        phrase: String::new(),
        private_key: true,
    };
    let rows = || vec![row("first", "key-a"), row("second", "key-b")];
    let mut accounts = Accounts::new();
    merge(&mut accounts, rows(), |value| Ok(Some(value.into())))?;
    let mut accounts: Accounts =
        serde_json::from_value(serde_json::to_value(accounts).unwrap()).unwrap();
    assert!(!merge(&mut accounts, rows(), |_| panic!(
        "already imported"
    ))?);
    let mut settings = Services37::default();
    settings.roots.insert("second".into(), "/srv".into());
    let plan = Install37 {
        id: "1".repeat(32),
        entry: "fixture".into(),
        pkg: "fixture".into(),
        version: "1.0.0".into(),
        args: Vec::new(),
        target: Target37 {
            id: "second".into(),
            host: "guest.invalid".into(),
            port: 22,
            username: "me".into(),
            fingerprint: pin.clone(),
        },
    }
    .plan(&settings, &accounts)?;
    assert_eq!(installed_account(&accounts, &plan).unwrap().key, "key-b");
    accounts.remove(plan["account"].as_str().unwrap());
    assert_eq!(accounts.values().next().unwrap().key, "key-a");
    merge(&mut accounts, vec![row("third", "key-c")], |value| {
        Ok(Some(value.into()))
    })?;
    assert!(installed_account(&accounts, &plan).is_none());
    Ok(())
}
