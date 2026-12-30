//! The local owner alone selects external files. Both actions use a stopped,
//! exclusively opened home, with no resident or network endpoint.
mod choice;
mod selection;

use super::DirectEdit;
use crate::commands::Commands;
use dalapp_kernel::{
    Error, Result, Target,
    resources::{MAX_FILE_BYTES, Resources},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    io,
    path::{Path, PathBuf},
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Selection {
    target: Target,
    project: String,
    managed: String,
    version: Option<String>,
    directory: PathBuf,
    relative: String,
}

const TEXT_LIMIT: usize = 16 * 1024;

fn details(size: usize, digest: &str, bytes: Option<&[u8]>) -> Value {
    // Only a complete text is a text preview. Binary files and large files
    // are identified by exact size and digest, never a truncated excerpt.
    let text = bytes
        .filter(|b| b.len() <= TEXT_LIMIT && !b.contains(&0))
        .and_then(|b| std::str::from_utf8(b).ok());
    json!({"size":size,"digest":digest,"text":text})
}

/// Read one selection and one explicit decision on stdin. Only the local
/// preview names the external path; the managed file stores its own label.
pub fn owner_file(action: &str, root: &Path) -> Result<Value> {
    transfer(action, root).map_err(|error| match error {
        Error::Io(e)
            if e.get_ref()
                .is_some_and(|v| v.is::<super::platform::Unconfirmed>()) =>
        {
            Error::Unconfirmed
        }
        Error::Io(e) if e.kind() == io::ErrorKind::InvalidData => Error::Stale,
        Error::Io(e) if e.kind() == io::ErrorKind::InvalidInput => Error::Invalid,
        Error::Io(e) if e.kind() == io::ErrorKind::PermissionDenied => Error::Denied,
        Error::Io(e) if e.kind() == io::ErrorKind::NotFound => Error::Missing,
        other => other,
    })
}

fn transfer(action: &str, root: &Path) -> Result<Value> {
    let write_original = match action {
        "import-copy" => false,
        "write-original" => true,
        _ => return Err(Error::Invalid),
    };
    let mut input = choice::stdin()?;
    let selected = choice::selection(&mut input)?;
    let (home, owner) = crate::open(root)?;
    let commands = Commands::default();
    let resources = Resources::new(&home, &owner, &commands);
    // The same check binds the home, assistant, grant epoch, project,
    // directory and exact file head, and excludes unresolved operations.
    let destination = || {
        resources.prepare_import(
            &selected.target,
            &selected.project,
            &selected.managed,
            selected.version.as_deref(),
        )
    };
    let binding = destination()?;
    let project = resources.item(&selected.project)?;
    let head = resources.head(&selected.project, &selected.managed)?;
    if write_original {
        let current = head.as_ref().ok_or(Error::Missing)?;
        if current.size > MAX_FILE_BYTES {
            return Err(Error::Budget);
        }
    }
    let managed = head
        .as_ref()
        .filter(|v| write_original || v.size <= TEXT_LIMIT)
        .map(|v| resources.file(&selected.target, v))
        .transpose()?;
    let workspace = selected.workspace(root)?;
    let (original, source) = selected.preview(&workspace)?;
    let disk = details(original.size(), original.digest(), Some(&source));
    drop(source);
    let copy = head
        .as_ref()
        .map(|v| details(v.size, &v.digest, managed.as_deref()));
    let (before, after) = if write_original {
        (Some(disk), copy)
    } else {
        (copy, Some(disk))
    };
    choice::approve(
        &mut input,
        json!({
            "action":action, "target":selected.target,
            "assistant":home.profile(&owner, &selected.target)?.name,
            "project":{"id":project.id,"name":project.name,"shared":project.owner.is_none()},
            "managed":selected.managed, "version":selected.version,
            "directory":selected.directory, "relative":selected.relative,
            "before":before, "after":after
        }),
    )?;
    if destination()? != binding {
        return Err(Error::Stale);
    }
    selected.recheck(root, &original)?;
    if write_original {
        let edit = DirectEdit::from_snapshot(&workspace, original, managed.ok_or(Error::Missing)?);
        let receipt = edit.confirm()?;
        Ok(json!({
            "action":action, "managed":head, "bytes_written":receipt.bytes_written,
            "before_digest":receipt.before_digest, "after_digest":receipt.after_digest
        }))
    } else {
        let saved = resources.import(&binding, &workspace.read(&original)?)?;
        Ok(json!({"action":action,"managed":saved}))
    }
}
