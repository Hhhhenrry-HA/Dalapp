//! Owner-only Android device settings. MCP requires a fresh test; a shell
//! requires an explicit account grant. Secrets stay out of tool definitions.
pub(super) mod dsh;
mod files;
mod pc;
mod peers;
mod phone_link;
mod ssh;
mod terminal;
pub(super) mod upgrade37;
mod vps;
use crate::{
    Bridge,
    assembly::{load_bytes, stage},
    fingerprint,
    network::Network,
};
use dalapp_kernel::{
    Error, Result, Target,
    resources::{
        Control, Item, Kind, McpCost, McpTool, Outcome, Request, ResourceHost, Resources,
        ServiceEdit,
    },
};
use dalapp_resident::{Code, Mcp, McpExchange, mcp_sources};
use jni::{JNIEnv, objects::JObject};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use ssh::Pipe;
use std::{
    cell::RefCell,
    collections::BTreeMap,
    io::Cursor,
    sync::{Arc, Mutex, RwLock},
};

const LABEL: &str = "phone_ssh_mcp";
const SHELL: &str = "ssh_exec_";

pub(super) fn managed(item: &Item) -> bool {
    item.kind == Kind::Mcp
        && (item.body == LABEL
            || item
                .body
                .strip_prefix(LABEL)
                .is_some_and(|v| v.starts_with("_r")))
}

fn revision<'a>(item: &'a Item, grants: &'a [Target]) -> ServiceEdit<'a> {
    ServiceEdit {
        previous: Some((&item.id, item.revision)),
        kind: Kind::Mcp,
        private: None,
        name: &item.name,
        body: LABEL,
        grants,
    }
}

pub(super) fn reset_grants(resources: &Resources<'_>, items: &[Item]) -> Result<()> {
    let mut edits = Vec::new();
    for item in items.iter().filter(|it| managed(it)) {
        if !resources.service_grants(&item.id)?.is_empty() {
            edits.push(revision(item, &[]));
        }
    }
    if !edits.is_empty() {
        resources.configure_services(&edits, |_| Ok(()))?;
    }
    Ok(())
}

// The profile key identifies a saved login even when several keys share the
// same endpoint. The number only disambiguates its human-readable scope.
// Keep the first scope unchanged so 39 grants, terminals and routes still bind.
#[derive(Clone, Serialize, Deserialize)]
struct Profile {
    key: String,
    number: u32,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    handover: Option<upgrade37::Roster>,
}

#[derive(Clone, Serialize, Deserialize)]
struct Account {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    profile: Option<Profile>,
    #[serde(default)]
    name: String,
    host: String,
    port: u16,
    user: String,
    #[serde(default, skip_serializing_if = "String::is_empty")]
    root: String,
    pin: String,
    password: String,
    key: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    management: Option<vps::Grant>,
}

