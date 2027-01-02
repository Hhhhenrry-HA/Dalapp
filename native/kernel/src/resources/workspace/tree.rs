//! Project folders are first-class even when empty. Immutable file versions
//! remain the only file store for owners, tools, deliveries and backups.
use super::{EntryKey, files};
use crate::{Error, Result, unique};
use rusqlite::{Connection, OptionalExtension, functions::FunctionFlags, params};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub(crate) fn install(db: &Connection) -> Result<()> {
    let flags = FunctionFlags::SQLITE_UTF8 | FunctionFlags::SQLITE_DETERMINISTIC;
    db.create_scalar_function("workspace_parent", 1, flags, |ctx| {
        Ok(parent(ctx.get_raw(0).as_str()?).to_owned())
    })?;
    db.create_scalar_function("workspace_fold", 1, flags, |ctx| {
        Ok(ctx.get_raw(0).as_str()?.to_lowercase())
    })?;
    Ok(())
}

fn parent(path: &str) -> &str {
    path.rsplit_once('/').map_or("", |(dir, _)| dir)
}

fn folder(db: &Connection, project: &str, path: &str) -> Result<Option<String>> {
    if path.is_empty() {
        return Ok(Some(project.to_owned()));
    }
    Ok(db
        .query_row(
            "SELECT id FROM res_folders WHERE project=? AND path=?",
            params![project, path],
            |r| r.get(0),
        )
        .optional()?)
}

pub(in crate::resources) fn parent_id(
    db: &Connection,
    project: &str,
    path: &str,
) -> Result<Option<String>> {
    folder(db, project, parent(path))
}

