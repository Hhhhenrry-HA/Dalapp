//! One private login per link. A durable receipt precedes every submission;
//! after a restart the dispatcher has no instructions to resend, only IDs.
use super::*;
use crate::process::{self, Outcome};
use dalapp_kernel::{
    Target,
    channels::{AssignmentStatus, RecordedJobResult, RemoteJobResult, RemoteJobs},
};
use dalapp_resident::{
    desktop_link::{JobCall, JobKey},
    management::{AssignmentRequest, ManagementReply},
};
use std::{collections::BTreeMap, fs, sync::atomic::Ordering, thread};

const STORE: Vault = Vault {
    directory: "commission-links",
    limit: 1024 * 1024,
};
const RESULTS: Vault = Vault {
    directory: "commission-results",
    limit: 2 * 1024 * 1024,
};
#[derive(Serialize, Deserialize, Clone)]
struct Peer {
    sender: String,
    title: String,
    route: relay::Endpoint,
}
#[derive(Default, Serialize, Deserialize)]
struct Book {
    links: BTreeMap<String, Peer>,
    pending: BTreeMap<String, String>,
}
/// A job link as the owner's phone lists it: which local assistant may send
/// work to which server.
#[derive(Serialize)]
pub struct JobLink {
    pub id: String,
    pub server: String,
    pub sender: String,
    pub title: String,
}
fn job_value(value: impl Serialize) -> Result<Value> {
    serde_json::to_value(value).map_err(|_| Error::Content)
}

pub(in crate::local::desktop) struct Jobs {
    root: PathBuf,
    gate: Mutex<()>,
    transport: Mutex<()>,
}
fn file(id: &str) -> String {
    format!("job-{id}")
}
impl Jobs {
    pub(super) fn new(root: &Path) -> Self {
        Self {
            root: root.into(),
            gate: Mutex::new(()),
            transport: Mutex::new(()),
        }
    }
    fn book(&self, home: &str) -> Result<(std::sync::MutexGuard<'_, ()>, Book)> {
        let guard = self.gate.lock().map_err(|_| Error::Poisoned)?;
        let data = STORE.load(&self.root, home, 1)?.unwrap_or_default();
        Ok((guard, data))
    }
    fn save(&self, home: &str, book: &Book) -> Result<()> {
        STORE.stage(&self.root, home, 1, book)
    }
    fn generate(&self, id: &str) -> Result<Value> {
        let name = file(id);
        if !self.root.join(&name).try_exists()? {
            let mut cmd = relay::command(&self.root, "ssh-keygen.exe")?;
            cmd.args([
                "-q", "-t", "ecdsa", "-b", "256", "-N", "", "-C", "dalapp", "-f", &name,
            ]);
            if !matches!(process::run(&mut cmd,Duration::from_secs(12),Duration::from_secs(2),&||false)?,Outcome::Exited(status) if status.success())
            {
                return Err(Error::Storage);
            }
        }
        let value = fs::read_to_string(self.root.join(format!("{name}.pub")))?;
        let key = value.split_whitespace().nth(1).ok_or(Error::Content)?;
        job_value(JobKey {
            id: id.into(),
            key: key.into(),
        })
    }
}