impl Account {
    fn new(name: &str, host: &str, port: u16, user: &str) -> Result<Self> {
        let raw = host.trim().trim_matches(['[', ']']);
        let host = if let Ok(ip) = raw.parse::<std::net::Ipv6Addr>() {
            format!("[{ip}]")
        } else {
            if raw.is_empty()
                || raw.len() > 253
                || !raw
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b))
            {
                return Err(Error::Invalid);
            }
            url::Host::parse(raw)
                .map_err(|_| Error::Invalid)?
                .to_string()
        };
        let user = user.trim();

        if port == 0
            || user.is_empty()
            || user.len() > 128
            || user
                .chars()
                .any(|c| c.is_control() || c.is_whitespace() || c == '@')
        {
            return Err(Error::Invalid);
        }
        Ok(Self {
            profile: None,
            name: name.trim().to_owned(),
            host,
            port,
            user: user.to_owned(),
            root: String::new(),
            pin: String::new(),
            key: String::new(),
            password: String::new(),
            management: None,
        })
    }
    fn url(&self) -> String {
        format!("ssh://{}:{}", self.host, self.port)
    }
    fn login_id(&self) -> String {
        format!("{}@{}:{}", self.user, self.host, self.port)
    }
    fn id(&self) -> String {
        let mut id = self.login_id();
        if let Some(profile) = &self.profile
            && profile.number > 1
        {
            id.push_str(&format!(" #{}", profile.number));
        }
        if !self.root.is_empty() {
            id.push_str(" · ");
            id.push_str(&self.root);
        }
        id
    }
    fn profile_key(&self) -> Option<&str> {
        self.profile.as_ref().map(|p| p.key.as_str())
    }
    fn assign_profile(
        &mut self,
        accounts: &Accounts,
        previous: Option<&str>,
        origin: Option<String>,
    ) -> Result<()> {
        self.profile = match previous {
            Some(id) => accounts.get(id).ok_or(Error::Stale)?.profile.clone(),
            None => Some(Profile {
                key: match origin {
                    Some(id) => id,
                    None => peers::id()?,
                },
                number: 1,
                handover: None,
            }),
        };
        let id = self.id();
        if previous != Some(id.as_str()) && accounts.contains_key(&id) {
            let number = accounts
                .values()
                .filter(|a| a.login_id() == self.login_id() && a.root == self.root)
                .filter_map(|a| a.profile.as_ref().map(|p| p.number))
                .fold(1, u32::max)
                .checked_add(1)
                .ok_or(Error::Budget)?;
            match self.profile.as_mut() {
                Some(profile) => profile.number = number,
                None => {
                    self.profile = Some(Profile {
                        key: peers::id()?,
                        number,
                        handover: None,
                    })
                }
            }
        }
        Ok(())
    }
    fn matches_plan(&self, plan: &Value) -> bool {
        plan["account"] == self.id()
            && (plan["profile"].is_null()
                || self
                    .profile_key()
                    .is_some_and(|key| plan["profile"] == fingerprint(key)))
    }
    fn public(&self) -> Value {
        json!({"id":self.id(),"name":self.name,"ready":self.verified(&self.id()),"stored":self.has_secret(),"pin":self.pin,"host":self.host,"port":self.port,"user":self.user})
    }
    fn destination(&self) -> Value {
        let mut row = self.public();
        row["server"] = json!(self.management.as_ref().map(|grant| &grant.home));
        if let Some(roster) = self.profile.as_ref().and_then(|p| p.handover.as_ref()) {
            row["handover"] = json!(roster.people);
        }
        row
    }
    fn has_secret(&self) -> bool {
        !self.key.is_empty() || !self.password.is_empty()
    }
    fn verified(&self, id: &str) -> bool {
        id == self.id() && self.has_secret() && self.valid_pin()
    }
    fn valid_pin(&self) -> bool {
        use base64::{Engine as _, engine::general_purpose::STANDARD_NO_PAD};
        self.pin.strip_prefix("SHA256:").is_some_and(|pin| {
            STANDARD_NO_PAD
                .decode(pin)
                .is_ok_and(|digest| digest.len() == 32)
        })
    }
    fn shell_key(&self, home: &str) -> String {
        let hash = fingerprint(&format!("{home}\0{}\0{}", self.id(), self.pin));
        format!("{SHELL}{hash}")
    }
    fn matches_shell(&self, home: &str, item: &Item) -> bool {
        if item.kind != Kind::Command || item.owner.is_some() || item.name != self.id() {
            return false;
        }
        let key = self.shell_key(home);
        match item.revision {
            1 => item.body == key,
            n if n > 1 => item.body == format!("{key}_r{n}"),
            _ => false,
        }
    }
}

#[derive(Clone)]
struct Active {
    revision: i64,
    account: Account,
    plan: Value,
    tools: Vec<McpTool>,
    cost: McpCost,
}
#[derive(Default)]
struct Editor {
    invite: Option<peers::Invite>,
    nonce: u64,
    shell_epoch: u64,
    probe: Option<Account>,
    editing: Option<String>,
    plan: Option<Value>,
    document: Option<files::Opened>,
}

#[derive(Clone)]
pub(super) struct Devices(Arc<State>);
struct State {
    phones: phone_link::Links,
    network: Arc<Network>,
    editor: Mutex<Editor>,
    // Never hold this lock across a network call. Offline posting must not
    // wait behind a slow SSH connection.
    letters: Mutex<()>,
    terminal: Mutex<Option<terminal::Terminal>>,
    active: RwLock<BTreeMap<String, Arc<Active>>>,
    shells: RwLock<BTreeMap<String, (Item, Account)>>,
    log: Mutex<BTreeMap<String, Vec<Value>>>,
    notifications: Mutex<BTreeMap<String, dsh::Watch>>,
}
impl Devices {
    pub(super) fn new(network: Arc<Network>) -> Self {
        Self(Arc::new(State {
            phones: phone_link::Links::default(),
            network,
            editor: Mutex::default(),
            letters: Mutex::default(),
            terminal: Mutex::default(),
            active: RwLock::default(),
            shells: RwLock::default(),
            log: Mutex::default(),
            notifications: Mutex::default(),
        }))
    }
    fn lookup(&self, item: &Item) -> Option<Arc<Active>> {
        self.0
            .active
            .read()
            .ok()?
            .get(&item.id)
            .filter(|a| managed(item) && item.revision == a.revision)
            .cloned()
    }
    fn with_shell<T>(&self, item: &Item, read: impl FnOnce(&Account) -> T) -> Option<T> {
        if item.kind != Kind::Command {
            return None;
        }
        let bindings = self.0.shells.read().ok()?;
        let (bound, account) = bindings.get(&item.id)?;
        (item == bound).then(|| read(account))
    }
    fn has_shell(&self, item: &Item) -> bool {
        self.with_shell(item, |_| ()).is_some()
    }
    fn shell_account(&self, item: &Item) -> Option<Account> {
        self.with_shell(item, Account::clone)
    }
    fn bind_shell(&self, item: Item, account: &Account) -> Result<()> {
        self.0
            .shells
            .write()
            .map_err(|_| Error::Poisoned)?
            .insert(item.id.clone(), (item, account.clone()));
        Ok(())
    }
    fn resume_shells(
        &self,
        home: &str,
        res: &Resources<'_>,
        items: &[Item],
        accounts: &Accounts,
    ) -> Result<()> {
        for item in items.iter().filter(|item| item.kind == Kind::Command) {
            if !self.has_shell(item)
                && let Some(account) = shell_login(home, accounts, item)
                && !res.service_grants(&item.id)?.is_empty()
            {
                self.bind_shell(item.clone(), account)?;
            }
        }
        Ok(())
    }
    pub(super) fn restore_shells(
        &self,
        env: &mut JNIEnv,
        vault: &JObject,
        home: &str,
        res: &Resources<'_>,
        items: &[Item],
    ) -> Result<()> {
        if !items
            .iter()
            .any(|item| item.kind == Kind::Command && item.body.starts_with(SHELL))
        {
            return Ok(());
        }
        // If the vault is unavailable, withhold shell access without blocking
        // chat. Device settings retry this read and report a persistent error.
        match load_accounts(env, vault, &accounts_key(home)) {
            Ok(accounts) => self.resume_shells(home, res, items, &accounts),
            Err(Error::Storage) => Ok(()),
            Err(error) => Err(error),
        }
    }
    fn remove_shell(&self, res: &Resources<'_>, item: &Item) -> Result<()> {
        res.delete(&item.id, item.revision)?;
        self.0
            .shells
            .write()
            .map_err(|_| Error::Poisoned)?
            .remove(&item.id);
        Ok(())
    }
}

