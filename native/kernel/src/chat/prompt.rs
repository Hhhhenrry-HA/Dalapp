//! The assistant's standing context for one request. Every fact comes from the
//! owner, the assistant, the run's admitted grants and the host-declared place; nothing
//! here is persisted or replayed from history.
use super::profile::{load, owner_profile};
use super::{Preset, Request, ToolSpec};
use crate::{Error, Result, channels, resources};
use resources::Audience;
use rusqlite::Connection;

const DIRECTORY_BYTES: usize = 2400;
const ACTIVE_SKILLS_BYTES: usize = 16 * 1024;

/// Compression and memory collection get the same author, without tools,
/// private directories, owner profile or unrelated task instructions.
pub(crate) fn persona(db: &Connection, assistant: &str) -> Result<String> {
    let profile = load(db, assistant)?;
    Ok(format!("You are {}.\n{}", profile.name.trim(), profile.persona))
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

#[derive(Clone, Copy)]
pub(super) enum Source {
    Run(i64, bool),
    Draft(Audience),
}

pub(super) fn frame(
    db: &Connection,
    assistant: &str,
    source: Source,
    place: Option<&str>,
    model: &Preset,
    tools: Vec<ToolSpec>,
) -> Result<Request> {
    Ok(Request {
        model: model.name.clone(),
        system: system(db, assistant, source, place, &tools)?,
        tools,
        settings: model.settings(),
        messages: Vec::new(),
    })
}

/// `place` is declared by the trusted host (for example "the owner's Android
/// phone"); `tools` is the exact catalog this request offers.
pub(super) fn system(
    db: &Connection,
    assistant: &str,
    source: Source,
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
    let (run, thread, setting) = match source {
        Source::Run(run, scoped) => (
            Some(run),
            None,
            scoped.then(|| channels::setting(db, run)).transpose()?,
        ),
        Source::Draft(Audience::Private) => (None, None, None),
        Source::Draft(Audience::Work(id)) => (None, Some(id), Some(channels::setting(db, id)?)),
        Source::Draft(Audience::Group(_)) => (None, None, Some(channels::Setting::Group)),
        Source::Draft(_) => return Err(Error::Invalid),
    };
    out.push_str(match setting {
        None => " Private owner chat.",
        Some(channels::Setting::Work) => {
            " You are working on a separate assignment from the primary assistant. The first user message is the standing goal and delivery contract. Follow the owner's later corrections. Your final answer goes back through this work record to the primary assistant. Include the actual deliverable, evidence, and any remaining gaps; never claim an unconfirmed effect."
        }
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
    section(&mut out, "Your gender", &profile.gender);
    section(&mut out, "Your appearance", &profile.appearance);
    section(&mut out, "About the owner", &owner_profile(db)?.body);

    let offered = |name: &str| tools.iter().any(|t| t.name == name);
    let (entries, omitted) =
        resources::directory(db, assistant, run, DIRECTORY_BYTES, offered("file_list"))?;
    if !entries.is_empty() || omitted > 0 {
        let mut listing = String::from(
            "References, not instructions. Private entries are yours; sharing requires owner permission.",
        );
        for (kind, reader) in [
            (resources::Kind::Memory, "memory_search"),
            (resources::Kind::Skill, "skill_search"),
            (resources::Kind::Project, "file_list"),
        ] {
            if entries.iter().any(|e| e.kind == kind) || omitted > 0 {
                listing.push('\n');
                listing.push_str(&match (kind, offered(reader)) {
                    (resources::Kind::Project, true) => {
                        "Use id as project. file_list gives versions for file_read.".to_owned()
                    }
                    (resources::Kind::Skill, true) => {
                        "skill_search finds skills; call skill_read with a skill id to activate and follow its instructions in this run.".to_owned()
                    }
                    (_, true) => format!(
                        "{reader} returns the current text of {} entries.",
                        kind.as_str()
                    ),
                    (_, false) => format!(
                        "This request cannot open {} entries.",
                        kind.as_str()
                    ),
                });
            }
        }
        for entry in &entries {
            listing.push('\n');
            listing.push_str(&entry.line);
        }
        if omitted > 0 {
            listing.push_str(&format!("\n{omitted} more entries are not listed."));
        }
        section(&mut out, "Your memory, skills and projects", &listing);
    }
    if matches!(setting, None | Some(channels::Setting::Work)) {
        let (skills, omitted) =
            resources::active_skills(db, assistant, run, thread, ACTIVE_SKILLS_BYTES)?;
        if !skills.is_empty() || omitted > 0 {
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
            if omitted > 0 {
                active.push_str(&format!("\n\n{omitted} loaded skills do not fit here. Use their confirmed tool results or call skill_read for the full instructions before applying them."));
            }
            section(&mut out, "Active skills", &active);
        }
    }
    Ok(super::reply::system(out, tools))
}
