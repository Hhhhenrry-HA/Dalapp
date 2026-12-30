//! Local-only backup and archive reader. The path comes from startWith, never
//! from a document provider, a model, the backup itself or a resident intent.
use super::{
    Bridge,
    assembly::{load_bytes, stage},
};
use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    chat::{Cursor, Message, Transcript},
    portable,
};
use dalapp_resident::Code;
use jni::{JNIEnv, objects::JObject};
use serde_json::{Value, json};
use std::{fs, path::Path, sync::Mutex, time::UNIX_EPOCH};

static ACCESS: Mutex<()> = Mutex::new(());
const COPY: &str = "restored-";
const TRANSFER: &str = "transfer-";
const PAGE: usize = 24;

fn id(text: &str) -> bool {
    text.len() == 32 && text.bytes().all(|b| b.is_ascii_hexdigit())
}

fn field<'a>(data: &'a Value, key: &str) -> Result<&'a str> {
    data[key].as_str().ok_or(Error::Invalid)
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

fn copies(root: &Path) -> Result<Value> {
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
            list.push(json!({"id":copy,"at":modified,"ready":file.path().join("home").is_dir()}));
        }
    }
    list.sort_by_key(|value| std::cmp::Reverse(value["at"].as_u64()));
    Ok(
        json!({"copies":list, "limit":portable::MAX_ARCHIVE_BYTES,"minimum":portable::MIN_PASSPHRASE_BYTES}),
    )
}

fn messages(
    turns: Vec<Transcript>,
    next: Value,
    author: &str,
    delegated: Option<(i64, String)>,
) -> Value {
    let mut lines = Vec::new();
    for turn in turns.into_iter().rev() {
        for (index, line) in turn.lines.into_iter().enumerate() {
            let (from, text) = match line.message {
                Message::User(body) => (
                    delegated
                        .as_ref()
                        .filter(|(id, _)| turn.version == Some(*id) && index == 0)
                        .map(|(_, issuer)| issuer.as_str()),
                    body,
                ),
                Message::Assistant { text, .. } => (Some(author), text),
                _ => continue,
            };
            if !text.is_empty() || !line.attachments.is_empty() {
                lines.push(json!({"from":from,"body":text,"files":line.attachments}));
            }
        }
        if !turn.exports.is_empty() {
            lines.push(json!({"from":author,"body":"","files":turn.exports}));
        }
    }
    json!({"lines":lines,"next":next})
}

fn read(home: &Home, key: &Credential, req: &Value) -> Result<Value> {
    let op = field(req, "op")?;
    let before = req["before"].as_i64();
    if op == "inbox" {
        return Ok(json!({"rows":home.inbox(key)?}));
    }
    if let Some(room) = req["room"].as_i64() {
        let group = home.group(key, room)?;
        let rows = home.group_page(key, &group, before, "", PAGE + 1)?;
        let start = usize::from(rows.len() > PAGE);
        let next = rows.get(start).filter(|_| start > 0).map(|r| r.id);
        let lines: Vec<_> = rows
            .into_iter()
            .skip(start)
            .map(|r| -> Result<Value> {
                if r.profile {
                    let profile: Value =
                        serde_json::from_str(&r.body).map_err(|_| Error::Content)?;
                    let names = profile["members"]
                        .as_array()
                        .ok_or(Error::Content)?
                        .iter()
                        .map(|member| field(member, "name"))
                        .collect::<Result<Vec<_>>>()?;
                    return Ok(json!({"title":field(&profile,"title")?, "members":names,
                        "body":field(&profile,"announcement")?, "files":[]}));
                }
                Ok(json!({"from":r.author_name,"body":r.body,"files":r.files}))
            })
            .collect::<Result<_>>()?;
        return Ok(json!({"lines":lines,"next":next}));
    }
    let target = Target {
        home: home.identity(key)?.to_owned(),
        assistant: field(req, "address")?.to_owned(),
    };
    if op == "work" {
        let mut tasks = home.work_list(key, &target, before, PAGE + 1)?;
        let next = tasks
            .get(PAGE - 1)
            .filter(|_| tasks.len() > PAGE)
            .map(|w| w.run);
        tasks.truncate(PAGE);
        return Ok(json!({"rows":tasks,"next":next}));
    }
    if let Some(thread) = req["thread"].as_i64() {
        let page = home.work_page(key, &target, thread, before, PAGE)?;
        let author = home.archive_author(key, &page.work.assistant)?;
        let delegated = page
            .work
            .issuer
            .as_deref()
            .map(|issuer| home.archive_author(key, issuer).map(|name| (thread, name)))
            .transpose()?;
        return Ok(messages(page.turns, json!(page.next), &author, delegated));
    }
    let cursor: Option<Cursor> =
        serde_json::from_value(req["before"].clone()).map_err(|_| Error::Invalid)?;
    let page = home.timeline(key, &target, "", cursor.as_ref(), PAGE)?;
    let author = home.archive_author(key, &target.assistant)?;
    Ok(messages(page.turns, json!(page.next), &author, None))
}

