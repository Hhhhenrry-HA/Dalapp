//! An unfinished switch records only durable facts, never a credential.
//! Commit the new program only after loader, account and identity verification.
use super::*;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Plan {
    active: bool,
    enable: bool,
    pub home: String,
    pub initial: bool,
    pub next: String,
    pub old: Option<String>,
}
pub(super) fn pending(user: &Account) -> Result<Option<Plan>> {
    let path = user.base.join(PLAN);
    if !exists(&path)? {
        return Ok(None);
    }
    let raw = read(&path, SMALL, &[0o600])?;
    let plan: Plan = serde_json::from_slice(&raw)?;
    require(encode(&plan)? == raw && hex(&plan.home, 32), "IDENTITY")?;
    artifact::slot_pin(&plan.next)?;
    if let Some(old) = &plan.old {
        artifact::slot_pin(old)?;
    }
    Ok(Some(plan))
}

pub(super) fn stage(
    user: &Account,
    package: Package,
    home: &str,
    old: Option<&str>,
    mobile: bool,
) -> Result<Plan> {
    require(!exists(&user.base.join(PLAN))?, "PENDING_SWITCH")?;
    let (active, enable) = if let Some(token) = old {
        require(unit_token(user)? == token, "CHANGED")?;
        let state = service::state(user)?;
        if !mobile {
            require(state.stopped() && state.boot == "disabled", "ACTIVE")?;
        }
        require(state.active() || state.stopped(), "INACTIVE")?;
        let previous = slot(user, token)?;
        if state.active() {
            running(user, &previous, home)?;
        }
        (state.active(), state.enabled())
    } else {
        service::absent(user)?;
        (mobile, mobile && service::linger()?)
    };
    let initial = home.is_empty();
    if initial {
        require(
            old.is_none() && !exists(&user.root)? && !exists(&user.base.join("identity.env"))?,
            "EXISTING_HOME",
        )?;
    } else {
        require(user.identity()? == home, "IDENTITY")?;
    }
    user.ensure(UNIT_DIR)?;
    let next = package.stage(user)?;
    let home = if initial {
        let folder = user.base.join("slots").join(&next);
        let fresh = folder.join("initial");
        let value: crate::HostReceipt =
            serde_json::from_value(host(&folder.join(PROGRAM), "init", &fresh, None, None)?)?;
        require(
            value.protocol == PROTOCOL && hex(&value.home, 32),
            "IDENTITY",
        )?;
        sync(&folder)?;
        value.home
    } else {
        home.to_owned()
    };
    let plan = Plan {
        active,
        enable,
        home,
        initial,
        next,
        old: old.map(str::to_owned),
    };
    write_atomic(&user.base, PLAN, &encode(&plan)?)?;
    Ok(plan)
}
fn activate_home(user: &Account, plan: &Plan) -> Result<()> {
    if plan.initial {
        let folder = user.base.join("slots").join(&plan.next);
        let fresh = folder.join("initial");
        if exists(&fresh)? {
            private(&fresh)?;
            require(
                !exists(&user.root)? && !exists(&user.base.join("identity.env"))?,
                "EXISTING_HOME",
            )?;
            fs::rename(&fresh, &user.root)?;
            sync(&user.base)?;
            sync(&folder)?;
        }
        private(&user.root)?;
        if !exists(&user.base.join("identity.env"))? {
            write_atomic(
                &user.base,
                "identity.env",
                format!("{IDENTITY}={}\n", plan.home).as_bytes(),
            )?;
        }
    }
    require(user.identity()? == plan.home, "IDENTITY")
}
pub(super) fn finish(user: &Account, plan: &Plan, rollback: bool) -> Result<()> {
    let wanted = if rollback {
        plan.old
            .as_deref()
            .ok_or_else(|| Failure::new("switch", "NO_PREVIOUS"))?
    } else {
        &plan.next
    };
    let program = slot(user, wanted)?;
    activate_home(user, plan)?;
    let current = if exists(&user.unit)? {
        Some(unit_token(user)?)
    } else {
        None
    };
    require(
        current == plan.old || current.as_ref() == Some(&plan.next),
        "FOREIGN_UNIT",
    )?;
    if let Some(token) = current.as_deref() {
        service::control("daemon-reload")?;
        let state = service::state(user)?;
        match state.phase.as_str() {
            "failed" => service::control("reset-failed")?,
            "active" => {
                running(user, &slot(user, token)?, &plan.home)?;
                if token != wanted || !plan.active {
                    service::stop(user)?;
                }
            }
            "inactive" => require(state.stopped(), "UNCLEAN_EXIT")?,
            _ => return Err(Failure::new("switch", "BUSY")),
        }
    } else {
        service::absent(user)?;
    }
    if current.as_deref() != Some(wanted) {
        service::publish(user, wanted)?;
    }
    if plan.active {
        service::control("start")?;
        running(user, &program, &plan.home)?;
    } else {
        require(service::state(user)?.stopped(), "ACTIVE")?;
        let observed: crate::HostReceipt = serde_json::from_value(host(
            &program,
            "check-home",
            &user.root,
            Some(&plan.home),
            None,
        )?)?;
        require(
            observed.protocol == PROTOCOL && observed.home == plan.home,
            "IDENTITY",
        )?;
    }
    let boot = if plan.enable { "enabled" } else { "disabled" };
    if service::state(user)?.boot != boot {
        service::set_boot(user, plan.enable)?;
    }
    access::refresh(user, wanted)?;
    fs::remove_file(user.base.join(PLAN))?;
    sync(&user.base)
}

pub(super) fn install(user: &Account, package: Package, initialize: bool) -> Result<Value> {
    let pin = package.pin.clone();
    let previous = if exists(&user.unit)? {
        Some(unit_token(user)?)
    } else {
        None
    };
    let current = if initialize {
        String::new()
    } else {
        user.identity()?
    };
    let plan = stage(user, package, &current, previous.as_deref(), false)?;
    finish(user, &plan, false)?;
    Ok(json!({"installed":true,"home":plan.home,"arch":ARCH,"manifest":pin,"active":false}))
}
