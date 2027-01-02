use crate::{Credential, Error, Grant, Phase, Preview, Result, Target, archive, unique};
use rusqlite::{Connection, OpenFlags, params};
use std::{
    collections::HashMap,
    fs::{self, File, OpenOptions, TryLockError},
    io::Read,
    path::{Path, PathBuf},
    sync::{Mutex, MutexGuard},
};

const APP: i64 = 0x44414C50;
pub(crate) const SCHEMA: i64 = 22;
pub(crate) const DB: &str = "home.sqlite";

pub(crate) fn interrupt_runs(db: &Connection) -> Result<()> {
    db.execute(
        "UPDATE chat_memory_progress SET dispatch='unknown' WHERE dispatch='sent'",
        [],
    )?;
    db.execute(
        "UPDATE request_log SET memory_outcome='unknown' WHERE memory_outcome='sent'",
        [],
    )?;
    crate::resources::recover_operations(db)?;
    db.execute(
        "UPDATE runs SET phase=?,object=NULL WHERE phase IN (?,?,?,?)",
        params![
            Phase::Interrupted,
            Phase::Prepared,
            Phase::Accepted,
            Phase::AwaitingApproval,
            Phase::Writing
        ],
    )?;
    // A tool can finish just before the process exits. A complete receipt is
    // not an unknown dispatch. Neither drafts nor unpaired batches are replayed.
    db.execute(
        "UPDATE chat_operations SET outcome='unknown' WHERE outcome='sent'",
        [],
    )?;
    db.execute(
        "UPDATE runs SET phase=? WHERE phase IN (?,?)
        AND EXISTS(SELECT 1 FROM chat_turns WHERE run=runs.id)
        AND NOT EXISTS(SELECT 1 FROM chat_operations WHERE run=runs.id AND outcome='unknown'
                       AND NOT(kind='summary' AND id GLOB ? || '*'))",
        params![
            Phase::Interrupted,
            Phase::Requesting,
            Phase::Stopping,
            crate::chat::OPTIONAL_SUMMARY
        ],
    )?;
    db.execute(
        "UPDATE runs SET phase=? WHERE phase IN (?,?)",
        params![Phase::Unconfirmed, Phase::Requesting, Phase::Stopping],
    )?;
    Ok(())
}
const LOCK: &str = "writer.lock";

// Remove only the empty sample layout; unexpected files must fail the test.
#[cfg(test)]
pub(crate) fn clean_sample(root: &Path) -> Result<()> {
    for file in [DB, LOCK, crate::device::DB] {
        let path = root.join(file);
        if path.try_exists()? {
            fs::remove_file(path)?;
        }
    }
    let portraits = root.join(crate::device::PORTRAITS);
    if portraits.try_exists()? {
        fs::remove_dir(portraits)?;
    }
    for folder in [archive::SOURCES, archive::OBJECTS] {
        fs::remove_dir(root.join(folder))?;
    }
    fs::remove_dir(root)?;
    Ok(())
}

pub(crate) struct Inner {
    pub db: Connection,
    pub device: Option<Connection>,
    pub inputs: HashMap<i64, crate::chat::input::Window>,
    // No approval survives an execution host restart.
    pub proposals: HashMap<i64, Preview>,
    // Only the latest local capacity failure per assistant is needed by the polling view.
    pub over_budget: HashMap<String, i64>,
    pub compression: crate::chat::CompactionGuard,
    pub last_finished: HashMap<String, i64>,
    // A sweep may restart at the first record without losing any history.
    pub large_after: i64,
    // The owner reads progress through a separate request from the command
    // worker. Neither the output window nor a review survives a restart.
    pub command_tails: HashMap<String, crate::resources::CommandTail>,
}

pub struct Home {
    pub(crate) root: PathBuf,
    pub(crate) id: String,
    inner: Mutex<Inner>,
    // Field order matters: release only after both databases are closed.
    _writer: WriterLock,
}

struct WriterLock {
    _file: File,
}

#[cfg(unix)]
impl Drop for WriterLock {
    fn drop(&mut self) {
        // flock belongs to the open file description. A concurrent child
        // between fork and exec can still hold a duplicate after our close.
        // Explicitly surrender the lock before the File itself is closed.
        if let Err(error) = self._file.unlock() {
            eprintln!("writer unlock: {error}");
        }
    }
}

fn lock(root: &Path, new: bool) -> Result<WriterLock> {
    let writer = OpenOptions::new()
        .create_new(new)
        .read(true)
        .write(true)
        .open(root.join(LOCK))?;
    writer.try_lock().map_err(|e| match e {
        TryLockError::WouldBlock => Error::Locked,
        TryLockError::Error(e) => Error::Io(e),
    })?;
    Ok(WriterLock { _file: writer })
}

