//! Device state stays here when the owner exports or moves an assistant.
use crate::{Error, Home, Result, home::Inner};
use rusqlite::{Connection, OpenFlags};
mod appearance;
pub use appearance::{Appearance, Display};

pub(crate) const DB: &str = "device.sqlite";
pub(crate) const PORTRAITS: &str = "portraits";

impl Inner {
    pub fn device(&mut self, home: &Home) -> Result<&mut Connection> {
        if self.device.is_none() {
            self.device = Some(open(home, &self.db)?);
        }
        self.device.as_mut().ok_or(Error::Storage)
    }
}

fn open(home: &Home, primary: &Connection) -> Result<Connection> {
    let db = Connection::open_with_flags(
        home.root.join(DB),
        OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    db.execute_batch(
        "PRAGMA foreign_keys=ON; PRAGMA synchronous=FULL; PRAGMA trusted_schema=OFF;
        PRAGMA temp_store=MEMORY;
        CREATE TABLE IF NOT EXISTS attachment_copies (
            id TEXT PRIMARY KEY
        ) STRICT;
        CREATE TABLE IF NOT EXISTS outgoing (
            position INTEGER PRIMARY KEY AUTOINCREMENT,
            address TEXT NOT NULL,
            id TEXT NOT NULL UNIQUE,
            revision INTEGER NOT NULL DEFAULT 1,
            state TEXT NOT NULL,
            packet TEXT NOT NULL
        ) STRICT;
        CREATE INDEX IF NOT EXISTS pending ON outgoing(address,position);
        CREATE TABLE IF NOT EXISTS chat_display (
            address TEXT PRIMARY KEY,
            pinned INTEGER NOT NULL DEFAULT 0, muted INTEGER NOT NULL DEFAULT 0,
            hidden INTEGER, seen INTEGER NOT NULL DEFAULT 0, position INTEGER, avatar TEXT,
            dismissed_issue TEXT
        ) STRICT;
        CREATE TABLE IF NOT EXISTS drafts (
            address TEXT PRIMARY KEY, content TEXT NOT NULL
        ) STRICT;
        CREATE TABLE IF NOT EXISTS self_display (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            nickname TEXT NOT NULL DEFAULT '', display TEXT
        ) STRICT;
        INSERT OR IGNORE INTO self_display(singleton) VALUES(1);
        CREATE TABLE IF NOT EXISTS phone_controls (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            alerts INTEGER NOT NULL DEFAULT 0, inline_reply INTEGER NOT NULL DEFAULT 0,
            assistant INTEGER NOT NULL DEFAULT 0
        ) STRICT;
        INSERT OR IGNORE INTO phone_controls(singleton) VALUES(1);
        CREATE TABLE IF NOT EXISTS phone_widgets (
            widget INTEGER PRIMARY KEY, address TEXT NOT NULL, action TEXT NOT NULL
        ) STRICT;
        CREATE TABLE IF NOT EXISTS phone_share (
            position INTEGER PRIMARY KEY, address TEXT NOT NULL UNIQUE
        ) STRICT;
        CREATE TABLE IF NOT EXISTS document_access (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1), token TEXT NOT NULL,
            home TEXT NOT NULL, address TEXT NOT NULL, project TEXT NOT NULL,
            revision INTEGER NOT NULL, epoch INTEGER NOT NULL
        ) STRICT;
        CREATE TEMP TABLE phone_unsent (
            run INTEGER PRIMARY KEY, address TEXT NOT NULL, body TEXT
        ) STRICT;
        CREATE TABLE IF NOT EXISTS compression_preference (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            percent INTEGER NOT NULL, record TEXT
        ) STRICT;",
    )?;
    // Pre-directory candidate: move its one owner photo once on opening device.sqlite.
    if db
        .prepare("SELECT 1 FROM pragma_table_info('self_display') WHERE name='avatar'")?
        .exists([])?
    {
        let tx = db.unchecked_transaction()?;
        tx.execute_batch("ALTER TABLE chat_display ADD COLUMN avatar TEXT;
            INSERT INTO chat_display(address,avatar) SELECT 'self',avatar FROM self_display WHERE avatar IS NOT NULL
            ON CONFLICT(address) DO UPDATE SET avatar=excluded.avatar;
            ALTER TABLE self_display DROP COLUMN avatar;")?;
        tx.commit()?;
    }
    if !db
        .prepare("SELECT 1 FROM pragma_table_info('chat_display') WHERE name='dismissed_issue'")?
        .exists([])?
    {
        db.execute_batch("ALTER TABLE chat_display ADD COLUMN dismissed_issue TEXT;")?;
    }
    cleanup_retired(home, primary, &db, true)?;

    // A process may stop between the group commit and retiring its device
    // draft. Only a receipt with the same room and immutable edit id wins.
    let submitted = db
        .prepare(
            "SELECT address,json_extract(content,'$.group.request') FROM drafts
        WHERE json_type(content,'$.group.request')='text'",
        )?
        .query_map([], |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)))?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    for (address, request) in submitted {
        if let Some(room) = address
            .strip_prefix("group:")
            .and_then(|s| s.parse::<i64>().ok())
            && primary
                .prepare_cached("SELECT 1 FROM ch_posts WHERE room=? AND request=?")?
                .exists(rusqlite::params![room, request])?
        {
            finish_group_draft(home, &db, room, &request)?;
        }
    }
    // The exclusive home writer is held. Preparing a new input must open this
    // connection first, so these reservations all predate the current session.
    let copies = db
        .prepare("SELECT id FROM attachment_copies")?
        .query_map([], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<String>>>()?;
    release(home, &db, copies)?;
    Ok(db)
}

