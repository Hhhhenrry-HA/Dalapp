//! Local, single-use v0.0.37 reader. This module has no RPC, network or
//! scheduling entry. Remove after the owner's 0.0.38 handover is confirmed.
mod groups;
mod history;
mod library;
mod models;
mod records;
mod snapshot;
mod tasks;
#[cfg(test)]
mod tests;
pub use models::Stage;

use crate::{Credential, Error, Home, Result};
use rusqlite::{Connection, OpenFlags};
use std::{fs, path::Path};

pub enum Source<'a> {
    Android {
        databases: &'a Path,
        files: &'a Path,
        stage: &'a mut Stage<'a>,
    },
    Host(&'a Path),
}

fn database(path: &Path, version: i64, app: i64) -> Result<Connection> {
    // This is a private duplicate, so SQLite may recover interrupted journals.
    let db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    db.execute_batch("PRAGMA trusted_schema=OFF; PRAGMA query_only=ON;")?;
    if db.query_row("PRAGMA user_version", [], |r| r.get::<_, i64>(0))? != version
        || db.query_row("PRAGMA application_id", [], |r| r.get::<_, i64>(0))? != app
        || db.query_row("PRAGMA quick_check", [], |r| r.get::<_, String>(0))? != "ok"
        || db.prepare("PRAGMA foreign_key_check")?.exists([])?
    {
        return Err(Error::Storage);
    }
    Ok(db)
}

#[derive(Default, Debug, PartialEq, Eq, serde::Serialize)]
pub struct Report {
    pub assistants: i64,
    pub questions: i64,
    pub answers: i64,
    pub attachments: i64,
    pub memories: i64,
    pub skills: i64,
    pub files: i64,
    pub groups: i64,
    pub posts: i64,
    pub drafts: i64,
    pub tasks: i64,
    pub tasks_without_owner: i64,
    pub services_to_authorize: i64,
}

impl Report {
    fn verify(&self, db: &Connection) -> Result<()> {
        for (name, count) in [
            ("assistants", self.assistants),
            ("messages", self.questions),
            ("chat_answers", self.answers),
            ("chat_attachments", self.attachments),
            ("ch_groups", self.groups),
            ("ch_posts WHERE profile=0", self.posts),
            (
                "ch_plans WHERE paused=1 AND automatic=0 AND due IS NULL",
                self.tasks,
            ),
            ("res_items WHERE kind='memory'", self.memories),
            ("res_skills", self.skills),
            ("res_files", self.files),
        ] {
            if db.query_row(&format!("SELECT count(*) FROM {name}"), [], |r| {
                r.get::<_, i64>(0)
            })? != count
            {
                return Err(Error::Storage);
            }
        }
        if db.prepare("PRAGMA foreign_key_check")?.exists([])?
            || db.query_row("PRAGMA integrity_check", [], |r| r.get::<_, String>(0))? != "ok"
        {
            return Err(Error::Storage);
        }
        for table in ["res_files", "chat_attachments", "res_portraits"] {
            let mut stmt = db.prepare(&format!("SELECT sha256,bytes FROM {table}"))?;
            let mut rows = stmt.query([])?;
            while let Some(row) = rows.next()? {
                if row.get::<_, String>(0)?
                    != crate::digest(row.get_ref(1)?.as_blob().map_err(|_| Error::Storage)?)
                {
                    return Err(Error::Content);
                }
            }
        }
        Ok(())
    }
}

