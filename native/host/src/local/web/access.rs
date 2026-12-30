use super::*;

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Rights {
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
pub(super) struct Grant {
    pub id: String,
    pub label: String,
    pub expires: u64,
    pub rights: Rights,
}
#[derive(Default, Serialize, Deserialize)]
pub(super) struct Access {
    pub origin: String,
    home: String,
    generation: String,
    pub sessions: BTreeMap<String, Grant>,
}
pub(super) struct Pending {
    verifier: String,
    origin: String,
    generation: String,
    expires: Instant,
    label: String,
}
fn read(root: &Root, name: &str) -> Result<Vec<u8>> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(root.child(name))?;
    require_private_file(&file)?;
    let mut bytes = Vec::new();
    file.take(1 << 20).read_to_end(&mut bytes)?;
    Ok(bytes)
}
const STORE: &str = "web-access.json";
fn generation(root: &Root, home: &str) -> Result<String> {
    let record: Value =
        serde_json::from_slice(&read(root, "../phone.json")?).map_err(|_| Error::Storage)?;
    if record["home"] != home {
        return Err(Error::Denied);
    }
    Ok(field(&record, "generation")?.into())
}

impl Portal {
    pub(super) fn load(&self, home: &str) -> Result<Access> {
        let dir = Root::open(&self.root)?;
        let bytes = match read(&dir, STORE) {
            Ok(raw) => raw,
            Err(Error::Io(e)) if e.kind() == io::ErrorKind::NotFound => {
                return Ok(Access::default());
            }
            Err(e) => return Err(e),
        };
        let mut state: Access = serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
        if state.home != home || generation(&dir, home)? != state.generation {
            return Err(Error::Denied);
        }
        let time = now()?;
        state.sessions.retain(|_, s| s.expires > time);
        Ok(state)
    }

    pub(super) fn store(&self, state: &Access) -> Result<()> {
        let dir = Root::open(&self.root)?;
        if generation(&dir, &state.home)? != state.generation {
            return Err(Error::Denied);
        }
        if state.origin.is_empty() {
            fs::remove_file(dir.child(STORE))?;
        } else {
            let data = serde_json::to_vec(state).map_err(|_| Error::Storage)?;
            if data.len() > 1 << 20 {
                return Err(Error::Budget);
            }
            let part = dir.child("web-access.new");
            let mut file = OpenOptions::new()
                .mode(0o600)
                .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
                .write(true)
                .create(true)
                .open(&part)?;
            require_private_file(&file)?;
            file.set_len(0)?;
            file.write_all(&data)?;
            file.sync_all()?;
            fs::rename(part, dir.child(STORE))?;
        }
        dir.sync()?;
        Ok(())
    }