pub(super) fn verify_dir(db: &Connection, project: &str, key: &EntryKey) -> Result<()> {
    if folder(db, project, &key.path)?.as_ref() != Some(&key.id) {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(in crate::resources) fn check_file(db: &Connection, project: &str, path: &str) -> Result<()> {
    if !files::path_ok(path) {
        return Err(Error::Invalid);
    }
    if folder(db, project, path)?.is_some() {
        return Err(Error::Conflict);
    }
    for (i, _) in path.match_indices('/') {
        if files::head(db, project, &path[..i])?.is_some() {
            return Err(Error::Conflict);
        }
    }
    Ok(())
}

fn vacant(db: &Connection, project: &str, path: &str) -> Result<bool> {
    Ok(files::head(db, project, path)?.is_none() && folder(db, project, path)?.is_none())
}

pub(super) fn mkdir(db: &Connection, project: &str, path: &str) -> Result<()> {
    // A valid new parent can still make a descendant exceed the path limit.
    if !files::path_ok(path) {
        return Err(Error::Invalid);
    }
    if !vacant(db, project, path)? {
        return Err(Error::Conflict);
    }
    if parent_id(db, project, path)?.is_none() {
        return Err(Error::Missing);
    }
    db.execute(
        "INSERT INTO res_folders(project,path,id) VALUES(?,?,?)",
        params![project, path, unique()?],
    )?;
    Ok(())
}

// file_write accepts a relative path in a single operation. No parent becomes
// visible until its file has committed in this same transaction.
pub(in crate::resources) fn ensure_parents(
    db: &Connection,
    project: &str,
    path: &str,
) -> Result<()> {
    for (i, _) in path.match_indices('/') {
        let dir = &path[..i];
        if folder(db, project, dir)?.is_none() {
            mkdir(db, project, dir)?;
        }
    }
    Ok(())
}

pub(super) fn child(dir: &str, raw: &str) -> Result<String> {
    let name = raw.trim();
    if name.contains('/') {
        return Err(Error::Invalid);
    }
    let path = if dir.is_empty() {
        name.into()
    } else {
        format!("{dir}/{name}")
    };
    if !files::path_ok(&path) {
        return Err(Error::Invalid);
    }
    Ok(path)
}

fn relocation(path: &str, destination: &str, rename: bool) -> Result<String> {
    if path.is_empty() {
        return Err(Error::Denied);
    }
    if rename {
        return child(parent(path), destination);
    }
    let to = destination.trim();
    if !files::path_ok(to)
        || to
            .strip_prefix(path)
            .is_some_and(|suffix| suffix.starts_with('/'))
    {
        return Err(Error::Invalid);
    }
    Ok(to.into())
}

/// Syntax only. No directory contents or authority are required for a preview.
#[derive(Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum WorkspaceNaming {
    Child { directory: String },
    Rename { path: String },
    Move { path: String },
}

#[derive(Serialize)]
pub struct WorkspaceNamePreview {
    pub value: Option<String>,
    pub invalid: bool,
}

impl WorkspaceNaming {
    pub fn preview(&self, raw: &str) -> WorkspaceNamePreview {
        let result = match self {
            Self::Child { directory } => child(directory, raw).map(|_| true),
            Self::Rename { path } => relocation(path, raw, true).map(|to| to != *path),
            Self::Move { path } => relocation(path, raw, false).map(|to| to != *path),
        };
        WorkspaceNamePreview {
            invalid: result.is_err() && !raw.is_empty(),
            value: result
                .ok()
                .filter(|changed| *changed)
                .map(|_| raw.trim().to_owned()),
        }
    }
}

pub(super) fn import_name(db: &Connection, project: &str, dir: &str, name: &str) -> Result<String> {
    let path = child(dir, name)?;
    if vacant(db, project, &path)? {
        return Ok(path);
    }
    let name = name.trim();
    let split = name.rfind('.').filter(|&i| i > 0).unwrap_or(name.len());
    let (stem, ext) = name.split_at(split);
    for serial in 2..=100 {
        let candidate = child(dir, &format!("{stem} ({serial}){ext}"))?;
        if vacant(db, project, &candidate)? {
            return Ok(candidate);
        }
    }
    Err(Error::Conflict)
}

/// One page of a project folder, or of a search across the project.
#[derive(Serialize)]
pub struct FolderListing {
    pub directory: EntryKey,
    pub entries: Vec<FolderEntry>,
    pub next: Option<usize>,
    pub stamp: String,
}

#[derive(Serialize)]
pub struct FolderEntry {
    pub key: EntryKey,
    pub directory: bool,
    pub child_count: i64,
    pub empty_first: bool,
    pub size: i64,
}

fn entries(db: &Connection, project: &str, prefix: &str) -> Result<Vec<(EntryKey, bool)>> {
    let mut stmt = db.prepare_cached(&format!(
        "SELECT path,id,1 FROM res_folders WHERE project=?1 AND instr(path,?2)=1
        UNION ALL SELECT f.path,f.id,0 {} AND instr(f.path,?2)=1
        ORDER BY 3 DESC,1",
        files::CURRENT
    ))?;
    Ok(stmt
        .query_map(params![project, prefix], |r| {
            Ok((
                EntryKey {
                    path: r.get(0)?,
                    id: r.get(1)?,
                },
                r.get(2)?,
            ))
        })?
        .collect::<rusqlite::Result<_>>()?)
}

pub(super) fn list(
    db: &Connection,
    project: &str,
    path: String,
    query: &str,
    offset: usize,
) -> Result<FolderListing> {
    let id = folder(db, project, &path)?.ok_or(Error::Missing)?;
    let needle = query.trim().to_lowercase();
    // Browsing is one level deep. Search covers files throughout the
    // project. Neither path loads the files or materializes a tree in Rust.
    let prefix = if path.is_empty() || !needle.is_empty() {
        String::new()
    } else {
        format!("{path}/")
    };
    let mut stmt = db.prepare_cached(&format!(
        "WITH tree(path,id,dir,size) AS (
            SELECT path,id,1,0 FROM res_folders WHERE project=?1 AND ?3='' AND instr(path,?2)=1
            UNION ALL SELECT f.path,f.id,0,length(f.bytes) {} AND instr(f.path,?2)=1
        ), counts AS (
            SELECT workspace_parent(path) AS folder,count(*) AS n FROM tree WHERE ?3='' GROUP BY 1
        )
        SELECT path,id,dir,size,coalesce(n,0) FROM tree LEFT JOIN counts ON folder=path AND dir=1
        WHERE CASE WHEN ?3='' THEN workspace_parent(path)=?4 ELSE instr(workspace_fold(path),?3)>0 END
        ORDER BY dir DESC, workspace_fold(path), path",
        files::CURRENT
    ))?;
    let mut rows = stmt.query(params![project, prefix, needle, path])?;
    let mut total = 0usize;
    let mut stamp = Sha256::new();
    let mut entries = Vec::new();
    while let Some(row) = rows.next()? {
        let child_count: i64 = row.get(4)?;
        // A new path or version always gets a fresh id. Include the child
        // count so a concurrent insertion also refreshes the folder row.
        stamp.update(
            row.get_ref(1)?
                .as_str()
                .map_err(|_| Error::Storage)?
                .as_bytes(),
        );
        stamp.update(child_count.to_le_bytes());
        if (offset..offset.saturating_add(files::PAGE_MAX)).contains(&total) {
            entries.push(FolderEntry {
                key: EntryKey {
                    path: row.get(0)?,
                    id: row.get(1)?,
                },
                directory: row.get(2)?,
                child_count,
                empty_first: child_count > 0,
                size: row.get(3)?,
            });
        }
        total += 1;
    }
    let next = offset.saturating_add(entries.len());
    Ok(FolderListing {
        directory: EntryKey { path, id },
        entries,
        next: (next < total).then_some(next),
        stamp: crate::hex_digest(&stamp.finalize()),
    })
}

