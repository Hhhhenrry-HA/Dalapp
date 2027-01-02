//! One SSH owner channel. Each frame takes a fresh lock and rechecks the grant.
//! Only read requests may be retried by the caller after loss of a reply.
use super::*;
use dalapp_resident::management::settings::{BindingCall, BindingIssue, BindingReceipt, BindingStep};
use dalapp_resident::management::{Method, Request, ServiceEvent, ServiceEventKind, Snapshot};

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Grant {
    home: String,
    generation: String,
    verifier: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    binding: Option<BindingReceipt>,
}
impl Grant {
    fn load(user: &Account) -> Result<Self> {
        let record: Self =
            serde_json::from_slice(&read(&user.base.join(RECORD), SMALL, &[0o600])?)?;
        require(
            hex(&record.generation, 32) && hex(&record.home, 32) && hex(&record.verifier, 64),
            "AUTH",
        )?;
        Ok(record)
    }
    fn save(&self, user: &Account) -> Result<()> {
        let raw = encode(self)?;
        require(raw.len() <= SMALL, "INPUT")?;
        write_atomic(&user.base, RECORD, &raw)
    }
    fn matches(&self, secret: Option<&str>) -> bool {
        let Some(secret) = secret.filter(|s| hex(s, 64)) else {
            return false;
        };
        let proof = digest(secret.as_bytes());
        self.verifier
            .bytes()
            .zip(proof.bytes())
            .fold(0u8, |diff, (a, b)| diff | (a ^ b))
            == 0
    }
}
fn clear_access(user: &Account) -> Result<()> {
    access::clear(user)?;
    let file = user.root.join("web-access.json");
    if exists(&file)? {
        private(&user.root)?;
        read(&file, LIMIT, &[0o600])?;
        fs::remove_file(file)?;
        sync(&user.root)?;
    }
    Ok(())
}
fn authorize(user: &Account, home: &str, secret: &str) -> Result<()> {
    require(hex(home, 32) && hex(secret, 64), "AUTH")?;
    let record = Grant {
        home: home.into(),
        generation: nonce()?,
        verifier: digest(secret.as_bytes()),
        binding: None,
    };
    clear_access(user)?;
    record.save(user)
}
pub(super) fn revoke(user: &Account) -> Result<Value> {
    clear_access(user)?;
    let path = user.base.join(RECORD);
    if exists(&path)? {
        read(&path, SMALL, &[0o600])?;
        fs::remove_file(path)?;
        sync(&user.base)?;
    }
    Ok(json!({"revoked":true}))
}

fn snapshot(view: &Snapshot) -> Result<Value> {
    Ok(serde_json::to_value(view)?)
}
fn empty() -> Snapshot {
    Snapshot {
        arch: ARCH.into(),
        ..Snapshot::default()
    }
}
pub(super) fn inspect(user: &Account, secret: Option<&str>, probe: bool) -> Result<Snapshot> {
    let mut view = empty();
    view.isolated = user.isolated;
    let plan = switch::pending(user)?;
    if exists(&user.base.join("identity.env"))? {
        view.home = user.identity()?;
    } else if let Some(plan) = plan.as_ref().filter(|p| p.initial) {
        view.home = plan.home.clone();
    } else {
        require(!exists(&user.root)? && !exists(&user.unit)?, "IDENTITY")?;
    }
    if let Some(plan) = plan {
        require(plan.home == view.home, "IDENTITY")?;
        view.pending = true;
        view.switch = Some(plan.next);
        view.rollback = plan.old.is_some();
    }
    if exists(&user.unit)? {
        view.slot = Some(unit_token(user)?);
    }
    if exists(&user.base.join(RECORD))? {
        let grant = Grant::load(user)?;
        require(grant.home == view.home, "IDENTITY")?;
        view.authorized = grant.matches(secret);
        view.linked = true;
        view.generation = Some(grant.generation);
    }
    if probe
        && view.authorized
        && !view.pending
        && let Some(token) = &view.slot
    {
        let state = service::state(user)?;
        view.manifest = Some(artifact::slot_pin(token)?.into());
        view.enabled = state.enabled();
        view.linger = service::linger()?;
        view.failed = state.failed();
        if !view.failed && !state.stopped() {
            match slot(user, token).and_then(|program| running(user, &program, &view.home)) {
                Ok(confirmed) => {
                    view.active = true;
                    view.pid = serde_json::from_value(confirmed["pid"].clone())?;
                }
                Err(error)
                    if matches!(error.code.as_str(), "IDENTITY" | "OLD_WRITER" | "denied") =>
                {
                    return Err(error);
                }
                Err(_) => view.failed = true,
            }
        }
    }
    Ok(view)
}

