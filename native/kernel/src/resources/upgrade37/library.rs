use super::{Connection, Error, Report, Result, snapshot};
use crate::resources::{Kind, SkillDraft, access, files, skills, workspace};
use std::{fs, path::Path};

pub(super) fn material(
    db: &Connection,
    dir: &Path,
    assistant: Option<&str>,
    report: &mut Report,
) -> Result<()> {
    let memory = dir.join("memory");
    if snapshot::present(&memory)? {
        walk(db, &memory, "", assistant, None, report)?
    }
    if let Some(id) = assistant {
        let space = access::insert(db, Kind::Project, Some(id), "工作区", "")?;
        let root = dir.join("workspace");
        if snapshot::present(&root)? {
            walk(db, &root, "", assistant, Some(&space.id), report)?
        }
    }
    Ok(())
}

fn walk(
    db: &Connection,
    root: &Path,
    dir: &str,
    owner: Option<&str>,
    project: Option<&str>,
    r: &mut Report,
) -> Result<()> {
    for entry in fs::read_dir(root)? {
        let entry = entry?;
        let name = entry
            .file_name()
            .into_string()
            .map_err(|_| Error::Content)?;
        let path = format!("{dir}{name}");
        if !files::path_ok(&path) {
            return Err(Error::Content);
        }
        let kind = entry.file_type()?;
        if kind.is_dir() {
            if let Some(project) = project {
                workspace::ensure_parents(db, project, &format!("{path}/_"))?;
            }
            walk(db, &entry.path(), &format!("{path}/"), owner, project, r)?;
        } else if !kind.is_file() {
            return Err(Error::Denied);
        } else if let Some(project) = project {
            if entry.metadata()?.len() > crate::resources::MAX_INPUT_BYTES as u64 {
                return Err(Error::Content);
            }
            let data = fs::read(entry.path())?;
            files::Destination {
                project: project.into(),
                path,
                base: None,
            }
            .save(db, "input", &data, None, None, false)?;
            r.files += 1;
        } else if name.ends_with(".md") {
            let data = fs::read_to_string(entry.path())?;
            let item = access::insert(db, Kind::Memory, owner, &path, &data)?;
            if owner.is_none() {
                access::share_library(db, &item.id, true)?
            }
            r.memories += 1;
        }
    }
    Ok(())
}

pub(super) fn phone_skills(db: &Connection, dir: &Path, report: &mut Report) -> Result<()> {
    if !snapshot::present(dir)? {
        return Ok(());
    }
    for entry in fs::read_dir(dir)? {
        let entry = entry?;
        let name = entry
            .file_name()
            .into_string()
            .map_err(|_| Error::Content)?;
        let Some(id) = name.strip_suffix(".md") else {
            continue;
        };
        let raw = fs::read_to_string(entry.path())?.replace("\r\n", "\n");
        let mut draft = SkillDraft {
            id: id.into(),
            name: id.into(),
            description: String::new(),
            body: raw.trim().into(),
            enabled: true,
        };
        if let Some((meta, body)) = raw
            .strip_prefix("---\n")
            .and_then(|s| s.split_once("\n---\n"))
        {
            draft.body = body.trim().into();
            for line in meta.lines() {
                let Some((key, v)) = line.split_once(':') else {
                    continue;
                };
                let v = v.trim();
                let value = if v.starts_with('"') && v.ends_with('"') {
                    serde_json::from_str::<String>(v).map_err(|_| Error::Content)?
                } else {
                    v.strip_prefix('\'')
                        .and_then(|s| s.strip_suffix('\''))
                        .unwrap_or(v)
                        .into()
                };
                match key.trim().to_lowercase().as_str() {
                    "name" if !value.trim().is_empty() => draft.name = value,
                    "description" => draft.description = value,
                    "enabled" => draft.enabled = value.eq_ignore_ascii_case("true"),
                    _ => {}
                }
            }
        } else if !raw.starts_with("---\n")
            && let Some(title) = raw.lines().map(str::trim).find(|s| s.starts_with('#'))
        {
            let title = title.trim_start_matches('#').trim();
            if !title.is_empty() {
                draft.name = title.into()
            }
        }
        skills::store(db, None, &draft)?;
        report.skills += 1;
    }
    Ok(())
}

#[derive(serde::Deserialize)]
struct Document {
    id: String,
    name: String,
    description: String,
    body: String,
    enabled: Option<bool>,
}

pub(super) fn host_skills(db: &Connection, old: &Connection, report: &mut Report) -> Result<()> {
    let mut stmt =
        old.prepare("SELECT id,payload FROM sharing WHERE kind='skill' AND payload IS NOT NULL")?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let Document {
            id,
            name,
            description,
            body,
            enabled,
        } = super::parse(&row.get::<_, String>(1)?)?;
        if row.get::<_, String>(0)? != id {
            return Err(Error::Conflict);
        }
        skills::store(
            db,
            None,
            &SkillDraft {
                id,
                name,
                description,
                body,
                enabled: enabled.unwrap_or(true),
            },
        )?;
        report.skills += 1;
    }
    Ok(())
}