pub(super) fn file(db: &Connection, project: &str, entry: &EntryKey) -> Result<files::FileVersion> {
    files::head(db, project, &entry.path)?
        .filter(|v| v.id == entry.id)
        .ok_or(Error::Stale)
}

fn destination(project: &str, entry: &EntryKey) -> files::Destination {
    files::Destination {
        project: project.into(),
        path: entry.path.clone(),
        base: Some(entry.id.clone()),
    }
}

pub(super) fn remove(db: &Connection, project: &str, entry: &EntryKey) -> Result<()> {
    if entry.path.is_empty() {
        return Err(Error::Denied);
    }
    if folder(db, project, &entry.path)?.is_some() {
        verify_dir(db, project, entry)?;
        if db
            .prepare_cached(&format!(
                "SELECT 1 FROM res_folders WHERE project=?1 AND instr(path,?2)=1
             UNION ALL SELECT 1 {} AND instr(f.path,?2)=1",
                files::CURRENT
            ))?
            .exists(params![project, format!("{}/", entry.path)])?
        {
            return Err(Error::Busy);
        }
        db.execute("DELETE FROM res_folders WHERE id=?", [&entry.id])?;
    } else {
        destination(project, entry).erase(db, None)?;
    }
    Ok(())
}

fn relocate_file(db: &Connection, project: &str, entry: &EntryKey, to: &str) -> Result<()> {
    let prior = files::load(db, project, &entry.id, None)?;
    if prior.version.path != entry.path {
        return Err(Error::Stale);
    }
    let next = files::Destination {
        project: project.into(),
        path: to.into(),
        base: None,
    };
    next.save(
        db,
        &prior.version.kind,
        &prior.bytes,
        Some(&entry.id),
        None,
        false,
    )?;
    destination(project, entry).erase(db, None)?;
    Ok(())
}

pub(super) fn relocate(
    db: &Connection,
    project: &str,
    entry: &EntryKey,
    destination: &str,
    rename: bool,
) -> Result<()> {
    let to = relocation(&entry.path, destination, rename)?;
    if !vacant(db, project, &to)? || parent_id(db, project, &to)?.is_none() {
        return Err(Error::Conflict);
    }
    if folder(db, project, &entry.path)?.is_none() {
        return relocate_file(db, project, entry, &to);
    }
    verify_dir(db, project, entry)?;
    let prefix = format!("{}/", entry.path);
    let children = entries(db, project, &prefix)?;
    mkdir(db, project, &to)?;
    // Folder names precede their descendants in the ordered projection.
    // Prior versions stay addressed by their original receipts, not by path.
    for (child, directory) in children {
        let path = format!("{}{}", to, &child.path[entry.path.len()..]);
        if directory {
            mkdir(db, project, &path)?;
        } else {
            relocate_file(db, project, &child, &path)?;
        }
    }
    db.execute(
        "DELETE FROM res_folders WHERE project=?1 AND (id=?2 OR instr(path,?3)=1)",
        params![project, entry.id, prefix],
    )?;
    Ok(())
}

pub(crate) fn validate_tree(db: &Connection) -> Result<()> {
    if db.prepare("SELECT 1 FROM res_folders d JOIN res_items i ON i.id=d.project WHERE i.kind!='project'")?.exists([])? {
        return Err(Error::Content);
    }
    let mut stmt = db.prepare("SELECT id FROM res_items WHERE kind='project'")?;
    for project in stmt.query_map([], |r| r.get::<_, String>(0))? {
        let project = project?;
        for (entry, directory) in entries(db, &project, "")? {
            let path = &entry.path;
            if !files::path_ok(path)
                || parent_id(db, &project, path)?.is_none()
                || !directory && folder(db, &project, path)?.is_some()
            {
                return Err(Error::Content);
            }
        }
    }
    Ok(())
}
