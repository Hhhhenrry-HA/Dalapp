//! One bounded, volatile receiver per owner. A new transfer supersedes
//! an interrupted one. A late continuation cannot commit the new bytes.
use crate::Core;
use dalapp_kernel::{
    Error, Result,
    resources::{FileVersion, ImportTarget, MAX_INPUT_BYTES},
};
use serde::{Deserialize, Serialize};
use serde_json::Value;

#[derive(serde::Serialize, Deserialize, PartialEq)]
#[serde(deny_unknown_fields)]
pub struct Delivery {
    id: String,
    choice: ImportTarget,
    size: usize,
    digest: String,
}

#[derive(serde::Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Block {
    transfer: Delivery,
    offset: usize,
    bytes: Vec<u8>,
}

impl Block {
    pub fn new(
        id: String,
        choice: ImportTarget,
        file: &FileVersion,
        offset: usize,
        bytes: Vec<u8>,
    ) -> Self {
        Self {
            transfer: Delivery {
                id,
                choice,
                size: file.size,
                digest: file.digest.clone(),
            },
            offset,
            bytes,
        }
    }
}

pub(super) struct Incoming {
    transfer: Delivery,
    data: Vec<u8>,
}

/// The receiver either accepted a prefix or committed the verified file.
#[derive(Deserialize, Serialize)]
#[serde(untagged)]
pub enum ReceiveReceipt {
    Complete { file: FileVersion },
    Continued { offset: usize },
}

impl ReceiveReceipt {
    fn value(self) -> Result<Value> {
        serde_json::to_value(self).map_err(|_| Error::Content)
    }
}

impl Core {
    pub(super) fn receive(&self, block: Block) -> Result<Value> {
        let Block {
            transfer,
            offset,
            bytes,
        } = block;
        if transfer.id.is_empty()
            || transfer.size > MAX_INPUT_BYTES
            || offset
                .checked_add(bytes.len())
                .is_none_or(|n| n > transfer.size)
            || (bytes.is_empty() && transfer.size != 0)
        {
            return Err(Error::Invalid);
        }
        let mut slot = self.delivery.lock().map_err(|_| Error::Poisoned)?;
        if offset == 0 {
            *slot = Some(Incoming {
                transfer,
                data: Vec::new(),
            });
        } else if !slot
            .as_ref()
            .is_some_and(|v| v.transfer == transfer && v.data.len() == offset)
        {
            return Err(Error::Stale);
        }
        let file = slot.as_mut().ok_or(Error::Stale)?;
        file.data.extend(bytes);
        if file.data.len() < file.transfer.size {
            return ReceiveReceipt::Continued {
                offset: file.data.len(),
            }
            .value();
        }
        let file = slot.take().ok_or(Error::Stale)?;
        drop(slot);
        ReceiveReceipt::Complete {
            file: self.resources().receive(
                &file.transfer.choice,
                &file.data,
                &file.transfer.digest,
            )?,
        }
        .value()
    }
}
