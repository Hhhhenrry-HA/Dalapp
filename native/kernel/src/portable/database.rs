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
    ["assistants", "grants", "runs", "messages"]
        .into_iter()
        .chain(chat::PORTABLE_TABLES.iter().copied())
        .chain(resources::PORTABLE_TABLES.iter().copied())
        .chain(channels::PORTABLE_TABLES.iter().copied())
}

fn empty() -> Result<Connection> {
    let db = Connection::open_in_memory()?;
    db.execute_batch(
        "PRAGMA trusted_schema=OFF; PRAGMA temp_store=MEMORY; PRAGMA foreign_keys=ON;",
    )?;
    home::install_schema(&db)?;
    Ok(db)
}

fn schema(db: &Connection) -> Result<String> {
    let mut sql = db.prepare(
        "SELECT type,name,sql FROM main.sqlite_schema
        WHERE name NOT GLOB 'sqlite_*' ORDER BY type,name",
    )?;
    let entries = sql
        .query_map([], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?.replace("\r\n", "\n"),
            ))
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    let mut allowed: BTreeSet<_> = tables().collect();
    allowed.insert("home");
    for (kind, name, _) in &entries {
        if kind == "table" && !allowed.remove(name.as_str()) {
            return Err(Error::Storage);
        }
    }
    if !allowed.is_empty() {
        return Err(Error::Storage);
    }
    Ok(digest(
        &serde_json::to_vec(&entries).map_err(|_| Error::Storage)?,
    ))
}

pub(super) fn check_live(db: &Connection, id: &str) -> Result<String> {
    let fingerprint = schema(db)?;
    if !super::validate::hex(id, 32)
        || db.query_row("PRAGMA user_version", [], |r| r.get::<_, i64>(0))? != home::SCHEMA
        || !db
            .prepare("SELECT 1 FROM home WHERE singleton=1 AND identity=?")?
            .exists([id])?
        || fingerprint != schema(&empty()?)?
    {
        return Err(Error::Storage);
    }
    Ok(fingerprint)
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
                ValueRef::Blob(v) if name == "res_files" && field == "bytes" => {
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
        "SELECT coalesce(sum(length(bytes)),0) FROM res_files",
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

fn insert(db: &Connection, name: &str, records: &[Record], files: &Files) -> Result<()> {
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
    let mut remaining = super::package::FILES_LIMIT;
    for record in records {
        if record.len() != fields.len() {
            return Err(Error::Storage);
        }
        let values = fields
            .iter()
            .map(|&key| {
                let value = record.get(key).ok_or(Error::Storage)?;
                if value.is_object() && (name != "res_files" || key != "bytes") {
                    return Err(Error::Storage);
                }
                let cell = cell(value, files)?;
                if let Sql::Blob(bytes) = &cell {
                    if bytes.len() > resources::MAX_FILE_BYTES {
                        return Err(Error::Content);
                    }
                    remaining = remaining.checked_sub(bytes.len()).ok_or(Error::Budget)?;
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

pub(super) fn rebuild_unlocked(
    id: &str,
    fingerprint: &str,
    records: &Records,
    files: &Files,
) -> Result<Connection> {
    let mut db = empty()?;
    if schema(&db)? != fingerprint || records.tables.len() != tables().count() {
        return Err(Error::Storage);
    }
    let tx = db.transaction()?;
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;
    tx.execute("INSERT INTO home VALUES(1,?)", [id])?;
    for name in tables() {
        insert(
            &tx,
            name,
            records.tables.get(name).ok_or(Error::Storage)?,
            files,
        )?;
    }
    tx.execute("DELETE FROM sqlite_sequence", [])?;
    for (name, value) in &records.sequences {
        tx.execute(
            "INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)",
            params![name, value],
        )?;
    }
    if sequences(&tx)? != records.sequences {
        return Err(Error::Storage);
    }
    disarm(&tx)?;
    super::validate::references(&tx)?;
    tx.commit()?;
    Ok(db)
}

pub(super) fn load_into_live(tx: &Connection, records: &Records, files: &Files) -> Result<()> {
    tx.execute_batch("PRAGMA defer_foreign_keys=ON;")?;
    for name in tables() {
        insert(
            tx,
            name,
            records.tables.get(name).ok_or(Error::Storage)?,
            files,
        )?;
    }
    tx.execute("DELETE FROM sqlite_sequence", [])?;
    for (name, value) in &records.sequences {
        tx.execute(
            "INSERT INTO sqlite_sequence(name,seq) VALUES(?,?)",
            params![name, value],
        )?;
    }
    if sequences(tx)? != records.sequences {
        return Err(Error::Storage);
    }
    disarm(tx)?;
    Ok(())
}
