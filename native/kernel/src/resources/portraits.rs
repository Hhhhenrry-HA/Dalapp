//! The owner's per-contact originals. Never infer a portrait from the chat avatar.
use super::{MAX_FILE_BYTES, Resources};
use crate::{Error, Result, Target, digest};
use rusqlite::{Connection, OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};

#[derive(Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum PortraitEdit {
    List {
        revision: Option<i64>,
    },
    Read {
        hash: String,
    },
    Save {
        revision: i64,
        replace: Option<String>,
    },
    Prefer {
        revision: i64,
        hash: String,
    },
    Remove {
        revision: i64,
        hash: String,
    },
}

#[derive(serde::Serialize, serde::Deserialize)]
pub struct ReviewedScene {
    pub people: Vec<Person>,
    pub surcharge: bool,
}

#[derive(Clone)]
pub(super) struct Scene {
    people: Vec<Person>,
    novel: bool,
}

#[derive(Clone, serde::Serialize, serde::Deserialize)]
pub struct Person {
    pub name: String,
    pub assistant: String,
    pub appearance: String,
    pub revision: i64,
    pub photos: Vec<String>,
    pub text_only: bool,
}

fn person(
    db: &Connection,
    who: String,
    text_only: bool,
    policy: super::PortraitPolicy,
    bytes: &mut usize,
) -> Result<Person> {
    let (name, appearance, revision): (String, String, i64) = db.query_row(
        "SELECT name,appearance,profile_revision FROM active_contacts WHERE id=?",
        [&who],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )?;
    let mut photos = Vec::new();
    if !text_only {
        let mut query=db.prepare("SELECT sha256,length(bytes) FROM res_portraits WHERE assistant=? ORDER BY preferred DESC,slot LIMIT ?")?;
        let mut rows = query.query(params![who, policy.photos as i64])?;
        while let Some(row) = rows.next()? {
            photos.push(row.get(0)?);
            *bytes += row.get::<_, u32>(1)? as usize;
        }
    }
    Ok(Person {
        name,
        assistant: who,
        revision,
        appearance,
        photos,
        text_only,
    })
}

impl Resources<'_> {
    pub fn portrait_trial(
        &self,
        target: &Target,
        item: &super::Item,
        revision: i64,
        prompt: &str,
        photos: bool,
    ) -> Result<(Value, Vec<super::ImageReference>)> {
        let policy = self.host.portrait_policy(item);
        let state = self.home.state()?;
        let db = &state.db;
        self.authorize(db, target)?;
        if item.kind!=super::Kind::Image || !db.prepare_cached(
            "SELECT 1 FROM res_items i JOIN res_grants g ON g.item=i.id
             WHERE i.id=? AND i.revision=? AND i.kind='image' AND g.assistant=? AND g.access=2 AND (i.owner IS NULL OR i.owner=g.assistant)"
        )?.exists(params![item.id,item.revision,target.assistant])? {return Err(Error::Denied)}
        if photos && policy.people == 0 {
            return Err(Error::Denied);
        }
        let mut size = 0;
        let person = person(db, target.assistant.clone(), !photos, policy, &mut size)?;
        if revision != person.revision || photos && person.photos.is_empty() {
            return Err(Error::Stale);
        }
        if size > super::MAX_INPUT_BYTES {
            return Err(Error::Budget);
        }
        let scene = Scene {
            people: vec![person],
            novel: policy.novel,
        };
        let spec = json!({"prompt":prompt,"depicted":["self"],"portrait_mode":if photos {"photos"} else {"description"}});
        let mut images = vec![];
        let prepared = scene.bind(db, &spec, &mut images)?;
        Ok((prepared, images))
    }
}

