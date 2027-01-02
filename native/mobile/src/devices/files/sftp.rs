//! The Android transport opens a raw SFTP subsystem. The owner's root,
//! directory traversal, version checks and commit policy stay here.
mod wire;
use super::super::{Pipe, reply::SshOutcome};
use super::{Account, LIMIT, RemoteFileProblem, Settings, fingerprint, valid_name};
use dalapp_kernel::Result;
use std::collections::BTreeMap;
use wire::*;

type Flow<T> = std::result::Result<T, &'static str>;
const RENAME_ATOMIC: &str = "posix-rename@openssh.com";
const FSYNC: &str = "fsync@openssh.com";
const BLOCK: usize = 32 * 1024;
const UNKNOWN: &str = "unconfirmed";

pub(super) enum Operation<'a> {
    List {
        after: &'a str,
    },
    Read,
    Mkdir,
    Write {
        text: &'a str,
        expected: Option<&'a str>,
    },
}

pub(super) enum Outcome {
    Listing {
        entries: Vec<(String, bool)>,
        more: bool,
    },
    Document {
        text: String,
        version: String,
    },
    DirectoryCreated,
    Failed(RemoteFileProblem),
}

pub(super) fn request(
    settings: &Settings<'_, '_, '_>,
    account: &Account,
    parts: &[&str],
    operation: Operation<'_>,
) -> Result<Outcome> {
    use RemoteFileProblem as Problem;
    let (pipe, response) = Pipe::sftp(&settings.devices.0.network, account)?;
    let refused = match response {
        SshOutcome::Connected { .. } => None,
        SshOutcome::Connection => Some(Problem::Connection),
        SshOutcome::Changed => Some(Problem::Changed),
        SshOutcome::Login => Some(Problem::Login),
        SshOutcome::Key => Some(Problem::Key),
        SshOutcome::NoSftp => Some(Problem::NoSftp),
        SshOutcome::Probe { .. } | SshOutcome::Ok | SshOutcome::NoShell => {
            Some(Problem::Unconfirmed)
        }
    };
    if let Some(problem) = refused {
        return Ok(Outcome::Failed(problem));
    }
    let reply =
        Client::init(pipe).and_then(|mut session| session.request(&account.root, parts, operation));
    Ok(reply.unwrap_or_else(|status| {
        Outcome::Failed(match status {
            "no_sftp" => Problem::NoSftp,
            "root_missing" => Problem::RootMissing,
            "write_unsupported" => Problem::WriteUnsupported,
            "invalid" => Problem::Invalid,
            "not_text" => Problem::NotText,
            "not_regular" => Problem::NotRegular,
            "read_only" => Problem::ReadOnly,
            "access" => Problem::Access,
            "large" => Problem::Large,
            "exists" => Problem::Exists,
            "missing" => Problem::Missing,
            "conflict" => Problem::Conflict,
            _ => Problem::Unconfirmed,
        })
    }))
}

fn child(folder: &str, name: &str) -> String {
    format!("{}/{name}", folder.trim_end_matches('/'))
}

impl Client {
    fn realpath(&mut self, path: &str) -> Flow<String> {
        let mut packet = self.call(REALPATH, field(path), NAME)?;
        if packet.number()? != 1 {
            return Err("access");
        }
        let result = std::str::from_utf8(packet.bytes()?).map_err(|_| "access")?;
        if !result.starts_with('/') || result.contains('\0') {
            return Err("access");
        }
        Ok(result.to_string())
    }

    fn stat(&mut self, path: &str) -> Flow<Attrs> {
        self.call(LSTAT, field(path), ATTRS)?.attrs()
    }

    fn request(
        &mut self,
        root: &str,
        mut parts: &[&str],
        operation: Operation<'_>,
    ) -> Flow<Outcome> {
        let mut parent = self
            .realpath(if root.is_empty() { "." } else { root })
            .map_err(|e| {
                if matches!(e, "missing" | "access") {
                    "root_missing"
                } else {
                    e
                }
            })?;
        let listing = matches!(operation, Operation::List { .. });
        let mut name = "";
        if !listing {
            (name, parts) = parts
                .split_last()
                .map(|(n, rest)| (*n, rest))
                .ok_or("invalid")?;
        }
        for part in parts {
            parent = child(&parent, part);
            if !self.stat(&parent)?.directory() {
                return Err("access");
            }
        }
        if !self.stat(&parent)?.directory() || self.realpath(&parent)? != parent {
            return Err("access");
        }
        let path = child(&parent, name);
        match operation {
            Operation::List { after } => self.list(&parent, after),
            Operation::Read => {
                let (text, version, _) = self.read(&path)?;
                Ok(Outcome::Document { text, version })
            }
            Operation::Mkdir => {
                self.vacant(&path)?;
                self.action(MKDIR, field(&path).int(MODE).int(0o700))?;
                Ok(Outcome::DirectoryCreated)
            }
            Operation::Write { text, expected } => {
                self.commit(&parent, &path, text, expected)?;
                let (saved, version, _) = self.read(&path).map_err(|_| UNKNOWN)?;
                if saved != text {
                    return Err(UNKNOWN);
                }
                Ok(Outcome::Document {
                    text: saved,
                    version,
                })
            }
        }
    }