pub(crate) fn reserved(db: &Connection, id: &str) -> Result<bool> {
    Ok(db
        .prepare_cached("SELECT 1 FROM attachment_copies WHERE id=?")?
        .exists([id])?)
}

pub(crate) fn reserve(home: &Home, db: &Connection, id: &str) -> Result<()> {
    // Do not adopt pre-existing files, including dangling links. Android also
    // opens the destination exclusively before copying any provider bytes.
    match std::fs::symlink_metadata(home.root.join(format!("incoming-{id}"))) {
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
        Err(e) => return Err(e.into()),
        Ok(_) => return Err(Error::Conflict),
    }
    db.execute("INSERT INTO attachment_copies(id) VALUES(?)", [id])?;
    Ok(())
}

pub(crate) fn finish_group_draft(
    home: &Home,
    db: &Connection,
    room: i64,
    request: &str,
) -> Result<()> {
    let address = format!("group:{room}");
    let files = staged(db, &address, Some(""), true)?;
    if db.execute(
        "DELETE FROM drafts WHERE address=? AND json_extract(content,'$.group.request')=?",
        rusqlite::params![address, request],
    )? != 0
    {
        release(home, db, files)?;
    }
    Ok(())
}

/// Only prune registered copies after handoff, discard or interrupted staging.
/// A pending offer stays referenced by outgoing until the receiving journal
/// has acknowledged it, even across a process restart.
pub(crate) fn release(home: &Home, db: &Connection, ids: Vec<String>) -> Result<()> {
    for id in ids {
        if !crate::chat::attachments::valid_id(&id) || !reserved(db, &id)? {
            continue;
        }
        let busy=db.prepare_cached(
            "SELECT 1 FROM drafts d,json_each(d.content,'$.files') a WHERE a.value->>'id'=?1
             UNION ALL SELECT 1 FROM outgoing o,json_each(
                CASE WHEN json_valid(o.packet) THEN o.packet ELSE '{}' END,'$.message.attachments') a
             WHERE a.value->>'id'=?1 LIMIT 1"
        )?.exists([&id])?;
        if busy {
            continue;
        }
        let path = home.root.join(format!("incoming-{id}"));
        match std::fs::remove_file(&path) {
            Ok(()) => (),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Err(e) => return Err(e.into()),
        }
        // A crash after unlink but before this commit is safe to replay.
        db.execute("DELETE FROM attachment_copies WHERE id=?", [&id])?;
    }
    Ok(())
}

