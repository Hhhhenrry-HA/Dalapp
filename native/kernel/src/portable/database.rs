//! Logical snapshots only. All identifiers and all DDL come from this build; an
//! incoming package can supply values, never SQL, SQLite pages or table names.
use super::{Files, Record, resource_name};
use crate::{Error, Phase, Result, channels, chat, digest, home, resources};
use rusqlite::{
    Connection, params, params_from_iter,
    types::{Value as Sql, ValueRef},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet};

#[derive(Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub(super) struct Records {
    pub tables: BTreeMap<String, Vec<Record>>,
    // The highest surviving row need not be the last id issued before removal.
    pub sequences: BTreeMap<String, i64>,
}

fn tables() -> impl Iterator<Item = &'static str> {
    ["owner_profile", "assistants", "grants", "runs", "messages"]
        .into_iter()
        .chain(chat::PORTABLE_TABLES.iter().copied())
        .chain(resources::PORTABLE_TABLES.iter().copied())
        .chain(channels::PORTABLE_TABLES.iter().copied())
}

const LOCAL_TABLES: [&str; 3] = ["home", "request_log", "res_memory_undo"];

fn empty() -> Result<Connection> {
    let db = Connection::open_in_memory()?;
    db.execute_batch(
        "PRAGMA trusted_schema=OFF; PRAGMA temp_store=MEMORY; PRAGMA foreign_keys=ON;",
    )?;
    home::install_schema(&db)?;
    Ok(db)
}

// Deployed v22 archives have no device-only rules, translations or history annotations.
// Check their exact schema locally without changing the archive fingerprint.
const CHAT_LOCAL: [&str; 4] = [
    "chat_media_rules",
    "chat_translations",
    "chat_history_details",
    "chat_group_history",
];

fn schema(db: &Connection, portable: bool) -> Result<String> {
    let mut sql = db.prepare(
        "SELECT type,name,sql FROM main.sqlite_schema
        WHERE name NOT GLOB 'sqlite_*' ORDER BY type,name",
    )?;
    let mut entries = sql
        .query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?.replace("\r\n", "\n"),
            ))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    // Only the live writer has disposable FTS tables. No index pages or
    // tokenizer-specific data are part of the portable schema.
    entries.retain(|(_, name, _)| !crate::search::derived(name));
    let mut allowed: BTreeSet<_> = tables().collect();
    // Required in a live home, never copied into portable records.
    // Before-images are local undo, not portable memories. Never export
    // a superseded version through a backup or an assistant-only export.
    allowed.extend(LOCAL_TABLES);
    allowed.extend(CHAT_LOCAL);
    for (kind, name, _) in &entries {
        if kind == "table" && !allowed.remove(name.as_str()) {
            return Err(Error::Storage);
        }
    }
    if !allowed.is_empty() {
        return Err(Error::Storage);
    }
    if portable {
        entries.retain(|(_, name, _)| !CHAT_LOCAL.contains(&name.as_str()));
    }
    Ok(digest(
        &serde_json::to_vec(&entries).map_err(|_| Error::Storage)?,
    ))
}

pub(crate) fn check_live(db: &Connection, id: &str) -> Result<String> {
    let fingerprint = schema(db, false)?;
    if !super::validate::hex(id, 32)
        || db.query_row("PRAGMA user_version", [], |r| r.get::<_, i64>(0))? != home::SCHEMA
        || !db
            .prepare("SELECT 1 FROM home WHERE singleton=1 AND identity=?")?
            .exists([id])?
        || fingerprint != schema(&empty()?, false)?
    {
        return Err(Error::Storage);
    }
    schema(db, true)
}

pub(super) fn check_integrity(db: &Connection) -> Result<()> {
    if db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))? != "ok"
        || db.prepare("PRAGMA foreign_key_check")?.exists([])?
    {
        return Err(Error::Storage);
    }
    Ok(())
}

fn select(name: &str) -> String {
    // The verifier must never leave the live connection, even for a still-active grant.
    let fields = if name == "grants" {
        "id,scope,assistant"
    } else {
        "*"
    };
    format!("SELECT {fields} FROM main.\"{name}\" ORDER BY rowid")
}

