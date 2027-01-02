//! In-memory owner proposals. Both preview and commit refer to the same
//! captured documents; the only persisted product is an approved revision.
use super::{
    Kind, access,
    skills::{self, Skill, SkillDraft},
};
use crate::{
    Error, Result, Target,
    chat::{ProfileChange, ToolCall},
};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Clone, Serialize)]
#[serde(tag = "source", rename_all = "snake_case")]
pub enum ReviewedSkill {
    Library { draft: SkillDraft },
    Individual { name: String, body: String },
}

impl ReviewedSkill {
    fn individual(item: &super::Item) -> Self {
        Self::Individual {
            name: item.name.clone(),
            body: item.body.clone(),
        }
    }
}

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum ReviewedChange {
    Profile {
        fields: Vec<crate::chat::ProfileDifference>,
    },
    DeleteSkill {
        before: ReviewedSkill,
    },
    CreateSkill {
        after: ReviewedSkill,
    },
    UpdateSkill {
        before: ReviewedSkill,
        after: ReviewedSkill,
    },
}

#[derive(Clone)]
pub(super) enum Proposal {
    Profile(ProfileChange),
    Library {
        previous: Option<Skill>,
        next: SkillDraft,
    },
    Individual {
        previous: super::Item,
        name: String,
        body: String,
    },
    Delete {
        item: String,
        revision: i64,
        preview: ReviewedSkill,
    },
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Save {
    id: String,
    name: String,
    description: Option<String>,
    body: String,
    revision: Option<i64>,
}

impl Proposal {
    pub(super) fn prepare(
        db: &Connection,
        target: &Target,
        run: i64,
        call: &ToolCall,
        grants: &mut Vec<access::Permit>,
    ) -> Result<Self> {
        if call.name == "update_profile" {
            return Ok(Self::Profile(ProfileChange::prepare(
                db,
                &target.assistant,
                &call.arguments,
            )?));
        }
        if call.name == "skill_delete" {
            if !super::catalog::scope(db, run)?.personal {
                return Err(Error::Denied);
            }
            let input: super::tools::Remove =
                serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
            let item = skills::item_id(db, &input.id)?.unwrap_or(input.id);
            let grant = access::permit(db, target, run, &item, Kind::Skill, true)?;
            if grant.item.revision != input.revision {
                return Err(Error::Stale);
            }
            let preview = match skills::get(db, &item) {
                Ok(skill) => ReviewedSkill::Library { draft: skill.draft },
                Err(Error::Missing) => ReviewedSkill::individual(&grant.item),
                Err(e) => return Err(e),
            };
            grants.push(grant);
            return Ok(Self::Delete {
                item,
                revision: input.revision,
                preview,
            });
        }
        let input: Save =
            serde_json::from_value(call.arguments.clone()).map_err(|_| Error::Invalid)?;
        let name = input.name.trim().to_owned();
        let previous = if let Some(revision) = input.revision {
            let Some(item) = skills::item_id(db, &input.id)? else {
                // Individually granted documents have no library metadata.
                if !super::catalog::scope(db, run)?.personal {
                    return Err(Error::Denied);
                }
                let grant = access::permit(db, target, run, &input.id, Kind::Skill, true)?;
                if grant.item.revision != revision
                    || db
                        .prepare_cached("SELECT 1 FROM res_skills WHERE item=?")?
                        .exists([&input.id])?
                {
                    return Err(Error::Stale);
                }
                if input.description.is_some_and(|d| !d.is_empty()) {
                    return Err(Error::Invalid);
                }
                access::validate(Kind::Skill, &name, &input.body)?;
                let previous = grant.item.clone();
                grants.push(grant);
                return Ok(Self::Individual {
                    previous,
                    name,
                    body: input.body,
                });
            };
            let grant = access::permit(db, target, run, &item, Kind::Skill, true)?;
            if grant.item.revision!=revision || !db.prepare_cached(
                "SELECT 1 FROM chat_operations WHERE run=? AND skill=? AND skill_revision=?"
            )?.exists(rusqlite::params![run,item,revision])? {
                return Err(Error::Stale);
            }
            grants.push(grant);
            Some(skills::get(db, &item)?)
        } else {
            None
        };
        let description = input.description.ok_or(Error::Invalid)?;
        if description.trim().is_empty() || description.contains(['\n', '\r']) {
            return Err(Error::Invalid);
        }
        let next = SkillDraft {
            id: input.id,
            name,
            description: description.trim().into(),
            body: input.body.trim().replace("\r\n", "\n"),
            enabled: previous.is_some(),
        };
        skills::check(db, previous.as_ref().map(|s| &s.source), &next)?;
        Ok(Self::Library { previous, next })
    }

    pub(super) fn summary(&self) -> ReviewedChange {
        match self {
            Self::Profile(change) => ReviewedChange::Profile {
                fields: change.preview.clone(),
            },
            Self::Delete { preview, .. } => ReviewedChange::DeleteSkill {
                before: preview.clone(),
            },
            Self::Individual {
                previous,
                name,
                body,
            } => ReviewedChange::UpdateSkill {
                before: ReviewedSkill::individual(previous),
                after: ReviewedSkill::Individual {
                    name: name.clone(),
                    body: body.clone(),
                },
            },
            Self::Library { previous, next } => {
                let after = ReviewedSkill::Library {
                    draft: next.clone(),
                };
                match previous {
                    Some(skill) => ReviewedChange::UpdateSkill {
                        before: ReviewedSkill::Library {
                            draft: skill.draft.clone(),
                        },
                        after,
                    },
                    None => ReviewedChange::CreateSkill { after },
                }
            }
        }
    }

    pub(super) fn recheck(&self, db: &Connection, target: &Target) -> Result<()> {
        match self {
            Self::Profile(change) => change.recheck(db, &target.assistant),
            Self::Individual { .. } | Self::Delete { .. } => Ok(()), // Plan::recheck verifies the exact grant and revision.
            Self::Library { previous, next } => {
                skills::check(db, previous.as_ref().map(|s| &s.source), next)
            }
        }
    }

    pub(super) fn apply(&self, db: &Connection, target: &Target) -> Result<Value> {
        match self {
            Self::Profile(change) => change.apply(db, &target.assistant),
            Self::Delete { item, revision, .. } => {
                access::remove(db, item, *revision)?;
                Ok(json!({"id":item,"deleted":true}))
            }
            Self::Individual {
                previous,
                name,
                body,
            } => {
                let saved = access::update(db, previous, previous.revision, name, body)?;
                Ok(json!({"id":saved.id,"revision":saved.revision}))
            }
            Self::Library { previous, next } => {
                let saved = skills::store(db, previous.as_ref().map(|s| &s.source), next)?;
                Ok(
                    json!({"ok":true,"id":next.id,"name":next.name,"enabled":next.enabled,
                    "created":previous.is_none(),"revision":saved.source.revision}),
                )
            }
        }
    }
}
