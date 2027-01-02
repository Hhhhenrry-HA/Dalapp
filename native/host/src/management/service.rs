//! Manage the one account-owned service. Never stop or replace another unit.
use super::*;
use std::collections::BTreeMap;

const TEMPLATE: &str = include_str!("../../../distribution/dalapp-host.service.in");
const PROPERTIES: &str = "LoadState,FragmentPath,DropInPaths,NeedDaemonReload,UnitFileState,ActiveState,SubState,MainPID,InvocationID,Result,ExecMainCode,ExecMainStatus";

fn render(token: &str) -> Result<String> {
    artifact::slot_pin(token)?;
    Ok(TEMPLATE
        .replace("\r\n", "\n")
        .replace(
            "@EXECUTABLE@",
            &format!("%h/{INSTALL}/slots/{token}/{PROGRAM}"),
        )
        .replace("@EXPECTED@", IDENTITY)
        .replace("@ROOT@", &format!("%h/{INSTALL}/home"))
        .replace("@IDENTITY@", &format!("%h/{INSTALL}/identity.env")))
}
pub(super) fn unit_token(user: &Account) -> Result<String> {
    let body = String::from_utf8(read(&user.unit, SMALL, &[0o600])?)
        .map_err(|_| Failure::new("unit", "FOREIGN_UNIT"))?;
    let token = body
        .split_once("/slots/")
        .and_then(|(_, s)| s.split_once('/'))
        .map(|(token, _)| token)
        .ok_or_else(|| Failure::new("unit", "FOREIGN_UNIT"))?;
    require(render(token)? == body, "FOREIGN_UNIT")?;
    Ok(token.into())
}
pub(super) fn publish(user: &Account, token: &str) -> Result<()> {
    let folder = user.ensure(UNIT_DIR)?;
    write_atomic(&folder, UNIT, render(token)?.as_bytes())?;
    control("daemon-reload")?;
    state(user)?;
    Ok(())
}
pub(super) fn linger() -> Result<bool> {
    let raw = system(
        command("/usr/bin/loginctl").args([
            "show-user",
            &account::uid().to_string(),
            "--property=Linger",
            "--value",
        ]),
        "linger",
    )?;
    match raw.as_slice() {
        b"yes\n" => Ok(true),
        b"no\n" => Ok(false),
        _ => Err(Failure::new("linger", "LINGER_UNKNOWN")),
    }
}
fn manager() -> Command {
    let mut cmd = command("/usr/bin/systemctl");
    cmd.args(["--user", "--no-pager", "--no-ask-password"]);
    cmd
}
pub(super) fn control(action: &'static str) -> Result<()> {
    let mut cmd = manager();
    cmd.arg(action);
    if action != "daemon-reload" {
        cmd.arg(UNIT);
    }
    invoke(action, &mut cmd, 150, &[0], None)?;
    Ok(())
}

