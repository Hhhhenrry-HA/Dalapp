//! Each home owns one library. The resource is the only copy of the name,
//! instructions and revision; the identifier is editable display metadata.
use super::{Kind, Resources, access};
use crate::{Error, Grant, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

pub const MAX_SKILL_BYTES: usize = 1 << 20;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SkillSource {
    pub item: String,
    pub revision: i64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct SkillDraft {
    pub id: String,
    pub name: String,
    pub description: String,
    pub body: String,
    pub enabled: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
pub struct Skill {
    pub source: SkillSource,
    #[serde(flatten)]
    pub draft: SkillDraft,
}

#[derive(Serialize)]
pub struct SkillLibrary {
    pub entries: Vec<Skill>,
    pub active: Vec<String>,
    pub generate: &'static str,
}

fn valid_id(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id.as_bytes()[0].is_ascii_alphanumeric()
        && id
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
}

pub(super) fn item_id(db: &Connection, id: &str) -> Result<Option<String>> {
    Ok(db
        .query_row(
            "SELECT item FROM res_skills WHERE identifier=?",
            [id],
            |r| r.get(0),
        )
        .optional()?)
}

fn suggest(db: &Connection, text: &str) -> Result<String> {
    let mut slug = String::new();
    for c in text.chars() {
        if c.is_ascii_alphanumeric() {
            slug.push(c.to_ascii_lowercase());
        } else if !slug.is_empty() && !slug.ends_with('-') {
            slug.push('-');
        }
        if slug.len() == 48 {
            break;
        }
    }
    let mut stem = slug.trim_end_matches('-');
    if stem.is_empty() {
        stem = "skill";
    }
    let mut candidate = stem.to_owned();
    let mut serial = 1;
    while item_id(db, &candidate)?.is_some() {
        serial += 1;
        candidate = format!("{stem}-{serial}");
    }
    Ok(candidate)
}

fn decode(row: &rusqlite::Row<'_>) -> rusqlite::Result<Skill> {
    Ok(Skill {
        source: SkillSource {
            item: row.get(0)?,
            revision: row.get(1)?,
        },
        draft: SkillDraft {
            id: row.get(2)?,
            name: row.get(3)?,
            description: row.get(4)?,
            body: row.get(5)?,
            enabled: row.get(6)?,
        },
    })
}

fn select(body: bool) -> String {
    let text = if body { "i.body" } else { "''" };
    format!(
        "SELECT i.id,i.revision,s.identifier,i.name,s.description,{text},i.share_new
        FROM res_skills s JOIN res_items i ON s.item=i.id WHERE i.kind='skill' AND i.owner IS NULL"
    )
}

pub(super) fn get(db: &Connection, item: &str) -> Result<Skill> {
    db.query_row(&format!("{} AND i.id=?", select(true)), [item], decode)
        .optional()?
        .ok_or(Error::Missing)
}

pub(super) fn check(
    db: &Connection,
    source: Option<&SkillSource>,
    draft: &SkillDraft,
) -> Result<()> {
    access::validate(Kind::Skill, &draft.name, &draft.body)?;
    if !valid_id(&draft.id)
        || draft.description.len() > 4096
        || draft.description.contains('\0')
        || draft.body.contains('\0')
    {
        return Err(Error::Invalid);
    }
    if db
        .prepare_cached("SELECT 1 FROM res_items WHERE id=?")?
        .exists([&draft.id])?
        || item_id(db, &draft.id)?.is_some_and(|item| source.is_none_or(|v| v.item != item))
    {
        return Err(Error::Conflict);
    }
    if let Some(original) = source
        && get(db, &original.item)?.source != *original
    {
        return Err(Error::Stale);
    }
    Ok(())
}

pub(super) fn store(
    db: &Connection,
    source: Option<&SkillSource>,
    draft: &SkillDraft,
) -> Result<Skill> {
    check(db, source, draft)?;
    let (item, changed) = if let Some(source) = source {
        let current = get(db, &source.item)?;
        if current.draft == *draft {
            return Ok(current);
        }
        db.execute(
            "UPDATE res_items SET name=?,body=?,revision=revision+1 WHERE id=?",
            params![draft.name, draft.body, source.item],
        )?;
        (source.item.clone(), current.draft.enabled != draft.enabled)
    } else {
        let skill = access::insert(db, Kind::Skill, None, &draft.name, &draft.body)?;
        (skill.id, draft.enabled)
    };
    db.execute("INSERT INTO res_skills(item,identifier,description) VALUES(?,?,?)
        ON CONFLICT(item) DO UPDATE SET identifier=excluded.identifier,description=excluded.description",
        params![item,draft.id,draft.description])?;
    if changed {
        access::share_library(db, &item, draft.enabled)?;
    }
    get(db, &item)
}

impl Resources<'_> {
    pub fn skills(&self, target: Option<&Target>, thread: Option<i64>) -> Result<SkillLibrary> {
        let state = self.home.state()?;
        let db = &state.db;
        Grant::owner(db, self.owner)?;
        let active = if let Some(target) = target {
            self.home.check_target(db, target)?;
            let run = if let Some(thread) = thread {
                Some(
                    db.query_row(
                        "SELECT w.run FROM ch_work_turns w JOIN runs r ON r.id=w.run
                     WHERE r.assistant=? AND w.thread=? ORDER BY w.run DESC LIMIT 1",
                        params![target.assistant, thread],
                        |r| r.get(0),
                    )
                    .optional()?
                    .ok_or(Error::Missing)?,
                )
            } else {
                None
            };
            access::active_ids(db, &target.assistant, run)?
        } else if thread.is_none() {
            Default::default()
        } else {
            return Err(Error::Invalid);
        };
        let mut stmt = db.prepare(&format!("{} ORDER BY i.name,s.identifier", select(false)))?;
        let mut entries = Vec::new();
        let mut loaded = Vec::new();
        for row in stmt.query_map([], decode)? {
            let item = row?;
            if active.contains(&item.source.item) {
                loaded.push(item.draft.id.clone());
            }
            entries.push(item);
        }
        Ok(SkillLibrary {
            entries,
            active: loaded,
            generate: "把这段对话中可复用的流程整理并保存为技能。",
        })
    }

    pub fn skill(&self, source: &SkillSource) -> Result<Skill> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        let found = get(&state.db, &source.item)?;
        if found.source != *source {
            return Err(Error::Stale);
        }
        Ok(found)
    }

    pub fn save_skill(&self, source: Option<&SkillSource>, draft: &SkillDraft) -> Result<Skill> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        let saved = store(&tx, source, draft)?;
        tx.commit()?;
        Ok(saved)
    }

    pub fn enable_skill(&self, source: &SkillSource, enabled: bool) -> Result<Skill> {
        let mut skill = self.skill(source)?;
        skill.draft.enabled = enabled;
        self.save_skill(Some(source), &skill.draft)
    }

    pub fn delete_skill(&self, source: &SkillSource) -> Result<()> {
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, self.owner)?;
        let current = get(&tx, &source.item)?;
        access::remove(&tx, &current.source.item, source.revision)?;
        tx.commit()?;
        Ok(())
    }

    pub fn skill_identifier(&self, name: &str, custom: Option<&str>) -> Result<(String, bool)> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        if let Some(id) = custom {
            return Ok((id.trim().into(), valid_id(id.trim())));
        }
        Ok((suggest(&state.db, name)?, true))
    }

    pub fn import_skill(&self, filename: &str, raw: &str) -> Result<SkillDraft> {
        let state = self.home.state()?;
        Grant::owner(&state.db, self.owner)?;
        parse_markdown(&state.db, filename, raw)
    }
}