type Session = Box<dyn FnMut(&[u8], &dyn Fn() -> bool) -> Result<McpExchange<Cursor<Vec<u8>>>>>;
fn client(pipe: Pipe) -> Mcp<impl Fn(&str) -> Result<Session>> {
    let one = RefCell::new(Some(pipe));
    Mcp::stdio(move |_: &str| -> Result<Session> {
        let mut pipe = one.take().ok_or(Error::Stale)?;
        Ok(Box::new(move |body, cancel| pipe.exchange(body, cancel)))
    })
}
impl ResourceHost for Devices {
    fn available(&self, item: &Item) -> bool {
        self.has_shell(item) || self.lookup(item).is_some()
    }
    fn shell(&self, item: &Item) -> Option<&dyn dalapp_kernel::resources::RemoteShell> {
        self.has_shell(item).then_some(self)
    }
    fn known_mcp(&self, item: &Item) -> Result<Option<McpCost>> {
        Ok(self.lookup(item).map(|active| active.cost))
    }
    fn mcp_destination(&self, item: &Item) -> Option<Value> {
        let current = self.lookup(item)?;
        let plan = &current.plan;
        Some(
            json!({"account":current.account.id(),"package":plan["package"],"version":plan["version"],"entry":plan["entry"]}),
        )
    }
    fn discover(&self, item: &Item, cancel: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        if cancel() {
            return Err(Error::Stale);
        }
        Ok(self.lookup(item).ok_or(Error::Denied)?.tools.clone())
    }
    fn invoke(
        &self,
        operation: &str,
        item: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Some(active) = self.lookup(item) else {
            return Ok(Outcome::NotSent);
        };
        let Request::Mcp { remote, .. } = &request else {
            return Ok(Outcome::NotSent);
        };
        let Some(tool) = active.tools.iter().find(|tool| tool.name == *remote) else {
            return Ok(Outcome::NotSent);
        };
        let cancel = || control.cancelled() || !self.available(item);
        let result = match Pipe::open(&self.0.network, &active.account, &active.plan, &cancel) {
            Ok((pipe, status)) if status["status"] == "ok" && !cancel() => {
                client(pipe).invoke_checked(operation, item, request, control, Some(tool))
            }
            _ => Ok(Outcome::NotSent),
        };
        let outcome = match &result {
            Ok(Outcome::Data { .. }) => "ok",
            Ok(Outcome::NotSent) => "unsent",
            Ok(_) => "failed",
            Err(_) => "unknown",
        };
        let mut log = self.0.log.lock().unwrap_or_else(|e| e.into_inner());
        let lines = log.entry(item.id.clone()).or_default();
        if lines.len() >= 64 {
            lines.remove(0);
        }
        lines.push(json!({"tool":tool.name,"outcome":outcome}));
        result
    }
}

fn field<'a>(value: &'a Value, key: &str) -> Result<&'a str> {
    value[key].as_str().ok_or(Error::Invalid)
}
fn local<T>(handle: i64, home: &str, apply: impl FnOnce(&Resources<'_>) -> Result<T>) -> Result<T> {
    let slot = crate::slot().map_err(|_| Error::Storage)?;
    slot.resident(handle)
        .map_err(|_| Error::Stale)?
        .tool_settings(home, |res, _| apply(res))
}

type Accounts = BTreeMap<String, Account>;

fn accounts_key(home: &str) -> String {
    format!("ssh:{home}")
}

fn load_accounts(env: &mut JNIEnv, vault: &JObject, key: &str) -> Result<Accounts> {
    match load_bytes(env, vault, key)? {
        None => Ok(Accounts::new()),
        Some(data) => serde_json::from_slice(&data).map_err(|_| Error::Storage),
    }
}

fn shell_login<'a>(home: &str, accounts: &'a Accounts, item: &Item) -> Option<&'a Account> {
    accounts
        .get(&item.name)
        .filter(|account| account.verified(&item.name) && account.matches_shell(home, item))
}

