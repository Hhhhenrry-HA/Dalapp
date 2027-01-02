//! Local-only backup and archive reader. The path comes from startWith, never
//! from a document provider, a model, the backup itself or a resident intent.
use super::{
    Bridge,
    assembly::{load_bytes, stage},
};
use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    chat::{self, Message, Transcript},
    portable,
};
use dalapp_resident::Code;
use jni::{JNIEnv, objects::JObject};
use std::{fs, path::Path, sync::Mutex, time::UNIX_EPOCH};

static ACCESS: Mutex<()> = Mutex::new(());
const COPY: &str = "restored-";
const TRANSFER: &str = "transfer-";
const PAGE: usize = 24;

#[derive(serde::Serialize, serde::Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum ArchiveCommand {
    List,
    Export {
        selection: portable::BackupSelection,
        password: String,
    },
    Readable {
        selection: portable::BackupSelection,
    },
    Restore {
        password: String,
    },
    Delete,
    Inbox,
    Group {
        room: i64,
        before: Option<i64>,
    },
    Private {
        address: String,
        before: Option<chat::Cursor>,
    },
    Work {
        address: String,
        before: Option<i64>,
    },
    Thread {
        address: String,
        thread: i64,
        before: Option<i64>,
    },
    Attachment {
        attachment: String,
        sha256: String,
    },
}

fn id(text: &str) -> bool {
    text.len() == 32 && text.bytes().all(|b| b.is_ascii_hexdigit())
}

// Private transfers include explicitly requested readable ZIPs. Clean up
// after process death before any new transfer, never touch a restored copy.
pub(super) fn clean_transfers(root: &Path) -> Result<()> {
    for file in fs::read_dir(root)? {
        let file = file?;
        if file
            .file_name()
            .to_str()
            .and_then(|n| n.strip_prefix(TRANSFER))
            .is_some_and(id)
            && file.file_type()?.is_file()
        {
            fs::remove_file(file.path())?;
        }
    }
    Ok(())
}

#[derive(serde::Serialize)]
pub(crate) struct ArchiveCopy {
    id: String,
    at: i64,
    ready: bool,
}

#[derive(serde::Serialize)]
pub(crate) struct ArchiveCatalog {
    copies: Vec<ArchiveCopy>,
    limit: i64,
    minimum: usize,
}

fn copies(root: &Path) -> Result<ArchiveCatalog> {
    let mut list = Vec::new();
    for file in fs::read_dir(root)? {
        let file = file?;
        let name = file.file_name();
        if let Some(copy) = name
            .to_str()
            .and_then(|n| n.strip_prefix(COPY))
            .filter(|s| id(s))
            && file.file_type()?.is_dir()
        {
            let modified = file
                .metadata()?
                .modified()?
                .duration_since(UNIX_EPOCH)
                .map_err(|_| Error::Storage)?
                .as_millis();
            list.push(ArchiveCopy {
                id: copy.to_owned(),
                at: i64::try_from(modified).map_err(|_| Error::Storage)?,
                ready: file.path().join("home").is_dir(),
            });
        }
    }
    list.sort_by_key(|copy| std::cmp::Reverse(copy.at));
    Ok(ArchiveCatalog {
        copies: list,
        limit: portable::MAX_ARCHIVE_BYTES as i64,
        minimum: portable::MIN_PASSPHRASE_BYTES,
    })
}

#[derive(serde::Serialize)]
pub(crate) struct ArchiveRow {
    name: String,
    destination: ArchiveCommand,
}

#[derive(serde::Serialize)]
pub(crate) struct ArchiveLine {
    from: Option<String>,
    title: Option<String>,
    body: String,
    members: Option<Vec<String>>,
    files: Vec<chat::Attachment>,
}

#[derive(serde::Serialize, Default)]
pub(crate) struct ArchivePage {
    rows: Vec<ArchiveRow>,
    lines: Vec<ArchiveLine>,
    work: Option<ArchiveCommand>,
    next: Option<ArchiveCommand>,
}

