//! One private login per link. A durable receipt precedes every submission;
//! after a restart the dispatcher has no instructions to resend, only IDs.
use super::*;
use crate::process::{self, Outcome};
use dalapp_kernel::{Target, channels::RemoteJobs};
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
        Ok(json!({"id":id,"key":key}))
    }
}

impl Jobs {
    pub(super) fn manage(&self, home: &str, method: &str, data: &Value) -> Result<Value> {
        let (_guard, mut book) = self.book(home)?;
        if method == "job_links" {
            return Ok(Value::Array(
                book.links
                    .iter()
                    .map(|(id, peer)| {
                        json!({"id":id,
                "server":peer.route.server,"sender":peer.sender,"title":peer.title})
                    })
                    .collect(),
            ));
        }
        let id = field(data, "id")?;
        if !hex(id, 32) {
            return Err(Error::Invalid);
        }
        match method {
            "job_key" if !book.links.contains_key(id) => self.generate(id),
            "job_add" if !book.links.contains_key(id) => {
                let sender = field(data, "sender")?;
                let title = field(data, "title")?;
                if !hex(sender, 32)
                    || title.is_empty()
                    || title.len() > 320
                    || !self.root.join(file(id)).is_file()
                {
                    return Err(Error::Invalid);
                }
                let route = relay::Endpoint::parse(&data["endpoint"])?;
                fs::write(
                    self.root.join(format!("{}.host", file(id))),
                    format!("dalapp {}\n", route.key),
                )?;
                book.links.insert(
                    id.into(),
                    Peer {
                        sender: sender.into(),
                        title: title.into(),
                        route,
                    },
                );
                self.save(home, &book)?;
                Ok(Value::Null)
            }
            "job_remove" => {
                let removed = book.links.remove(id);
                for (receipt, link) in &book.pending {
                    if link == id {
                        RESULTS.stage(
                            &self.root,
                            receipt,
                            1,
                            &json!({"phase":"revoked","active":false,"receipt":receipt,"sender":removed.as_ref().map(|p| &p.sender)}),
                        )?
                    }
                }
                book.pending.retain(|_, link| link != id);
                self.save(home, &book)?;
                for suffix in ["", ".pub", ".host"] {
                    let path = self.root.join(format!("{}{suffix}", file(id)));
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
    ) -> Result<Value> {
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
        let payload = json!({"home":route.server,"request":receipt,"action":if instruction.is_some(){"submit"}else{"status"},"text":instruction});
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
        let reply: Value = serde_json::from_slice(&output.ok_or(Error::Unconfirmed)?.stdout)
            .map_err(|_| Error::Unconfirmed)?;
        let mut result = match reply["status"].as_str() {
            Some("ok") => reply["value"].clone(),
            _ if reply["code"] == "MEMBER_REVOKED" => json!({"active":false,"phase":"revoked"}),
            _ => return Err(Error::Unconfirmed),
        };
        let (_guard, mut book) = self.book(home)?;
        if book.pending.get(receipt).map(String::as_str) != Some(id) {
            return Err(Error::Stale);
        }
        result["receipt"] = json!(receipt);
        result["sender"] = json!(peer.sender);
        if !result["active"].as_bool().ok_or(Error::Content)? {
            RESULTS.stage(&self.root, receipt, 1, &result)?;
            book.pending.remove(receipt);
            self.save(home, &book)?;
        }
        Ok(result)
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
    ) -> Result<Value> {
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
            if let Some(result) = RESULTS.load::<Value>(&self.root, &receipt, 1)? {
                return Ok(result);
            }
            if book.pending.contains_key(&receipt) {
                return Ok(json!({"receipt":receipt,"active":true}));
            }
            if cancel() {
                return Err(Error::Stale);
            }
            book.pending.insert(receipt.clone(), link.into());
            self.save(&target.home, &book)?;
        }
        match self.exchange(&target.home, link, &receipt, Some(text), cancel) {
            Ok(value) => Ok(value),
            Err(_) => Ok(json!({"receipt":receipt,"phase":"unconfirmed","active":true})),
        }
    }
    fn status(&self, target: &Target, receipt: &str) -> Result<Value> {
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
            return Ok(json!({"receipt":receipt,"active":true}));
        }
        RESULTS
            .load::<Value>(&self.root, receipt, 1)?
            .filter(|v| v["sender"] == target.assistant)
            .ok_or(Error::Missing)
    }
}