fn host_call(
    user: &Account,
    view: &Snapshot,
    method: Method,
    mut data: Value,
) -> Result<(PathBuf, &'static str, Value, bool)> {
    let token = view
        .slot
        .as_deref()
        .ok_or_else(|| Failure::new("host", "INACTIVE"))?;
    let program = slot(user, token)?;
    let state = service::state(user)?;
    require(!state.failed() && !view.pending, "INACTIVE")?;
    let home = &view.home;
    let (action, payload) = match method {
        Method::WebAdmin => {
            require(state.active(), "INACTIVE")?;
            (
                "web-admin",
                json!({"home":home,"generation":view.generation,"edit":data}),
            )
        }
        Method::Request => {
            require(state.active(), "INACTIVE")?;
            (
                "phone-request",
                json!({"home":home,"protocol":PROTOCOL,"intent":data}),
            )
        }
        method => {
            let setting = method
                .setting()
                .ok_or_else(|| Failure::new("setting", "INPUT"))?;
            require(data.is_object(), "INPUT")?;
            require(state.active() || state.stopped(), "INACTIVE")?;
            data["home"] = json!(home);
            (setting, data)
        }
    };
    Ok((
        program,
        action,
        payload,
        method.setting().is_some() && state.active(),
    ))
}

pub(super) fn run_host(
    user: &Account,
    view: &Snapshot,
    method: Method,
    data: Value,
) -> Result<Value> {
    let (program, action, payload, restart) = host_call(user, view, method, data)?;
    if restart {
        service::stop(user)?;
    }
    let result = host(
        &program,
        action,
        &user.root,
        Some(&view.home),
        Some(payload),
    );
    if restart && service::manage(user, "start").is_err() {
        return Err(Failure::new(action, "CHECK_EDIT"));
    }
    result
}