fn messages(
    turns: Vec<Transcript>,
    author: &str,
    delegated: Option<(i64, String)>,
) -> Vec<ArchiveLine> {
    let mut lines = Vec::new();
    for turn in turns.into_iter().rev() {
        for (index, line) in turn.lines.into_iter().enumerate() {
            let (from, body) = match line.message {
                Message::User(body) => (
                    delegated
                        .as_ref()
                        .filter(|(id, _)| turn.version == Some(*id) && index == 0)
                        .map(|(_, name)| name.clone()),
                    body,
                ),
                Message::Assistant { text, .. } => (Some(author.to_owned()), text),
                _ => continue,
            };
            if !body.is_empty() || !line.attachments.is_empty() {
                lines.push(ArchiveLine {
                    from,
                    title: None,
                    body,
                    members: None,
                    files: line.attachments,
                });
            }
        }
        if !turn.exports.is_empty() {
            lines.push(ArchiveLine {
                from: Some(author.to_owned()),
                title: None,
                body: String::new(),
                members: None,
                files: turn.exports,
            });
        }
    }
    lines
}

fn read(home: &Home, key: &Credential, op: ArchiveCommand) -> Result<ArchivePage> {
    use ArchiveCommand::*;
    let mut result = ArchivePage::default();
    match op {
        Inbox => {
            result.rows = home
                .inbox(key)?
                .into_iter()
                .map(|row| ArchiveRow {
                    name: row.name,
                    destination: match row.room {
                        Some(room) => Group { room, before: None },
                        None => Private {
                            address: row.address,
                            before: None,
                        },
                    },
                })
                .collect();
        }
        Group { room, before } => {
            let group = home.group(key, room)?;
            let rows = home.group_page(key, &group, before, "", PAGE + 1)?;
            let start = usize::from(rows.len() > PAGE);
            result.next = rows.get(start).filter(|_| start > 0).map(|row| Group {
                room,
                before: Some(row.id),
            });
            result.lines = rows
                .into_iter()
                .skip(start)
                .map(|row| {
                    if let Some(profile) = row.profile_snapshot {
                        ArchiveLine {
                            from: None,
                            title: Some(profile.title),
                            body: profile.announcement,
                            members: Some(
                                profile
                                    .members
                                    .into_iter()
                                    .map(|member| member.name)
                                    .collect(),
                            ),
                            files: vec![],
                        }
                    } else {
                        ArchiveLine {
                            from: row.author_name,
                            title: None,
                            body: row.body,
                            members: None,
                            files: row.files,
                        }
                    }
                })
                .collect();
        }
        Work { address, before } => {
            let target = archive_target(home, key, &address)?;
            let tasks = home.work_list(key, &target, before, PAGE)?;
            result.next = tasks.more.map(|cursor| Work {
                address: address.clone(),
                before: Some(cursor),
            });
            result.rows = tasks.items
                .into_iter()
                .map(|work| ArchiveRow {
                    name: work.title,
                    destination: Thread {
                        address: address.clone(),
                        thread: work.id,
                        before: None,
                    },
                })
                .collect();
        }
        Thread {
            address,
            thread,
            before,
        } => {
            let target = archive_target(home, key, &address)?;
            let page = home.work_page(key, &target, thread, before, PAGE)?;
            let author = home.archive_author(key, &page.work.assistant)?;
            let delegated = page
                .work
                .issuer
                .as_deref()
                .map(|issuer| home.archive_author(key, issuer).map(|name| (thread, name)))
                .transpose()?;
            result.lines = messages(page.turns, &author, delegated);
            result.next = page.next.map(|before| Thread {
                address,
                thread,
                before: Some(before),
            });
        }
        Private { address, before } => {
            let target = archive_target(home, key, &address)?;
            let page = home.timeline(key, &target, "", before.as_ref(), PAGE)?;
            let author = home.archive_author(key, &target.assistant)?;
            result.lines = messages(page.turns, &author, None);
            result.work = Some(Work {
                address: address.clone(),
                before: None,
            });
            result.next = page.next.map(|before| Private {
                address,
                before: Some(before),
            });
        }
        _ => return Err(Error::Invalid),
    }
    Ok(result)
}