impl Jobs {
    pub(super) fn manage(&self, home: &str, call: JobCall) -> Result<Value> {
        let (_guard, mut book) = self.book(home)?;
        let id = match &call {
            JobCall::JobKey { id } | JobCall::JobRemove { id } | JobCall::JobAdd { id, .. } => id,
            JobCall::JobLinks(()) => {
                let links: Vec<_> = book
                    .links
                    .into_iter()
                    .map(|(id, peer)| JobLink {
                        id,
                        server: peer.route.server,
                        sender: peer.sender,
                        title: peer.title,
                    })
                    .collect();
                return job_value(links);
            }
        };
        if !hex(id, 32) {
            return Err(Error::Invalid);
        }
        match call {
            JobCall::JobKey { id } if !book.links.contains_key(&id) => self.generate(&id),
            JobCall::JobAdd {
                id,
                sender,
                title,
                endpoint: route,
            } if !book.links.contains_key(&id) => {
                if !hex(&sender, 32)
                    || title.is_empty()
                    || title.len() > 320
                    || !self.root.join(file(&id)).is_file()
                {
                    return Err(Error::Invalid);
                }
                relay::validate_endpoint(&route)?;
                fs::write(
                    self.root.join(format!("{}.host", file(&id))),
                    format!("dalapp {}\n", route.key),
                )?;
                book.links.insert(
                    id,
                    Peer {
                        sender,
                        title,
                        route,
                    },
                );
                self.save(home, &book)?;
                Ok(Value::Null)
            }
            JobCall::JobRemove { id } => {
                let removed = book.links.remove(&id);
                for (receipt, link) in &book.pending {
                    if link == &id {
                        RESULTS.stage(
                            &self.root,
                            receipt,
                            1,
                            &RecordedJobResult::revoked(
                                receipt,
                                removed.as_ref().map(|p| p.sender.clone()),
                            ),
                        )?
                    }
                }
                book.pending.retain(|_, link| *link != id);
                self.save(home, &book)?;
                for suffix in ["", ".pub", ".host"] {
                    let path = self.root.join(format!("{}{suffix}", file(&id)));
                    if path.try_exists()? {
                        fs::remove_file(path)?
                    }
                }
                Ok(Value::Null)
            }
            _ => Err(Error::Conflict),
        }
    }

    fn exchange(
        &self,
        home: &str,
        id: &str,
        receipt: &str,
        instruction: Option<&str>,
        cancel: &dyn Fn() -> bool,
    ) -> Result<RemoteJobResult> {
        let peer = {
            let (_guard, mut book) = self.book(home)?;
            if book.pending.get(receipt).map(String::as_str) != Some(id) {
                return Err(Error::Stale);
            }
            book.links.remove(id).ok_or(Error::Denied)?
        };
        let route = &peer.route;
        let mut cmd = relay::command(&self.root, "ssh.exe")?;
        cmd.args([
            "-F",
            "none",
            "-T",
            "-oBatchMode=yes",
            "-oIdentitiesOnly=yes",
            "-oIdentityAgent=none",
            "-oStrictHostKeyChecking=yes",
            "-oGlobalKnownHostsFile=none",
            "-oHostKeyAlias=dalapp",
            &format!("-oUserKnownHostsFile={}.host", file(id)),
            "-oUpdateHostKeys=no",
            "-oConnectTimeout=12",
            "-i",
            &file(id),
            "-p",
            &route.port.to_string(),
            "-l",
            &route.user,
            &route.host,
            "commission",
        ]);
        let remote_home = route.server.clone();
        let request = receipt.to_owned();
        let payload = match instruction {
            Some(text) => AssignmentRequest::Submit {
                home: remote_home,
                request,
                text: text.to_owned(),
            },
            None => AssignmentRequest::Status {
                home: remote_home,
                request,
            },
        };
        let mut line = serde_json::to_vec(&payload).map_err(|_| Error::Invalid)?;
        line.push(b'\n');
        let (exit, output) = process::run_captured(
            &mut cmd,
            Duration::from_secs(100),
            Duration::from_secs(3),
            cancel,
            1 << 20,
            &|_| true,
            Some(&line),
        )?;
        if !matches!(exit,Outcome::Exited(status) if status.success()) {
            return Err(Error::Unconfirmed);
        }
        let reply: ManagementReply<AssignmentStatus> =
            serde_json::from_slice(&output.ok_or(Error::Unconfirmed)?.stdout)
                .map_err(|_| Error::Unconfirmed)?;
        let (result, active) = match reply {
            ManagementReply::Ok { value: status } => {
                let active = status.active();
                let result = RecordedJobResult::Confirmed {
                    status,
                    receipt: receipt.into(),
                    sender: peer.sender,
                };
                (result, active)
            }
            ManagementReply::Error { code, .. } if code == "MEMBER_REVOKED" => (
                RecordedJobResult::revoked(receipt, Some(peer.sender)),
                false,
            ),
            _ => return Err(Error::Unconfirmed),
        };
        let (_guard, mut book) = self.book(home)?;
        if book.pending.get(receipt).map(String::as_str) != Some(id) {
            return Err(Error::Stale);
        }
        if !active {
            RESULTS.stage(&self.root, receipt, 1, &result)?;
            book.pending.remove(receipt);
            self.save(home, &book)?;
        }
        Ok(RemoteJobResult::Recorded(result))
    }
}

