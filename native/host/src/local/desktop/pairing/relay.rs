//! Authenticated management on the LAN only. The SSH account used here
//! can listen on one loopback port; no phone or VPS login secret is sent.
use super::*;
use crate::process::{self, Outcome};
use std::{env, fs, process::Command, sync::atomic::Ordering, thread};

#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub(super) struct Route {
    listen: u16,
    #[serde(flatten)]
    endpoint: Endpoint,
}
#[derive(Clone, Serialize, Deserialize, PartialEq, Eq)]
pub(super) struct Endpoint {
    pub(super) host: String,
    pub(super) user: String,
    pub(super) port: u16,
    pub(super) server: String,
    pub(super) key: String,
}

pub(super) fn command(root: &Path, exe: &str) -> Result<Command> {
    let win = PathBuf::from(env::var_os("SystemRoot").ok_or(Error::Missing)?);
    let mut cmd = Command::new(win.join("System32/OpenSSH").join(exe));
    cmd.current_dir(root).env("SystemRoot", win);
    Ok(cmd)
}

const KEY: &str = "relay.key";
const HOSTS: &str = "relay.host";
pub(super) fn clear(root: &Path) -> Result<()> {
    for file in [KEY, "relay.key.pub", HOSTS] {
        let path = root.join(file);
        if path.try_exists()? {
            fs::remove_file(path)?;
        }
    }
    Ok(())
}

pub(super) fn public_key(root: &Path) -> Result<String> {
    if !root.join(KEY).try_exists()? {
        clear(root)?;
        let mut cmd = command(root, "ssh-keygen.exe")?;
        cmd.args(["-q", "-t", "ed25519", "-N", "", "-C", "dalapp", "-f", KEY]);
        if !matches!(process::run(&mut cmd,Duration::from_secs(12),Duration::from_secs(2),&||false)?,
            Outcome::Exited(status) if status.success())
        {
            return Err(Error::Storage);
        }
    }
    let key = fs::read_to_string(root.join("relay.key.pub"))?;
    let mut parts = key.split_whitespace();
    if parts.next() != Some("ssh-ed25519") {
        return Err(Error::Content);
    }
    Ok(parts.next().ok_or(Error::Content)?.into())
}

impl Endpoint {
    pub(super) fn parse(data: &Value) -> Result<Self> {
        let v: Self = serde_json::from_value(data.clone()).map_err(|_| Error::Invalid)?;
        let simple = |s: &str, extra: &str| {
            !s.is_empty()
                && s.len() <= 255
                && !s.starts_with('-')
                && s.chars()
                    .all(|c| c.is_ascii_alphanumeric() || extra.contains(c))
        };
        let Some((algorithm, body)) = v.key.split_once(' ') else {
            return Err(Error::Invalid);
        };
        if !hex(&v.server, 32)
            || v.port == 0
            || !simple(&v.host, ".:-")
            || !simple(&v.user, "._-")
            || !matches!(
                algorithm,
                "ssh-ed25519"
                    | "ssh-rsa"
                    | "ecdsa-sha2-nistp256"
                    | "ecdsa-sha2-nistp384"
                    | "ecdsa-sha2-nistp521"
            )
            || body.is_empty()
            || body.len() > 4096
            || !body
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || b"+/=".contains(&c))
        {
            return Err(Error::Denied);
        }
        Ok(v)
    }
}

impl Route {
    pub(super) fn parse(data: &Value) -> Result<Self> {
        let listen = data["listen"]
            .as_u64()
            .filter(|n| (49152..=65535).contains(n))
            .ok_or(Error::Denied)?;
        Ok(Self {
            listen: listen as u16,
            endpoint: Endpoint::parse(data)?,
        })
    }
    pub(super) fn view(&self) -> Value {
        json!({"server":self.endpoint.server,"port":self.listen})
    }
    fn publish(&self, root: &Path, local: u16, cancel: &dyn Fn() -> bool) -> Result<()> {
        fs::write(root.join(HOSTS), format!("dalapp {}\n", self.endpoint.key))?;
        let mut cmd = command(root, "ssh.exe")?;
        cmd.args([
            "-F",
            "none",
            "-N",
            "-T",
            "-oBatchMode=yes",
            "-oIdentitiesOnly=yes",
            "-oIdentityAgent=none",
            "-oExitOnForwardFailure=yes",
            "-oStrictHostKeyChecking=yes",
            "-oGlobalKnownHostsFile=none",
            "-oUserKnownHostsFile=relay.host",
            "-oHostKeyAlias=dalapp",
            "-oUpdateHostKeys=no",
            "-oServerAliveInterval=15",
            "-oServerAliveCountMax=3",
            "-oConnectTimeout=12",
            "-i",
            KEY,
            "-p",
            &self.endpoint.port.to_string(),
            "-l",
            &self.endpoint.user,
            "-R",
            &format!("127.0.0.1:{}:127.0.0.1:{local}", self.listen),
            &self.endpoint.host,
        ]);
        match process::run(
            &mut cmd,
            Duration::from_secs(86400),
            Duration::from_secs(2),
            cancel,
        )? {
            Outcome::Stopped => Ok(()),
            Outcome::Unknown => Err(Error::Unconfirmed),
            Outcome::Exited(_) => Err(Error::Missing),
        }
    }
}

pub(super) fn maintain(link: &Link, host: &Resident) {
    let stopping = || host.stopping().load(Ordering::Acquire);
    while !stopping() {
        let active = link.state(host.identity()).ok().and_then(|state| {
            let record = state.record.as_ref()?;
            Some((
                record.generation.clone(),
                record.relay.clone()?,
                record.identity.port,
            ))
        });
        let Some((generation, route, port)) = active else {
            thread::sleep(Duration::from_millis(400));
            continue;
        };
        let stale = || {
            stopping()
                || !link.state(host.identity()).is_ok_and(|s| {
                    s.record.as_ref().is_some_and(|r| {
                        r.generation == generation && r.relay.as_ref() == Some(&route)
                    })
                })
        };
        let result = route.publish(&link.settings.root, port, &stale);
        // Do not launch a second tunnel on an uncertain termination.
        if matches!(result, Err(Error::Unconfirmed)) {
            break;
        }
        for _ in 0..20 {
            if stale() {
                break;
            }
            thread::sleep(Duration::from_millis(250));
        }
    }
}