pub fn migrate(mut source: Source<'_>, root: &Path, owner: &Credential) -> Result<Report> {
    let parent = root.parent().ok_or(Error::Invalid)?;
    let (_lock, temporary) = snapshot::reserve(parent)?;
    if snapshot::present(root)? {
        return Err(Error::Conflict);
    }
    // Only the launcher holding the exclusive OS account lock can enter.
    // Staging never contains the sole copy of any input or a published home.
    if snapshot::present(&temporary)? {
        if !temporary.is_dir() {
            return Err(Error::Storage);
        }
        fs::remove_dir_all(&temporary)?;
    }
    snapshot::private_dir(&temporary)?;
    let scratch = temporary.join("offline");
    snapshot::private_dir(&scratch)?;
    // Resolve the OS-provided app directory before adding any legacy
    // entries. SQLite must still reject links inside the private copy.
    let scratch = scratch.canonicalize()?;
    let _ = fs::write(
        parent.join("synthetic-path.txt"),
        format!("fixture resolved: {scratch:?}"),
    );
    let index = source.snapshot(Some(&scratch))?;
    let backup = parent.join(snapshot::backup_name(&index));
    snapshot::verify(&scratch, &index)?;
    if snapshot::present(&backup)? {
        snapshot::verify(&backup, &index)?;
    } else {
        let first = temporary.join("backup");
        snapshot::private_dir(&first)?;
        if source.snapshot(Some(&first))? != index {
            return Err(Error::Stale);
        }
        snapshot::verify(&first, &index)?;
        snapshot::sync_dir(&first)?;
        fs::rename(&first, &backup)?;
        snapshot::sync_dir(parent)?;
    }
    let staging = temporary.join("home");
    let home = Home::create(&staging, owner)?;
    let identity = home.identity(owner)?.to_owned();
    let mut report = Report::default();
    let progress = |name: &str| {
        let _ = fs::write(
            parent.join("synthetic-stage.txt"),
            format!("fixture stage: {name}"),
        );
    };
    progress("services");
    if let Source::Android { stage, .. } = &mut source {
        let service = scratch.join("dalapp-services.db");
        if snapshot::present(&service)? {
            let models = database(&service, 1, 0)?;
            progress("profiles");
            models::profiles(&models, &home, owner, *stage)?;
        }
    }
    {
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        progress("records");
        match &source {
            Source::Android { .. } => records::phone(&scratch, &tx, &mut report)?,
            Source::Host(_) => records::host(&scratch.join("server"), &tx, &mut report)?,
        }
        tx.commit()?;
    }
    progress("groups");
    let mut drafts = Vec::new();
    if let Source::Android { .. } = &source
        && snapshot::present(&scratch.join("dalapp.db"))?
    {
        let old = database(&scratch.join("dalapp.db"), 17, 0)?;
        let rooms = {
            let mut state = home.state()?;
            let tx = state.db.transaction()?;
            let rooms = groups::import(&old, &tx, &scratch, &mut report)?;
            tx.commit()?;
            rooms
        };
        drafts = groups::drafts(&old, &home, owner, &scratch, &rooms)?;
        report.drafts = drafts.len() as i64;
    }
    progress("receipt");
    let written = receipt(&home.state()?.db)?;
    drop(home);
    let reopened = Home::open_expected(&staging, owner, Some(&identity))?;
    report.verify(&reopened.state()?.db)?;
    for (address, expected) in drafts {
        let draft = reopened
            .draft(owner, &address, None)?
            .ok_or(Error::Missing)?;
        if serde_json::to_value(&draft).map_err(|_| Error::Content)? != expected {
            return Err(Error::Storage);
        }
        for file in draft.files {
            let item: crate::chat::attachments::Attachment =
                serde_json::from_value(file).map_err(|_| Error::Content)?;
            if crate::digest(&fs::read(item.path(&reopened)?)?) != item.sha256 {
                return Err(Error::Content);
            }
        }
    }
    if receipt(&reopened.state()?.db)? != written {
        return Err(Error::Storage);
    }
    drop(reopened);
    fs::remove_dir_all(&scratch)?;
    if source.snapshot(None)? != index {
        return Err(Error::Stale);
    }
    snapshot::sync_dir(&staging)?;
    if snapshot::present(root)? {
        return Err(Error::Conflict);
    }
    fs::rename(&staging, root)?;
    snapshot::sync_dir(parent).map_err(|_| Error::Unconfirmed)?;
    fs::remove_dir(temporary).map_err(|_| Error::Unconfirmed)?;
    Ok(report)
}

fn parse<T: serde::de::DeserializeOwned>(text: &str) -> Result<T> {
    serde_json::from_str(text).map_err(|_| Error::Content)
}

// Verify content and its ownership across a cold reopen, not just counts.
// SQLite's length-delimited values keep boundaries unambiguous for arbitrary text.
fn receipt(db: &Connection) -> Result<[u8; 32]> {
    use sha2::{Digest, Sha256};
    let mut hash = Sha256::new();
    for table in [
        "owner_profile",
        "assistants",
        "chat_services",
        "chat_selection",
        "runs",
        "messages",
        "chat_turns",
        "chat_answers",
        "chat_attachments",
        "ch_groups",
        "ch_members",
        "ch_posts",
        "ch_plans",
        "res_items",
        "res_skills",
        "res_files",
        "res_portraits",
    ] {
        hash.update(table.as_bytes());
        let mut stmt = db.prepare(&format!("SELECT * FROM {table} ORDER BY rowid"))?;
        let fields = stmt.column_count();
        let mut rows = stmt.query([])?;
        while let Some(row) = rows.next()? {
            for index in 0..fields {
                use rusqlite::types::ValueRef;
                match row.get_ref(index)? {
                    ValueRef::Null => hash.update([0]),
                    ValueRef::Integer(v) => {
                        hash.update([1]);
                        hash.update(v.to_be_bytes())
                    }
                    ValueRef::Real(v) => {
                        hash.update([2]);
                        hash.update(v.to_be_bytes())
                    }
                    v @ (ValueRef::Text(b) | ValueRef::Blob(b)) => {
                        hash.update([if matches!(v, ValueRef::Text(_)) { 3 } else { 4 }]);
                        hash.update((b.len() as u64).to_be_bytes());
                        hash.update(b)
                    }
                }
            }
        }
    }
    Ok(hash.finalize().into())
}
