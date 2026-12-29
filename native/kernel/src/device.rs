//! Device state stays here when the owner exports or moves an assistant.
use crate::{Error, Home, Result, home::Inner};
use rusqlite::{Connection, OpenFlags};

impl Inner {
    pub fn device(&mut self, home: &Home) -> Result<&mut Connection> {
        if self.device.is_none() {
            self.device = Some(open(home)?);
        }
        self.device.as_mut().ok_or(Error::Storage)
    }
}

fn open(home: &Home) -> Result<Connection> {
    let db = Connection::open_with_flags(
        home.root.join("device.sqlite"),
        OpenFlags::SQLITE_OPEN_READ_WRITE
            | OpenFlags::SQLITE_OPEN_CREATE
            | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    db.execute_batch(
        "PRAGMA foreign_keys=ON; PRAGMA synchronous=FULL; PRAGMA trusted_schema=OFF;
        CREATE TABLE IF NOT EXISTS outgoing (
            position INTEGER PRIMARY KEY AUTOINCREMENT,
            address TEXT NOT NULL,
            id TEXT NOT NULL UNIQUE,
            revision INTEGER NOT NULL DEFAULT 1,
            state TEXT NOT NULL,
            packet TEXT NOT NULL
        ) STRICT;
        CREATE INDEX IF NOT EXISTS pending ON outgoing(address,position);",
    )?;
    db.execute_batch(include_str!("jobs/schema.sql"))?;
    Ok(db)
}
