//! Owner-only snapshots of one home. A readable export and a recovery
//! sample are unencrypted. A password backup restores into a new identity.
//! The host supplies private parents and keeps the trusted receipt separately.
mod backup;
mod database;
mod package;
mod readable;
mod validate;
pub(crate) use backup::{manifest_first, private_archive};
pub(crate) use database::check_live;
pub use readable::ReadableArchive;

pub use backup::{
    BackupReceipt, BackupSelection, ImportSummary, MAX_ARCHIVE_BYTES, MIN_PASSPHRASE_BYTES,
    PreparedBackup, import_backup, prepare_backup,
};

use crate::{
    Credential, Error, Grant, Home, Result, Target, Version, archive, chat, resources, unique,
};
use package::{Kind, Manifest};
use rusqlite::{Connection, params};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
};

pub type Record = BTreeMap<String, serde_json::Value>;
type Files = BTreeMap<String, Vec<u8>>;

fn source_name(id: &str) -> String {
    format!("source-{id}.txt")
}
fn delivery_name(id: &str) -> String {
    format!("delivery-{id}.txt")
}
fn resource_name(hash: &str) -> String {
    format!("resource-{hash}.bin")
}

/// An out-of-band integrity receipt issued after an owner-authorized snapshot.
/// It must come from trusted storage, NOT from the directory being verified.
/// This is not a signature, login credential, or permission to run anything.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
pub struct Seal {
    pub source_home: String,
    pub manifest_sha256: String,
}

struct Snapshot {
    db: Connection,
    schema: String,
    records: database::Records,
    files: Files,
    assistant_count: usize,
}

impl Home {
    /// Snapshot under the writer mutex and one SQLite read transaction. The
    /// domain cleanup hooks run only against a transient in-memory projection.
    fn capture(&self, owner: &Credential, selection: &BackupSelection) -> Result<Snapshot> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        let schema = database::check_live(&tx, &self.id)?;
        database::check_integrity(&tx)?;
        let (db, assistant_count) =
            database::selected(&tx, |db| backup::apply_selection(db, selection))?;
        let mut files = Files::new();
        let records = database::collect(&db, &mut files)?;
        validate::documents(&db, &mut files, |_, assistant, version| match version {
            None => Ok(archive::source(&self.root, assistant)?.into_bytes()),
            Some(v) => archive::sealed(&self.root, v),
        })?;
        tx.commit()?;
        Ok(Snapshot {
            db,
            schema,
            records,
            files,
            assistant_count,
        })
    }

    pub fn readable_archive(
        &self,
        owner: &Credential,
        selection: &BackupSelection,
    ) -> Result<ReadableArchive> {
        let Snapshot {
            db,
            schema,
            records,
            files,
            ..
        } = self.capture(owner, selection)?;
        let manifest = Manifest::new(&self.id, Kind::Readable, schema, records)?;
        ReadableArchive::prepare(&db, manifest, files)
    }

    pub fn export_readable(&self, owner: &Credential, new_dir: &Path) -> Result<()> {
        self.readable_archive(owner, &BackupSelection::default())?
            .save(new_dir)
    }

    pub fn recovery_sample(&self, owner: &Credential, new_dir: &Path) -> Result<Seal> {
        let Snapshot {
            schema,
            records,
            files,
            ..
        } = self.capture(owner, &BackupSelection::default())?;
        let mut manifest = Manifest::new(&self.id, Kind::RecoverySample, schema, records)?;
        Ok(package::save(new_dir, &mut manifest, &files)?.1)
    }

    /// Rebuild only derived SQLite indexes, not history, grants or approvals.
    pub fn rebuild_indexes(&self, owner: &Credential) -> Result<()> {
        let mut state = self.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        database::check_live(&tx, &self.id)?;
        tx.execute_batch("REINDEX;")?;
        crate::search::rebuild_home(&tx)?;
        database::check_integrity(&tx)?;
        tx.commit()?;
        Ok(())
    }
}

/// Validate the supplied logical data before creating any output. Never
/// instantiate `Home`, adopt a writer lock or open a supplied SQLite file.
pub fn restore(sample: &Path, seal: &Seal, new_dir: &Path) -> Result<Restored> {
    let (_, mut manifest, files) = package::load(sample, seal, Kind::RecoverySample)?;
    manifest.kind = Kind::ReadOnly;
    manifest.read_only_identity = Some(unique()?);
    let db = manifest.rebuild(&files)?;
    let (root, seal) = package::save(new_dir, &mut manifest, &files)?;
    Ok(Restored {
        db,
        root,
        seal,
        manifest,
    })
}