impl Scene {
    pub(super) fn select(
        db: &Connection,
        target: &Target,
        run: i64,
        route: super::Audience,
        generation: &super::tools::Generate,
        policy: super::PortraitPolicy,
        other: usize,
    ) -> Result<Option<Self>> {
        use super::{Audience, Kind, access};
        let spec = &generation.spec;
        let Some(values) = spec.get("depicted") else {
            return if spec.get("portrait_mode").is_some() {
                Err(Error::Invalid)
            } else {
                Ok(None)
            };
        };
        if !matches!(
            route,
            Audience::Private | Audience::Work(_) | Audience::Group(_)
        ) {
            return Err(Error::Denied);
        }
        let names = values
            .as_array()
            .filter(|v| !v.is_empty() && v.len() <= 14)
            .ok_or(Error::Invalid)?;
        let text_only = match spec["portrait_mode"].as_str() {
            Some("description") => true,
            Some("photos") => false,
            _ => return Err(Error::Invalid),
        };
        if !text_only && (policy.people == 0 || policy.novel && names.len() != 1) {
            return Err(Error::Denied);
        }
        let mut people: Vec<Person> = Vec::new();
        let mut count = other;
        let mut bytes = 0usize;
        for value in names {
            let who = match (value.as_str(), route) {
                (Some("self"), _) => target.assistant.clone(),
                (Some(name), Audience::Group(room)) => {
                    let mut query=db.prepare("SELECT a.id FROM active_contacts a JOIN ch_members m ON m.assistant=a.id WHERE m.room=? AND a.name=? LIMIT 2")?;
                    let found = query
                        .query_map(params![room, name], |r| r.get::<_, String>(0))?
                        .collect::<rusqlite::Result<Vec<_>>>()?;
                    if found.len() != 1 {
                        return Err(Error::Denied);
                    }
                    found[0].clone()
                }
                _ => return Err(Error::Denied),
            };
            let depicted = Target {
                home: target.home.clone(),
                assistant: who.clone(),
            };
            access::permit(db, &depicted, run, &generation.service, Kind::Image, true)?;
            let person = person(db, who, text_only, policy, &mut bytes)?;
            if people
                .iter()
                .any(|p| p.name.trim().to_lowercase() == person.name.trim().to_lowercase())
            {
                return Err(Error::Invalid);
            }
            count += person.photos.len();
            people.push(person);
        }
        if !text_only && count == other {
            return Err(Error::Missing);
        }
        if count > policy.photos && !text_only
            || people.iter().filter(|p| !p.photos.is_empty()).count() > policy.people
            || bytes > super::MAX_INPUT_BYTES
        {
            return Err(Error::Budget);
        }
        Ok(Some(Self {
            people,
            novel: policy.novel,
        }))
    }

    pub(super) fn summary(&self) -> ReviewedScene {
        ReviewedScene {
            people: self.people.clone(),
            surcharge: self.novel && self.people.iter().any(|p| !p.photos.is_empty()),
        }
    }

    pub(super) fn recheck(&self, db: &Connection, review: &super::Review) -> Result<()> {
        for person in &self.people {
            let target = Target {
                home: review.target.home.clone(),
                assistant: person.assistant.clone(),
            };
            let service = review.call.arguments["service"]
                .as_str()
                .ok_or(Error::Stale)?;
            super::access::permit(db, &target, review.run, service, super::Kind::Image, true)?;
            if !db
                .prepare_cached("SELECT 1 FROM active_contacts WHERE id=? AND profile_revision=?")?
                .exists(params![person.assistant, person.revision])?
            {
                return Err(Error::Stale);
            }
        }
        Ok(())
    }