fn archive_target(home: &Home, key: &Credential, address: &str) -> Result<Target> {
    Ok(Target {
        home: home.identity(key)?.to_owned(),
        assistant: address.to_owned(),
    })
}

fn encode(value: impl serde::Serialize) -> Bridge<Vec<u8>> {
    serde_json::to_vec(&value).map_err(|_| Code::Storage)
}

pub(super) fn request(
    env: &mut JNIEnv,
    handle: i64,
    home: &str,
    vault: &JObject,
    op: ArchiveCommand,
    copy: Option<&str>,
) -> Bridge<Vec<u8>> {
    let _guard = ACCESS.lock().map_err(|_| Code::Storage)?;
    let slot = super::slot()?;
    let resident = slot.resident(handle)?;
    if resident.identity() != home {
        return Err(Code::Denied);
    }
    let root = slot.directory.clone().ok_or(Code::Unavailable)?;
    let export = resident.backup_exporter();
    let readable = resident.readable_exporter();
    drop(slot);
    use ArchiveCommand::*;
    if matches!(op, List) {
        return encode(copies(&root)?);
    }
    let copy = copy.ok_or(Code::Invalid)?;
    if !id(copy) {
        return Err(Code::Invalid);
    }
    let transfer = root.join(format!("{TRANSFER}{copy}"));
    let dir = root.join(format!("{COPY}{copy}"));
    let folder = dir.join("home");
    let slot_name = format!("restore:{home}:{copy}");
    match &op {
        Export { selection, .. } | Readable { selection } => {
            // Phone exports always name the visible selection, even for "all".
            // The kernel verifies membership against the same snapshot it exports.
            if selection.assistants.is_none() {
                return Err(Code::Invalid);
            }
            if let Export { password, .. } = &op {
                return encode(export(selection, password, &transfer)?);
            }
            readable(selection, &transfer)?;
            return encode(());
        }
        Restore { password } => {
            let prepared = portable::prepare_backup(&transfer, password)?;
            let key = Credential::issue()?;
            fs::create_dir(&dir).map_err(Error::from)?;
            let result = (|| -> Result<portable::ImportSummary> {
                let staging = dir.join("partial");
                let (loaded, summary) = prepared.restore(&staging, &key)?;
                drop(loaded);
                stage(env, vault, &slot_name, key.key_bytes())?;
                let sealed = recover_key(env, vault, &slot_name)?;
                drop(Home::open_expected(
                    &staging,
                    &sealed,
                    Some(&summary.imported_home),
                )?);
                fs::rename(staging, &folder)?;
                Ok(summary)
            })();
            if result.is_err() {
                fs::remove_dir_all(&dir).map_err(Error::from)?;
            }
            return encode(result?);
        }
        Delete
        | Inbox
        | Group { .. }
        | Private { .. }
        | Work { .. }
        | Thread { .. }
        | Attachment { .. } => {}
        List => return Err(Code::Invalid),
    }
    if !dir
        .symlink_metadata()
        .map_err(Error::from)?
        .file_type()
        .is_dir()
    {
        return Err(Code::Missing);
    }
    if matches!(op, Delete) {
        // Only the selected copy, including its sealed local key.
        fs::remove_dir_all(dir).map_err(Error::from)?;
        return encode(());
    }
    let key = recover_key(env, vault, &slot_name)?;
    let archive = Home::open(&folder, &key)?;
    if let Attachment { attachment, sha256 } = op {
        return Ok(archive.archive_attachment(&key, &attachment, &sha256)?);
    }
    encode(read(&archive, &key, op)?)
}

fn recover_key(env: &mut JNIEnv, vault: &JObject, slot: &str) -> Result<Credential> {
    let mut sealed = load_bytes(env, vault, slot)?.ok_or(Error::Missing)?;
    let key = Credential::restore(sealed.as_slice().try_into().map_err(|_| Error::Storage)?);
    sealed.fill(0);
    Ok(key)
}
