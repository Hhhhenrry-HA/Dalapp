//! Derived literal search for each local journal. The index has no copy of the
//! body, credentials or grants. A hit is an address, never permission to read.
use crate::{Error, Result};
use rusqlite::{Connection, functions::FunctionFlags};
use std::fmt::Write;

// One token per Unicode scalar gives FTS5 phrase positions the same meaning as
// substring offsets. This includes single Han characters, punctuation in code
// and whitespace. The separator between fields ("z") cannot occur in hex.
fn terms(text: &str) -> String {
    let mut tokens = String::with_capacity(text.len() * 3);
    for ch in text.to_lowercase().chars() {
        write!(tokens, "{:x} ", ch as u32).expect("writing to String");
    }
    tokens
}

pub(crate) fn literal(text: &str) -> Result<String> {
    if text.is_empty() || text.len() > 1024 {
        return Err(Error::Invalid);
    }
    Ok(format!("body : \"{}\"", terms(text)))
}

fn functions(db: &Connection) -> Result<()> {
    let flags = FunctionFlags::SQLITE_UTF8
        | FunctionFlags::SQLITE_DETERMINISTIC
        | FunctionFlags::SQLITE_INNOCUOUS;
    db.create_scalar_function("history_terms", 1, flags, |ctx| {
        Ok(terms(ctx.get_raw(0).as_str_or_null()?.unwrap_or_default()))
    })?;
    db.create_scalar_function("history_contains", 2, flags, |ctx| {
        let value = ctx.get_raw(0).as_str_or_null()?.unwrap_or_default();
        let query = ctx.get_raw(1).as_str()?;
        Ok(value.to_lowercase().contains(&query.to_lowercase()))
    })?;
    Ok(())
}

pub(crate) fn home(db: &Connection) -> Result<()> {
    functions(db)?;
    // A partial index on messages cannot depend on runs.scope. Materialize
    // only the two seek keys. No body, state or permissions live in it.
    let missing_order = !db.table_exists(Some("main"), "private_order")?;
    db.execute_batch(include_str!("search/home.sql"))?;
    if missing_order {
        index_order(db)?;
    }
    ensure(db, PRIVATE)?;
    ensure(db, GROUP)
}

fn index_order(db: &Connection) -> Result<()> {
    db.execute_batch(
        "DELETE FROM private_order;
         INSERT INTO private_order SELECT assistant,seq FROM chat_history;",
    )?;
    Ok(())
}

const PRIVATE: &str = "private_fts";
const GROUP: &str = "group_fts";

// Names in DDL are exclusively the two constants above. Derived tables
// never enter a portable snapshot. Fresh imports index the inserted originals.
fn ensure(db: &Connection, index: &str) -> Result<()> {
    db.execute_batch(
        "CREATE TABLE IF NOT EXISTS search_progress (
            journal TEXT PRIMARY KEY, revision INTEGER NOT NULL
        ) STRICT;",
    )?;
    if !db.table_exists(Some("main"), index)? {
        db.execute_batch(&format!(
            "CREATE VIRTUAL TABLE {index} USING fts5(
                scope, body, content='', contentless_delete=1, tokenize='ascii'
            );"
        ))?;
        rebuild(db, index)?;
    } else if !db
        .prepare("SELECT 1 FROM search_progress WHERE journal=?")?
        .exists([index])?
    {
        rebuild(db, index)?;
    }
    Ok(())
}

fn rebuild(db: &Connection, index: &str) -> Result<()> {
    db.execute_batch(&format!(
        "INSERT INTO {index}({index}) VALUES('delete-all');
         INSERT INTO {index}(rowid,scope,body) SELECT id,scope,body FROM {index}_source;
         INSERT INTO search_progress VALUES('{index}',1)
         ON CONFLICT(journal) DO UPDATE SET revision=revision+1;"
    ))?;
    Ok(())
}

pub(crate) fn rebuild_home(db: &Connection) -> Result<()> {
    index_order(db)?;
    rebuild(db, PRIVATE)?;
    rebuild(db, GROUP)
}

pub(crate) fn derived(name: &str) -> bool {
    matches!(name, "search_progress" | "private_order")
        || [PRIVATE, GROUP].into_iter().any(|table| {
            matches!(
                name.strip_prefix(table),
                Some("" | "_data" | "_idx" | "_docsize" | "_config")
            )
        })
}