/// Only invoked when creating a product home. Reopening and restoring preserve
/// the owner's edits, disabled skills and deletions, including an empty library.
pub(crate) fn install_starters(db: &Connection) -> Result<()> {
    macro_rules! starter {
        ($name:literal) => {
            parse_markdown(db, $name, include_str!(concat!("skills/", $name)))?
        };
    }
    for draft in [
        starter!("generate-skill.md"),
        starter!("deploy-dsh.md"),
        starter!("office.md"),
    ] {
        store(db, None, &draft)?;
    }
    Ok(())
}

fn parse_markdown(db: &Connection, filename: &str, raw: &str) -> Result<SkillDraft> {
    if raw.len() > MAX_SKILL_BYTES || raw.contains('\0') {
        return Err(Error::Invalid);
    }
    let stem = filename.rsplit_once('.').map_or(filename, |(stem, _)| stem);
    let stem = if stem.eq_ignore_ascii_case("skill") {
        ""
    } else {
        stem
    };
    let text = raw.trim_start_matches('\u{feff}').replace("\r\n", "\n");
    let mut draft = SkillDraft {
        id: String::new(),
        name: stem.into(),
        description: String::new(),
        body: text.trim().into(),
        enabled: true,
    };
    if let Some((header, body)) = text
        .strip_prefix("---\n")
        .and_then(|s| s.split_once("\n---\n"))
    {
        for line in header.lines() {
            let Some((key, value)) = line.split_once(':') else {
                continue;
            };
            let value = value.trim();
            let value = if value.starts_with('"') && value.ends_with('"') {
                serde_json::from_str::<String>(value).unwrap_or_else(|_| value.into())
            } else {
                value
                    .strip_prefix('\'')
                    .and_then(|v| v.strip_suffix('\''))
                    .unwrap_or(value)
                    .to_owned()
            };
            match key.trim().to_ascii_lowercase().as_str() {
                "name" if !value.trim().is_empty() => draft.name = value,
                "description" => draft.description = value,
                "enabled" => draft.enabled = value.eq_ignore_ascii_case("true"),
                _ => (),
            }
        }
        draft.body = body.trim().into();
    } else if let Some(title) = text.lines().map(str::trim).find(|s| s.starts_with('#')) {
        let name = title.trim_start_matches('#').trim();
        if !name.is_empty() {
            draft.name = name.into();
        }
    }
    draft.id = suggest(db, if stem.is_empty() { &draft.name } else { stem })?;
    Ok(draft)
}
