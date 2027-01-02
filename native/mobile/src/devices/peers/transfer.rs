//! Only a selected file version or a released part crosses homes.
use super::*;
use contract::TransferSource;
use dalapp_kernel::resources::{
    EntryKey, FileVersion, ImportTarget, Part, Workspace, WorkspaceAction,
};
use dalapp_resident::{Block, ReceiveReceipt};

#[derive(Deserialize)]
struct Export {
    file: FileVersion,
    bytes: Vec<u8>,
}

pub(super) fn copy(
    link: &mut Link<'_, '_, '_, '_>,
    remote: bool,
    source: TransferSource,
    space: Workspace,
    directory: EntryKey,
    name: String,
) -> Flow {
    let choice: ImportTarget = serde_json::from_value(link.forward(
        !remote,
        Intent::Workspace {
            space,
            operation: WorkspaceAction::New {
                directory,
                name,
                import: false,
            },
        },
    )?)
    .map_err(|_| Error::Content)?;
    let transfer = id()?;
    let mut first = None;
    let mut offset = 0;
    loop {
        let Export { file, bytes } = match &source {
            TransferSource::Workspace { space, entry } => {
                let page = link.forward(
                    remote,
                    Intent::Workspace {
                        space: space.clone(),
                        operation: WorkspaceAction::Export {
                            entry: entry.clone(),
                            offset,
                        },
                    },
                )?;
                serde_json::from_value(page).map_err(|_| Error::Content)?
            }
            TransferSource::Released {
                target,
                reply,
                position,
            } => {
                let Some(Part::File(file)) = reply.parts.get(*position) else {
                    return Err(Error::Invalid.into());
                };
                let data = link.forward(
                    remote,
                    Intent::Download {
                        target: target.clone(),
                        reply: reply.clone(),
                        position: *position,
                        offset,
                    },
                )?;
                Export {
                    file: file.clone(),
                    bytes: serde_json::from_value(data).map_err(|_| Error::Content)?,
                }
            }
        };
        if first.get_or_insert_with(|| file.clone()) != &file {
            return Err(Error::Stale.into());
        }
        let n = bytes.len();
        let result = link.forward(
            !remote,
            Intent::Receive {
                block: Block::new(transfer.clone(), choice.clone(), &file, offset, bytes),
            },
        )?;
        offset = offset.checked_add(n).ok_or(Error::Content)?;
        match serde_json::from_value(result).map_err(|_| Error::Content)? {
            ReceiveReceipt::Complete { file: saved }
                if offset == file.size && saved.digest == file.digest =>
            {
                return serde_json::to_value(saved).map_err(|_| Error::Content.into());
            }
            ReceiveReceipt::Continued { offset: accepted } if n != 0 && accepted == offset => {}
            _ => return Err(Error::Content.into()),
        }
    }
}