fn binding(user: &Account, view: &Snapshot, req: &Request, current: bool) -> Result<Value> {
    // A stale service snapshot may be rejected by id, but an unrelated home
    // or revoked grant must never be able to read or replace a receipt.
    require(view.authorized && req.home == view.home, "AUTH")?;
    let mut grant = Grant::load(user)?;
    let call: BindingCall = serde_json::from_value(req.data.clone())?;
    let token = call.id;
    require(hex(&token, 32), "INPUT")?;
    if let Some(last) = &grant.binding
        && last.id() == token
    {
        return Ok(json!(last));
    }
    let Some(method) = call.method else {
        return Ok(Value::Null);
    };
    let reject = |grant: &mut Grant, error: Failure| {
        record_binding(user, grant, BindingReceipt::rejected(token.clone(), error.code))
    };
    let ready = require(current, "CHANGED")
        .and_then(|()| require(view.slot.is_some(), "INACTIVE"))
        .and_then(|()| require(!view.pending, "PENDING_SWITCH"))
        .and_then(|()| require(method.setting().is_some(), "INPUT"));
    if let Err(error) = ready {
        return reject(&mut grant, error).map(|receipt| json!(receipt));
    }
    // The phone can query this exact operation without resubmitting a secret.
    grant.binding = Some(BindingReceipt::Pending { id: token.clone() });
    grant.save(user)?;
    let (program, action, payload, restart) = match host_call(user, view, method, call.input) {
        Ok(prepared) => prepared,
        Err(error) => return reject(&mut grant, error).map(|receipt| json!(receipt)),
    };
    let home = Some(view.home.as_str());
    let mut issues = Vec::new();
    if restart {
        issues.push(BindingIssue { step: BindingStep::BindingRestart, code: None });
    }
    // A failed stop is a definite refusal of the *edit*, even when systemd
    // lost its own reply. Restore the previously active service either way.
    let stopped = if restart { service::stop(user).map(|_| ()) } else { Ok(()) };
    let outcome = match stopped {
        Err(error) => Ok(BindingReceipt::Rejected { id: token.clone(), error: error.code, issues }),
        Ok(()) => match host_phase(
            &program,
            action,
            &user.root,
            home,
            Some(payload),
            Some(BindingHostPhase::Edit),
        ) {
            Ok(result) => {
                issues.push(BindingIssue { step: BindingStep::BindingCleanup, code: None });
                BindingReceipt::applied(token.clone(), method, result, issues)
                    .map_err(|_| Failure::new(action, "UNCONFIRMED"))
            }
            Err(error) if matches!(error.code.as_str(), "unconfirmed" | "UNCONFIRMED" | "COMMAND" | "EXEC") => Err(error),
            Err(error) => Ok(BindingReceipt::Rejected { id: token.clone(), error: error.code, issues }),
        },
    };
    let mut recorded = outcome.and_then(|receipt| record_binding(user, &mut grant, receipt));
    if let Ok(receipt @ BindingReceipt::Applied { .. }) = &mut recorded {
        let cleanup = host_phase(
            &program,
            action,
            &user.root,
            home,
            None,
            Some(BindingHostPhase::Cleanup),
        );
        receipt.settle(BindingStep::BindingCleanup, cleanup.err().map(|error| error.code));
    }
    if restart {
        // Restore a previously running service even when the edit failed or
        // its receipt could not be saved. Restart cannot prove an edit.
        let result = service::manage(user, "start");
        if let Ok(receipt) = &mut recorded {
            receipt.settle(BindingStep::BindingRestart, result.err().map(|error| error.code));
        } else if let Err(error) = result {
            log_binding_failure(&token, error);
        }
    }
    let receipt = recorded?;
    if restart || matches!(&receipt, BindingReceipt::Applied { .. }) {
        return record_binding(user, &mut grant, receipt).map(|receipt| json!(receipt));
    }
    Ok(json!(receipt))
}

fn record_binding(
    user: &Account,
    grant: &mut Grant,
    receipt: BindingReceipt,
) -> Result<BindingReceipt> {
    grant.binding = Some(receipt.clone());
    grant.save(user)?;
    Ok(receipt)
}

fn log_binding_failure(id: &str, error: Failure) {
    eprintln!("{}", json!({"id":id,"step":error.step,"code":error.code}));
}

fn logs() -> Result<Value> {
    // Journal messages and command lines can contain private data.
    let raw = system(
        command("/usr/bin/journalctl").args([
            "--user",
            "--no-pager",
            "--quiet",
            "-u",
            UNIT,
            "-n",
            "60",
            "-o",
            "json",
            "--output-fields=PRIORITY,JOB_TYPE,JOB_RESULT,UNIT_RESULT,EXIT_STATUS",
        ]),
        "logs",
    )?;
    let mut events = Vec::new();
    for line in raw.split(|b| *b == b'\n').filter(|line| !line.is_empty()) {
        let row: Value = serde_json::from_slice(line)?;
        let kind = match row["JOB_TYPE"].as_str() {
            Some("start") => ServiceEventKind::Start,
            Some("stop") => ServiceEventKind::Stop,
            Some("restart") => ServiceEventKind::Restart,
            _ if !row["EXIT_STATUS"].is_null() => ServiceEventKind::Exit,
            _ => ServiceEventKind::Event,
        };
        let time = field(&row, "__REALTIME_TIMESTAMP")?
            .parse::<u64>()
            .map_err(|_| Failure::new("logs", "UNCONFIRMED"))?
            / 1000;
        let error = row["PRIORITY"]
            .as_str()
            .and_then(|s| s.parse::<u8>().ok())
            .is_some_and(|n| n <= 3)
            || row["JOB_RESULT"].as_str().is_some_and(|s| s != "done")
            || row["UNIT_RESULT"].as_str().is_some_and(|s| s != "success")
            || row["EXIT_STATUS"].as_str().is_some_and(|s| s != "0");
        events.push(ServiceEvent { time, kind, error });
    }
    events.reverse();
    Ok(json!(events))
}

