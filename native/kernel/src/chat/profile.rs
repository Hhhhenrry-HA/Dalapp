//! Standing text for a single assistant and its owner. Direct edits and
//! approved proposals use the same validators and revision checks.
use crate::{Credential, Error, Grant, Home, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

const MAX_FIELD: usize = 64 * 1024;

// These names are also the saved profile keys in the device vault.
#[allow(non_camel_case_types)]
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
pub enum TtsProvider {
    SYSTEM,
    FISH_AUDIO,
    OPENAI,
    DISABLED,
}

impl TtsProvider {
    pub fn cloud(self) -> bool {
        matches!(self, Self::FISH_AUDIO | Self::OPENAI)
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct ContactVoice {
    pub provider: TtsProvider,
    pub voice_id: String,
}

impl ContactVoice {
    fn valid(&self) -> bool {
        self.provider.cloud()
            && self.voice_id.trim() == self.voice_id
            && !self.voice_id.is_empty()
            && self.voice_id.encode_utf16().count() <= 128
            && !self.voice_id.chars().any(char::is_control)
    }
}

fn decode_voice(value: Option<String>) -> Result<Option<ContactVoice>> {
    value
        .map(|raw| {
            serde_json::from_str::<ContactVoice>(&raw)
                .ok()
                .filter(ContactVoice::valid)
                .ok_or(Error::Content)
        })
        .transpose()
}

pub(crate) fn contact_voice(db: &Connection, assistant: &str) -> Result<Option<ContactVoice>> {
    decode_voice(db.query_row(
        "SELECT voice FROM active_contacts WHERE id=?",
        [assistant],
        |r| r.get(0),
    )?)
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Profile {
    pub name: String,
    pub persona: String,
    pub style: String,
    pub gender: String,
    pub appearance: String,
    pub voice: Option<ContactVoice>,
    pub revision: i64,
}

#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct OwnerProfile {
    pub body: String,
    pub revision: i64,
}

pub(super) fn owner_profile(db: &Connection) -> Result<OwnerProfile> {
    Ok(db
        .query_row("SELECT body,revision FROM owner_profile", [], |r| {
            Ok(OwnerProfile {
                body: r.get(0)?,
                revision: r.get(1)?,
            })
        })
        .optional()?
        .unwrap_or_default())
}

pub(super) fn load(db: &Connection, assistant: &str) -> Result<Profile> {
    let (mut profile, voice) = db.query_row(
        "SELECT name,persona,style,gender,appearance,profile_revision,voice FROM assistants WHERE id=?",
        [assistant],
        |r| {
            Ok((Profile {
                name: r.get(0)?,
                persona: r.get(1)?,
                style: r.get(2)?,
                gender: r.get(3)?,
                appearance: r.get(4)?,
                voice: None,
                revision: r.get(5)?,
            }, r.get(6)?))
        },
    )
    .optional()?
    .ok_or(Error::Missing)?;
    profile.voice = decode_voice(voice)?;
    Ok(profile)
}

impl Home {
    pub fn owner_profile(&self, owner: &Credential) -> Result<OwnerProfile> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        owner_profile(&state.db)
    }

    pub fn set_owner_profile(
        &self,
        owner: &Credential,
        revision: i64,
        body: &str,
    ) -> Result<OwnerProfile> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        save_owner(&state.db, revision, body)
    }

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
        save(&state.db, &target.assistant, next)
    }
}

fn save_owner(db: &Connection, revision: i64, body: &str) -> Result<OwnerProfile> {
    if body.encode_utf16().count() > MAX_FIELD {
        return Err(Error::Invalid);
    }
    let current = owner_profile(db)?;
    if current.revision != revision {
        return Err(Error::Stale);
    }
    if current.body == body {
        return Ok(current);
    }
    // Clearing retains only the revision: a stale editor must not recreate deleted text.
    db.execute(
        "INSERT INTO owner_profile VALUES(1,?,1)
            ON CONFLICT(singleton) DO UPDATE SET body=excluded.body,revision=revision+1",
        [body],
    )?;
    owner_profile(db)
}

pub(crate) fn valid_display_name(name: &str) -> bool {
    !name.trim().is_empty()
        && !name.chars().any(char::is_control)
        && name
            .trim()
            .chars()
            .map(|c| if c.is_ascii() { 1 } else { 2 })
            .sum::<usize>()
            <= 16
}