fn read_table(db: &Connection, name: &str, files: &mut Files) -> Result<Vec<Record>> {
    let mut sql = db.prepare(&select(name))?;
    let fields: Vec<_> = sql.column_names().into_iter().map(str::to_owned).collect();
    let mut rows = sql.query([])?;
    let mut result = Vec::new();
    while let Some(row) = rows.next()? {
        let mut values = Record::new();
        for (i, field) in fields.iter().enumerate() {
            let value = match row.get_ref(i)? {
                ValueRef::Null => Value::Null,
                ValueRef::Integer(v) => v.into(),
                ValueRef::Text(v) => std::str::from_utf8(v).map_err(|_| Error::Content)?.into(),
                ValueRef::Blob(v)
                    if matches!(name, "res_files" | "res_portraits" | "chat_attachments")
                        && field == "bytes" =>
                {
                    let hash = digest(v);
                    if row.get::<_, String>("sha256")? != hash {
                        return Err(Error::Content);
                    }
                    let key = resource_name(&hash);
                    files.entry(key.clone()).or_insert_with(|| v.to_vec());
                    json!({"file":key})
                }
                _ => return Err(Error::Storage),
            };
            values.insert(field.clone(), value);
        }
        result.push(values);
    }
    Ok(result)
}

fn sequences(db: &Connection) -> Result<BTreeMap<String, i64>> {
    let mut seq = BTreeMap::new();
    let mut sql = db.prepare("SELECT name,seq FROM main.sqlite_sequence")?;
    let mut rows = sql.query([])?;
    while let Some(row) = rows.next()? {
        let name: String = row.get(0)?;
        if LOCAL_TABLES.contains(&name.as_str()) {
            continue;
        }
        let value = row.get(1)?;
        if seq.insert(name, value).is_some() {
            return Err(Error::Storage);
        }
    }
    let mut auto = db.prepare(
        "SELECT 1 FROM main.sqlite_schema WHERE type='table' AND name=?
               AND instr(upper(sql),'AUTOINCREMENT')>0",
    )?;
    for name in tables() {
        if auto.exists([name])? {
            let query = format!("SELECT coalesce(max(rowid),0) FROM main.\"{name}\"");
            let high: i64 = db.query_row(&query, [], |r| r.get(0))?;
            if seq.get(name).copied().unwrap_or(0) < high {
                return Err(Error::Storage);
            }
        } else if seq.contains_key(name) {
            return Err(Error::Storage);
        }
    }
    if seq
        .iter()
        .any(|(name, &n)| n < 0 || !tables().any(|t| t == name))
    {
        return Err(Error::Storage);
    }
    Ok(seq)
}

pub(super) fn collect(db: &Connection, files: &mut Files) -> Result<Records> {
    let blob_bytes: i64 = db.query_row(
        "SELECT (SELECT coalesce(sum(length(bytes)),0) FROM res_files)
         + (SELECT coalesce(sum(length(bytes)),0) FROM chat_attachments)
         + (SELECT coalesce(sum(length(bytes)),0) FROM res_portraits)",
        [],
        |r| r.get(0),
    )?;
    if blob_bytes > super::package::FILES_LIMIT as i64 {
        return Err(Error::Budget);
    }
    let mut records = BTreeMap::new();
    for name in tables() {
        records.insert(name.to_owned(), read_table(db, name, files)?);
    }
    Ok(Records {
        tables: records,
        sequences: sequences(db)?,
    })
}