fn execute(user: &Account, req: &Request, view: &Snapshot, asset: &Asset) -> Result<Value> {
    use Method::*;
    let secret = req.secret.as_deref().unwrap_or_default();
    if req.method == Inspect {
        return snapshot(view);
    }
    let current = req.home == view.home
        && req.slot == view.slot
        && req.generation == view.generation
        && req.switch == view.switch;
    if req.method == Binding {
        return binding(user, view, req, current);
    }
    require(current, "CHANGED")?;
    match req.method {
        Authorize => {
            require(
                !view.home.is_empty() && req.replace == Some(view.linked),
                "AUTH",
            )?;
            authorize(user, &view.home, secret)?;
        }
        Revoke => {
            require(view.authorized, "AUTH")?;
            return revoke(user);
        }
        Logs => {
            require(view.authorized && view.slot.is_some(), "AUTH")?;
            return logs();
        }
        Resume | Rollback => {
            require(view.authorized && view.pending, "AUTH")?;
            let plan = switch::pending(user)?.ok_or_else(|| Failure::new("switch", "CHANGED"))?;
            switch::finish(user, &plan, req.method == Rollback)?;
        }
        Install | Upgrade => {
            require(!view.pending, "PENDING_SWITCH")?;
            require((req.method == Upgrade) == view.slot.is_some(), "CHANGED")?;
            require(
                (view.home.is_empty() || view.authorized) && hex(secret, 64),
                "AUTH",
            )?;
            require(
                req.manifest.as_deref() == Some(asset.pin.as_str()),
                "MANIFEST_PIN",
            )?;
            let package = Package::running(&asset.raw, &asset.pin, &asset.program)?;
            let plan = switch::stage(user, package, &view.home, view.slot.as_deref(), true)?;
            if view.home.is_empty() {
                authorize(user, &plan.home, secret)?;
            }
            switch::finish(user, &plan, false)?;
        }
        method => {
            require(view.authorized && view.slot.is_some(), "AUTH")?;
            require(
                !view.pending || matches!(method, Stop | Disable),
                "PENDING_SWITCH",
            )?;
            let action = match method {
                Family => return access::manage(user, view, &req.data),
                Relay => return access::relay(user, &req.data),
                Request | WebAdmin | ConfigureService | ConfigureResource | RemoveService
                | RemoveResource => return run_host(user, view, method, req.data.clone()),
                Uninstall => {
                    require(!access::has_relay(user)?, "RELAY_IN_USE")?;
                    let current = service::state(user)?;
                    if current.failed() && current.pid == 0 {
                        service::control("reset-failed")?;
                    }
                    // Revoke active assignments before stopping the only worker
                    // that can acknowledge their cancellation.
                    access::clear(user)?;
                    service::manage(user, "disable")?;
                    service::manage(user, "stop")?;
                    return service::manage(user, "uninstall");
                }
                Start => "start",
                Stop => "stop",
                Restart => "restart",
                Enable => "enable",
                Disable => "disable",
                _ => return Err(Failure::new("method", "INPUT")),
            };
            service::manage(user, action)?;
        }
    }
    snapshot(&inspect(user, Some(secret), true)?)
}

