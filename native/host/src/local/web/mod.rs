//! Shared desktop operations, with a separate browser gateway on Linux.
//! The management protocol is accepted only on the existing owner socket.
#[cfg(target_os = "linux")]
mod access;
pub(super) mod actions;
#[cfg(target_os = "linux")]
mod http;
#[cfg(target_os = "linux")]
use super::{Channel, Listener, Root, require_private_file};
#[cfg(target_os = "linux")]
use dalapp_kernel::Target;
use dalapp_kernel::{Error, Result};
use dalapp_resident::{Envelope, Intent, PROTOCOL, Resident, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::BTreeSet;
#[cfg(target_os = "linux")]
use std::{
    collections::BTreeMap,
    fs::{self, OpenOptions},
    io::{self, Read, Write},
    os::unix::fs::OpenOptionsExt,
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(in crate::local) struct Rights {
    #[serde(skip)]
    pub local: bool,
    pub assistants: BTreeSet<String>,
    pub send: bool,
    pub stop: bool,
    pub files: bool,
    pub write: bool,
    pub review: bool,
    pub groups: bool,
    pub tasks: bool,
}
#[derive(Clone, Serialize, Deserialize)]
pub(in crate::local) struct Grant {
    pub id: String,
    pub label: String,
    pub expires: u64,
    pub rights: Rights,
}
pub(super) fn matrix(text: &str) -> Result<Vec<String>> {
    let qr = qrcodegen::QrCode::encode_text(text, qrcodegen::QrCodeEcc::Medium)
        .map_err(|_| Error::Budget)?;
    let rows: Vec<String> = (0..qr.size())
        .map(|y| {
            (0..qr.size())
                .map(|x| if qr.get_module(x, y) { '1' } else { '0' })
                .collect()
        })
        .collect();

    Ok(rows)
}

#[cfg(target_os = "linux")]
pub(super) const PREFIX: &[u8] = b"\0web-admin:";
#[cfg(target_os = "linux")]
pub fn admin_request(root: &Path, input: &[u8]) -> Result<Vec<u8>> {
    let frame = [PREFIX, input].concat();
    Ok(super::request(root, &frame)?)
}

pub(super) fn field<'a>(data: &'a Value, key: &str) -> Result<&'a str> {
    data[key].as_str().ok_or(Error::Invalid)
}
fn number(data: &Value, key: &str) -> Result<i64> {
    data[key].as_i64().ok_or(Error::Invalid)
}
pub(super) fn digest(bytes: &[u8]) -> String {
    crate::hex_digest(&Sha256::digest(bytes))
}
pub(super) fn random() -> Result<String> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).map_err(|_| Error::Random)?;
    Ok(digest(&bytes))
}
#[cfg(target_os = "linux")]
fn now() -> Result<u64> {
    Ok(SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::Storage)?
        .as_secs())
}

#[cfg(target_os = "linux")]
pub(super) struct Portal {
    root: PathBuf,
    online: AtomicBool,
    pending: Mutex<BTreeMap<String, access::Pending>>,
}

#[cfg(target_os = "linux")]
impl Portal {
    pub(super) fn new(root: &Path) -> Self {
        Self {
            root: root.into(),
            online: AtomicBool::new(false),
            pending: Mutex::default(),
        }
    }
    pub(super) fn serve(&self, resident: &Resident) {
        let Ok(listener) = Listener::bind(&self.root, Channel::Web) else {
            return;
        };
        self.online.store(true, Ordering::Release);
        let _closed = listener.serve(resident.stopping(), &|stream| self.http(resident, stream));
        self.online.store(false, Ordering::Release);
    }
    pub(super) fn manage(&self, resident: &Resident, payload: &[u8]) -> Vec<u8> {
        match self.edit(resident, payload) {
            Ok(view) => Response::Ok(view),
            Err(e) => Response::Error(crate::error_code(e)),
        }
        .encode()
    }
}
