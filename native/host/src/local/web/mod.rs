//! A private, same-uid HTTP upstream for a dedicated HTTPS origin.
//! The management protocol is accepted only on the existing owner socket.
mod access;
mod actions;
mod http;
use super::{Channel, Listener, Root, require_private_file};
use dalapp_kernel::{Error, Result, Target};
use dalapp_resident::{Envelope, Intent, PROTOCOL, Resident, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, BTreeSet},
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

pub(super) const PREFIX: &[u8] = b"\0web-admin:";
pub fn admin_request(root: &Path, input: &[u8]) -> Result<Vec<u8>> {
    let frame = [PREFIX, input].concat();
    Ok(super::request(root, &frame)?)
}

fn field<'a>(data: &'a Value, key: &str) -> Result<&'a str> {
    data[key].as_str().ok_or(Error::Invalid)
}
fn number(data: &Value, key: &str) -> Result<i64> {
    data[key].as_i64().ok_or(Error::Invalid)
}
fn digest(bytes: &[u8]) -> String {
    crate::hex_digest(&Sha256::digest(bytes))
}
fn random() -> Result<String> {
    let mut bytes = [0u8; 32];
    getrandom::fill(&mut bytes).map_err(|_| Error::Random)?;
    Ok(digest(&bytes))
}
fn now() -> Result<u64> {
    Ok(SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::Storage)?
        .as_secs())
}

pub(super) struct Portal {
    root: PathBuf,
    online: AtomicBool,
    pending: Mutex<BTreeMap<String, access::Pending>>,
}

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