fn validate(next: &Profile) -> Result<()> {
    if !valid_display_name(&next.name)
        || next.gender.encode_utf16().count() > 32
        || next.gender.chars().any(char::is_control)
        || next.appearance.encode_utf16().count() > 2000
        || next.voice.as_ref().is_some_and(|v| !v.valid())
        || [&next.persona, &next.style]
            .iter()
            .any(|f| f.encode_utf16().count() > MAX_FIELD)
    {
        return Err(Error::Invalid);
    }
    Ok(())
}

fn save(db: &Connection, assistant: &str, next: &Profile) -> Result<i64> {
    validate(next)?;
    let revision = next.revision.checked_add(1).ok_or(Error::Invalid)?;
    if db.execute(
        "UPDATE assistants SET name=?,persona=?,style=?,gender=?,appearance=?,voice=?,profile_revision=?
            WHERE id=? AND profile_revision=?",
        params![
            next.name,
            next.persona,
            next.style,
            next.gender,
            next.appearance,
            next.voice.as_ref().map(serde_json::to_string).transpose().map_err(|_| Error::Invalid)?,
            revision,
            assistant,
            next.revision
        ],
    )? != 1
    {
        return Err(Error::Stale);
    }
    Ok(revision)
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ProfileField {
    Name,
    Identity,
    Soul,
    Gender,
    Appearance,
    User,
}

#[derive(Clone, Debug, Serialize)]
pub struct ProfileDifference {
    field: ProfileField,
    before: String,
    after: String,
}

#[derive(Clone, Debug)]
pub(crate) struct ProfileChange {
    friend: Option<Profile>,
    user: Option<OwnerProfile>,
    pub(crate) preview: Vec<ProfileDifference>,
}

impl ProfileChange {
    pub(crate) fn prepare(db: &Connection, assistant: &str, arguments: &Value) -> Result<Self> {
        let mut friend = load(db, assistant)?;
        let mut user = owner_profile(db)?;
        let mut changed = false;
        let mut shared = false;
        let mut fields = Vec::new();
        for (name, value) in arguments.as_object().ok_or(Error::Invalid)? {
            let text = value.as_str().ok_or(Error::Invalid)?;
            let field = ProfileField::deserialize(serde::de::value::StrDeserializer::<
                serde::de::value::Error,
            >::new(name))
            .map_err(|_| Error::Invalid)?;
            let next = if matches!(field, ProfileField::Name) || text.trim().is_empty() {
                text.trim()
            } else {
                text
            };
            let previous = match field {
                ProfileField::Name => &mut friend.name,
                ProfileField::Identity => &mut friend.persona,
                ProfileField::Soul => &mut friend.style,
                ProfileField::Gender => &mut friend.gender,
                ProfileField::Appearance => &mut friend.appearance,
                ProfileField::User => &mut user.body,
            };
            if previous == next {
                continue;
            }
            if matches!(field, ProfileField::User) {
                shared = true;
            } else {
                changed = true;
            }
            fields.push(ProfileDifference {
                field,
                before: std::mem::replace(previous, next.into()),
                after: next.into(),
            });
        }
        if fields.is_empty() || user.body.encode_utf16().count() > MAX_FIELD {
            return Err(Error::Invalid);
        }
        validate(&friend)?;
        Ok(Self {
            friend: changed.then_some(friend),
            user: shared.then_some(user),
            preview: fields,
        })
    }

    pub(crate) fn recheck(&self, db: &Connection, assistant: &str) -> Result<()> {
        if let Some(friend) = &self.friend
            && load(db, assistant)?.revision != friend.revision
        {
            return Err(Error::Stale);
        }
        if let Some(user) = &self.user
            && owner_profile(db)?.revision != user.revision
        {
            return Err(Error::Stale);
        }
        Ok(())
    }

    pub(crate) fn apply(&self, db: &Connection, assistant: &str) -> Result<Value> {
        if let Some(friend) = &self.friend {
            save(db, assistant, friend)?;
        }
        if let Some(user) = &self.user {
            save_owner(db, user.revision, &user.body)?;
        }
        Ok(json!({"ok":true}))
    }
}
