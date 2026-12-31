//! Only the authenticated local desktop may expose a two-minute invitation.
//! The phone stores its own random key before enrolling. Inspecting that same
//! key recovers a dropped reply without issuing or replacing an authorization.
mod guests;
mod jobs;
mod relay;
mod wire;
use super::settings::Settings;
use super::*;
use crate::vault::Vault;
use dalapp_resident::desktop_link::{self as protocol, hex};
use std::{
    net::{IpAddr, Ipv4Addr},
    sync::Arc,
};
use web::{digest, matrix};

const STORE: Vault = Vault {
    directory: "paired",
    limit: 64 << 10,
};
const VALID: Duration = Duration::from_secs(120);
#[derive(Serialize, Deserialize, Clone)]
struct Identity {
    cert: Vec<u8>,
    key: Vec<u8>,
    port: u16,
}
#[derive(Serialize, Deserialize, Clone)]
struct Record {
    identity: Identity,
    home: String,
    phone: String,
    verifier: String,
    generation: String,
    binding: Option<Value>,
    relay: Option<relay::Route>,
    #[serde(default)]
    visitors: std::collections::BTreeMap<String, guests::Visitor>,
}
struct Invitation {
    code: String,
    expires: Instant,
}
#[derive(Default)]
struct State {
    loaded: bool,
    record: Option<Record>,
    open: Option<Arc<wire::Socket>>,
    invite: Option<Invitation>,
    offer: Option<guests::Offer>,
}
pub(super) struct Link {
    pub(super) jobs: Arc<jobs::Jobs>,
    pub(super) settings: Settings,
    state: Mutex<State>,
}

impl Link {
    pub(super) fn new(root: &Path, commands: crate::commands::Commands) -> Self {
        Self {
            jobs: Arc::new(jobs::Jobs::new(root)),
            settings: Settings {
                root: root.into(),
                commands,
            },
            state: Mutex::default(),
        }
    }
    pub(super) fn listen(&self, host: &Resident, grant: &Grant) {
        std::thread::scope(|scope| {
            scope.spawn(|| relay::maintain(self, host));
            scope.spawn(|| self.jobs.maintain(host));
            wire::listen(self, host, grant)
        })
    }
    fn state(&self, home: &str) -> Result<std::sync::MutexGuard<'_, State>> {
        let mut s = self.state.lock().map_err(|_| Error::Poisoned)?;
        if !s.loaded {
            let record: Option<Record> = STORE.load(&self.settings.root, home, 1)?;
            if record.is_none() {
                relay::clear(&self.settings.root)?;
            }
            if record.as_ref().is_some_and(|r| r.home != home) {
                return Err(Error::Denied);
            }
            s.record = record;
            s.loaded = true;
        }
        if s.invite
            .as_ref()
            .is_some_and(|i| i.expires <= Instant::now())
        {
            s.invite = None;
            if s.record.is_none() {
                s.open = None
            }
        }
        Ok(s)
    }
    fn save(&self, state: &mut State, record: Record) -> Result<()> {
        STORE.stage(&self.settings.root, &record.home, 1, &record)?;
        state.record = Some(record);
        Ok(())
    }
    fn revoke(&self, state: &mut State) -> Result<()> {
        STORE.retain(&self.settings.root, std::iter::empty())?;
        state.record = None;
        state.open = None;
        state.invite = None;
        state.offer = None;
        relay::clear(&self.settings.root)?;
        Ok(())
    }
    pub(super) fn local(&self, host: &Resident, req: &Value) -> Result<Value> {
        let home = host.identity();
        let mut s = self.state(home)?;
        match field(req, "op")? {
            // A temporary bind failure must never prevent local revocation.
            // The listener owns retries; status only reports its readiness.
            "pair_status" => {}
            "pair_code" if s.record.is_none() => {
                let mut addresses: Vec<Ipv4Addr> = if_addrs::get_if_addrs()?
                    .into_iter()
                    .filter_map(|item| match item.ip() {
                        IpAddr::V4(v) if v.is_private() => Some(v),
                        _ => None,
                    })
                    .collect();
                addresses.sort_unstable();
                addresses.dedup();
                addresses.truncate(protocol::ADDRESSES);
                if addresses.is_empty() {
                    return Err(Error::Missing);
                }
                if s.open.is_none() {
                    s.open = Some(Arc::new(wire::Socket::fresh()?))
                }
                let identity = &s.open.as_ref().ok_or(Error::Missing)?.identity;
                let code = random()?;
                let address = protocol::Address {
                    home: home.into(),
                    port: identity.port,
                    pin: digest(&identity.cert),
                    addresses,
                };
                let body = json!({"address":address,"code":code});
                let qr = matrix(&format!("{}{body}", protocol::QR))?;
                s.invite = Some(Invitation {
                    code: code.clone(),
                    expires: Instant::now() + VALID,
                });
                return Ok(json!({"qr":qr,"check":&code[..8],"seconds":VALID.as_secs()}));
            }
            "pair_cancel" => {
                if s.invite
                    .as_ref()
                    .is_some_and(|i| req["check"] == &i.code[..8])
                {
                    s.invite = None;
                    s.open = None;
                }
            }
            "unpair"
                if s.record
                    .as_ref()
                    .is_some_and(|r| req["generation"] == r.generation) =>
            {
                self.revoke(&mut s)?;
            }
            _ => return Err(Error::Stale),
        }
        Ok(match &s.record {
            Some(r) => {
                json!({"paired":true,"phone":r.phone,"generation":r.generation,"listening":s.open.is_some()})
            }
            None => json!({"paired":false,"pending":s.invite.is_some()}),
        })
    }
}