/// The projection owns only local relational data until selection is final.
/// Blob tables preserve the source rowid inside this transaction; the one-byte
/// stand-in never reaches collect(), verification of file digests or disk.
pub(super) fn selected(
    source: &Connection,
    filter: impl FnOnce(&mut Connection) -> Result<usize>,
) -> Result<(Connection, usize)> {
    let mut db = empty()?;
    let tx = db.transaction()?;
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;
    tx.execute("INSERT INTO home VALUES(1,?)", [crate::unique()?])?;
    let mut deferred = Vec::new();
    for name in tables() {
        let query = source.prepare(&select(name))?;
        let mut columns = query.column_names();
        let blobs = columns.contains(&"bytes");
        if blobs {
            columns.insert(0, "rowid");
            deferred.push(name);
        }
        let fields = columns
            .iter()
            .map(|c| format!("\"{c}\""))
            .collect::<Vec<_>>();
        let targets = fields.join(",");
        let mut reads = fields;
        if let Some(at) = columns.iter().position(|c| *c == "bytes") {
            reads[at] = "zeroblob(1)".into();
        }
        let placeholders = vec!["?"; columns.len()].join(",");
        let mut read = source.prepare(&format!(
            "SELECT {} FROM main.\"{name}\" ORDER BY rowid",
            reads.join(",")
        ))?;
        let mut writer = tx.prepare(&format!(
            "INSERT INTO main.\"{name}\"({targets}) VALUES({placeholders})"
        ))?;
        let mut rows = read.query([])?;
        while let Some(row) = rows.next()? {
            let values = (0..columns.len())
                .map(|i| row.get::<_, Sql>(i))
                .collect::<rusqlite::Result<Vec<_>>>()?;
            writer.execute(params_from_iter(values))?;
        }
    }
    restore_sequences(&tx, &sequences(source)?)?;
    disarm(&tx)?;
    tx.commit()?;
    let count = filter(&mut db)?;
    let mut remaining = super::package::FILES_LIMIT;
    let tx = db.transaction()?;
    for name in deferred {
        let mut keys = tx.prepare(&format!("SELECT rowid FROM main.\"{name}\" ORDER BY rowid"))?;
        let mut source_file =
            source.prepare(&format!("SELECT bytes FROM main.\"{name}\" WHERE rowid=?"))?;
        let mut insert =
            tx.prepare(&format!("UPDATE main.\"{name}\" SET bytes=? WHERE rowid=?"))?;
        let ids = keys
            .query_map([], |r| r.get::<_, i64>(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for row in ids {
            let bytes: Vec<u8> = source_file.query_row([row], |r| r.get(0))?;
            remaining = remaining.checked_sub(bytes.len()).ok_or(Error::Budget)?;
            insert.execute(params![bytes, row])?;
        }
    }
    super::validate::references(&tx)?;
    tx.commit()?;
    Ok((db, count))
}

fn cell(value: &Value, files: &Files) -> Result<Sql> {
    match value {
        Value::Null => Ok(Sql::Null),
        Value::Number(n) => Ok(Sql::Integer(n.as_i64().ok_or(Error::Storage)?)),
        Value::String(s) => Ok(Sql::Text(s.clone())),
        Value::Object(fields) if fields.len() == 1 => {
            let name = fields
                .get("file")
                .and_then(Value::as_str)
                .ok_or(Error::Storage)?;
            Ok(Sql::Blob(files.get(name).ok_or(Error::Content)?.clone()))
        }
        _ => Err(Error::Storage),
    }
}

fn insert(
    db: &Connection,
    name: &str,
    records: &[Record],
    files: &Files,
    remaining: &mut usize,
) -> Result<()> {
    let query = db.prepare(&select(name))?;
    let fields = query.column_names();
    let columns = fields
        .iter()
        .map(|s| format!("\"{s}\""))
        .collect::<Vec<_>>()
        .join(",");
    let params = vec!["?"; fields.len()].join(",");
    let mut sql = db.prepare(&format!(
        "INSERT INTO main.\"{name}\"({columns}) VALUES({params})"
    ))?;
    for record in records {
        if record.len() != fields.len() {
            return Err(Error::Storage);
        }
        let values = fields
            .iter()
            .map(|&key| {
                let value = record.get(key).ok_or(Error::Storage)?;
                if value.is_object()
                    && (!matches!(name, "res_files" | "res_portraits" | "chat_attachments")
                        || key != "bytes")
                {
                    return Err(Error::Storage);
                }
                let cell = cell(value, files)?;
                if let Sql::Blob(bytes) = &cell {
                    let limit = if name == "chat_attachments" {
                        chat::attachments::MAX_BYTES
                    } else if record.get("kind").and_then(Value::as_str) == Some("input") {
                        resources::MAX_INPUT_BYTES
                    } else {
                        resources::MAX_FILE_BYTES
                    };
                    if bytes.len() > limit {
                        return Err(Error::Content);
                    }
                    *remaining = remaining.checked_sub(bytes.len()).ok_or(Error::Budget)?;
                }
                Ok(cell)
            })
            .collect::<Result<Vec<_>>>()?;
        sql.execute(params_from_iter(values))?;
    }
    Ok(())
}

// Only ever called on the isolated connection. No access grants, pending
// approvals, resumable automation or private, uncommitted versions travel.
fn disarm(db: &Connection) -> Result<()> {
    home::interrupt_runs(db)?;
    chat::disarm(db)?;
    resources::disarm(db)?;
    channels::disarm(db)?;
    db.execute("UPDATE assistants SET writable=0", [])?;
    db.execute(
        "UPDATE runs SET phase=? WHERE phase=?",
        params![Phase::Interrupted, Phase::Suspended],
    )?;
    Ok(())
}

pub(super) fn rebuild(
    id: &str,
    fingerprint: &str,
    records: &Records,
    files: &Files,
) -> Result<Connection> {
    let db = rebuild_unlocked(id, fingerprint, records, files)?;
    db.execute_batch("REINDEX; PRAGMA query_only=ON;")?;
    check_integrity(&db)?;
    Ok(db)
}

/// Both recovery formats must already be disarmed and name exactly their
/// own files. Re-reading also checks the bytes against every stored digest.
pub(super) fn verified_snapshot(
    id: &str,
    fingerprint: &str,
    records: &Records,
    files: &Files,
) -> Result<Connection> {
    let db = rebuild(id, fingerprint, records, files)?;
    verify_contents(&db, records, files, |name, _, _| {
        files.get(name).cloned().ok_or(Error::Content)
    })?;
    Ok(db)
}

/// Use the same comparison for an in-memory projection and a reopened import.
pub(super) fn verify_contents(
    db: &Connection,
    records: &Records,
    files: &Files,
    read: impl FnMut(&str, &str, Option<&crate::Version>) -> Result<Vec<u8>>,
) -> Result<()> {
    let mut expected = Files::new();
    if collect(db, &mut expected)? != *records {
        return Err(Error::Storage);
    }
    super::validate::documents(db, &mut expected, read)?;
    if &expected != files {
        return Err(Error::Content);
    }
    Ok(())
}

fn rebuild_unlocked(
    id: &str,
    fingerprint: &str,
    records: &Records,
    files: &Files,
) -> Result<Connection> {
    let mut db = empty()?;
    if schema(&db, true)? != fingerprint || records.tables.len() != tables().count() {
        return Err(Error::Storage);
    }
    let tx = db.transaction()?;
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;
    tx.execute("INSERT INTO home VALUES(1,?)", [id])?;
    load_into_live(&tx, records, files)?;
    super::validate::references(&tx)?;
    tx.commit()?;
    Ok(db)
}

pub(super) fn load_into_live(tx: &Connection, records: &Records, files: &Files) -> Result<()> {
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;
    let mut remaining = super::package::FILES_LIMIT;
    for name in tables() {
        insert(
            tx,
            name,
            records.tables.get(name).ok_or(Error::Storage)?,
            files,
            &mut remaining,
        )?;
    }
    restore_sequences(tx, &records.sequences)?;
    disarm(tx)
}

fn restore_sequences(tx: &Connection, values: &BTreeMap<String, i64>) -> Result<()> {
    tx.execute("DELETE FROM sqlite_sequence", [])?;
    for (name, value) in values {
        tx.execute(
            "INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)",
            params![name, value],
        )?;
    }
    if sequences(tx)? != *values {
        return Err(Error::Storage);
    }
    Ok(())
}
