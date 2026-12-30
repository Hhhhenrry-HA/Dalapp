//! Only the trusted local launcher can name a backup file or a new data
//! directory. No resident intent, browser request or paired device equivalent.
use dalapp_kernel::{
    Error, Result,
    portable::{self, BackupReceipt, BackupSelection},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    io::IsTerminal,
    path::{Path, PathBuf},
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Backup {
    home: String,
    password: String,
    #[serde(default)]
    selection: BackupSelection,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Inspect {
    password: String,
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Restore {
    file: PathBuf,
    receipt: BackupReceipt,
    password: String,
}

pub(super) fn name(action: &str) -> Result<String> {
    let mut nonce = [0; 16];
    getrandom::fill(&mut nonce).map_err(|_| Error::Random)?;
    Ok(format!("{action}-{:032x}", u128::from_le_bytes(nonce)))
}

fn secret<T: serde::de::DeserializeOwned>() -> Result<T> {
    // Plain stdin from a terminal could echo the password to the screen.
    if std::io::stdin().is_terminal() {
        return Err(Error::Invalid);
    }
    let mut input = super::input()?;
    let parsed = serde_json::from_slice(&input).map_err(|_| Error::Invalid);
    input.fill(0);
    std::hint::black_box(&input);
    parsed
}

pub(super) fn archive(action: &str, path: &Path) -> Result<Value> {
    match action {
        "backup" => {
            let request: Backup = secret()?;
            let (home, key) = dalapp_host::open(path)?;
            if home.identity(&key)? != request.home {
                return Err(Error::Denied);
            }
            let file = path.join(format!("{}.dalappbk", name(action)?));
            let receipt = home.export_backup(&key, &request.selection, &request.password, &file)?;
            Ok(json!({"file":file,"receipt":receipt}))
        }
        "inspect-backup" => {
            let request: Inspect = secret()?;
            let prepared = portable::prepare_backup(path, &request.password)?;
            Ok(json!(prepared.receipt()))
        }
        "restore-copy" => {
            let request: Restore = secret()?;
            if !request.file.is_absolute() {
                return Err(Error::Invalid);
            }
            let prepared = portable::prepare_backup(&request.file, &request.password)?;
            if prepared.receipt() != &request.receipt {
                return Err(Error::Stale);
            }
            let report = dalapp_host::restore_copy(path, prepared)?;
            Ok(json!({"directory":path,"summary":report}))
        }
        _ => Err(Error::Invalid),
    }
}
