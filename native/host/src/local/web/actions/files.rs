//! The page selects a versioned entry. Only the host chooses identity and grants.
use super::*;
use dalapp_kernel::resources::{Workspace, WorkspaceAction as Browse, WorkspaceChoice};

impl Client<'_> {
    fn browse(
        &self,
        assistant: &str,
        project: &str,
        epoch: i64,
        revision: i64,
        operation: Browse,
    ) -> Result<Value> {
        let target = self.target(assistant)?;
        let space = Workspace {
            target,
            project: project.to_owned(),
            epoch,
            revision,
        };
        self.call(Intent::Workspace { space, operation })
    }
    fn download(&self, d: wire::DownloadInput) -> Result<Value> {
        let target = self.target(&d.assistant)?;
        let audience = match (d.room, d.id) {
            (Some(room), None) => {
                let group = self.group(room)?;
                require(
                    rows(&group["members"])?
                        .iter()
                        .any(|a| a.as_str() == Some(d.assistant.as_str())),
                )?;
                Audience::Group(room)
            }
            (None, Some(id)) if self.rights.tasks => Audience::Work(id),
            (None, None) => Audience::Private,
            _ => return Err(Error::Denied),
        };
        let reply = self.call(Intent::Released {
            target: target.clone(),
            run: d.run,
            audience,
        })?;
        let position = d.position as usize;
        if !reply["parts"][position]["file"].is_object()
            || reply["parts"][position]["file"]["digest"] != d.digest
        {
            return Err(Error::Stale);
        }
        self.call(Intent::Download {
            target,
            reply: decode(reply)?,
            position,
            offset: offset(d.offset)?,
        })
    }
    pub(super) fn files(&self, request: Request, grant: &Grant) -> Result<Value> {
        match request {
            Request::Projects(d) => {
                let target = self.target(&d.assistant)?;
                let choices: Vec<WorkspaceChoice> =
                    decode(self.call(Intent::ProjectPermissions {
                        target: target.clone(),
                        destination: false,
                    })?)?;
                let mut items = Vec::with_capacity(choices.len());
                for choice in choices {
                    let space = choice.space;
                    require(space.target == target)?;
                    items.push(wire::Project {
                        name: choice.name,
                        writable: self.rights.write && choice.writable,
                        space: wire::Space {
                            assistant: space.target.assistant,
                            project: space.project,
                            revision: space.revision,
                            epoch: space.epoch,
                        },
                    });
                }
                serde_json::to_value(wire::Projects {
                    items,
                    max_input: dalapp_kernel::resources::MAX_INPUT_BYTES as u64,
                    max_preview: dalapp_kernel::resources::PREVIEW_BYTES as u64,
                })
                .map_err(|_| Error::Content)
            }
            Request::List(d) => self.browse(
                &d.assistant,
                &d.project,
                d.epoch,
                d.revision,
                Browse::List {
                    path: d.path,
                    query: d.query,
                    offset: offset(d.offset)?,
                },
            ),
            Request::Preview(d) => self.browse(
                &d.assistant,
                &d.project,
                d.epoch,
                d.revision,
                Browse::Preview {
                    entry: decode(json!(d.entry))?,
                },
            ),
            Request::Quote(d) => self.browse(
                &d.assistant,
                &d.project,
                d.epoch,
                d.revision,
                Browse::Quote {
                    entry: decode(json!(d.entry))?,
                },
            ),
            Request::Export(d) => self.browse(
                &d.assistant,
                &d.project,
                d.epoch,
                d.revision,
                Browse::Export {
                    entry: decode(json!(d.entry))?,
                    offset: offset(d.offset)?,
                },
            ),
            Request::Folder(d) if self.rights.write => self.browse(
                &d.assistant,
                &d.project,
                d.epoch,
                d.revision,
                Browse::Folder {
                    directory: decode(json!(d.directory))?,
                    name: d.name,
                },
            ),
            Request::Upload(d) if self.rights.write => {
                let choice = self.browse(
                    &d.assistant,
                    &d.project,
                    d.epoch,
                    d.revision,
                    Browse::New {
                        directory: decode(json!(d.directory))?,
                        name: d.name,
                        import: false,
                    },
                )?;
                let id = format!("{}:{}", grant.id, token(&d.request)?);
                self.call(Intent::Receive {
                    block: decode(json!({"offset":d.offset,"bytes":d.bytes,
                "transfer":{"id":id,"choice":choice,"digest":d.digest,"size":d.size}}))?,
                })
            }
            Request::Save(d) if self.rights.write => {
                let choice = self.browse(
                    &d.assistant,
                    &d.project,
                    d.epoch,
                    d.revision,
                    Browse::Edit {
                        entry: decode(json!(d.entry))?,
                    },
                )?;
                self.call(Intent::UploadText {
                    choice: decode(choice)?,
                    text: d.text,
                })
            }
            Request::Attachment(d) => {
                require(d.id.is_none() || self.rights.tasks)?;
                self.call(Intent::Attachment {
                    target: self.target(&d.assistant)?,
                    thread: d.id,
                    id: d.attachment,
                    offset: offset(d.offset)?,
                })
            }
            Request::GroupAttachment(d) => {
                let group = self.group(d.room)?;
                let block = self.call(Intent::GroupAttachment {
                    room: d.room,
                    post: d.post,
                    id: d.attachment,
                    offset: d.offset.try_into().map_err(|_| Error::Invalid)?,
                })?;
                if self.group(d.room)? != group {
                    return Err(Error::Stale);
                }
                Ok(block)
            }
            Request::Download(d) => self.download(d),
            _ => Err(Error::Denied),
        }
    }
}