fn ok(value: Value) -> Value {
    json!({"status":"ok","value":value})
}
fn fail(code: &str) -> Value {
    json!({"status":"error","code":code})
}
fn fault(code: Code) -> Value {
    json!({"status":"error","code":code})
}
fn view(record: &Record) -> Value {
    json!({"home":record.home,"active":true,"authorized":true,"generation":record.generation,"windows":true,
           "relay":record.relay.as_ref().map(relay::Route::view)})
}

impl Link {
    fn dispatch(
        &self,
        host: &Resident,
        grant: &Grant,
        socket: &Arc<wire::Socket>,
        req: Value,
        relayed: bool,
    ) -> Result<Value> {
        let home = host.identity();
        let mut s = self.state(home)?;
        let method = field(&req, "method")?;
        let phone = field(&req, "phone")?;
        let secret = field(&req, "secret")?;
        if req["home"] != home
            || !hex(phone, 32)
            || phone == home
            || !hex(secret, 64)
            || host.stopping().load(std::sync::atomic::Ordering::Acquire)
            || s.open.as_ref().is_none_or(|v| !Arc::ptr_eq(socket, v))
        {
            return Ok(fail("AUTH"));
        }
        let verifier = digest(secret.as_bytes());
        if matches!(method, "visit" | "join") {
            if relayed {
                return Ok(fail("AUTH"));
            }
            return self.visit(host, s, &req, phone, verifier);
        }
        if relayed {
            if matches!(method, "relay_key" | "relay_set" | "relay_off" | "pair") {
                return Ok(fail("RELAYED"));
            }
            if s.record.as_ref().and_then(|r| r.relay.as_ref()).is_none() {
                return Ok(fail("AUTH"));
            }
        }
        if method == "pair" {
            if s.record.is_some()
                || s.invite
                    .as_ref()
                    .is_none_or(|i| req["data"]["code"] != i.code)
            {
                return Ok(fail("EXPIRED"));
            }
            let record = Record {
                identity: socket.identity.clone(),
                home: home.into(),
                phone: phone.into(),
                verifier: verifier.clone(),
                generation: random()?,
                binding: None,
                relay: None,
                visitors: Default::default(),
            };
            self.save(&mut s, record)?;
            s.invite = None;
        }
        let Some(record) = s
            .record
            .as_ref()
            .filter(|r| r.phone == phone && r.verifier == verifier)
        else {
            return Ok(fail("AUTH"));
        };
        let generation = record.generation.clone();
        let data = &req["data"];
        let mut reply = match method {
            "pair" | "inspect" => {
                let mut details = view(record);
                details["relayed"] = json!(relayed);
                ok(details)
            }
            _ if req["generation"] != generation => fail("CHANGED"),
            "job_links" | "job_key" | "job_remove" | "job_add" => {
                ok(self.jobs.manage(home, method, data)?)
            }
            "relay_key" if record.relay.is_none() => {
                ok(json!({"key":relay::public_key(&self.settings.root)?}))
            }
            "relay_set" if record.relay.is_none() => {
                let mut next = record.clone();
                next.relay = Some(relay::Route::parse(data)?);
                self.save(&mut s, next)?;
                ok(Value::Null)
            }
            "relay_off" => {
                let mut next = record.clone();
                next.relay = None;
                self.save(&mut s, next)?;
                relay::clear(&self.settings.root)?;
                ok(Value::Null)
            }
            "revoke" => {
                self.revoke(&mut s)?;
                return Ok(ok(Value::Null));
            }
            "request" => {
                let intent: Intent =
                    serde_json::from_value(data.clone()).map_err(|_| Error::Invalid)?;
                intent.phone_read().ok_or(Error::Denied)?;
                // Send may wait on this assistant's compaction. Never hold
                // the pairing lock across that wait.
                drop(s);
                match host.accept(Envelope {
                    home: Some(home.into()),
                    protocol: PROTOCOL,
                    intent,
                }) {
                    Response::Ok(v) => ok(v),
                    Response::Error(code) => fault(code),
                }
            }
            "review"
                if matches!(
                    field(data, "op")?,
                    "approvals" | "decide" | "review_bytes" | "stop" | "stop_group"
                ) =>
            {
                drop(s);
                ok(self.settings.use_case(host, grant, data)?)
            }
            "binding" => ok(self.binding(host, &mut s, data)?),
            "configure-service" | "remove-service" | "configure-resource" | "remove-resource" => {
                ok(self.settings.apply(host, method, data.clone())?)
            }
            _ => fail("AUTH"),
        };
        reply["generation"] = json!(generation);
        Ok(reply)
    }

    fn binding(&self, host: &Resident, state: &mut State, data: &Value) -> Result<Value> {
        let mut record = state.record.clone().ok_or(Error::Denied)?;
        let id = field(data, "id")?;
        if !hex(id, 32) {
            return Err(Error::Invalid);
        }
        if let Some(receipt) = &record.binding
            && receipt["id"] == id
        {
            return Ok(receipt.clone());
        }
        if data.get("method").is_none() {
            return Ok(Value::Null);
        }
        let mut receipt = json!({"id":id});
        record.binding = Some(receipt.clone());
        self.save(state, record.clone())?;
        match self
            .settings
            .apply(host, field(data, "method")?, data["input"].clone())
        {
            Ok(v) => receipt["result"] = v,
            Err(Error::Storage | Error::Io(_) | Error::Unconfirmed) => {
                return Err(Error::Unconfirmed);
            }
            Err(e) => receipt["error"] = json!(crate::error_code(e)),
        }
        record.binding = Some(receipt.clone());
        self.save(state, record)?;
        Ok(receipt)
    }
}