fn local_permission(host: &str) -> Option<Value> {
    let name = host.trim().trim_matches(['[', ']']).trim_end_matches('.');
    (name.parse().is_ok_and(crate::network::dns::lan)
        || name.to_ascii_lowercase().ends_with(".local"))
    .then(|| json!({"status":"permission","host":name}))
}

fn installed_account<'a>(accounts: &'a Accounts, plan: &Value) -> Option<&'a Account> {
    accounts
        .get(plan["account"].as_str()?)
        .filter(|a| plan["pin"] == a.pin && a.matches_plan(plan) && a.verified(&a.id()))
}

fn save(env: &mut JNIEnv, vault: &JObject, key: &str, data: &impl Serialize) -> Result<()> {
    let bytes = serde_json::to_vec(data).map_err(|_| Error::Storage)?;
    if bytes.len() > 1 << 20 {
        return Err(Error::Budget);
    }
    stage(env, vault, key, &bytes)
}

fn installation(env: &mut JNIEnv, vault: &JObject, id: &str) -> Result<Value> {
    let bytes = load_bytes(env, vault, id)?.ok_or(Error::Missing)?;
    let plan: Value = serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
    if plan["id"] != id || plan["op"] != "start" {
        return Err(Error::Storage);
    }
    Ok(plan)
}

pub(super) fn request(
    env: &mut JNIEnv,
    handle: i64,
    home: &str,
    vault: &JObject,
    req: &Value,
) -> Bridge<Value> {
    let devices = {
        let slot = crate::slot()?;
        if slot.resident(handle)?.identity() != home {
            return Err(Code::Denied);
        }
        slot.devices.clone().ok_or(Code::Denied)?
    };
    if req["op"] == "phone_link" {
        return devices
            .0
            .phones
            .command(env, handle, home, vault, req)
            .map_err(Code::from);
    }
    if req["op"] == "terminal" {
        return terminal::exchange(&devices, req).map_err(Code::from);
    }
    if req["op"] == "friends" {
        let _guard = devices.0.letters.lock().map_err(|_| Code::Storage)?;
        let accounts = load_accounts(env, vault, &accounts_key(home)).map_err(Code::from)?;
        return peers::letters::local(env, vault, &accounts, req).map_err(Code::from);
    }
    let mut editor = devices.0.editor.try_lock().map_err(|_| Code::Busy)?;
    #[cfg(any(target_os = "android", target_os = "linux"))]
    if req["op"] == "terminal_open" && req["assistant"].is_string() {
        return terminal::phone(&devices, handle, home, req).map_err(Code::from);
    }
    let key = accounts_key(home);
    let accounts = load_accounts(env, vault, &key).map_err(Code::from)?;
    Settings {
        env,
        handle,
        home,
        vault,
        accounts,
        key,
        devices: &devices,
    }
    .command(&mut editor, req)
    .map_err(Code::from)
}

struct Settings<'a, 'j, 'v> {
    env: &'a mut JNIEnv<'j>,
    handle: i64,
    home: &'a str,
    vault: &'a JObject<'v>,
    accounts: Accounts,
    key: String,
    devices: &'a Devices,
}