/// The reader exposes no SQLite handle, scheduler, credentials or write methods.
/// Its identity is local to this isolated copy. Original assistant ids and run
/// namespaces survive as provenance, not as routable live requests.
pub struct Restored {
    db: Connection,
    root: PathBuf,
    seal: Seal,
    manifest: Manifest,
}

impl Restored {
    /// Rebuild even after losing both the original home and the recovery sample.
    pub fn open(path: &Path, seal: &Seal) -> Result<Self> {
        let (root, manifest, files) = package::load(path, seal, Kind::ReadOnly)?;
        let db = manifest.rebuild(&files)?;
        Ok(Self {
            db,
            root,
            manifest,
            seal: seal.clone(),
        })
    }

    /// Store this separately to reopen the isolated copy, not the original sample.
    pub fn seal(&self) -> &Seal {
        &self.seal
    }

    pub fn identity(&self) -> &str {
        self.manifest
            .read_only_identity
            .as_deref()
            .expect("validated isolated identity")
    }

    pub fn targets(&self) -> Result<Vec<Target>> {
        Ok(self
            .db
            .prepare("SELECT id FROM active_contacts ORDER BY id")?
            .query_map([], |row| {
                Ok(Target {
                    home: self.identity().to_owned(),
                    assistant: row.get(0)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }

    fn check(&self, target: &Target) -> Result<()> {
        if target.home != self.identity()
            || !self
                .db
                .prepare("SELECT 1 FROM active_contacts WHERE id=?")?
                .exists([&target.assistant])?
        {
            return Err(Error::Denied);
        }
        Ok(())
    }

    /// Current private transcript, oldest first. Previous answers, receipts,
    /// memory, group records and task logs remain separately inspectable.
    pub fn history(&self, target: &Target) -> Result<Vec<chat::Record>> {
        self.check(target)?;
        readable::history(&self.db, &target.assistant)
    }

    pub fn records(&self, table: &str) -> Result<&[Record]> {
        self.manifest
            .records
            .tables
            .get(table)
            .map(Vec::as_slice)
            .ok_or(Error::Missing)
    }

    pub fn sequences(&self) -> &BTreeMap<String, i64> {
        &self.manifest.records.sequences
    }

    fn asset(&self, name: &str) -> Result<Vec<u8>> {
        let stamp = self.manifest.files.get(name).ok_or(Error::Missing)?;
        package::asset(&self.root, name, stamp)
    }

    pub fn source(&self, target: &Target) -> Result<String> {
        self.check(target)?;
        String::from_utf8(self.asset(&source_name(&target.assistant))?).map_err(|_| Error::Content)
    }

    pub fn delivery(&self, target: &Target, wanted: &Version) -> Result<Vec<u8>> {
        self.check(target)?;
        if archive::version(&self.db, wanted.run, &target.assistant)? != *wanted {
            return Err(Error::Stale);
        }
        self.asset(&delivery_name(&wanted.id))
    }

    pub fn resource_versions(&self) -> Result<Vec<resources::FileVersion>> {
        resources::portable_versions(&self.db)
    }

    pub fn resource_file(&self, wanted: &resources::FileVersion) -> Result<Vec<u8>> {
        if !self
            .db
            .prepare(
                "SELECT 1 FROM res_files WHERE id=? AND project=? AND path=? AND revision=?
                AND kind=? AND sha256=? AND length(bytes)=? AND source IS ? AND private=0",
            )?
            .exists(params![
                wanted.id,
                wanted.project,
                wanted.path,
                wanted.revision,
                wanted.kind,
                wanted.digest,
                i64::try_from(wanted.size).map_err(|_| Error::Invalid)?,
                wanted.source
            ])?
        {
            return Err(Error::Stale);
        }
        self.asset(&resource_name(&wanted.digest))
    }

    pub fn export_readable(&self, new_dir: &Path) -> Result<()> {
        let (_, manifest, files) = package::load(&self.root, &self.seal, Kind::ReadOnly)?;
        ReadableArchive::prepare(&self.db, manifest, files)?.save(new_dir)
    }
}
