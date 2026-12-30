//! Both model connections and host tools are private, revision-bound records.
//! The kernel's committed revision is the only selector. Linux can therefore
//! fsync a new slot without overwriting the last working one during an edit.
use crate::connections::platform;
use dalapp_kernel::{Error, Result};
use serde::{Serialize, de::DeserializeOwned};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fmt::Write as _,
    fs,
    io::{self, Read, Write},
    path::Path,
};

pub(crate) struct Vault {
    pub directory: &'static str,
    pub limit: u64,
}

fn name(id: &str, revision: i64) -> String {
    let mut slot = String::with_capacity(84);
    for byte in Sha256::digest(id.as_bytes()) {
        write!(slot, "{byte:02x}").expect("writing to a String");
    }
    if cfg!(target_os = "linux") {
        write!(slot, ".{revision}").expect("writing to a String");
    }
    slot
}

// Never clean unrelated files, even in our own directory.
fn managed(filename: &str) -> bool {
    let slot = filename.strip_suffix(".new").unwrap_or(filename);
    let hash = if cfg!(target_os = "linux") {
        let Some((hash, rev)) = slot.split_once('.') else {
            return false;
        };
        if !rev
            .parse::<i64>()
            .is_ok_and(|r| r > 0 && r.to_string() == rev)
        {
            return false;
        }
        hash
    } else {
        slot
    };
    hash.len() == 64
        && hash
            .bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
}

impl Vault {
    fn inside<T>(
        &self,
        root: &Path,
        create: bool,
        access: impl FnOnce(&Path) -> Result<T>,
    ) -> Result<T> {
        #[cfg(target_os = "linux")]
        {
            let held = platform::directory(root, self.directory, create)?;
            access(&held.child("."))
        }
        #[cfg(windows)]
        {
            let dir = root.join(self.directory);
            if create {
                platform::create_dir(&dir)?;
            }
            access(&dir)
        }
    }

    pub fn load<T: DeserializeOwned>(
        &self,
        root: &Path,
        id: &str,
        revision: i64,
    ) -> Result<Option<T>> {
        let read = self.inside(root, false, |dir| {
            let path = dir.join(name(id, revision));
            #[cfg(target_os = "linux")]
            let file = platform::read_file(&path)?;
            #[cfg(windows)]
            let file = fs::File::open(path)?;
            let mut bytes = Vec::new();
            file.take(self.limit + 1).read_to_end(&mut bytes)?;
            if bytes.len() as u64 > self.limit {
                return Err(Error::Budget);
            }
            let clear = platform::unprotect(&mut bytes);
            bytes.fill(0);
            let mut clear = clear?;
            let value = serde_json::from_slice(&clear).map_err(|_| Error::Content);
            clear.fill(0);
            value.map(Some)
        });
        match read {
            Err(Error::Io(e)) if e.kind() == io::ErrorKind::NotFound => Ok(None),
            other => other,
        }
    }

    pub fn stage(
        &self,
        root: &Path,
        id: &str,
        revision: i64,
        value: &impl Serialize,
    ) -> Result<()> {
        let mut clear = serde_json::to_vec(value).map_err(|_| Error::Invalid)?;
        let protected = platform::protect(&mut clear);
        clear.fill(0);
        let mut bytes = protected?;
        let result = self.inside(root, true, |dir| {
            if bytes.len() as u64 > self.limit {
                return Err(Error::Budget);
            }
            let slot = name(id, revision);
            let staging = dir.join(format!("{slot}.new"));
            {
                let mut file = platform::create_file(&staging)?;
                file.write_all(&bytes)?;
                file.sync_all()?;
            }
            fs::rename(staging, dir.join(slot))?;
            #[cfg(target_os = "linux")]
            fs::File::open(dir)?.sync_all()?;
            Ok(())
        });
        bytes.fill(0);
        result
    }

    /// Garbage collection must not take unrelated assistants offline.
    /// Opening each active record still enforces all permissions and limits.
    pub fn recover<'a>(
        &self,
        root: &Path,
        active: impl Iterator<Item = (&'a str, i64)>,
    ) -> Result<()> {
        match self.retain(root, active) {
            Err(error @ Error::Io(_)) => {
                eprintln!(
                    "{}",
                    serde_json::json!({
                        "cleanup": self.directory, "error": crate::error_code(error)
                    })
                );
                Ok(())
            }
            other => other,
        }
    }

    /// Called with the writer lock, before any registration and after a
    /// successful edit. Reclaims partial writes and interrupted retirements.
    pub fn retain<'a>(
        &self,
        root: &Path,
        active: impl Iterator<Item = (&'a str, i64)>,
    ) -> Result<()> {
        let keep: HashSet<_> = active.map(|(id, rev)| name(id, rev)).collect();
        let result = self.inside(root, false, |dir| {
            let mut changed = false;
            for file in fs::read_dir(dir)? {
                let file = file?;
                let name = file.file_name();
                if let Some(slot) = name.to_str()
                    && managed(slot)
                    && !keep.contains(slot)
                {
                    fs::remove_file(file.path())?;
                    changed = true;
                }
            }
            if changed {
                #[cfg(target_os = "linux")]
                fs::File::open(dir)?.sync_all()?;
            }
            Ok(())
        });
        match result {
            Err(Error::Io(e)) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            other => other,
        }
    }
}
