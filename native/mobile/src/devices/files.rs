//! Owner-only file access. No assistant grant or executable command is created.
mod sftp;
use super::{Account, Editor, Settings, field, fingerprint};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

const LIMIT: usize = 128 * 1024;

pub(super) struct Opened {
    nonce: u64,
    account: String,
    pin: String,
    path: String,
    version: String,
}

fn valid_name(name: &str) -> bool {
    !matches!(name, "" | "." | "..")
        && name.len() <= 255
        && !name.chars().any(|c| {
            c.is_control()
                || matches!(c, '/' | '\\' |
            '\u{061c}' | '\u{200b}'..='\u{200f}' | '\u{202a}'..='\u{202e}' |
            '\u{2066}'..='\u{2069}' | '\u{feff}')
        })
}

fn components(path: &str, root: bool) -> Result<Vec<&str>> {
    if root && path.is_empty() {
        return Ok(vec![]);
    }
    if path.len() > 4095 || !path.split('/').all(valid_name) {
        return Err(Error::Invalid);
    }
    Ok(path.split('/').collect())
}

/// Empty means the login home. Relative directories are always relative to
/// that home, not to a previous terminal or file browser visit.
pub(super) fn root(input: &str) -> Option<String> {
    let raw = input.trim();
    let absolute = raw.starts_with('/');
    let raw = raw
        .strip_prefix("~/")
        .unwrap_or(if raw == "~" { "" } else { raw });
    let mut root = if absolute {
        String::from("/")
    } else {
        String::new()
    };
    for part in raw.split('/').filter(|s| !matches!(*s, "" | ".")) {
        if !valid_name(part) {
            return None;
        }
        if !root.is_empty() && root != "/" {
            root.push('/');
        }
        root.push_str(part);
    }
    (root.len() <= 4095).then_some(root)
}

fn expected<'a>(
    editor: &'a Editor,
    account: &Account,
    path: &str,
    nonce: &Value,
) -> Result<&'a str> {
    let document = editor
        .document
        .as_ref()
        .filter(|file| {
            file.account == account.id()
                && file.pin == account.pin
                && file.path == path
                && nonce.as_u64() == Some(file.nonce)
        })
        .ok_or(Error::Stale)?;
    Ok(&document.version)
}

pub(super) fn request(
    settings: &Settings<'_, '_, '_>,
    editor: &mut Editor,
    account: &Account,
    req: &Value,
) -> Result<Value> {
    let op = field(req, "method")?;
    let folder = field(req, "path")?;
    let selected;
    let path = if matches!(op, "mkdir" | "create") {
        let name = field(req, "name")?;
        if !valid_name(name) {
            return Err(Error::Invalid);
        }
        selected = join(folder, name);
        selected.as_str()
    } else {
        folder
    };
    let parts = components(path, op == "list")?;
    let mut plan = json!({"method":op});
    match op {
        "list" => {
            if let Some(after) = req.get("after") {
                let after = after
                    .as_str()
                    .filter(|s| valid_name(s))
                    .ok_or(Error::Invalid)?;
                plan["after"] = json!(after);
            }
        }
        "read" | "mkdir" => (),
        "save" | "create" => {
            if op == "save" {
                plan["expected"] = json!(expected(editor, account, path, &req["nonce"])?);
            }
            let text = field(req, "text")?;
            if text.len() > LIMIT {
                return Ok(json!({"status":"large"}));
            }
            if text.contains('\0') {
                return Err(Error::Invalid);
            }
            plan["text"] = json!(text);
        }
        _ => return Err(Error::Invalid),
    }
    // No transparent retries: the server may already have committed.
    let mut reply = sftp::request(settings, account, &parts, &plan)?;
    if reply["status"] != "ok" {
        return Ok(reply);
    }
    if op == "list" {
        let entries = reply["entries"].as_array_mut().ok_or(Error::Content)?;
        let mut previous = req["after"].as_str().unwrap_or_default().to_owned();
        for entry in entries.iter_mut() {
            let name = field(entry, "name")?;
            if !valid_name(name) || name <= previous.as_str() || !entry["directory"].is_boolean() {
                return Err(Error::Content);
            }
            previous = name.to_owned();
            entry["path"] = json!(join(folder, &previous));
        }
        let empty = entries.is_empty();
        if !reply["more"].is_boolean() || (reply["more"] == true && empty) {
            return Err(Error::Content);
        }
        if reply["more"] == true {
            reply["after"] = json!(previous);
        }
        if !folder.is_empty() {
            reply["up"] = json!(folder.rsplit_once('/').map_or("", |(parent, _)| parent));
        }
        editor.document = None;
        return Ok(reply);
    }
    if op == "mkdir" {
        return Ok(reply);
    }
    let text = field(if op == "read" { &reply } else { req }, "text")?;
    if text.len() > LIMIT || text.contains('\0') {
        return Err(Error::Content);
    }
    let version = field(&reply, "version")?;
    if version
        .split_once(':')
        .is_none_or(|(digest, _)| digest != fingerprint(text))
    {
        return Err(Error::Unconfirmed);
    }
    editor.nonce += 1;
    editor.document = Some(Opened {
        nonce: editor.nonce,
        account: account.id(),
        pin: account.pin.clone(),
        path: path.to_owned(),
        version: version.to_owned(),
    });
    reply["nonce"] = json!(editor.nonce);
    reply["path"] = json!(path);
    Ok(reply)
}

fn join(folder: &str, name: &str) -> String {
    if folder.is_empty() {
        name.to_owned()
    } else {
        format!("{folder}/{name}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn remote_writes_are_bound_to_the_open_file_and_server() {
        assert_eq!(root("./").as_deref(), Some(""));
        assert_eq!(root("~//project").as_deref(), Some("project"));
        assert_eq!(root("/srv/./data/").as_deref(), Some("/srv/data"));
        assert!(root("../escape").is_none());
        for path in [
            "",
            "/a",
            "../a",
            "one/../two",
            "one//two",
            "one/.",
            "a\u{202e}b",
        ] {
            assert!(components(path, false).is_err());
        }
        let mut account = Account {
            profile: None,
            name: String::new(),
            root: String::new(),
            user: "me".into(),
            host: "server".into(),
            port: 22,
            pin: "first".into(),
            key: String::new(),
            password: String::new(),
            management: None,
        };
        let path = "一/二";
        let editor = Editor {
            nonce: 9,
            document: Some(Opened {
                nonce: 9,
                account: account.id(),
                pin: account.pin.clone(),
                path: path.into(),
                version: "seen".into(),
            }),
            ..Editor::default()
        };
        assert_eq!(
            expected(&editor, &account, path, &json!(9)).unwrap(),
            "seen"
        );
        assert!(expected(&editor, &account, path, &json!(8)).is_err());
        assert!(expected(&editor, &account, "other", &json!(9)).is_err());
        account.root = "/elsewhere".into();
        assert!(expected(&editor, &account, path, &json!(9)).is_err());
        account.root.clear();
        account.pin = "second".into();
        assert!(expected(&editor, &account, path, &json!(9)).is_err());
    }
}