    pub(super) fn bind(
        &self,
        db: &Connection,
        spec: &Value,
        refs: &mut Vec<super::ImageReference>,
    ) -> Result<Value> {
        let mut input = spec.clone();
        let mut prompt = input["prompt"]
            .as_str()
            .filter(|v| !v.trim().is_empty())
            .ok_or(Error::Invalid)?
            .to_owned();
        let start = refs.len();
        let mut size = refs.iter().map(|r| r.bytes.len()).sum::<usize>();
        for person in &self.people {
            if self.novel {
                if !person.appearance.trim().is_empty() {
                    prompt.push_str(&format!(", {}", person.appearance.trim()));
                }
            } else {
                prompt.push_str(&format!(
                    "\nFixed appearance of {}: {}",
                    json!(person.name),
                    person.appearance.trim()
                ));
            }
            for hash in &person.photos {
                let bytes = original(db, &person.assistant, hash)?;
                size += bytes.len();
                if size > super::MAX_INPUT_BYTES {
                    return Err(Error::Budget);
                }
                let mime = db.query_row(
                    "SELECT mime FROM res_portraits WHERE assistant=? AND sha256=?",
                    params![person.assistant, hash],
                    |r| r.get(0),
                )?;
                refs.push(super::ImageReference { bytes, mime });
                if !self.novel {
                    prompt.push_str(&format!(" [image {}]", refs.len()));
                }
            }
        }
        if refs.len() > start && !self.novel {
            prompt.push_str("\nUse the numbered portraits only for each named person's identity. Keep people distinct. Follow the scene for clothing, expression, pose, camera and setting.");
        }
        input["prompt"] = json!(prompt);
        Ok(input)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub struct PortraitRequest {
    pub target: Target,
    pub edit: PortraitEdit,
}

#[derive(serde::Serialize)]
pub struct PortraitPhoto {
    hash: String,
    mime: String,
    size: i64,
    preferred: bool,
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PortraitCollection {
    name: String,
    revision: i64,
    photos: Vec<PortraitPhoto>,
    limit: usize,
    max_bytes: usize,
    can_add: bool,
}

const PORTRAIT_LIMIT: usize = 4;

fn list(db: &Connection, who: &str) -> Result<PortraitCollection> {
    let (name, revision): (String, i64) = db.query_row(
        "SELECT name,profile_revision FROM active_contacts WHERE id=?",
        [who],
        |r| Ok((r.get(0)?, r.get(1)?)),
    )?;
    let mut stmt=db.prepare("SELECT sha256,mime,length(bytes),preferred FROM res_portraits WHERE assistant=? ORDER BY preferred DESC,slot")?;
    let photos = stmt
        .query_map([who], |r| {
            Ok(PortraitPhoto {
                hash: r.get(0)?,
                mime: r.get(1)?,
                size: r.get(2)?,
                preferred: r.get(3)?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(PortraitCollection {
        name,
        revision,
        can_add: photos.len() < PORTRAIT_LIMIT,
        photos,
        limit: PORTRAIT_LIMIT,
        max_bytes: MAX_FILE_BYTES,
    })
}

pub(super) fn original(db: &Connection, who: &str, hash: &str) -> Result<Vec<u8>> {
    let bytes: Vec<u8> = db
        .query_row(
            "SELECT bytes FROM res_portraits WHERE assistant=? AND sha256=?",
            params![who, hash],
            |r| r.get(0),
        )
        .optional()?
        .ok_or(Error::Stale)?;
    if digest(&bytes) != hash {
        return Err(Error::Content);
    }
    Ok(bytes)
}

impl Resources<'_> {
    /// Trusted owner surface only, distinct from the model's image tool.
    pub fn portraits(
        &self,
        target: &Target,
        action: PortraitEdit,
        bytes: Option<&[u8]>,
    ) -> Result<Vec<u8>> {
        if bytes.is_some() != matches!(action, PortraitEdit::Save { .. }) {
            return Err(Error::Invalid);
        }
        let incoming = if let Some(raw) = bytes {
            if raw.is_empty() || raw.len() > MAX_FILE_BYTES {
                return Err(Error::Budget);
            }
            let info = self.inspect("image", raw)?;
            let mime = info["mime"]
                .as_str()
                .filter(|m| matches!(*m, "image/png" | "image/jpeg" | "image/webp"))
                .ok_or(Error::Content)?;
            Some((digest(raw), mime.to_owned(), raw))
        } else {
            None
        };
        let mut state = self.home.state()?;
        self.authorize(&state.db, target)?;
        let who = &target.assistant;
        let revision = match &action {
            PortraitEdit::List { revision } => {
                let collection = list(&state.db, who)?;
                if revision.is_some_and(|expected| expected != collection.revision) {
                    return Err(Error::Stale);
                }
                return serde_json::to_vec(&collection).map_err(|_| Error::Storage);
            }
            PortraitEdit::Read { hash } => return original(&state.db, who, hash),
            PortraitEdit::Save { revision, .. }
            | PortraitEdit::Remove { revision, .. }
            | PortraitEdit::Prefer { revision, .. } => *revision,
        };
        let tx = state.db.transaction()?;
        if tx.execute("UPDATE assistants SET profile_revision=profile_revision+1 WHERE id=? AND profile_revision=? AND retired=0",params![who,revision])?!=1 {return Err(Error::Stale)}
        let changed = match action {
            PortraitEdit::Save { replace, .. } => {
                let (hash, mime, raw) = incoming.ok_or(Error::Invalid)?;
                if tx
                    .prepare("SELECT 1 FROM res_portraits WHERE assistant=? AND sha256=?")?
                    .exists(params![who, hash])?
                {
                    return Err(Error::Invalid);
                }
                if let Some(old) = replace {
                    tx.execute("UPDATE res_portraits SET sha256=?,mime=?,bytes=? WHERE assistant=? AND sha256=?",params![hash,mime,raw,who,old])?
                } else {
                    let slot:i64=tx.query_row("WITH slots(n) AS (VALUES (0),(1),(2),(3)) SELECT n FROM slots WHERE n NOT IN (SELECT slot FROM res_portraits WHERE assistant=?) ORDER BY n LIMIT 1",[who],|r|r.get(0)).optional()?.ok_or(Error::Budget)?;
                    tx.execute("INSERT INTO res_portraits(assistant,slot,sha256,mime,bytes,preferred) VALUES (?,?,?,?,?,NOT EXISTS(SELECT 1 FROM res_portraits WHERE assistant=?))",params![who,slot,hash,mime,raw,who])?
                }
            }
            PortraitEdit::Prefer { hash, .. } => {
                tx.execute(
                    "UPDATE res_portraits SET preferred=0 WHERE assistant=?",
                    [who],
                )?;
                tx.execute(
                    "UPDATE res_portraits SET preferred=1 WHERE assistant=? AND sha256=?",
                    params![who, hash],
                )?
            }
            PortraitEdit::Remove { hash, .. } => tx.execute(
                "DELETE FROM res_portraits WHERE assistant=? AND sha256=?",
                params![who, hash],
            )?,
            _ => return Err(Error::Invalid),
        };
        if changed != 1 {
            return Err(Error::Stale);
        }
        tx.execute("UPDATE res_portraits SET preferred=1 WHERE assistant=?1 AND slot=(SELECT min(slot) FROM res_portraits WHERE assistant=?1) AND NOT EXISTS(SELECT 1 FROM res_portraits WHERE assistant=?1 AND preferred=1)",[who])?;
        let result = serde_json::to_vec(&list(&tx, who)?).map_err(|_| Error::Storage)?;
        tx.commit()?;
        Ok(result)
    }
}