    pub(super) fn edit(&self, resident: &Resident, bytes: &[u8]) -> Result<Value> {
        let req: Value = serde_json::from_slice(bytes).map_err(|_| Error::Invalid)?;
        let home = resident.identity();
        let edit = &req["edit"];
        let mut pending = self.pending.lock().map_err(|_| Error::Poisoned)?;
        let current = generation(&Root::open(&self.root)?, home)?;
        if req["home"] != home || req["generation"] != current {
            return Err(Error::Denied);
        }
        let mut state = self.load(home)?;
        let op = field(edit, "op")?;
        if op != "list" && edit["origin"] != state.origin {
            return Err(Error::Stale);
        }
        match op {
            "list" => {}
            "enable" => {
                if !self.online.load(Ordering::Acquire) {
                    return Err(Error::Busy);
                }
                let next = field(edit, "url")?.trim().trim_end_matches('/');
                let parsed = url::Url::parse(next).map_err(|_| Error::Invalid)?;
                if parsed.scheme() != "https"
                    || parsed.origin().ascii_serialization() != next
                    || next.len() > 255
                    || !state.origin.is_empty()
                {
                    return Err(Error::Invalid);
                }
                state = Access {
                    origin: next.into(),
                    home: home.into(),
                    generation: current,
                    sessions: BTreeMap::new(),
                };
                self.store(&state)?;
            }
            "disable" => {
                state.origin.clear();
                state.sessions.clear();
                self.store(&state)?;
                pending.clear();
            }
            "revoke" => {
                let id = field(edit, "id")?;
                state.sessions.retain(|_, s| s.id != id);
                self.store(&state)?;
            }
            "scan" | "approve" | "reject" => {
                let id = field(edit, "code")?
                    .strip_prefix(&format!("dalapp:web:1:{home}:"))
                    .ok_or(Error::Denied)?;
                let entry = pending
                    .get(id)
                    .filter(|p| {
                        p.expires > Instant::now()
                            && p.generation == current
                            && p.origin == state.origin
                    })
                    .ok_or(Error::Stale)?;
                if op == "scan" {
                    return Ok(json!({"check":&id[..8],"label":entry.label}));
                }
                if op == "approve" {
                    let rights: Rights = serde_json::from_value(edit["rights"].clone())
                        .map_err(|_| Error::Invalid)?;
                    if rights.assistants.is_empty()
                        || rights.write && !rights.files
                        || rights.assistants.len() > 128
                        || state.sessions.len() >= 64
                    {
                        return Err(Error::Invalid);
                    }
                    for assistant in &rights.assistants {
                        let target = Target {
                            home: home.into(),
                            assistant: assistant.clone(),
                        };
                        if !matches!(
                            resident.accept(Envelope {
                                protocol: PROTOCOL,
                                home: Some(home.into()),
                                intent: Intent::Profile { target }
                            }),
                            Response::Ok(_)
                        ) {
                            return Err(Error::Stale);
                        }
                    }
                    state.sessions.insert(
                        entry.verifier.clone(),
                        Grant {
                            id: random()?,
                            label: entry.label.clone(),
                            rights,
                            expires: now()? + 30 * 86400,
                        },
                    );
                    self.store(&state)?;
                }
                pending.remove(id);
            }
            _ => return Err(Error::Invalid),
        }
        let sessions = state.sessions.values().collect::<Vec<_>>();
        Ok(
            json!({"origin":state.origin,"sessions":sessions,"online":self.online.load(Ordering::Acquire),
            "socket":self.root.join("web.sock")}),
        )
    }

    pub(super) fn start(
        &self,
        home: &str,
        state: &Access,
        label: &str,
        previous: &str,
    ) -> Result<(String, Value)> {
        let mut pending = self.pending.lock().map_err(|_| Error::Poisoned)?;
        let fresh = self.load(home)?;
        if fresh.origin != state.origin
            || fresh.generation != state.generation
            || fresh.sessions.contains_key(previous)
        {
            return Err(Error::Stale);
        }
        pending.retain(|_, p| p.expires > Instant::now() && p.verifier != previous);
        if pending.len() >= 128 {
            return Err(Error::Busy);
        }
        let id = random()?;
        let secret = random()?;
        let qr = qrcodegen::QrCode::encode_text(
            &format!("dalapp:web:1:{home}:{id}"),
            qrcodegen::QrCodeEcc::Medium,
        )
        .map_err(|_| Error::Budget)?;
        let rows: Vec<String> = (0..qr.size())
            .map(|y| {
                (0..qr.size())
                    .map(|x| if qr.get_module(x, y) { '1' } else { '0' })
                    .collect()
            })
            .collect();
        pending.insert(
            id.clone(),
            Pending {
                verifier: digest(secret.as_bytes()),
                origin: state.origin.clone(),
                generation: state.generation.clone(),
                label: label
                    .chars()
                    .filter(|c| c.is_ascii_graphic() || *c == ' ')
                    .take(160)
                    .collect(),
                expires: Instant::now() + Duration::from_secs(120),
            },
        );
        Ok((secret, json!({"qr":rows,"check":&id[..8]})))
    }

    pub(super) fn waiting(&self, verifier: &str) -> Result<bool> {
        Ok(self
            .pending
            .lock()
            .map_err(|_| Error::Poisoned)?
            .values()
            .any(|p| p.verifier == verifier && p.expires > Instant::now()))
    }
    pub(super) fn logout(&self, home: &str, verifier: &str) -> Result<()> {
        let mut pending = self.pending.lock().map_err(|_| Error::Poisoned)?;
        pending.retain(|_, p| p.verifier != verifier);
        let mut state = self.load(home)?;
        if state.sessions.remove(verifier).is_some() {
            self.store(&state)?;
        }
        Ok(())
    }
}