struct Asset {
    program: File,
    raw: Vec<u8>,
    pin: String,
}
fn operation(req: &Request, asset: &Asset, root: bool) -> Result<Value> {
    let initial = req.method == Method::Install && req.home.is_empty();
    if initial {
        require(req.secret.as_deref().is_some_and(|s| hex(s, 64)), "AUTH")?;
        require(
            req.manifest.as_deref() == Some(asset.pin.as_str()),
            "MANIFEST_PIN",
        )?;
    }
    if account::uid() == 0 {
        if initial {
            require(req.isolated == Some(true), "CHANGED")?;
        }
        if !account::enter_service(initial)? {
            require(req.method == Method::Inspect, "SERVICE_ACCOUNT")?;
            return snapshot(&Snapshot {
                isolated: true,
                ..empty()
            });
        }
    }
    crate::linux::prepare(false).map_err(|_| Failure::new("phone", "USER"))?;
    let (user, preview) = Account::current(
        req.method == Method::Inspect,
        req.method == Method::ProtectLocal || initial && req.protect == Some(true),
    )?;
    if req.method == Method::ProtectLocal {
        return Ok(Value::Null);
    }
    if preview {
        require(
            !exists(&user.base)? && !exists(&user.unit)?,
            "LOCAL_GROUP_WRITE",
        )?;
        return snapshot(&Snapshot {
            protect: true,
            isolated: root,
            ..empty()
        });
    }
    if req.method == Method::Install {
        user.ensure(INSTALL)?;
    }
    if !exists(&user.base)? {
        require(
            req.method == Method::Inspect && !exists(&user.unit)?,
            "CHANGED",
        )?;
        return snapshot(&Snapshot {
            isolated: root,
            ..empty()
        });
    }
    let _lock = user.lock()?;
    let view = inspect(&user, req.secret.as_deref(), req.method == Method::Inspect)?;
    execute(&user, req, &view, asset)
}

pub(super) fn reply(result: Result<Value>) -> Result<()> {
    use dalapp_resident::management::ManagementReply;
    send(&match result {
        Ok(value) => ManagementReply::Ok { value },
        Err(error) => ManagementReply::Error {
            code: error.code,
            step: error.step.into(),
        },
    })
}

pub(super) fn input(reader: &mut impl BufRead, limit: usize) -> Result<Vec<u8>> {
    // SAFETY: only the top-level single-threaded SSH reader arms this timer.
    // No alarm is armed during a lock, installation, change or request.
    unsafe {
        libc::alarm(90);
    }
    let result = line(reader, limit);
    unsafe {
        libc::alarm(0);
    }
    result
}
fn channel(args: &[OsString]) -> Result<bool> {
    let pin = args
        .get(1)
        .and_then(|p| p.to_str())
        .filter(|s| hex(s, 64))
        .ok_or_else(|| Failure::new("manifest", "MANIFEST_PIN"))?;
    require(args.len() == 2, "INPUT")?;
    let program = File::open("/proc/self/exe")?;
    {
        let mut out = io::stdout().lock();
        writeln!(out, "dalapp {pin}")?;
        out.flush()?;
    }
    let mut stdin = io::stdin().lock();
    let raw = input(&mut stdin, SMALL)?;
    artifact::manifest(&raw, pin)?;
    let asset = Asset {
        program,
        raw,
        pin: pin.to_owned(),
    };
    let root = account::uid() == 0;
    loop {
        let req: Request = serde_json::from_slice(&input(
            &mut stdin,
            dalapp_resident::management::owner_frame_limit(),
        )?)?;
        let result = operation(&req, &asset, root)?;
        let keep = match req.method {
            Method::Inspect => result["authorized"] == true,
            Method::ProtectLocal | Method::Revoke | Method::Uninstall => false,
            _ => true,
        };
        reply(Ok(result))?;
        if req.method != Method::Request || req.more != Some(true) {
            return Ok(keep);
        }
        // Permit a clean end of a multi-frame channel without a second reply.
        // SAFETY: alarm covers only the potentially blocking EOF probe.
        unsafe {
            libc::alarm(90);
        }
        let end = stdin.fill_buf()?.is_empty();
        unsafe {
            libc::alarm(0);
        }
        if end {
            return Ok(keep);
        }
    }
}
pub(super) fn serve(args: &[OsString]) -> ExitCode {
    match channel(args) {
        Ok(true) => ExitCode::SUCCESS,
        Ok(false) => ExitCode::from(20),
        Err(error) => {
            let _ = reply(Err(error));
            ExitCode::FAILURE
        }
    }
}