impl Settings<'_, '_, '_> {
    fn send(&self, account: &Account, value: &Value) -> Result<Value> {
        Pipe::open(&self.devices.0.network, account, value, &|| false).map(|(_, reply)| reply)
    }
    fn targets(&self, req: &Value) -> Result<Vec<Target>> {
        Ok(serde_json::from_value::<Vec<String>>(req["grant"].clone())
            .map_err(|_| Error::Invalid)?
            .into_iter()
            .map(|assistant| Target {
                home: self.home.to_owned(),
                assistant,
            })
            .collect())
    }
    fn shell_state<'i>(
        &self,
        res: &Resources<'_>,
        items: &'i [Item],
        account: &Account,
        epoch: u64,
    ) -> Result<(Option<&'i Item>, Value)> {
        let current = items
            .iter()
            .find(|item| account.matches_shell(self.home, item));
        let grants = match current {
            Some(item) => res.service_grants(&item.id)?,
            None => vec![],
        };
        Ok((
            current,
            json!({
                "session":self.handle, "epoch":epoch, "scope":account.shell_key(self.home),
                "id":current.map(|item| &item.id),
                "revision":current.map(|item| item.revision), "grant":grants,
            }),
        ))
    }
    fn grant_shell(&self, editor: &mut Editor, req: &Value) -> Result<Value> {
        let id = field(req, "account")?;
        let Some(account) = installed_account(&self.accounts, req).filter(|a| a.verified(id))
        else {
            return Ok(json!({"status":"stale"}));
        };
        let grants = self.targets(req)?;
        local(self.handle, self.home, |res| {
            let items = res.service_items()?;
            let (current, seen) = self.shell_state(res, &items, account, editor.shell_epoch)?;
            if req["seen"] != seen {
                return Ok(json!({"status":"stale"}));
            }
            if grants.is_empty() {
                if let Some(item) = current {
                    self.devices.remove_shell(res, item)?;
                }
            } else {
                let item = res.configure_service(
                    ServiceEdit {
                        previous: current.map(|item| (item.id.as_str(), item.revision)),
                        kind: Kind::Command,
                        private: None,
                        name: id,
                        body: &account.shell_key(self.home),
                        grants: &grants,
                    },
                    |item| Ok(item.clone()),
                )?;
                self.devices.bind_shell(item, account)?;
            }
            editor.shell_epoch += 1;
            Ok(json!({"status":"ok"}))
        })
    }
    fn list(&mut self, editor: &Editor) -> Result<Value> {
        use crate::assembly::ToolStatus;
        let devices = self.devices;
        local(self.handle, self.home, |res| {
            let items = res.service_items()?;
            devices.resume_shells(self.home, res, &items, &self.accounts)?;
            let mut accounts = Vec::with_capacity(self.accounts.len());
            for account in self.accounts.values() {
                let mut row = account.public();
                row["root"] = json!(account.root);
                row["invalid_root"] = json!(files::root(&account.root).is_none());
                row["paired"] = json!(account.management.is_some());
                row["shell"] = self
                    .shell_state(res, &items, account, editor.shell_epoch)?
                    .1;
                accounts.push(row);
            }
            let mut rows = Vec::new();
            for item in items.into_iter().filter(managed) {
                let active = devices.lookup(&item);
                let tools = active
                    .as_ref()
                    .map(|a| a.tools.iter().map(|t| &t.name).collect::<Vec<_>>());
                let plan = match installation(self.env, self.vault, &item.id) {
                    Ok(value) => Some(value),
                    Err(Error::Missing) => None,
                    Err(error) => return Err(error),
                };
                let grants = res.service_grants(&item.id)?;
                let available = plan
                    .as_ref()
                    .and_then(|p| installed_account(&self.accounts, p))
                    .is_some();
                let check = plan.as_ref().is_some_and(|p| !p["integrity"].is_string());
                let running = active.is_some();
                let status = if !available {
                    ToolStatus::DeviceMissing
                } else if !running {
                    ToolStatus::Installed
                } else {
                    ToolStatus::access(&grants)
                };
                let log = devices.0.log.lock().map_err(|_| Error::Poisoned)?;
                rows.push(json!({"item":item,"plan":plan,"tools":tools,"grant":grants,"log":log.get(&item.id),
                    "authorized":grants.len(),"status":status,"available":available,"running":running,"needs_check":check}));
            }
            Ok(json!({"accounts":accounts,"services":rows}))
        })
    }
    fn command(&mut self, editor: &mut Editor, req: &Value) -> Result<Value> {
        let op = field(req, "op")?;
        if op == "list" {
            return self.list(editor);
        }
        if op == "vps_directory" {
            return Ok(
                json!({"accounts": self.accounts.values().map(Account::destination).collect::<Vec<_>>() }),
            );
        }
        if op == "restore_rosters" {
            return upgrade37::restore_rosters(self, req);
        }
        if op == "vps" {
            if req["method"] == "collaborate" || req["windows"] == true {
                return peers::request(self, editor, req);
            }
            return vps::request(self, req);
        }
        if op == "ssh_grant" {
            return self.grant_shell(editor, req);
        }
        if matches!(
            op,
            "probe"
                | "inspect"
                | "verify"
                | "install"
                | "login"
                | "start"
                | "uninstall"
                | "files"
                | "terminal_open"
                | "test_account"
        ) {
            if self.devices.0.network.channel().is_err() {
                return Ok(json!({"status":"unavailable"}));
            }
            if req["lan"] != true {
                let record;
                let host = match op {
                    "probe" => field(req, "host")?,
                    "login" => &editor.probe.as_ref().ok_or(Error::Stale)?.host,
                    _ => {
                        let plan = match op {
                            "inspect" | "files" | "test_account" | "terminal_open" => req,
                            "install" => editor.plan.as_ref().ok_or(Error::Stale)?,
                            _ => {
                                let id = field(req, "id")?;
                                record = installation(self.env, self.vault, id)?;
                                &record
                            }
                        };
                        &self
                            .accounts
                            .get(field(plan, "account")?)
                            .ok_or(Error::Stale)?
                            .host
                    }
                };
                if let Some(permission) = local_permission(host) {
                    return Ok(permission);
                }
            }
        }
        if op == "terminal_open" {
            let id = field(req, "account")?;
            let account = installed_account(&self.accounts, req)
                .filter(|a| a.verified(id))
                .ok_or(Error::Stale)?;
            return terminal::open(self.devices, account, req);
        }
        if op == "files" || op == "test_account" {
            let account = installed_account(&self.accounts, req).ok_or(Error::Stale)?;
            return if op == "files" {
                files::request(self, editor, account, req)
            } else {
                Pipe::authenticate(&self.devices.0.network, account)
            };
        }
        if op == "probe" {
            let mut account = Account::new(
                req["name"].as_str().unwrap_or_default(),
                field(req, "host")?,
                field(req, "port")?.parse().map_err(|_| Error::Invalid)?,
                field(req, "user")?,
            )?;
            editor.probe = None;
            editor.editing = None;
            editor.plan = None;
            let Some(root) = files::root(req["root"].as_str().unwrap_or_default()) else {
                return Ok(json!({"status":"invalid_root"}));
            };
            account.root = root;
            let edit = req["previous"].as_str();
            if let Some(prior) = edit {
                let previous = self.accounts.get(prior).ok_or(Error::Stale)?;
                if req["previous_pin"] != previous.pin {
                    return Err(Error::Stale);
                }
            }
            account.assign_profile(&self.accounts, edit, None)?;
            let id = account.id();
            let reply = Pipe::authenticate(&self.devices.0.network, &account)?;
            if reply["status"] != "probe" {
                return Ok(reply);
            }
            account.pin = field(&reply, "pin")?.to_owned();
            if self.accounts.values().any(|a| {
                a.host == account.host
                    && a.port == account.port
                    && !a.pin.is_empty()
                    && a.pin != account.pin
            }) {
                return Ok(json!({"status":"changed"}));
            }
            editor.nonce += 1;
            let old = edit.and_then(|prior| self.accounts.get(prior));
            let moved = old.is_some_and(|v| v.login_id() != account.login_id());
            let result = json!({"status":"probe","nonce":editor.nonce,"account":account.public(),
                "replace":old.is_some(),"moved":moved,"scope_changed":edit.is_some_and(|key|key!=id),
                "paired":old.is_some_and(|v|v.management.is_some())});
            editor.editing = edit.map(str::to_owned);
            editor.probe = Some(account);
            return Ok(result);
        }
        if op == "login" {
            if req["nonce"] != editor.nonce {
                return Err(Error::Stale);
            }
            let mut account = editor.probe.clone().ok_or(Error::Stale)?;
            let id = account.id();
            let previous_id = editor.editing.clone().unwrap_or_else(|| id.clone());
            let previous = editor
                .editing
                .as_ref()
                .and_then(|prior| self.accounts.get(prior));
            if (editor.editing.is_some() && previous.is_none())
                || (editor.editing.as_deref() != Some(id.as_str())
                    && self.accounts.contains_key(&id))
            {
                return Err(Error::Stale);
            }
            let same_login = previous.filter(|a| {
                a.login_id() == account.login_id() && (a.pin.is_empty() || a.pin == account.pin)
            });
            if req["reuse"] == true {
                let previous = same_login.ok_or(Error::Stale)?;
                account.key.clone_from(&previous.key);
                account.password.clone_from(&previous.password);
            } else {
                account.key = field(req, "key")?.trim().to_owned();
                account.password = field(req, "password")?.to_owned();
            }
            if account.key.is_empty() && account.password.is_empty()
                || account.key.len() > 256 * 1024
            {
                return Err(Error::Invalid);
            }
            let reply = Pipe::authenticate(&self.devices.0.network, &account)?;
            if reply["status"] != "ok" {
                return Ok(reply);
            }
            // A root is a separate shell and file scope. A VPS pairing is
            // tied to the verified login and may never follow a new host.
            account.management = same_login.and_then(|a| a.management.clone());
            if same_login.is_none()
                && let Some(profile) = &mut account.profile
            {
                profile.handover = None;
            }
            let rename_only = previous_id == id
                && req["reuse"] == true
                && same_login.is_some_and(|a| a.pin == account.pin);
            let retired = previous.filter(|_| same_login.is_none()).cloned();
            let active = &self.devices.0.active;
            local(self.handle, self.home, |res| {
                if rename_only || editor.editing.is_none() {
                    self.accounts.insert(id.clone(), account);
                    return save(self.env, self.vault, &self.key, &self.accounts);
                }
                let all = res.service_items()?;
                // Revoke before writing the new secret. An interrupted save
                // must never make a prior grant apply to the new login.
                let old = self.accounts.get(&previous_id).ok_or(Error::Stale)?;
                for item in all.iter().filter(|item| old.matches_shell(self.home, item)) {
                    self.devices.remove_shell(res, item)?;
                }
                let items = all
                    .into_iter()
                    .filter(|item| {
                        self.devices
                            .lookup(item)
                            .is_some_and(|a| a.account.id() == previous_id)
                    })
                    .collect::<Vec<_>>();
                reset_grants(res, &items)?;
                active
                    .write()
                    .map_err(|_| Error::Poisoned)?
                    .retain(|_, a| a.account.id() != previous_id);
                self.accounts.remove(&previous_id);
                self.accounts.insert(id.clone(), account);
                save(self.env, self.vault, &self.key, &self.accounts)
            })?;
            if let Some(old) = retired {
                peers::letters::retire(self, &old, None)?;
            }
            if !rename_only && editor.editing.is_some() {
                terminal::retire(self.devices, &previous_id)?;
            }
            editor.shell_epoch += 1;
            editor.probe = None;
            editor.plan = None;
            editor.document = None;
            return Ok(json!({"status":"ok","account":id}));
        }
        if op == "forget_account" {
            let id = field(req, "account")?;
            let account = self.accounts.remove(id).ok_or(Error::Stale)?;
            if req["pin"] != account.pin {
                return Err(Error::Stale);
            }
            local(self.handle, self.home, |res| {
                let items = res.service_items()?;
                for item in items.iter().filter(|item| managed(item)) {
                    if account.matches_plan(&installation(self.env, self.vault, &item.id)?) {
                        return Err(Error::Busy);
                    }
                }
                for item in items
                    .iter()
                    .filter(|item| account.matches_shell(self.home, item))
                {
                    self.devices.remove_shell(res, item)?;
                }
                save(self.env, self.vault, &self.key, &self.accounts)
            })?;
            peers::letters::retire(self, &account, None)?;
            terminal::retire(self.devices, id)?;
            editor.shell_epoch += 1;
            editor.plan = None;
            editor.probe = None;
            editor.document = None;
            return Ok(json!({"status":"ok"}));
        }
        if op == "inspect" {
            editor.probe = None;
            editor.plan = None;
            let id = field(req, "account")?;
            let account = self
                .accounts
                .get(id)
                .filter(|a| a.verified(id))
                .ok_or(Error::Stale)?;
            if req["pin"] != account.pin {
                return Err(Error::Stale);
            }
            let mut args: Vec<String> =
                serde_json::from_str(field(req, "args")?).map_err(|_| Error::Invalid)?;
            args.insert(
                0,
                format!("{}@{}", field(req, "package")?, field(req, "version")?),
            );
            let source = json!({"command":"npx","args":args});
            let mut plan = mcp_sources(&source.to_string())?.remove(0);
            if !plan["package"].is_string() {
                return Err(Error::Invalid);
            }
            plan["op"] = json!("inspect");
            let details = self.send(account, &plan)?;
            if details["status"] != "ok" {
                return Ok(details);
            }
            let version = field(&details, "version")?;
            let checked = mcp_sources(&format!("{}@{version}", field(&plan, "package")?))?;
            if version == "latest"
                || checked[0]["version"] != version
                || (plan["version"] != "latest" && plan["version"] != version)
            {
                return Err(Error::Invalid);
            }
            let entries = details["entries"]
                .as_array()
                .filter(|a| !a.is_empty())
                .ok_or(Error::Content)?;
            if entries.iter().any(|v| {
                v.as_str().is_none_or(|s| {
                    s.is_empty()
                        || s.len() > 128
                        || !s
                            .bytes()
                            .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
                })
            }) {
                return Err(Error::Content);
            }
            plan["version"] = json!(version);
            plan["integrity"] = details["integrity"].clone();
            plan["account"] = json!(id);
            if let Some(key) = account.profile_key() {
                plan["profile"] = json!(fingerprint(key));
            }
            plan["pin"] = json!(account.pin);
            plan["entries"] = json!(entries);
            editor.nonce += 1;
            let response =
                json!({"status":"ok","nonce":editor.nonce,"plan":plan,"details":details});
            editor.plan = Some(plan);
            return Ok(response);
        }
        if op == "install" {
            if req["nonce"] != editor.nonce {
                return Err(Error::Stale);
            }
            let mut plan = editor.plan.take().ok_or(Error::Stale)?;
            let entry = field(req, "entry")?;
            if !plan["entries"]
                .as_array()
                .ok_or(Error::Invalid)?
                .contains(&json!(entry))
            {
                return Err(Error::Invalid);
            }
            plan["entry"] = json!(entry);
            plan["op"] = json!("start");
            let account = installed_account(&self.accounts, &plan).ok_or(Error::Stale)?;
            let name = field(&plan, "package")?
                .chars()
                .take(160)
                .collect::<String>();
            // Register the exact destination before SSH. A lost install receipt
            // leaves a manageable directory, never an automatic retry.
            local(self.handle, self.home, |res| {
                res.configure_service(
                    ServiceEdit {
                        previous: None,
                        kind: Kind::Mcp,
                        private: None,
                        name: &name,
                        body: LABEL,
                        grants: &[],
                    },
                    |item| {
                        plan["id"] = json!(item.id);
                        save(self.env, self.vault, &item.id, &plan)
                    },
                )
            })?;
            plan["op"] = json!("install");
            return self.send(account, &plan);
        }
        self.manage(req, op)
    }
    fn manage(&mut self, req: &Value, op: &str) -> Result<Value> {
        let id = field(req, "id")?;
        let item = local(self.handle, self.home, |res| res.item(id))?;
        if !managed(&item) || req["revision"] != item.revision {
            return Err(Error::Stale);
        }
        let devices = self.devices;
        if op == "grant" || op == "stop" {
            let mut active = devices.lookup(&item).ok_or(Error::Stale)?;
            let grants: Vec<Target> = if op == "grant" {
                self.targets(req)?
            } else {
                vec![]
            };
            return local(self.handle, self.home, |res| {
                let new_item =
                    res.configure_service(revision(&item, &grants), |next| Ok(next.clone()))?;
                let mut running = devices.0.active.write().map_err(|_| Error::Poisoned)?;
                running.remove(id);
                if op == "grant" {
                    Arc::make_mut(&mut active).revision = new_item.revision;
                    running.insert(id.to_owned(), active);
                }
                Ok(json!({"status":"ok"}))
            });
        }
        if devices.available(&item) {
            return Err(Error::Busy);
        }
        if matches!(op, "start" | "uninstall" | "verify") {
            let mut plan = installation(self.env, self.vault, id)?;
            let account = installed_account(&self.accounts, &plan).ok_or(Error::Stale)?;
            // A registration without a package digest can only be checked
            // or removed. Verification never sends the start/install action.
            if op == "verify" {
                use base64::{Engine as _, engine::general_purpose::STANDARD};
                if plan["integrity"].is_string() {
                    return Err(Error::Stale);
                }
                let mut check = plan.clone();
                check["op"] = json!("verify");
                let reply = self.send(account, &check)?;
                if reply["status"] != "ok" {
                    return Ok(reply);
                }
                let integrity = field(&reply, "integrity")?;
                let valid = integrity
                    .strip_prefix("sha512-")
                    .and_then(|s| STANDARD.decode(s).ok())
                    .is_some_and(|bytes| bytes.len() == 64);
                if !valid {
                    return Err(Error::Content);
                }
                plan["integrity"] = json!(integrity);
                save(self.env, self.vault, id, &plan)?;
                if installation(self.env, self.vault, id)? != plan {
                    return Err(Error::Storage);
                }
                return Ok(json!({"status":"ok"}));
            }
            if op == "start" && !plan["integrity"].is_string() {
                return Err(Error::Stale);
            }
            if op == "uninstall" {
                plan["op"] = json!("remove");
            }
            let (pipe, status) = Pipe::open(&devices.0.network, account, &plan, &|| false)?;
            if status["status"] != "ok" {
                return Ok(status);
            }
            if op == "start" {
                let tools = client(pipe).discover(&item, &|| false)?;
                if tools.is_empty() {
                    return Ok(json!({"status":"empty"}));
                }
                let cost = McpCost::measure(&item, &tools)?;
                return local(self.handle, self.home, |res| {
                    let registered =
                        res.configure_service(revision(&item, &[]), |next| Ok(next.clone()))?;
                    devices
                        .0
                        .active
                        .write()
                        .map_err(|_| Error::Poisoned)?
                        .insert(
                            id.to_owned(),
                            Arc::new(Active {
                                revision: registered.revision,
                                account: account.clone(),
                                plan,
                                cost,
                                tools,
                            }),
                        );
                    Ok(json!({"status":"ok"}))
                });
            }
        } else if op != "forget" {
            return Err(Error::Invalid);
        }
        local(self.handle, self.home, |res| res.delete(id, item.revision))?;
        devices
            .0
            .log
            .lock()
            .map_err(|_| Error::Poisoned)?
            .remove(id);
        Ok(json!({"status":"ok","removed":id}))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::{Engine as _, engine::general_purpose::STANDARD_NO_PAD};

    // 契约：重开后只有同一本机、账号、主机和授权版本能接通；错配会在别人的设备上执行命令。
    #[test]
    fn shell_grants_do_not_follow_another_server_or_revision() {
        let pin = |byte: u8| format!("SHA256:{}", STANDARD_NO_PAD.encode([byte; 32]));
        let account = Account {
            profile: None,
            name: String::new(),
            root: String::new(),
            host: "server.example".into(),
            port: 22,
            user: "me".into(),
            pin: pin(1),
            key: String::new(),
            password: "secret".into(),
            management: None,
        };
        let mut item = Item {
            id: "command".into(),
            kind: Kind::Command,
            owner: None,
            name: account.id(),
            body: account.shell_key("phone"),
            revision: 1,
        };
        let mut vault = Accounts::from([(account.id(), account)]);
        assert!(shell_login("phone", &vault, &item).is_some());
        assert!(shell_login("other", &vault, &item).is_none());
        item.revision = 2;
        assert!(shell_login("phone", &vault, &item).is_none());
        item.body.push_str("_r2");
        assert!(shell_login("phone", &vault, &item).is_some());
        item.kind = Kind::Mcp;
        assert!(shell_login("phone", &vault, &item).is_none());
        item.kind = Kind::Command;
        vault.get_mut(&item.name).unwrap().pin = pin(2);
        assert!(shell_login("phone", &vault, &item).is_none());
        let changed = vault.get_mut(&item.name).unwrap();
        changed.pin = pin(1);
        changed.user = "other".into();
        assert!(shell_login("phone", &vault, &item).is_none());
    }
}
