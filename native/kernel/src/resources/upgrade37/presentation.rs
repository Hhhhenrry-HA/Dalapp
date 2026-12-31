//! Import display state separately from assistant portraits (model inputs).
use super::{Credential, Error, Home, Result, database, records, snapshot};
use crate::{
    chat::{CompactionChoice, attachments::valid_id},
    device,
};
use rusqlite::params;
use serde_json::{Value, json};
use std::{collections::HashMap, fs, io::Write, path::Path};

fn settings(home: &Home, owner: &Credential, p: &Value) -> Result<()> {
    if home.display_settings(owner)?.is_none()
        && [
            "theme_mode",
            "dynamic_color",
            "amoled_dark",
            "static_palette",
            "font_scale",
            "haptic_feedback",
        ]
        .iter()
        .any(|k| p.get(*k).is_some())
    {
        let display = json!({
            "themeMode":p["theme_mode"].as_str().unwrap_or("SYSTEM"),
            "dynamicColor":p["dynamic_color"].as_bool().unwrap_or(false),
            "amoledDark":p["amoled_dark"].as_bool().unwrap_or(false),
            "staticPalette":p["static_palette"].as_str().unwrap_or("SLATE_BLUE"),
            "fontScale":p["font_scale"].as_f64().unwrap_or(1.).clamp(0.85,1.25),
            "hapticFeedback":p["haptic_feedback"].as_bool().unwrap_or(true),
        });
        home.set_display_settings(
            owner,
            serde_json::from_value(display).map_err(|_| Error::Content)?,
        )?;
    }
    let previous = home.compression_preference(owner)?;
    if previous.percent == -1 && previous.record.is_none() {
        let mut choice = CompactionChoice {
            percent: match p["auto_compact_percent"].as_i64() {
                Some(n @ (0 | 70 | 80 | 90)) => n as i32,
                _ => -1,
            },
            record: p["compaction_preset_id"]
                .as_str()
                .filter(|id| !id.is_empty())
                .map(str::to_owned),
        };
        if choice != previous {
            // An absent or deleted preset cannot be rebound by display name.
            match home.set_compression_preference(owner, &previous, &choice) {
                Err(Error::Missing) if choice.record.is_some() => {
                    choice.record = None;
                    home.set_compression_preference(owner, &previous, &choice)?;
                }
                result => result?,
            }
        }
    }
    Ok(())
}

fn avatar(home: &Home, owner: &Credential, extra: &Path, address: &str, name: &str) -> Result<()> {
    let id = name
        .strip_suffix(".png")
        .filter(|id| valid_id(id))
        .ok_or(Error::Content)?;
    let mut source = extra.join("chat-avatars").join(name);
    if !snapshot::present(&source)? {
        // A photograph that was absent on upgrade can be recovered later.
        // Only the original UUID named by the sealed display index is valid.
        let originals = extra
            .parent()
            .and_then(Path::parent)
            .ok_or(Error::Invalid)?
            .join("chat-avatars");
        if !snapshot::present(&originals)? {
            return Err(Error::Content);
        }
        source = originals.join(name);
        if !snapshot::present(&source)? {
            return Err(Error::Content);
        }
    }
    let folder = home.root.join(device::PORTRAITS);
    if !snapshot::present(&folder.join(format!("self-{id}.png")))? {
        let part = folder.join(format!("self-{id}.part"));
        let mut staged = fs::File::create_new(&part)?;
        staged.write_all(&fs::read(source)?)?;
        staged.sync_all()?;
        drop(staged);
        home.set_avatar(owner, address, Some(id))?;
    }
    Ok(())
}

fn map_address(key: &str, rooms: &HashMap<String, i64>) -> Option<String> {
    if key == "self" {
        return Some(key.into());
    }
    if valid_id(key) {
        return Some(records::local_id(key));
    }
    rooms.get(key).map(|id| format!("group:{id}"))
}

pub(super) fn restore(
    home: &Home,
    owner: &Credential,
    scratch: &Path,
    extra: &Path,
    prefs: Option<&Value>,
    rooms: &HashMap<String, i64>,
    progress: &mut super::repair::Progress,
) -> Result<()> {
    if let Some(prefs) = prefs {
        progress.run("preferences", || settings(home, owner, prefs));
    }
    let live = |key: &str| -> Result<Option<String>> {
        let Some(address) = map_address(key, rooms) else {
            return Ok(None);
        };
        if valid_id(key)
            && !home
                .state()?
                .db
                .prepare_cached("SELECT 1 FROM active_contacts WHERE id=?")?
                .exists([&address])?
        {
            return Ok(None);
        }
        Ok(Some(address))
    };
    let path = scratch.join("chat-presentation.db");
    if snapshot::present(&path)? {
        let old = database(&path, 1, 0)?;
        let present = home.appearance(owner)?;
        let mut q =
            old.prepare("SELECT key,pinned,muted,avatar,nickname FROM chat_presentation")?;
        let mut rows = q.query([])?;
        while let Some(row) = rows.next()? {
            let Some(address) = live(&row.get::<_, String>(0)?)? else {
                continue;
            };
            if address == "self" {
                let name: String = row.get(4)?;
                progress.run("nickname", || {
                    if present.nickname.is_empty() && !name.is_empty() {
                        home.set_nickname(owner, &name)?;
                    }
                    Ok(())
                });
            } else {
                home.state()?.device(home)?.execute(
                    "INSERT OR IGNORE INTO chat_display(address,pinned,muted) VALUES(?,?,?)",
                    params![address, row.get::<_, bool>(1)?, row.get::<_, bool>(2)?],
                )?;
            }
            if let Some(name) = row.get::<_, Option<String>>(3)? {
                progress.run(&format!("avatar:{address}"), || {
                    if !present.avatars.contains_key(&address) {
                        avatar(home, owner, extra, &address, &name)?;
                    }
                    Ok(())
                });
            }
        }
    }
    if let Some(order) = prefs.and_then(|p| p["assistant_sidebar_order"].as_str()) {
        let order: Vec<String> = super::parse(order)?;
        let mut addresses = Vec::new();
        for key in order {
            if valid_id(&key)
                && let Some(address) = live(&key)?
            {
                addresses.push(address);
            }
        }
        let mut state = home.state()?;
        let tx = state.device(home)?.transaction()?;
        if !tx
            .prepare("SELECT 1 FROM chat_display WHERE position IS NOT NULL")?
            .exists([])?
        {
            for (i, address) in addresses.into_iter().enumerate() {
                tx.execute("INSERT INTO chat_display(address,position) VALUES(?,?) ON CONFLICT(address) DO UPDATE SET position=excluded.position",params![address,i as i64])?;
            }
        }
        tx.commit()?;
    }
    Ok(())
}
