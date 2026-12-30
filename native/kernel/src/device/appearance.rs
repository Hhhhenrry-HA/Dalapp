//! Device-only display. The Android picker provides an already cropped PNG,
//! never a URI, filename or original photo to a model or portable snapshot.
use crate::{Credential, Error, Grant, Home, Result, archive, chat::attachments::valid_id};
use rusqlite::Connection;
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, fs, io::Read};

const NICKNAME_LIMIT: usize = 40;
const AVATAR_EDGE: u32 = 384;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields, rename_all = "camelCase")]
pub struct Display {
    theme_mode: String,
    dynamic_color: bool,
    amoled_dark: bool,
    static_palette: String,
    font_scale: f32,
    haptic_feedback: bool,
}

#[derive(Serialize)]
pub struct Appearance {
    pub nickname: String,
    pub avatars: BTreeMap<String, String>,
    nickname_limit: usize,
    avatar_edge: u32,
}

fn current(db: &Connection) -> Result<Appearance> {
    let nickname = db.query_row("SELECT nickname FROM self_display", [], |row| row.get(0))?;
    let mut query =
        db.prepare("SELECT address,avatar FROM chat_display WHERE avatar IS NOT NULL")?;
    let avatars = query
        .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?
        .collect::<rusqlite::Result<BTreeMap<_, _>>>()?;
    if avatars.values().any(|id| !valid_id(id)) {
        return Err(Error::Storage);
    }
    Ok(Appearance {
        nickname,
        avatars,
        nickname_limit: NICKNAME_LIMIT,
        avatar_edge: AVATAR_EDGE,
    })
}

/// A process death before or after switching the pointer leaves at most a
/// discarded photo. Never touch the attachment or delivery directories.
pub(super) fn retire_unused(home: &Home, db: &Connection, opening: bool) -> Result<()> {
    let current = current(db)?
        .avatars
        .into_values()
        .collect::<std::collections::HashSet<_>>();
    let dir = home.root.join(super::PORTRAITS);
    if !dir.try_exists()? {
        fs::create_dir(&dir)?;
    }
    archive::require(&dir, true)?;
    for file in fs::read_dir(dir)? {
        let file = file?;
        let name = file.file_name();
        if let Some(id) = name
            .to_str()
            .and_then(|s| s.strip_prefix("self-"))
            .and_then(|s| {
                s.strip_suffix(".png").or_else(|| {
                    if opening {
                        s.strip_suffix(".part")
                    } else {
                        None
                    }
                })
            })
            && valid_id(id)
            && !current.contains(id)
        {
            archive::require(&file.path(), false)?;
            fs::remove_file(file.path())?;
        }
    }
    Ok(())
}

impl Home {
    pub fn display_settings(&self, owner: &Credential) -> Result<Option<Display>> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let stored: Option<String> =
            state
                .device(self)?
                .query_row("SELECT display FROM self_display", [], |row| row.get(0))?;
        stored
            .as_deref()
            .map(serde_json::from_str)
            .transpose()
            .map_err(|_| Error::Storage)
    }

    pub fn set_display_settings(&self, owner: &Credential, value: Display) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if !(0.85..=1.25).contains(&value.font_scale)
            || !matches!(value.theme_mode.as_str(), "SYSTEM" | "DARK" | "LIGHT")
            || !matches!(
                value.static_palette.as_str(),
                "SLATE_BLUE" | "WARM_AMBER" | "FOREST_SAGE" | "ROSE_QUARTZ"
            )
        {
            return Err(Error::Invalid);
        }
        let encoded = serde_json::to_string(&value).map_err(|_| Error::Invalid)?;
        state
            .device(self)?
            .execute("UPDATE self_display SET display=?", [encoded])?;
        Ok(())
    }

    pub fn appearance(&self, owner: &Credential) -> Result<Appearance> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        current(state.device(self)?)
    }

    pub fn set_nickname(&self, owner: &Credential, name: &str) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let name = name.trim();
        if name.chars().count() > NICKNAME_LIMIT || name.chars().any(char::is_control) {
            return Err(Error::Invalid);
        }
        state
            .device(self)?
            .execute("UPDATE self_display SET nickname=?", [name])?;
        Ok(())
    }

    pub fn set_avatar(
        &self,
        owner: &Credential,
        address: &str,
        staged: Option<&str>,
    ) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if address!="self" && !state.db.prepare_cached("SELECT 1 FROM active_contacts WHERE id=?1 UNION ALL SELECT 1 FROM ch_groups WHERE 'group:'||id=?1")?.exists([address])?{
            return Err(Error::Missing);
        }
        let db = state.device(self)?;
        if let Some(id) = staged {
            if !valid_id(id) {
                return Err(Error::Invalid);
            }
            let dir = self.root.join(super::PORTRAITS);
            archive::require(&dir, true)?;
            let source = dir.join(format!("self-{id}.part"));
            let destination = dir.join(format!("self-{id}.png"));
            archive::require(&source, false)?;
            let mut file = fs::File::open(&source)?;
            let mut header = [0u8; 24];
            file.read_exact(&mut header)?;
            if &header[..8] != b"\x89PNG\r\n\x1a\n"
                || &header[12..16] != b"IHDR"
                || header[16..20] != header[20..24]
                || !(1..=AVATAR_EDGE).contains(&u32::from_be_bytes([
                    header[16], header[17], header[18], header[19],
                ]))
                || file.metadata()?.len() > 1024 * 1024
                || destination.try_exists()?
            {
                return Err(Error::Invalid);
            }
            drop(file);
            fs::rename(source, &destination)?;
            #[cfg(unix)]
            fs::File::open(dir)?.sync_all()?;
        }
        let saved = db.execute("INSERT INTO chat_display(address,avatar) VALUES(?,?) ON CONFLICT(address) DO UPDATE SET avatar=excluded.avatar", rusqlite::params![address,staged]);
        retire_unused(self, db, false)?;
        saved?;
        Ok(())
    }
}