pub(crate) fn install_schema(db: &Connection) -> Result<()> {
    db.execute_batch(include_str!("schema.sql"))?;
    db.execute_batch(include_str!("chat/schema.sql"))?;
    db.execute_batch(include_str!("resources/schema.sql"))?;
    db.execute_batch(include_str!("channels/schema.sql"))?;
    db.execute_batch(include_str!("chat/local.sql"))?;
    Ok(())
}

fn connect(path: &Path, new: bool) -> Result<Connection> {
    let mut flags = OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW;
    if new {
        flags |= OpenFlags::SQLITE_OPEN_CREATE;
    }
    let db = Connection::open_with_flags(path, flags)?;
    crate::resources::workspace::install(&db)?;
    db.execute_batch(
        "PRAGMA foreign_keys=ON; PRAGMA synchronous=FULL; PRAGMA trusted_schema=OFF;",
    )?;
    Ok(db)
}

impl Home {
    pub(crate) fn state(&self) -> Result<MutexGuard<'_, Inner>> {
        self.inner.lock().map_err(|_| Error::Poisoned)
    }

    fn assemble(root: PathBuf, id: String, writer: WriterLock, db: Connection) -> Self {
        Self {
            root,
            id,
            _writer: writer,
            inner: Mutex::new(Inner {
                db,
                device: None,
                inputs: HashMap::new(),
                proposals: HashMap::new(),
                over_budget: HashMap::new(),
                compression: Default::default(),
                last_finished: HashMap::new(),
                large_after: 0,
                command_tails: HashMap::new(),
            }),
        }
    }

    /// An empty home for an exact restore or an isolated kernel probe.
    pub fn create(root: &Path, owner: &Credential) -> Result<Self> {
        Self::create_inner(root, owner, false)
    }

    /// The product creates ordinary editable skills once, in the home transaction.
    pub fn create_with_starters(root: &Path, owner: &Credential) -> Result<Self> {
        Self::create_inner(root, owner, true)
    }

    /// The parent is private storage supplied by the host. Never adopt an existing directory.
    fn create_inner(root: &Path, owner: &Credential, starters: bool) -> Result<Self> {
        fs::create_dir(root)?;
        let root = root.canonicalize()?;
        let writer = lock(&root, true)?;
        fs::create_dir(root.join(archive::SOURCES))?;
        fs::create_dir(root.join(archive::OBJECTS))?;
        let mut db = connect(&root.join(DB), true)?;
        let id = unique()?;
        let tx = db.transaction()?;
        tx.pragma_update(None, "application_id", APP)?;
        tx.pragma_update(None, "user_version", SCHEMA)?;
        install_schema(&tx)?;
        crate::search::home(&tx)?;
        // Establish the notification boundary before the first admission.
        crate::channels::live(&tx)?;
        tx.execute("INSERT INTO home VALUES (1,?)", [&id])?;
        tx.execute(
            "INSERT INTO grants(verifier,scope) VALUES (?,'owner')",
            [owner.verifier()],
        )?;
        if starters {
            crate::resources::install_starters(&tx)?;
        }
        tx.commit()?;
        Ok(Self::assemble(root, id, writer, db))
    }

    /// Opening never creates files in a foreign directory or fabricates a replacement key.
    pub fn open(root: &Path, owner: &Credential) -> Result<Self> {
        Self::open_expected(root, owner, None)
    }

    /// A supervised host pins the home it installed. Verify it before recovery
    /// can change any unfinished operations in a different, valid database.
    pub fn open_expected(root: &Path, owner: &Credential, expected: Option<&str>) -> Result<Self> {
        archive::require(root, true)?;
        let root = root.canonicalize()?;
        for (name, directory) in [
            (LOCK, false),
            (DB, false),
            (archive::SOURCES, true),
            (archive::OBJECTS, true),
        ] {
            let entry = root.join(name);
            archive::require(&entry, directory)?;
            #[cfg(target_os = "linux")]
            if !directory {
                use std::os::unix::fs::MetadataExt;
                if entry.symlink_metadata()?.nlink() != 1 {
                    return Err(Error::Storage);
                }
            }
        }
        let writer = lock(&root, false)?;
        let file = root.join(DB);
        // Check SQLite's header before opening it read/write (SQLite may recover a hot journal).
        let mut header = [0; 100];
        File::open(&file)?
            .read_exact(&mut header)
            .map_err(|_| Error::Storage)?;
        if &header[..16] != b"SQLite format 3\0"
            || header[60..64] != (SCHEMA as i32).to_be_bytes()
            || header[68..72] != (APP as i32).to_be_bytes()
        {
            return Err(Error::Storage);
        }
        let mut db = connect(&file, false)?;
        let id: String = db.query_row("SELECT identity FROM home WHERE singleton=1", [], |r| {
            r.get(0)
        })?;
        Grant::owner(&db, owner)?;
        if expected.is_some_and(|expected| expected != id) {
            return Err(Error::Denied);
        }
        // Opening a decade-old journal must not walk the archive. Verify the
        // current layout here. Full integrity and FK checks run on maintenance,
        // exports and imports; FK enforcement stays on for every write.
        // 38/39 homes predate the local-only tables. Install them together
        // on first open; a partially present or malformed layout fails closed.
        let tx = db.transaction()?;
        if !tx
            .prepare("SELECT 1 FROM sqlite_schema WHERE name='chat_media_rules'")?
            .exists([])?
        {
            tx.execute_batch(include_str!("chat/local.sql"))?;
        }
        crate::portable::check_live(&tx, &id)?;
        tx.commit()?;
        Self::recover(&mut db, &root)?;
        Ok(Self::assemble(root, id, writer, db))
    }

    fn recover(db: &mut Connection, root: &Path) -> Result<()> {
        let tx = db.transaction()?;
        crate::search::home(&tx)?;
        // Only reclaim files reserved by an interrupted uncommitted write. Unknown files stay put.
        {
            let mut stmt = tx.prepare("SELECT object FROM runs WHERE phase=?")?;
            for row in stmt.query_map([Phase::Writing], |r| r.get::<_, String>(0))? {
                archive::discard(root, &row?)?;
            }
        }
        interrupt_runs(&tx)?;
        tx.execute(
            "UPDATE chat_translations SET outcome='unknown' WHERE outcome='sent'",
            [],
        )?;
        crate::resources::recover(&tx)?;
        crate::channels::recover(&tx)?;
        tx.commit()?;
        Ok(())
    }

    /// Initialize a distinct assistant with its own earlier user messages and one work document.
    pub fn add_assistant(
        &self,
        owner: &Credential,
        name: &str,
        history: &[String],
        document: &str,
    ) -> Result<Target> {
        self.insert_assistant(owner, name, history, Some(document))
    }

    /// A new contact has no model until the owner chooses one in its private chat.
    pub fn create_assistant(&self, owner: &Credential, name: &str) -> Result<Target> {
        self.insert_assistant(owner, name, &[], None)
    }

    fn insert_assistant(
        &self,
        owner: &Credential,
        name: &str,
        history: &[String],
        document: Option<&str>,
    ) -> Result<Target> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        if !crate::chat::valid_display_name(name) || history.iter().any(|s| s.trim().is_empty()) {
            return Err(Error::Invalid);
        }
        let assistant = unique()?;
        let tx = state.db.transaction()?;
        tx.execute(
            "INSERT INTO assistants(id,name,has_source) VALUES (?,?,?)",
            params![assistant, name, document.is_some()],
        )?;
        crate::resources::join_library(&tx, &assistant)?;
        {
            let mut insert = tx.prepare("INSERT INTO messages(assistant,content) VALUES (?,?)")?;
            for line in history {
                insert.execute(params![assistant, line])?;
            }
        }
        if let Some(document) = document {
            archive::create(
                &self.root,
                archive::SOURCES,
                &assistant,
                document.as_bytes(),
            )?;
        } else {
            crate::resources::workspace::create(&tx, &assistant)?;
        }
        tx.commit()?;
        Ok(Target {
            home: self.id.clone(),
            assistant,
        })
    }
}

#[cfg(all(test, target_os = "linux"))]
#[test]
fn a_child_handle_cannot_extend_the_previous_writer_lifetime() -> Result<()> {
    let root = std::env::current_exe()?
        .parent()
        .ok_or(Error::Missing)?
        .join(format!("dalapp-writer-{}", unique()?));
    let key = Credential::issue()?;
    let original = Home::create(&root, &key)?;
    // dup and fork both retain the same open file description.
    let inherited = original._writer._file.try_clone()?;
    assert!(matches!(Home::open(&root, &key), Err(Error::Locked)));
    drop(original);
    let next = Home::open(&root, &key)?;
    drop(inherited);
    assert!(matches!(Home::open(&root, &key), Err(Error::Locked)));
    drop(next);
    clean_sample(&root)
}
