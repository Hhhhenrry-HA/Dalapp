//! Windows only. The launcher and host share this pipe codec, not a database
//! handle. A document can select a use case, never a native frame or an Intent.
mod pairing;
mod settings;
use super::web::{self, Grant, Rights, field, random};
use crate::webui::{self, contract::Request as WebRequest};
use dalapp_kernel::{Error, Result};
use dalapp_resident::{Code, Envelope, Intent, PROTOCOL, Resident, Response};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    io,
    path::{Path, PathBuf},
    sync::Mutex,
    time::{Duration, Instant},
};

pub(super) const PREFIX: &[u8] = b"\0desktop:";
pub const LOCAL: &str = "windows";

#[derive(Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
enum Frame {
    Hello {
        version: String,
    },
    Claim {
        ticket: String,
    },
    Request {
        home: String,
        key: String,
        call: Call,
    },
}

/// Only native Rust code selects a variant. Use and Session are the entire
/// document interface. The window cannot submit a path as an assistant tool.
#[derive(Serialize, Deserialize)]
#[serde(tag = "kind", rename_all = "snake_case", deny_unknown_fields)]
pub enum Call {
    Asset {
        path: String,
    },
    Session,
    Shutdown,
    Use {
        data: WebRequest,
    },
    Notices {
        foreground: bool,
    },
    Shown {
        foreground: bool,
        batch: Value,
    },
    Register {
        assistant: String,
        project: String,
        folder: PathBuf,
        name: String,
        script: String,
    },
    Forget {
        assistant: String,
        id: String,
        revision: i64,
    },
}

fn pipe(root: &Path, frame: Frame) -> io::Result<Value> {
    let mut data = PREFIX.to_vec();
    serde_json::to_writer(&mut data, &frame)?;
    let bytes = super::request(root, &data)?;
    serde_json::from_slice(&bytes).map_err(Into::into)
}

pub struct Window {
    root: PathBuf,
    home: String,
    key: String,
    pub pid: u32,
}
impl Window {
    pub fn connect(root: &Path) -> io::Result<Self> {
        let hello = pipe(
            root,
            Frame::Hello {
                version: webui::version().into(),
            },
        )?;
        if hello["error"] == "unsupported" {
            return Err(io::ErrorKind::Unsupported.into());
        }
        let token = hello["ok"].as_str().ok_or_else(super::denied)?;
        let claim = pipe(
            root,
            Frame::Claim {
                ticket: token.into(),
            },
        )?;
        let claim = &claim["ok"];
        Ok(Self {
            root: root.into(),
            home: claim["home"].as_str().ok_or_else(super::denied)?.into(),
            key: claim["key"].as_str().ok_or_else(super::denied)?.into(),
            pid: claim["pid"]
                .as_u64()
                .and_then(|n| u32::try_from(n).ok())
                .ok_or_else(super::denied)?,
        })
    }
    pub fn home(&self) -> &str {
        &self.home
    }
    pub fn request(&self, call: Call) -> io::Result<Value> {
        pipe(
            &self.root,
            Frame::Request {
                home: self.home.clone(),
                key: self.key.clone(),
                call,
            },
        )
    }
}

