//! 37 handover. Never replace records already changed in the current home.
//! Retire with the single-use 37 reader after the owner's acceptance.
use super::{
    Credential, Error, Home, Result, Services37, Source, database, preferences, presentation,
    records, snapshot,
};
use rusqlite::{Connection, params};
use serde::Deserialize;
use serde_json::Value;
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::Path,
};

#[derive(Default)]
pub struct SshBatch {
    pub rows: Vec<Ssh37>,
    pub restored: BTreeSet<String>,
}

pub struct Ssh37 {
    pub id: String,
    pub name: String,
    pub host: String,
    pub port: u16,
    pub user: String,
    pub root: String,
    pub directories_only: bool,
    pub pin: String,
    pub password: String,
    pub key: String,
    pub phrase: String,
    pub private_key: bool,
}

fn servers(db: &Connection, directories_only: bool) -> Result<Vec<Ssh37>> {
    let mut rows = db.prepare(
        "SELECT name,host,port,username,assistantGrant,authType,encryptedPassword,
         encryptedPrivateKeyPem,encryptedPassphrase,remoteRootDir,id FROM ssh_environments ORDER BY updatedAt DESC,id"
    )?;
    let mut result = Vec::new();
    let mut rows = rows.query([])?;
    while let Some(row) = rows.next()? {
        let grant = row
            .get::<_, Option<String>>(4)?
            .and_then(|data| serde_json::from_str::<Value>(&data).ok())
            .filter(|grant| grant["version"] == 1);
        let pin = grant
            .as_ref()
            .and_then(|g| g["hostKey"].as_str())
            .unwrap_or_default();
        result.push(Ssh37 {
            id: row.get(10)?,
            name: row.get(0)?,
            host: row.get(1)?,
            port: row.get(2)?,
            user: row.get(3)?,
            pin: pin.to_owned(),
            private_key: match row.get::<_, String>(5)?.as_str() {
                "PRIVATE_KEY" => true,
                "PASSWORD" => false,
                _ => return Err(Error::Content),
            },
            password: row.get(6)?,
            key: row.get(7)?,
            phrase: row.get(8)?,
            root: row.get(9)?,
            directories_only,
        });
    }
    Ok(result)
}

// No model inputs or credentials. Keep completed sections only until the
// last repair succeeds. A failed channel must not resurrect a removed photo.
#[derive(Default)]
pub(super) struct Progress {
    finished: BTreeSet<String>,
    pending: BTreeMap<String, &'static str>,
}

impl Progress {
    fn failed(&mut self, key: &str, error: Error) {
        let cause = match error {
            Error::Missing | Error::Content | Error::Invalid | Error::Budget | Error::Format => {
                "content"
            }
            Error::Denied | Error::Locked => "locked",
            _ => "storage",
        };
        // Only a category crosses the UI boundary, never a contact or secret.
        self.pending
            .insert(key.split(':').next().unwrap_or(key).into(), cause);
    }
    pub(super) fn run(&mut self, key: &str, change: impl FnOnce() -> Result<()>) {
        if self.finished.contains(key) {
            return;
        }
        match change() {
            Ok(()) => {
                self.finished.insert(key.to_owned());
            }
            Err(error) => self.failed(key, error),
        }
    }
}