impl Jobs {
    pub(super) fn maintain(&self, host: &Resident) {
        let stop = || host.stopping().load(Ordering::Acquire);
        let home = host.identity();
        while !stop() {
            if let Ok(pending) = self.book(home).map(|(_, b)| b.pending) {
                for (receipt, id) in pending {
                    if stop() {
                        return;
                    }
                    let Ok(_single) = self.transport.try_lock() else {
                        break;
                    };
                    // Only a query may leave this thread. On failure retain
                    // the original receipt and retry that query after reconnect.
                    if self.exchange(home, &id, &receipt, None, &stop).is_err() {
                        continue;
                    }
                }
            }
            for _ in 0..20 {
                if stop() {
                    return;
                }
                thread::sleep(Duration::from_millis(250));
            }
        }
    }
}
impl RemoteJobs for Jobs {
    fn links(&self, target: &Target) -> Result<Vec<(String, String)>> {
        let (_guard, book) = self.book(&target.home)?;
        Ok(book
            .links
            .into_iter()
            .filter(|(_, v)| v.sender == target.assistant)
            .map(|(k, v)| (k, v.title))
            .collect())
    }
    fn submit(
        &self,
        target: &Target,
        op: &str,
        link: &str,
        text: &str,
        cancel: &dyn Fn() -> bool,
    ) -> Result<RemoteJobResult> {
        let receipt = digest(format!("{}:{}:{op}", target.home, target.assistant).as_bytes())[..32]
            .to_string();
        let _single = self.transport.lock().map_err(|_| Error::Poisoned)?;
        {
            let (_guard, mut book) = self.book(&target.home)?;
            if book
                .links
                .get(link)
                .is_none_or(|v| v.sender != target.assistant)
            {
                return Err(Error::Denied);
            }
            if let Some(result) = RESULTS.load::<RecordedJobResult>(&self.root, &receipt, 1)? {
                if !result.matches(&receipt, &target.assistant) {
                    return Err(Error::Conflict);
                }
                return Ok(RemoteJobResult::Recorded(result));
            }
            if let Some(original) = book.pending.get(&receipt) {
                if original != link {
                    return Err(Error::Conflict);
                }
                return Ok(RemoteJobResult::waiting(receipt));
            }
            if cancel() {
                return Err(Error::Stale);
            }
            book.pending.insert(receipt.clone(), link.into());
            self.save(&target.home, &book)?;
        }
        match self.exchange(&target.home, link, &receipt, Some(text), cancel) {
            Ok(value) => Ok(value),
            Err(_) => Ok(RemoteJobResult::unconfirmed(receipt)),
        }
    }
    fn status(&self, target: &Target, receipt: &str) -> Result<RemoteJobResult> {
        if !hex(receipt, 32) {
            return Err(Error::Invalid);
        }
        let (_guard, book) = self.book(&target.home)?;
        if let Some(link) = book.pending.get(receipt)
            && book
                .links
                .get(link)
                .is_some_and(|v| v.sender == target.assistant)
        {
            return Ok(RemoteJobResult::waiting(receipt.to_owned()));
        }
        let result = RESULTS
            .load::<RecordedJobResult>(&self.root, receipt, 1)?
            .filter(|v| v.matches(receipt, &target.assistant))
            .ok_or(Error::Missing)?;
        Ok(RemoteJobResult::Recorded(result))
    }
}