#[derive(Default)]
struct Handoff {
    ticket: Option<(String, Instant)>,
    window: Option<String>,
}
pub(super) struct Endpoint {
    pairing: pairing::Link,
    handoff: Mutex<Handoff>,
    grant: Grant,
}
impl Endpoint {
    pub(super) fn jobs(&self) -> std::sync::Arc<dyn dalapp_kernel::channels::RemoteJobs> {
        self.pairing.jobs.clone()
    }
    pub(super) fn new(root: &Path, commands: crate::commands::Commands) -> Self {
        Self {
            pairing: pairing::Link::new(root, commands),
            handoff: Mutex::default(),
            grant: Grant {
                id: LOCAL.into(),
                label: String::new(),
                expires: 0,
                rights: Rights {
                    assistants: Default::default(),
                    send: true,
                    stop: true,
                    files: true,
                    write: true,
                    review: true,
                    groups: true,
                    tasks: true,
                },
            },
        }
    }
    pub(super) fn listen(&self, host: &Resident) {
        self.pairing.listen(host, &self.grant)
    }
    pub(super) fn exchange(&self, host: &Resident, bytes: &[u8]) -> Vec<u8> {
        let result = serde_json::from_slice(bytes)
            .map_err(|_| Error::Invalid)
            .and_then(|frame| self.frame(host, frame));
        match result {
            Ok(reply) => reply,
            Err(e) => Response::Error(crate::error_code(e)),
        }
        .encode()
    }
    fn frame(&self, host: &Resident, frame: Frame) -> Result<Response> {
        let mut access = self.handoff.lock().map_err(|_| Error::Poisoned)?;
        let home = host.identity();
        match frame {
            Frame::Hello { version } => {
                if version != webui::version() {
                    return Ok(Response::Error(Code::Unsupported));
                }
                let ticket = random()?;
                access.ticket = Some((ticket.clone(), Instant::now() + Duration::from_secs(15)));
                Ok(Response::Ok(json!(ticket)))
            }
            Frame::Claim { ticket } => {
                if !access
                    .ticket
                    .take()
                    .is_some_and(|(issued, expires)| expires > Instant::now() && ticket == issued)
                {
                    return Err(Error::Denied);
                }
                let key = random()?;
                access.window = Some(key.clone());
                Ok(Response::Ok(
                    json!({"home":home,"key":key,"pid":std::process::id()}),
                ))
            }
            Frame::Request {
                home: expected,
                key,
                call,
            } => {
                if expected != home || access.window.as_ref() != Some(&key) {
                    return Ok(Response::Error(Code::Unavailable));
                }
                drop(access);
                self.call(host, call)
            }
        }
    }

    fn call(&self, host: &Resident, call: Call) -> Result<Response> {
        let home = host.identity();
        let intent = |intent| {
            host.accept(Envelope {
                protocol: PROTOCOL,
                home: Some(home.into()),
                intent,
            })
        };
        let result = match call {
            Call::Asset { path } => {
                let (kind, body) = webui::asset(&path).ok_or(Error::Missing)?;
                json!({"kind":kind,"body":body})
            }
            Call::Session => json!({"home":home,"grant":self.grant,"desktop":true}),
            Call::Shutdown => return Ok(intent(Intent::Shutdown {})),
            Call::Notices { foreground } => return Ok(intent(Intent::Notices { foreground })),
            Call::Shown { foreground, batch } => {
                return Ok(intent(Intent::AcknowledgeNotices {
                    foreground,
                    handled: serde_json::from_value(batch).map_err(|_| Error::Invalid)?,
                }));
            }
            Call::Use { data } => match data {
                WebRequest::CreateAssistant(d) => {
                    return Ok(intent(Intent::Create { name: d.name }));
                }
                WebRequest::CreateProject(d) => {
                    return Ok(intent(Intent::Project {
                        target: dalapp_kernel::Target {
                            home: home.into(),
                            assistant: d.assistant,
                        },
                        name: d.name,
                        shared: false,
                        access: None,
                    }));
                }
                WebRequest::PairStatus(_)
                | WebRequest::PairCode(_)
                | WebRequest::PairCancel(_)
                | WebRequest::Unpair(_) => self.pairing.local(host, data)?,
                WebRequest::Visits(_)
                | WebRequest::InviteVisitor(_)
                | WebRequest::VisitorRights(_)
                | WebRequest::JoinVisitor(_)
                | WebRequest::VisitDialog(_)
                | WebRequest::VisitSend(_)
                | WebRequest::ForgetVisit(_) => self.pairing.guests(host, data)?,
                WebRequest::Commands(d) => self.pairing.settings.commands(host, &d.assistant)?,
                _ => self.pairing.settings.use_case(host, &self.grant, data)?,
            },
            Call::Register {
                assistant,
                project,
                folder,
                name,
                script,
            } => self
                .pairing
                .settings
                .register(host, assistant, project, folder, name, script)?,
            Call::Forget {
                assistant,
                id,
                revision,
            } => {
                self.pairing
                    .settings
                    .forget(host, &assistant, &id, revision)?;
                Value::Null
            }
        };
        Ok(Response::Ok(result))
    }
}
