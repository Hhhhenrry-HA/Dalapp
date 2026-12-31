//! Owner decisions for new chat media; never part of a profile proposal,
//! transferable profile or resource grant.
use crate::{Credential, Error, Grant, Home, Result, Target, channels};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Rule {
    #[default]
    Follow,
    Allow,
    Ask,
    Deny,
}

impl Rule {
    pub(crate) fn enabled(self) -> bool {
        self != Self::Deny
    }

    pub(crate) fn automatic(self, db: &Connection, who: &str) -> Result<bool> {
        match self {
            Self::Follow => {
                Ok(channels::approval_mode(db, who)? == channels::ApprovalMode::Automatic)
            }
            Self::Allow => Ok(true),
            Self::Ask => Ok(false),
            Self::Deny => Err(Error::Denied),
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MediaRules {
    pub image: Rule,
    pub speech: Rule,
}

pub(crate) fn current(db: &Connection, who: &str) -> Result<(i64, MediaRules)> {
    let row = db
        .prepare_cached("SELECT revision,rules FROM chat_media_rules WHERE assistant=?")?
        .query_row([who], |r| Ok((r.get(0)?, r.get::<_, String>(1)?)))
        .optional()?;
    match row {
        Some((revision, raw)) => Ok((
            revision,
            serde_json::from_str(&raw).map_err(|_| Error::Storage)?,
        )),
        None => Ok((0, MediaRules::default())),
    }
}

impl Home {
    pub fn media_rules(&self, owner: &Credential, target: &Target) -> Result<(i64, MediaRules)> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        current(&state.db, &target.assistant)
    }

    pub fn set_media_rules(
        &self,
        owner: &Credential,
        target: &Target,
        revision: i64,
        rules: MediaRules,
    ) -> Result<i64> {
        let state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        let (saved, prior) = current(db, &target.assistant)?;
        if saved != revision {
            return Err(Error::Stale);
        }
        if rules == prior {
            return Ok(revision);
        }
        db.query_row(
            "INSERT INTO chat_media_rules(assistant,revision,rules) VALUES (?,1,?)
             ON CONFLICT(assistant) DO UPDATE SET revision=revision+1,rules=excluded.rules RETURNING revision",
            params![target.assistant, serde_json::to_string(&rules).map_err(|_| Error::Invalid)?],
            |row| row.get(0),
        ).map_err(Into::into)
    }
}