pub(super) struct State {
    pub phase: String,
    pub boot: String,
    sub: String,
    pub pid: u32,
    invocation: String,
    clean: bool,
}
impl State {
    pub fn active(&self) -> bool {
        self.phase == "active"
    }
    pub fn enabled(&self) -> bool {
        self.boot == "enabled"
    }
    pub fn failed(&self) -> bool {
        self.phase == "failed"
    }
    pub fn stopped(&self) -> bool {
        self.phase == "inactive" && self.pid == 0 && self.clean
    }
    fn serving(&self) -> bool {
        self.active() && self.sub == "running" && self.pid > 0 && !self.invocation.is_empty()
    }
}
fn properties(user: &Account) -> Result<Option<State>> {
    let (code, out) = invoke(
        "manager",
        manager().args(["show", "--all", &format!("--property={PROPERTIES}"), UNIT]),
        15,
        &[0, 4],
        None,
    )?;
    let text = std::str::from_utf8(&out).map_err(|_| Failure::new("manager", "MANAGER_REPLY"))?;
    parse_state(user.unit.as_path(), code, text)
}
fn parse_state(unit: &Path, code: i32, text: &str) -> Result<Option<State>> {
    let fields: BTreeMap<_, _> = text
        .lines()
        .filter_map(|line| line.split_once('='))
        .collect();
    if fields.get("LoadState") == Some(&"not-found") {
        return Ok(None);
    }
    require(
        code == 0 && PROPERTIES.split(',').all(|k| fields.contains_key(k)),
        "MANAGER_REPLY",
    )?;
    require(
        fields["LoadState"] == "loaded"
            && Path::new(fields["FragmentPath"]) == unit
            && fields["DropInPaths"].is_empty()
            && fields["NeedDaemonReload"] == "no",
        "FOREIGN_UNIT",
    )?;
    Ok(Some(State {
        phase: fields["ActiveState"].into(),
        boot: fields["UnitFileState"].into(),
        sub: fields["SubState"].into(),
        invocation: fields["InvocationID"].into(),
        pid: fields["MainPID"]
            .parse()
            .map_err(|_| Failure::new("manager", "MANAGER_REPLY"))?,
        clean: fields["Result"] == "success"
            && matches!(fields["ExecMainCode"], "0" | "1")
            && fields["ExecMainStatus"] == "0",
    }))
}
pub(super) fn state(user: &Account) -> Result<State> {
    properties(user)?.ok_or_else(|| Failure::new("manager", "FOREIGN_UNIT"))
}
pub(super) fn absent(user: &Account) -> Result<()> {
    require(
        !exists(&user.unit)? && properties(user)?.is_none(),
        "FOREIGN_UNIT",
    )
}
pub(super) fn running(user: &Account, program: &Path, home: &str) -> Result<Value> {
    let before = state(user)?;
    require(before.serving(), "INACTIVE")?;
    let receipt: crate::HostReceipt =
        serde_json::from_value(host(program, "wait-ready", &user.root, Some(home), None)?)?;
    let after = state(user)?;
    confirm(&before, &after, &receipt, home)?;
    Ok(json!({"active":true,"pid":before.pid,"home":home}))
}
fn confirm(before: &State, after: &State, receipt: &crate::HostReceipt, home: &str) -> Result<()> {
    require(
        receipt.protocol == PROTOCOL && receipt.home == home,
        "IDENTITY",
    )?;
    require(
        receipt.pid.and_then(|pid| u32::try_from(pid).ok()) == Some(before.pid),
        "OLD_WRITER",
    )?;
    require(
        after.serving() && before.pid == after.pid && before.invocation == after.invocation,
        "CHANGED",
    )
}
pub(super) fn stop(user: &Account) -> Result<Value> {
    let current = state(user)?;
    if current.stopped() {
        return Ok(json!({"active":false,"already_stopped":true}));
    }
    require(
        !matches!(current.phase.as_str(), "inactive" | "failed"),
        "UNCLEAN_EXIT",
    )?;
    control("stop")?;
    require(state(user)?.stopped(), "UNCLEAN_EXIT")?;
    Ok(json!({"active":false,"stopped":true}))
}
pub(super) fn set_boot(user: &Account, enabled: bool) -> Result<()> {
    if enabled {
        require(linger()?, "LINGER")?;
    }
    control(if enabled { "enable" } else { "disable" })?;
    require(
        state(user)?.boot == if enabled { "enabled" } else { "disabled" },
        "BOOT",
    )
}
fn uninstall(user: &Account, program: &Path, current: &State) -> Result<Value> {
    require(!access::has_relay(user)?, "RELAY_IN_USE")?;
    require(current.stopped() && current.boot == "disabled", "ACTIVE")?;
    let folder = program
        .parent()
        .ok_or_else(|| Failure::new("uninstall", "SLOT"))?;
    let manifest = folder.join(MANIFEST);
    for entry in fs::read_dir(folder)? {
        let path = entry?.path();
        require(path == program || path == manifest, "SLOT")?;
    }
    phone::revoke(user)?;
    fs::remove_file(&user.unit)?;
    sync(&user.home.join(UNIT_DIR))?;
    control("daemon-reload")?;
    absent(user)?;
    fs::remove_file(program)?;
    fs::remove_file(manifest)?;
    fs::remove_dir(folder)?;
    sync(&user.base.join("slots"))?;
    Ok(json!({"installed":false,"data_retained":true}))
}
pub(super) fn manage(user: &Account, action: &str) -> Result<Value> {
    let token = unit_token(user)?;
    let current = state(user)?;
    // Stop and disable remain available even with a damaged executable or home.
    if action == "stop" {
        return stop(user);
    }
    if action == "disable" {
        set_boot(user, false)?;
        return Ok(json!({"enabled":false}));
    }
    let program = slot(user, &token)?;
    if action == "uninstall" {
        return uninstall(user, &program, &current);
    }
    let home = user.identity()?;
    match action {
        "check" => {
            artifact::runtime(&program, &user.root)?;
            return Ok(json!({"runtime":true,"arch":ARCH}));
        }
        "restart" => {
            if current.failed() {
                control("reset-failed")?;
            } else {
                stop(user)?;
            }
            control("start")?;
        }
        "start" => control("start")?,
        "status" | "enable" => {}
        _ => return Err(Failure::new("manage", "INPUT")),
    }
    let mut result = if action == "status" && current.stopped() {
        json!({"active":false})
    } else {
        running(user, &program, &home)?
    };
    if action == "enable" {
        set_boot(user, true)?;
        result["enabled"] = json!(true);
    } else if action == "status" {
        result["enabled"] = json!(current.enabled());
        result["linger"] = json!(linger()?);
    }
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample(
        phase: &str,
        pid: u32,
        result: &str,
        code: u8,
        status: u8,
        invocation: &str,
    ) -> State {
        let unit = Path::new("/account/dalapp.service");
        let report = format!(
            "LoadState=loaded\nFragmentPath={}\nDropInPaths=\nNeedDaemonReload=no\nUnitFileState=disabled\nActiveState={phase}\nSubState=running\nMainPID={pid}\nInvocationID={invocation}\nResult={result}\nExecMainCode={code}\nExecMainStatus={status}\n",
            unit.display()
        );
        parse_state(unit, 0, &report).unwrap().unwrap()
    }
    #[test]
    fn ready_requires_same_process_invocation_and_home() {
        let first = sample("active", 41, "success", 0, 0, "first");
        let changed = sample("active", 41, "success", 0, 0, "second");
        let ok = crate::HostReceipt::new("expected".into(), Some(41));
        assert!(confirm(&first, &first, &ok, "expected").is_ok());
        assert!(confirm(&first, &first, &ok, "other").is_err());
        assert!(confirm(&first, &changed, &ok, "expected").is_err());
        let wrong = crate::HostReceipt::new("expected".into(), Some(42));
        assert!(confirm(&first, &first, &wrong, "expected").is_err());
    }
    #[test]
    fn timeout_signal_or_remaining_writer_cannot_approve_replacement() {
        assert!(sample("inactive", 0, "success", 1, 0, "").stopped());
        for state in [
            sample("failed", 0, "signal", 1, 0, ""),
            sample("inactive", 0, "success", 2, 0, ""),
            sample("inactive", 0, "timeout", 1, 0, ""),
            sample("inactive", 41, "success", 1, 0, ""),
            sample("inactive", 0, "success", 1, 1, ""),
        ] {
            assert!(!state.stopped());
        }
    }
}
