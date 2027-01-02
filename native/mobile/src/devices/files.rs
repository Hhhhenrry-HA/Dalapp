//! Owner-only file access. No assistant grant or executable command is created.
mod sftp;
use super::{Account, Editor, Settings, fingerprint};
use dalapp_kernel::{Error, Result};
use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum RemoteFileProblem {
    Connection,
    Changed,
    Login,
    Key,
    NoSftp,
    Unavailable,
    RootMissing,
    WriteUnsupported,
    Invalid,
    NotText,
    NotRegular,
    ReadOnly,
    Access,
    Large,
    Exists,
    Missing,
    Conflict,
    Unconfirmed,
}

#[derive(Serialize)]
pub(crate) struct RemoteFileEntry {
    name: String,
    path: String,
    directory: bool,
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
pub(crate) enum RemoteFileReply {
    Permission {
        host: String,
    },
    Listing {
        entries: Vec<RemoteFileEntry>,
        after: Option<String>,
        up: Option<String>,
    },
    Document {
        path: String,
        text: String,
        nonce: u64,
    },
    DirectoryCreated,
    Failed {
        problem: RemoteFileProblem,
    },
}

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

fn expected<'a>(editor: &'a Editor, account: &Account, path: &str, nonce: u64) -> Result<&'a str> {
    let document = editor
        .document
        .as_ref()
        .filter(|file| {
            file.account == account.id()
                && file.pin == account.pin
                && file.path == path
                && nonce == file.nonce
        })
        .ok_or(Error::Stale)?;
    Ok(&document.version)
}

pub(super) fn request(
    settings: &Settings<'_, '_, '_>,
    editor: &mut Editor,
    account: &Account,
    input: super::protocol::RemoteFileAction,
) -> Result<RemoteFileReply> {
    use super::protocol::RemoteFileAction::*;
    use sftp::{Operation, Outcome};
    let (path, operation) = match &input {
        List { path, after } => {
            if after.as_deref().is_some_and(|name| !valid_name(name)) {
                return Err(Error::Invalid);
            }
            (
                path.clone(),
                Operation::List {
                    after: after.as_deref().unwrap_or_default(),
                },
            )
        }
        Read { path } => (path.clone(), Operation::Read),
        Mkdir { path, name } => {
            if !valid_name(name) {
                return Err(Error::Invalid);
            }
            (join(path, name), Operation::Mkdir)
        }
        Create { path, name, text } => {
            if !valid_name(name) {
                return Err(Error::Invalid);
            }
            (
                join(path, name),
                Operation::Write {
                    text,
                    expected: None,
                },
            )
        }
        Save { path, nonce, text } => (
            path.clone(),
            Operation::Write {
                text,
                expected: Some(expected(editor, account, path, *nonce)?),
            },
        ),
    };
    let parts = components(&path, matches!(operation, Operation::List { .. }))?;
    if let Operation::Write { text, .. } = &operation {
        if text.len() > LIMIT {
            return Ok(RemoteFileReply::Failed {
                problem: RemoteFileProblem::Large,
            });
        }
        if text.contains('\0') {
            return Err(Error::Invalid);
        }
    }
    // No transparent retries: the server may already have committed.
    Ok(match sftp::request(settings, account, &parts, operation)? {
        Outcome::Failed(problem) => RemoteFileReply::Failed { problem },
        Outcome::Listing { entries, more } => {
            // The SFTP listing already orders, filters and bounds entries.
            let after = if more {
                Some(entries.last().ok_or(Error::Content)?.0.clone())
            } else {
                None
            };
            let entries = entries
                .into_iter()
                .map(|(name, directory)| RemoteFileEntry {
                    path: join(&path, &name),
                    name,
                    directory,
                })
                .collect();
            let up = (!path.is_empty()).then(|| {
                path.rsplit_once('/')
                    .map_or("", |(parent, _)| parent)
                    .to_owned()
            });
            editor.document = None;
            RemoteFileReply::Listing { entries, after, up }
        }
        Outcome::DirectoryCreated => RemoteFileReply::DirectoryCreated,
        Outcome::Document { text, version } => {
            if text.len() > LIMIT || text.contains('\0') {
                return Err(Error::Content);
            }
            if version
                .split_once(':')
                .is_none_or(|(digest, _)| digest != fingerprint(&text))
            {
                return Err(Error::Unconfirmed);
            }
            editor.nonce += 1;
            editor.document = Some(Opened {
                nonce: editor.nonce,
                account: account.id(),
                pin: account.pin.clone(),
                path: path.clone(),
                version,
            });
            RemoteFileReply::Document {
                path,
                text,
                nonce: editor.nonce,
            }
        }
    })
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
        assert_eq!(expected(&editor, &account, path, 9).unwrap(), "seen");
        assert!(expected(&editor, &account, path, 8).is_err());
        assert!(expected(&editor, &account, "other", 9).is_err());
        account.root = "/elsewhere".into();
        assert!(expected(&editor, &account, path, 9).is_err());
        account.root.clear();
        account.pin = "second".into();
        assert!(expected(&editor, &account, path, 9).is_err());
    }
}