pub(crate) fn staged(
    db: &Connection,
    address: &str,
    letter: Option<&str>,
    draft: bool,
) -> Result<Vec<String>> {
    let mut stmt=db.prepare_cached(
        "SELECT a.value->>'id' FROM outgoing o,json_each(
            CASE WHEN json_valid(o.packet) THEN o.packet ELSE '{}' END,'$.message.attachments') a
         WHERE o.address=?1 AND (?2 IS NULL OR o.id=?2)
         UNION ALL SELECT a.value->>'id' FROM drafts d,json_each(d.content,'$.files') a WHERE ?3 AND address=?1"
    )?;
    Ok(stmt
        .query_map(rusqlite::params![address, letter, draft], |row| row.get(0))?
        .collect::<rusqlite::Result<_>>()?)
}

fn retired(primary: &Connection, address: &str) -> Result<bool> {
    if let Some(thread) = address
        .strip_prefix("work:")
        .and_then(|s| s.parse::<i64>().ok())
    {
        return Ok(primary
            .prepare_cached(
                "SELECT 1 FROM runs r JOIN assistants a ON a.id=r.assistant
            WHERE r.id=? AND r.scope=1 AND a.retired=1",
            )?
            .exists([thread])?);
    }
    Ok(primary
        .prepare_cached("SELECT 1 FROM assistants WHERE id=? AND retired=1")?
        .exists([address])?)
}

pub(crate) fn check_address(primary: &Connection, address: &str) -> Result<()> {
    if retired(primary, address)? {
        return Err(Error::Missing);
    }
    Ok(())
}

// The contact transaction is the durable decision. On a crash before the
// device commit, finish retiring local drafts before exposing this database.
pub(crate) fn cleanup_retired(
    home: &Home,
    primary: &Connection,
    db: &Connection,
    opening: bool,
) -> Result<()> {
    let tx = db.unchecked_transaction()?;
    let addresses=tx.prepare("SELECT address FROM drafts UNION SELECT address FROM outgoing UNION SELECT address FROM chat_display UNION SELECT address FROM phone_widgets UNION SELECT address FROM phone_share UNION SELECT address FROM document_access")?
        .query_map([],|r|r.get(0))?.collect::<rusqlite::Result<Vec<String>>>()?;
    let mut files = Vec::new();
    for address in addresses {
        let deleted_group = if let Some(room) = address.strip_prefix("group:") {
            !primary
                .prepare_cached("SELECT 1 FROM ch_groups WHERE id=?")?
                .exists([room])?
        } else {
            false
        };
        if deleted_group {
            tx.execute("DELETE FROM chat_display WHERE address=?", [&address])?;
            tx.execute("DELETE FROM phone_widgets WHERE address=?", [&address])?;
            tx.execute("DELETE FROM phone_share WHERE address=?", [&address])?;
        } else if retired(primary, &address)? {
            files.extend(staged(&tx, &address, None, true)?);
            forget(&tx, &address)?;
        }
    }
    tx.commit()?;
    release(home, db, files)?;
    appearance::retire_unused(home, db, opening)
}

pub(crate) fn retire_photos(home: &Home, db: &Connection) -> Result<()> {
    appearance::retire_unused(home, db, false)
}

pub(crate) fn forget(db: &Connection, address: &str) -> Result<()> {
    db.execute("DELETE FROM document_access WHERE address=?", [address])?;
    db.execute("DELETE FROM phone_widgets WHERE address=?", [address])?;
    db.execute("DELETE FROM phone_share WHERE address=?", [address])?;
    db.execute("DELETE FROM phone_unsent WHERE address=?", [address])?;
    db.execute("DELETE FROM outgoing WHERE address=?", [address])?;
    db.execute("DELETE FROM drafts WHERE address=?", [address])?;
    db.execute("DELETE FROM chat_display WHERE address=?", [address])?;
    Ok(())
}

pub(crate) fn forget_threads(home: &Home, state: &mut Inner, threads: &[i64]) -> Result<()> {
    if threads.is_empty() {
        return Ok(());
    }
    let db = state.device(home)?;
    let tx = db.transaction()?;
    let mut old = vec![];
    for &id in threads {
        let address = crate::outbox::work_address(id);
        old.extend(staged(&tx, &address, None, true)?);
        forget(&tx, &address)?;
    }
    tx.commit()?;
    release(home, db, old)
}
