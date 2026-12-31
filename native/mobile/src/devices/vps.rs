//! Owner-only VPS management. Never exposed to an assistant or a shell grant.
use super::{
    Account, Pipe, Settings, field, installed_account, local, local_permission, save, ssh,
};
use dalapp_kernel::{Credential, Error, Result};
use dalapp_resident::Intent;
use jni::{
    JNIEnv,
    objects::{JObject, JValue},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fmt::Write,
    time::{Duration, Instant},
};

#[derive(Clone, Serialize, Deserialize)]
pub(super) struct Grant {
    pub(super) secret: String,
    pub(super) home: String,
    #[serde(default)]
    pub(super) book: super::peers::Book,
}

impl Grant {
    pub(super) fn issue(home: &str) -> Result<Self> {
        let key = Credential::issue()?;
        let mut secret = String::with_capacity(64);
        for byte in key.key_bytes() {
            write!(secret, "{byte:02x}").expect("writing into String");
        }
        Ok(Self {
            secret,
            home: home.to_owned(),
            book: Default::default(),
        })
    }
}

pub(super) fn sources() -> String {
    macro_rules! manager {
        ($($name:literal),+) => {
            json!({$($name: include_str!(concat!("../../../distribution/", $name)).replace("\r\n", "\n")),+})
        };
    }
    manager!(
        "release.py",
        "layout.py",
        "linux_runtime.py",
        "user_service.py",
        "hostctl.py",
        "phone_switch.py",
        "root_bridge.py",
        "phone.py",
        "family.py",
        "dalapp-host.service.in"
    )
    .to_string()
}

pub(super) fn persist(s: &mut Settings<'_, '_, '_>, account: &Account) -> Result<()> {
    let previous = s.accounts.insert(account.id(), account.clone());
    local(s.handle, s.home, |_| {
        save(s.env, s.vault, &s.key, &s.accounts)
    })?;
    if let Some(old) = previous {
        super::peers::letters::retire(s, &old, account.management.as_ref())?;
    }
    Ok(())
}

fn transfer(
    env: &mut JNIEnv,
    vault: &JObject,
    arch: &str,
    pipe: &Pipe,
    cancel: &dyn Fn() -> bool,
) -> Result<()> {
    let opened = env.with_local_frame(4, |env| -> jni::errors::Result<_> {
        let target = env.new_string(arch)?;
        let stream = env
            .call_method(
                vault,
                "open",
                "(Ljava/lang/String;)Ljava/io/InputStream;",
                &[JValue::Object(&target)],
            )?
            .l()?;
        env.new_global_ref(stream)
    });
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Content);
    }
    let stream = opened.map_err(|_| Error::Content)?;
    let result = (|| {
        let bytes = env.new_byte_array(64 * 1024).map_err(|_| Error::Storage)?;
        let deadline = Instant::now() + Duration::from_secs(540);
        loop {
            if cancel() || pipe.retired() || Instant::now() >= deadline {
                return Err(Error::Stale);
            }
            let n = env
                .call_method(stream.as_obj(), "read", "([B)I", &[JValue::Object(&bytes)])
                .and_then(|v| v.i())
                .map_err(|_| Error::Content)?;
            if n == -1 {
                return Ok(());
            }
            let block = env.convert_byte_array(&bytes).map_err(|_| Error::Content)?;
            pipe.write(block.get(..n as usize).ok_or(Error::Content)?)?;
        }
    })();
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
    }
    let closed = env.call_method(stream.as_obj(), "close", "()V", &[]);
    if env.exception_check().unwrap_or(true) {
        let _ = env.exception_clear();
        return Err(Error::Content);
    }
    closed.map_err(|_| Error::Content)?;
    result
}

fn exchange(
    s: &mut Settings<'_, '_, '_>,
    account: &Account,
    body: &Value,
    arch: &Value,
    cancel: &dyn Fn() -> bool,
) -> Result<Value> {
    let (mut pipe, status) = Pipe::manager(&s.devices.0.network, account, cancel)?;
    if status["status"] != "connected" {
        return Ok(status);
    }
    let reply = pipe.request(body, cancel)?;
    if let Some(target) = reply["upload"].as_str() {
        if !matches!(body["method"].as_str(), Some("install" | "upgrade"))
            || Some(target) != arch.as_str()
        {
            return Err(Error::Denied);
        }
        if let Err(error) = transfer(s.env, s.vault, target, &pipe, cancel) {
            return match error {
                Error::Content => Ok(json!({"status":"error","code":"PACKAGE"})),
                _ => Ok(json!({"status":"error","code":"UPLOAD"})),
            };
        }
        if cancel() {
            return Err(Error::Stale);
        }
        pipe.write(b"commit\n")?;
        return serde_json::from_slice(&pipe.line(cancel)?).map_err(|_| Error::Unconfirmed);
    }
    Ok(reply)
}