pub fn repair_phone(
    root: &Path,
    owner: &Credential,
    databases: &Path,
    files: &Path,
    mut seal: impl FnMut(&Home, &Credential, Option<&mut SshBatch>, Services37) -> Result<()>,
) -> Result<BTreeMap<String, &'static str>> {
    let parent = root.parent().ok_or(Error::Invalid)?;
    let done = parent.join("handover-phone-details");
    if !snapshot::present(&parent.join("handover-v37.lock"))? || snapshot::present(&done)? {
        return Ok(BTreeMap::new());
    }
    let (_lock, temporary) = snapshot::reserve(parent)?;
    let directories_only = snapshot::present(&parent.join("handover-39"))?;
    let mut backups = Vec::new();
    for entry in fs::read_dir(parent)? {
        let entry = entry?;
        if entry
            .file_name()
            .to_string_lossy()
            .starts_with("backup-v37-")
        {
            backups.push(entry.path());
        }
    }
    let backup = match backups.as_slice() {
        [] => return Err(Error::Missing),
        [one] => one.clone(),
        _ => {
            // A failed 37 conversion can have an earlier, incomplete snapshot.
            let source = Source::Android {
                databases,
                files,
                stage: &mut |_, _, _| Err(Error::Denied),
            };
            parent.join(snapshot::backup_name(&source.snapshot(None)?))
        }
    };
    if snapshot::present(&temporary)? {
        fs::remove_dir_all(&temporary)?;
    }
    snapshot::private_dir(&temporary)?;
    let scratch = temporary.canonicalize()?;
    snapshot::copy_databases(&backup, &scratch)?;
    let extra = snapshot::phone_extras(parent, files, &scratch)?;
    let home = Home::open(root, owner)?;
    let progress_file = parent.join("handover-phone-progress");
    let mut progress = Progress::default();
    if snapshot::present(&progress_file)? {
        progress.finished =
            serde_json::from_slice(&fs::read(&progress_file)?).map_err(|_| Error::Storage)?;
    }
    let chat = scratch.join("dalapp.db");
    let mut rooms = std::collections::HashMap::new();
    if snapshot::present(&chat)? {
        match database(&chat, 17, 0) {
            Ok(old) => {
                progress.run("history", || {
                    let mut state = home.state()?;
                    let tx = state.db.transaction()?;
                    if !directories_only {
                        restore(&old, &tx)?;
                    }
                    super::history::supplement(&old, &tx)?;
                    tx.commit()?;
                    Ok(())
                });
                // Match group portraits by the original journal, including on a
                // retry where history itself was already restored.
                let groups = || -> Result<_> {
                    let mut state = home.state()?;
                    let tx = state.db.transaction()?;
                    let mapping = super::groups::supplement(&old, &tx)?;
                    tx.commit()?;
                    Ok(mapping)
                };
                match groups() {
                    Ok(mapping) => rooms = mapping,
                    Err(e) => progress.failed("groups", e),
                }
            }
            Err(e) => progress.failed("history", e),
        }
    }
    let prefs = match preferences::restore(&scratch, files) {
        Ok(value) => Some(value),
        Err(e) => {
            progress.failed("preferences", e);
            None
        }
    };
    if let Err(e) = presentation::restore(
        &home,
        owner,
        &scratch,
        &extra,
        prefs.as_ref(),
        &rooms,
        &mut progress,
    ) {
        progress.failed("display", e);
    }
    let ciphertext = |name: &str| -> Result<Option<String>> {
        let path = scratch.join(name);
        if !snapshot::present(&path)? {
            return Ok(None);
        }
        Ok(Some(fs::read_to_string(path)?))
    };
    let service = scratch.join("dalapp-services.db");
    let open = || -> Result<_> {
        if snapshot::present(&service)? {
            Ok(Some(database(&service, 1, 0)?))
        } else {
            Ok(None)
        }
    };
    match open() {
        Err(e) => progress.failed("services", e),
        Ok(db) => {
            if let Some(database) = db.as_ref() {
                let mut batch = SshBatch {
                    rows: Vec::new(),
                    restored: progress
                        .finished
                        .iter()
                        .filter_map(|v| v.strip_prefix("ssh:").map(str::to_owned))
                        .collect(),
                };
                progress.run("ssh", || {
                    batch.rows = servers(database, directories_only)?;
                    seal(&home, owner, Some(&mut batch), Services37::default())
                });
                if progress.pending.contains_key("ssh") {
                    progress
                        .finished
                        .extend(batch.restored.into_iter().map(|id| format!("ssh:{id}")));
                }
            }
            progress.run("mcp", || {
                let old = Services37::read(db.as_ref(), &Value::Null, None, None)?;
                seal(&home, owner, None, old)
            });
            // Do not bind a package to the first visible account while its
            // original profile is still locked. HTTP tools are independent.
            if !progress.pending.contains_key("ssh") {
                progress.run("installations", || {
                    let Some(cipher) = ciphertext("mcp-installations")? else {
                        return Ok(());
                    };
                    let mut old = Services37::read(db.as_ref(), &Value::Null, None, Some(&cipher))?;
                    old.mcp.clear();
                    seal(&home, owner, None, old)
                });
            }
        }
    }
    progress.run("speech", || {
        let speech = ciphertext("speech")?;
        let old = Services37::read(
            None,
            prefs.as_ref().unwrap_or(&Value::Null),
            speech.as_deref(),
            None,
        )?;
        let voice = Services37 {
            speech: old.speech,
            rate: old.rate,
            ..Default::default()
        };
        seal(&home, owner, None, voice)
    });
    if let Some(prefs) = prefs {
        for channel in ["image", "web"] {
            progress.run(channel, || {
                let mut old = Services37::read(None, &prefs, None, None)?;
                old.rate = None;
                if channel == "image" {
                    old.web_profiles.clear();
                } else {
                    old.image_profiles.clear();
                }
                seal(&home, owner, None, old)
            });
        }
    }
    if !progress.pending.is_empty() {
        let path = scratch.join("progress");
        let mut f = fs::File::create_new(&path)?;
        serde_json::to_writer(&mut f, &progress.finished).map_err(|_| Error::Storage)?;
        f.sync_all()?;
        drop(f);
        fs::rename(path, &progress_file)?;
        snapshot::sync_dir(parent)?;
        return Ok(progress.pending);
    }
    fs::remove_dir_all(&scratch)?;
    fs::File::create_new(done)?.sync_all()?;
    if snapshot::present(&progress_file)? {
        fs::remove_file(progress_file)?;
    }
    snapshot::sync_dir(parent)?;
    Ok(progress.pending)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Cut {
    archived_through: usize,
    #[serde(default)]
    skipped: bool,
    error: Option<String>,
    #[serde(default)]
    pinned_user: bool,
    turn_start: Option<Prefix>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Prefix {
    archived_through: usize,
    content: String,
}

fn restore(old: &Connection, db: &Connection) -> Result<()> {
    let mut people = old.prepare("SELECT conversationId FROM local_assistants")?;
    let mut exists =
        db.prepare("SELECT 1 FROM chat_checkpoints WHERE assistant=? AND thread IS NULL")?;
    for owner in people.query_map([], |r| r.get::<_, String>(0))? {
        let owner = owner?;
        let who = records::local_id(&owner);
        if exists.exists([&who])? {
            continue;
        }
        if let Some((seq, at, summary)) = boundary(old, db, &owner, &who)? {
            db.execute(
                "INSERT INTO chat_checkpoints(assistant, through_seq, created_ms, summary)
                VALUES(?,?,?,?)",
                params![who, seq, at, summary],
            )?;
            // The trigger queues new summaries. This one already belonged to
            // the old memory history: never buy work on the user's behalf.
            if db.execute(
                "UPDATE chat_memory_progress SET through_seq=pending,pending=NULL
                WHERE assistant=? AND lane=0 AND pending=? AND dispatch IS NULL",
                params![who, seq],
            )? != 1
            {
                return Err(Error::Storage);
            }
            crate::chat::invalidate(db, &who)?;
        }
    }
    Ok(())
}

fn boundary(
    old: &Connection,
    db: &Connection,
    owner: &str,
    who: &str,
) -> Result<Option<(i64, i64, String)>> {
    // 37 counts individual model records. 38 combines tool turns into
    // exchanges, addressed by the old user message id, never by timestamp.
    let mut scan = old.prepare(
        "SELECT id,role,CASE WHEN role='CHECKPOINT' THEN content END,
        compactionJson,createdAt FROM messages WHERE conversationId=? ORDER BY position",
    )?;
    let mut rows = scan.query([owner])?;
    let mut count = 0usize;
    let mut users = Vec::new();
    let mut latest = None;
    while let Some(row) = rows.next()? {
        let id: String = row.get(0)?;
        match row.get::<_, String>(1)?.as_str() {
            "CHECKPOINT" => {
                let cut = row
                    .get::<_, Option<String>>(3)?
                    .and_then(|data| serde_json::from_str::<Cut>(&data).ok());
                if let Some(cut) = cut
                    && !cut.skipped
                    && cut.error.is_none()
                {
                    latest = Some((cut, count, row.get::<_, String>(2)?, row.get::<_, i64>(4)?));
                }
                continue;
            }
            "NOTICE"
                if !id.starts_with("delegation-result-")
                    && !id.starts_with("delegation-resume-") =>
            {
                continue;
            }
            "USER" => users.push((count, id)),
            _ => {}
        }
        count += 1;
    }
    let Some((cut, prior, content, at)) = latest else {
        return Ok(None);
    };
    if cut.archived_through > prior {
        return Ok(None);
    }
    let complete = |end| {
        end > 0
            && end <= prior
            && (end == count || users.binary_search_by_key(&end, |u| u.0).is_ok())
    };
    let prefix = if !cut.pinned_user && complete(cut.archived_through) {
        Prefix {
            content,
            archived_through: cut.archived_through,
        }
    } else if let Some(start) = cut
        .turn_start
        .filter(|s| s.archived_through < cut.archived_through && complete(s.archived_through))
    {
        start
    } else {
        return Ok(None);
    };
    if prefix.content.trim().is_empty() {
        return Ok(None);
    }
    let mut actual = db.prepare(
        "SELECT m.seq,r.request,r.phase,t.edited FROM messages m
        JOIN runs r ON r.id=m.run LEFT JOIN chat_turns t ON t.run=m.run
        WHERE m.assistant=? AND m.reply=0 AND r.scope=0 ORDER BY m.seq",
    )?;
    let mut rows = actual.query([who])?;
    let mut end = None;
    for (_, id) in users.iter().take_while(|u| u.0 < prefix.archived_through) {
        let Some(row) = rows.next()? else {
            return Ok(None);
        };
        if row.get::<_, String>(1)? != super::history::request(who, id) || row.get::<_, bool>(3)? {
            return Ok(None);
        }
        end = Some((row.get::<_, i64>(0)?, row.get::<_, crate::Phase>(2)?));
    }
    Ok(match end {
        Some((seq, crate::Phase::Answered)) => Some((seq, at, prefix.content)),
        _ => None,
    })
}