fn encode(value: impl serde::Serialize) -> Bridge<Vec<u8>> {
    serde_json::to_vec(&value).map_err(|_| Code::Storage)
}

pub(super) fn request(
    env: &mut JNIEnv,
    handle: i64,
    home: &str,
    vault: &JObject,
    req: &Value,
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
    let op = field(req, "op")?;
    if op == "list" {
        return encode(copies(&root)?);
    }
    let copy = field(req, "id")?;
    if !id(copy) {
        return Err(Code::Invalid);
    }
    let transfer = root.join(format!("{TRANSFER}{copy}"));
    let dir = root.join(format!("{COPY}{copy}"));
    let folder = dir.join("home");
    let slot_name = format!("restore:{home}:{copy}");
    match op {
        "export" | "readable" => {
            let selection: portable::BackupSelection =
                serde_json::from_value(req["selection"].clone()).map_err(|_| Code::Invalid)?;
            // Phone exports always name the visible selection, even for "all".
            // The kernel verifies membership against the same snapshot it exports.
            if selection.assistants.is_none() {
                return Err(Code::Invalid);
            }
            if op == "readable" {
                readable(&selection, &transfer)?;
                return encode(Value::Null);
            }
            let receipt = export(&selection, field(req, "password")?, &transfer)?;
            return encode(receipt);
        }
        "restore" => {
            let prepared = portable::prepare_backup(&transfer, field(req, "password")?)?;
            let key = Credential::issue()?;
            fs::create_dir(&dir).map_err(Error::from)?;
            let result = (|| -> Result<Value> {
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
                Ok(json!(summary))
            })();
            if result.is_err() {
                fs::remove_dir_all(&dir).map_err(Error::from)?;
            }
            return encode(result?);
        }
        "delete" | "inbox" | "page" | "work" | "attachment" => {}
        _ => return Err(Code::Invalid),
    }
    if !dir
        .symlink_metadata()
        .map_err(Error::from)?
        .file_type()
        .is_dir()
    {
        return Err(Code::Missing);
    }
    if op == "delete" {
        // Only the selected copy, including its sealed local key.
        fs::remove_dir_all(dir).map_err(Error::from)?;
        return encode(Value::Null);
    }
    let key = recover_key(env, vault, &slot_name)?;
    let archive = Home::open(&folder, &key)?;
    if op == "attachment" {
        return Ok(archive.archive_attachment(
            &key,
            field(req, "attachment")?,
            field(req, "sha256")?,
        )?);
    }
    encode(read(&archive, &key, req)?)
}

fn recover_key(env: &mut JNIEnv, vault: &JObject, slot: &str) -> Result<Credential> {
    let mut sealed = load_bytes(env, vault, slot)?.ok_or(Error::Missing)?;
    let key = Credential::restore(sealed.as_slice().try_into().map_err(|_| Error::Storage)?);
    sealed.fill(0);
    Ok(key)
}