pub(super) fn request(s: &mut Settings<'_, '_, '_>, req: &Value) -> Result<Value> {
    let id = field(req, "account")?;
    let mut account = installed_account(&s.accounts, req)
        .filter(|a| a.verified(id))
        .cloned()
        .ok_or(Error::Stale)?;
    if req["lan"] != true
        && let Some(permission) = local_permission(&account.host)
    {
        return Ok(permission);
    }
    let method = field(req, "method")?;
    let read = match method {
        "inspect" | "logs" => true,
        "web-admin" => matches!(req["data"]["op"].as_str(), Some("list" | "scan")),
        "request" => serde_json::from_value::<Intent>(req["data"].clone())
            .map_err(|_| Error::Invalid)?
            .phone_read()
            .ok_or(Error::Denied)?,
        "protect-local" | "install" | "upgrade" | "resume" | "rollback" | "authorize"
        | "revoke" | "start" | "stop" | "restart" | "enable" | "disable" | "uninstall"
        | "configure-service" | "remove-service" | "configure-resource" | "remove-resource" => {
            false
        }
        _ => return Err(Error::Denied),
    };
    let seen = &req["seen"];
    let home = seen["home"].as_str().unwrap_or("");
    if matches!(method, "install" | "upgrade") && field(req, "manifest")?.is_empty() {
        return Ok(json!({"status":"error","code":"PACKAGE"}));
    }
    if method == "authorize" || (method == "install" && home.is_empty()) {
        // Retain proof before sending: a lost acknowledgement is resolved by inspect.
        if seen["authorized"] != false {
            return Err(Error::Stale);
        }
        account.management = Some(Grant::issue(home)?);
        persist(s, &account)?;
    } else if !matches!(method, "inspect" | "protect-local")
        && !account
            .management
            .as_ref()
            .is_some_and(|g| g.home == home && !home.is_empty())
    {
        return Err(Error::Denied);
    }
    let body = json!({"method":method, "home":home, "slot":seen["slot"], "switch":seen["switch"],
        "legacy":seen["legacy"],
        "protect":seen["protect"], "isolated":seen["isolated"],
        "generation":seen["generation"], "replace":seen["linked"], "manifest":req["manifest"],
        "secret":account.management.as_ref().map(|g| &g.secret), "data":req["data"]});
    let network = s.devices.0.network.clone();
    let epoch = network.route_epoch().map_err(|_| Error::Denied)?;
    let vm = s.env.get_java_vm().map_err(|_| Error::Storage)?;
    let vault = s.vault;
    let cancel = || {
        network.route_epoch().ok() != Some(epoch)
            || vm
                .attach_current_thread()
                .ok()
                .and_then(|mut env| {
                    env.call_method(vault, "cancelled", "()Z", &[])
                        .and_then(|v| v.z())
                        .ok()
                })
                .unwrap_or(true)
    };
    let mut waits = ssh::BACKOFF.into_iter();
    let mut reply = loop {
        let result = exchange(s, &account, &body, &seen["arch"], &cancel);
        let disconnected = match &result {
            Ok(value) => value["status"] == "connection",
            Err(Error::Io(_) | Error::Unconfirmed) => true,
            _ => false,
        };
        if read
            && disconnected
            && let Some(delay) = waits.next()
        {
            ssh::pause(delay, &cancel)?;
            continue;
        }
        match result {
            Ok(value) => break value,
            Err(_) if read && disconnected => return Ok(json!({"status":"connection"})),
            Err(_) if !read => return Ok(json!({"status":"error","code":"UNCONFIRMED"})),
            Err(e) => return Err(e),
        }
    };
    if reply["status"] == "ok" {
        match method {
            "request"
                if matches!(
                    req["data"]["action"].as_str(),
                    Some("create" | "delete_contact" | "set_profile")
                ) =>
            {
                let grant = account.management.as_mut().ok_or(Error::Denied)?;
                grant.book.refresh_friends = true;
                persist(s, &account)?;
            }
            "uninstall" | "revoke" => {
                account.management = None;
                if let Some(profile) = &mut account.profile {
                    profile.handover = None;
                }
                persist(s, &account)?;
            }
            "inspect" => {
                let value = &mut reply["value"];
                if value["home"] == ""
                    && let Some(roster) = account.profile.as_ref().and_then(|p| p.handover.as_ref())
                    && value["legacy"] != roster.server
                {
                    return Ok(json!({"status":"error","code":"OLD_IDENTITY"}));
                }
                // An explicit visit to this pinned SSH host can recover a missing
                // 41 directory. Names are not an authorization to open chat.
                if value["home"] == ""
                    && let Some(server) = value["legacy"].as_str().filter(|s| !s.is_empty())
                {
                    let people: Vec<String> = serde_json::from_value(value["people"].clone())
                        .map_err(|_| Error::Content)?;
                    if account.profile.is_none() {
                        account.profile = Some(super::Profile {
                            key: super::peers::id()?,
                            number: 1,
                            handover: None,
                        });
                    }
                    let profile = account.profile.as_mut().ok_or(Error::Storage)?;
                    if profile.handover.as_ref().is_none_or(|r| r.people != people) {
                        profile.handover = Some(super::upgrade37::Roster {
                            server: server.to_owned(),
                            people,
                        });
                        account.management = None;
                        persist(s, &account)?;
                    }
                }
                if value["authorized"] == true {
                    let grant = account.management.as_mut().ok_or(Error::Denied)?;
                    let observed = field(value, "home")?;
                    if !grant.home.is_empty() && grant.home != observed {
                        value["authorized"] = json!(false);
                    } else if grant.home.is_empty()
                        || account
                            .profile
                            .as_ref()
                            .is_some_and(|p| p.handover.is_some())
                    {
                        grant.home = observed.to_owned();
                        if let Some(profile) = &mut account.profile {
                            profile.handover = None;
                        }
                        persist(s, &account)?;
                    }
                } else if account.management.is_some() {
                    account.management = None;
                    persist(s, &account)?;
                }
                let pin = field(req, "manifest")?;
                value["bundled"] = json!(!pin.is_empty());
                value["update"] = json!(!pin.is_empty() && value["manifest"] != pin);
            }
            _ => {}
        }
    }
    Ok(reply)
}
