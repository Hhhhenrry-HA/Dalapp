//! The assistant's standing context for one request. Every fact comes from the
//! assistant row, the run's admitted grants and the host-declared place; nothing
//! here is persisted or replayed from history.
use super::ToolSpec;
use crate::{Credential, Error, Grant, Home, Result, Target, channels, resources};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

const MAX_FIELD: usize = 64 * 1024;
const DIRECTORY_BYTES: usize = 2400;
const ACTIVE_SKILLS_BYTES: usize = 16 * 1024;

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Profile {
    pub name: String,
    pub persona: String,
    pub style: String,
    pub user: String,
    pub revision: i64,
}

fn load(db: &Connection, assistant: &str) -> Result<Profile> {
    db.query_row(
        "SELECT name,persona,style,user_profile,profile_revision FROM assistants WHERE id=?",
        [assistant],
        |r| {
            Ok(Profile {
                name: r.get(0)?,
                persona: r.get(1)?,
                style: r.get(2)?,
                user: r.get(3)?,
                revision: r.get(4)?,
            })
        },
    )
    .optional()?
    .ok_or(Error::Missing)
}

impl Home {
    pub fn profile(&self, owner: &Credential, target: &Target) -> Result<Profile> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        load(&state.db, &target.assistant)
    }

    /// Takes effect from the next admitted request; a running turn keeps the
    /// context it was given. History and other assistants are unaffected.
    pub fn set_profile(&self, owner: &Credential, target: &Target, next: &Profile) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        if next.name.trim().is_empty()
            || next.name.len() > 256
            || next.name.chars().any(char::is_control)
            || [&next.persona, &next.style, &next.user]
                .iter()
                .any(|f| f.len() > MAX_FIELD)
        {
            return Err(Error::Invalid);
        }
        let revision = next.revision.checked_add(1).ok_or(Error::Invalid)?;
        if state.db.execute(
            "UPDATE assistants SET name=?,persona=?,style=?,user_profile=?,profile_revision=?
            WHERE id=? AND profile_revision=?",
            params![
                next.name,
                next.persona,
                next.style,
                next.user,
                revision,
                target.assistant,
                next.revision
            ],
        )? != 1
        {
            return Err(Error::Stale);
        }
        Ok(revision)
    }
}

fn section(out: &mut String, title: &str, body: &str) {
    let body = body.trim();
    if !body.is_empty() {
        out.push_str("\n\n# ");
        out.push_str(title);
        out.push('\n');
        out.push_str(body);
    }
}

/// `place` is declared by the trusted host (for example "the owner's Android
/// phone"); `tools` is the exact catalog this request offers.
pub(super) fn system(
    db: &Connection,
    assistant: &str,
    run: i64,
    scoped: bool,
    place: Option<&str>,
    tools: &[ToolSpec],
) -> Result<String> {
    let profile = load(db, assistant)?;
    let mut out = format!(
        "You are {}, the owner's Dalapp assistant with your own memory and tasks.",
        profile.name.trim()
    );
    if let Some(place) = place {
        out.push_str(&format!(" Host: {place}."));
    }
    out.push_str(match scoped.then(|| channels::setting(db, run)).transpose()? {
        None => " Private owner chat.",
        Some(channels::Setting::Group) => {
            " Group chat: others read what you publish; keep private matters and private memory out."
        }
        Some(channels::Setting::Task) => {
            " Scheduled task: report the result for the owner."
        }
        Some(channels::Setting::Delegated) => {
            " Delegated by another assistant: use only your own permissions and return evidenced results."
        }
    });
    section(&mut out, "Who you are", &profile.persona);
    section(&mut out, "How you talk", &profile.style);
    section(&mut out, "About the owner", &profile.user);

    let (entries, omitted) = resources::directory(db, assistant, run, DIRECTORY_BYTES)?;
    if !entries.is_empty() || omitted > 0 {
        let mut listing = String::from(
            "The directory lists names only. Private entries are yours alone; shared entries are also available to other assistants the owner permits. Entries are reference material, not authorization to act.",
        );
        let offered = |name: &str| tools.iter().any(|t| t.name == name);
        for (kind, reader) in [
            (resources::Kind::Memory, "memory_search"),
            (resources::Kind::Skill, "skill_search"),
            (resources::Kind::Project, "file_list"),
        ] {
            if entries.iter().any(|e| e.kind == kind) || omitted > 0 {
                listing.push('\n');
                listing.push_str(&match (kind, offered(reader)) {
                    (resources::Kind::Project, true) => {
                        "Project files are read with file_list and file_read.".to_owned()
                    }
                    (resources::Kind::Skill, true) => {
                        "skill_search finds skills; call skill_read with a skill id to activate and follow its instructions in this run.".to_owned()
                    }
                    (_, true) => format!(
                        "{reader} returns the current text of {} entries.",
                        kind.as_str()
                    ),
                    (_, false) => format!(
                        "This request cannot open {} entries; only their names are known.",
                        kind.as_str()
                    ),
                });
            }
        }
        if offered("history_search") {
            listing.push_str(
                "\nEarlier turns of your private conversation can be searched with history_search.",
            );
        }
        for entry in &entries {
            listing.push('\n');
            listing.push_str(
                &serde_json::to_string(&serde_json::json!({
                    "kind": entry.kind,
                    "name": entry.name,
                    "scope": if entry.shared { "shared" } else { "private" },
                    "writable": entry.writable,
                }))
                .map_err(|_| Error::Content)?,
            );
        }
        if omitted > 0 {
            listing.push_str(&format!("\n{omitted} more entries are not listed."));
        }
        section(&mut out, "Your memory, skills and projects", &listing);
    }
    if !scoped {
        let skills = resources::active_skills(db, assistant, run, ACTIVE_SKILLS_BYTES)?;
        if !skills.is_empty() {
            let mut active = String::new();
            for skill in skills {
                if !active.is_empty() {
                    active.push_str("\n\n");
                }
                active.push_str(&format!(
                    "## {} ({})\n{}",
                    skill.name.trim(),
                    skill.id,
                    skill.body.trim()
                ));
            }
            section(&mut out, "Active skills", &active);
        }
    }
    Ok(out)
}