    fn vacant(&mut self, path: &str) -> Flow<()> {
        match self.stat(path) {
            Err("missing") => Ok(()),
            Ok(_) => Err("exists"),
            Err(e) => Err(e),
        }
    }

    fn list(&mut self, parent: &str, after: &str) -> Flow<Outcome> {
        let handle = self.call(OPENDIR, field(parent), HANDLE)?.bytes()?.to_vec();
        let mut page = BTreeMap::new();
        loop {
            let mut reply = match self.call(READDIR, field(&handle), NAME) {
                Err(EOF) => break,
                value => value?,
            };
            let count = reply.number()?;
            if count == 0 {
                break;
            }
            for _ in 0..count {
                let raw = reply.bytes()?.to_vec();
                reply.bytes()?;
                let attrs = reply.attrs()?;
                let Ok(name) = String::from_utf8(raw) else {
                    continue;
                };
                if !valid_name(&name)
                    || name.as_str() <= after
                    || (!attrs.directory() && !attrs.regular())
                {
                    continue;
                }
                page.insert(name, attrs.directory());
                if page.len() > 101 {
                    page.pop_last();
                }
            }
        }
        self.action(CLOSE, field(handle))?;
        let more = page.len() > 100;
        let entries = page.into_iter().take(100).collect();
        Ok(Outcome::Listing { entries, more })
    }

    fn read(&mut self, path: &str) -> Flow<(String, String, Attrs)> {
        let meta = self.stat(path)?;
        if !meta.regular() || self.realpath(path)? != path {
            return Err("not_regular");
        }
        if meta.size > LIMIT as u64 {
            return Err("large");
        }
        let handle = self
            .call(OPEN, field(path).int(1).int(0), HANDLE)?
            .bytes()?
            .to_vec();
        if self.call(FSTAT, field(&handle), ATTRS)?.attrs()? != meta {
            return Err("conflict");
        }
        let mut data = Vec::new();
        loop {
            let bytes = match self.call(
                READ,
                field(&handle).offset(data.len()).int(BLOCK as u32),
                DATA,
            ) {
                Err(EOF) => break,
                value => value?.bytes()?.to_vec(),
            };
            if bytes.is_empty() || bytes.len() > BLOCK {
                return Err(UNKNOWN);
            }
            if data.len() + bytes.len() > LIMIT {
                return Err("large");
            }
            data.extend(bytes);
        }
        self.action(CLOSE, field(handle))?;
        if self.stat(path)? != meta || data.len() as u64 != meta.size {
            return Err("conflict");
        }
        let text = String::from_utf8(data).map_err(|_| "not_text")?;
        if text.contains('\0') {
            return Err("not_text");
        }
        let version = format!(
            "{}:{}:{}:{}:{:?}",
            fingerprint(&text),
            fingerprint(path),
            meta.modified,
            meta.mode,
            meta.owner
        );
        Ok((text, version, meta))
    }

    // Write only to an exclusive sibling. Ordinary v3 RENAME must refuse
    // collisions; only the explicit save path may use POSIX replacement.
    fn commit(&mut self, folder: &str, path: &str, text: &str, expected: Option<&str>) -> Flow<()> {
        if expected.is_some() {
            if !self.supports(RENAME_ATOMIC) {
                return Err("write_unsupported");
            }
        } else {
            self.vacant(path)?;
        }
        let scratch = child(
            folder,
            &format!(
                ".dalapp-write-{}",
                super::super::peers::id().map_err(|_| UNKNOWN)?
            ),
        );
        let write_create_exclusive = 2 | 8 | 32;
        let handle = self
            .call(
                OPEN,
                field(&scratch)
                    .int(write_create_exclusive)
                    .int(MODE)
                    .int(0o600),
                HANDLE,
            )?
            .bytes()?
            .to_vec();
        let outcome = (|| {
            for (n, block) in text.as_bytes().chunks(BLOCK).enumerate() {
                self.action(WRITE, field(&handle).offset(n * BLOCK).string(block))?;
            }
            if let Some(version) = expected {
                let (_, current, original) = self.read(path)?;
                if current != version {
                    return Err("conflict");
                }
                let staged = self.call(FSTAT, field(&handle), ATTRS)?.attrs()?;
                if original.owner.is_none()
                    || staged.owner != original.owner
                    || original.mode & 0o7200 != 0o200
                {
                    return Err("read_only");
                }
                self.action(
                    FSETSTAT,
                    field(&handle).int(MODE).int(original.mode & 0o777),
                )?;
            }
            if self.supports(FSYNC) {
                self.action(EXTENDED, field(FSYNC).string(&handle))?;
            }
            self.action(CLOSE, field(&handle))?;
            if self.realpath(folder)? != folder || self.read(&scratch)?.0 != text {
                return Err("conflict");
            }
            if let Some(version) = expected {
                if self.read(path)?.1 != version {
                    return Err("conflict");
                }
                self.action(EXTENDED, field(RENAME_ATOMIC).string(&scratch).string(path))
            } else {
                self.vacant(path)?;
                self.action(RENAME, field(&scratch).string(path))
            }
        })();
        if let Err(e) = outcome {
            // If the connection was lost, never retry a rename, and never
            // delete the destination, including after a lost rename reply.
            if e != UNKNOWN && self.realpath(folder).is_ok_and(|dir| dir == folder) {
                self.action(REMOVE, field(scratch))?;
            }
            return Err(e);
        }
        Ok(())
    }
}
