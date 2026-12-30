//! DSH owns its sessions. The phone owns only shortcuts to official web pages.
use super::{field, fingerprint, load_bytes, local_permission, save};
mod events;
use crate::Bridge;
use dalapp_kernel::{Error, Result};
use dalapp_resident::Code;
pub(super) use events::Watch;
use jni::{JNIEnv, objects::JObject};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    net::Ipv4Addr,
    sync::{Arc, atomic::AtomicBool},
};
use url::Url;

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Device {
    root: String,
    name: String,
}

// Deliberately not serializable: a signed URL must never become a bookmark.
struct Launch {
    root: Url,
    initial: Option<String>,
}

fn parse(raw: &str) -> Result<Launch> {
    let text = raw.trim();
    if text.is_empty()
        || text
            .chars()
            .any(|c| c == '\\' || c.is_whitespace() || c.is_control())
    {
        return Err(Error::Invalid);
    }
    let link = if text.contains("://") {
        text.to_owned()
    } else {
        if text.contains('?') || text.starts_with('/') {
            return Err(Error::Invalid);
        }
        let host = text.split([':', '/']).next().ok_or(Error::Invalid)?;
        let scheme = if host.parse::<Ipv4Addr>().is_ok_and(|ip| ip.is_private()) {
            "http"
        } else {
            "https"
        };
        format!("{scheme}://{text}")
    };
    let rest = link.split_once("://").ok_or(Error::Invalid)?.1;
    let authority = rest.split('?').next().ok_or(Error::Invalid)?;
    if authority.is_empty()
        || authority.contains('@')
        || authority.trim_end_matches('/').contains('/')
        || authority.ends_with("//")
        || authority.starts_with('/')
    {
        return Err(Error::Invalid);
    }
    let mut root = Url::parse(&link).map_err(|_| Error::Invalid)?;
    let host = root.host_str().ok_or(Error::Invalid)?;
    let local_http =
        root.scheme() == "http" && host.parse::<Ipv4Addr>().is_ok_and(|ip| ip.is_private());
    if !(root.scheme() == "https" || local_http)
        || root.path() != "/"
        || root.fragment().is_some()
        || root.port() == Some(0)
        || !root.username().is_empty()
        || root.password().is_some()
    {
        return Err(Error::Invalid);
    }
    let initial = if root.query().is_some() {
        let mut pairs = root.query_pairs();
        if !matches!(pairs.next(), Some((k,v)) if k=="token" && !v.trim().is_empty())
            || pairs.next().is_some()
        {
            return Err(Error::Invalid);
        }
        Some(root.to_string())
    } else {
        None
    };
    root.set_query(None);
    Ok(Launch { root, initial })
}

fn valid_name(name: &str) -> bool {
    !name.is_empty() && name.chars().count() <= 40 && !name.chars().any(|c| c.is_control()
        || "?=#%&/\\@".contains(c)
        || matches!(c, '\u{061c}'|'\u{200b}'..='\u{200f}'|'\u{2028}'..='\u{202e}'|'\u{2060}'..='\u{206f}'|'\u{feff}'))
}

fn edit(devices: &mut Vec<Device>, req: &Value, op: &str) -> Result<Value> {
    let root = req["root"].as_str();
    let entry = devices.iter().position(|d| Some(d.root.as_str()) == root);
    match op {
        "remove" => {
            devices.remove(entry.ok_or(Error::Stale)?);
        }
        "rename" => {
            let name = field(req, "name")?.trim();
            if !valid_name(name) {
                return Ok(json!({"status":"name"}));
            }
            devices[entry.ok_or(Error::Stale)?].name = name.to_owned();
        }
        "add" | "login" | "open" => {
            let launch = parse(field(req, if op == "open" { "root" } else { "input" })?)?;
            if op != "add" {
                if root != Some(launch.root.as_str()) {
                    return Ok(json!({"status":"mismatch"}));
                }
                entry.ok_or(Error::Stale)?;
                if op == "login" && launch.initial.is_none() {
                    return Ok(json!({"status":"token"}));
                }
            }
            let device =
                if let Some(i) = devices.iter().position(|d| d.root == launch.root.as_str()) {
                    devices.remove(i)
                } else {
                    let input = field(req, "name")?.trim();
                    let name = if input.is_empty() {
                        launch.root[url::Position::BeforeHost..url::Position::AfterPort]
                            .chars()
                            .take(40)
                            .collect()
                    } else {
                        input.to_owned()
                    };
                    if !valid_name(&name) {
                        return Ok(json!({"status":"name"}));
                    }
                    Device {
                        root: launch.root.to_string(),
                        name,
                    }
                };
            devices.insert(0, device);
            return Ok(json!({"status":"ok","initial":launch.initial}));
        }
        _ => return Err(Error::Invalid),
    }
    Ok(json!({"status":"ok"}))
}

fn checked_root(root: &str) -> Result<Url> {
    let url = parse(root)?.root;
    if url.as_str() != root {
        return Err(Error::Invalid);
    }
    Ok(url)
}

pub(crate) fn request(
    env: &mut JNIEnv,
    handle: i64,
    home: &str,
    vault: &JObject,
    req: &Value,
) -> Bridge<Value> {
    let slot = crate::slot()?;
    if slot.resident(handle)?.identity() != home {
        return Err(Code::Denied);
    }
    let op = field(req, "op")?;
    if matches!(op, "event" | "detach") {
        let devices = slot.devices.as_ref().ok_or(Code::Unavailable)?;
        let mut watches = devices.0.notifications.lock().map_err(|_| Code::Storage)?;
        let token = field(req, "watch")?;
        if op == "detach" {
            let Some(mut watch) = watches.remove(token) else {
                return Ok(json!({"actions":[]}));
            };
            return Ok(watch.close());
        }
        let watch = watches.get_mut(token).ok_or(Code::Stale)?;
        return watch.receive(req).map_err(Code::from);
    }
    let key = format!("dsh:{home}");
    let mut devices: Vec<Device> = match load_bytes(env, vault, &key)? {
        Some(data) => serde_json::from_slice(&data).map_err(|_| Code::Storage)?,
        None => vec![],
    };
    if devices
        .iter()
        .any(|d| !valid_name(&d.name) || checked_root(&d.root).is_err())
    {
        return Err(Code::Storage);
    }
    if op == "watch" {
        let root = field(req, "root")?;
        let token = field(req, "watch")?;
        if !devices.iter().any(|d| d.root == root) || token.len() != 36 {
            return Err(Code::Stale);
        }
        let state = slot.devices.as_ref().ok_or(Code::Unavailable)?;
        let mut watches = state.0.notifications.lock().map_err(|_| Code::Storage)?;
        let watch = Watch::new(root);
        watches.insert(token.to_owned(), watch);
        return Ok(json!({"device":fingerprint(root)}));
    }
    if op == "notice" {
        let key = field(req, "device")?;
        let target = devices.iter().find(|d| fingerprint(&d.root) == key);
        return Ok(json!({"status":"ok","devices":devices,"selected":target}));
    }
    if op == "route" {
        let root = field(req, "root")?;
        if !devices.iter().any(|d| d.root == root) {
            return Err(Code::Stale);
        }
        let url = checked_root(root)?;
        if req["lan"] != true
            && let Some(prompt) = local_permission(url.host_str().ok_or(Code::Invalid)?)
        {
            return Ok(prompt);
        }
        let network = slot.network.clone().ok_or(Code::Unavailable)?;
        drop(slot);
        network.channel()?;
        let route = network.web_route(
            &url,
            true,
            true,
            network.route_epoch()?,
            &Arc::new(AtomicBool::new(false)),
        )?;
        return Ok(json!({"status":"ok","route":route}));
    }
    let mut result = if op == "list" {
        json!({"status":"ok"})
    } else {
        let result = edit(&mut devices, req, op)?;
        if result["status"] != "ok" {
            return Ok(result);
        }
        save(env, vault, &key, &devices)?;
        result
    };
    result["devices"] = json!(devices);
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_launch_is_not_a_saved_device_or_a_cross_server_login() {
        let mut devices = vec![];
        for token in ["first-secret", "second-secret"] {
            let request = json!({"input":format!("https://a.example/?token={token}"),"name":"A"});
            let result = edit(&mut devices, &request, "add").unwrap();
            assert_eq!(result["initial"], request["input"]);
        }
        let saved = json!([{"name":"A","root":"https://a.example/"}]);
        assert_eq!(json!(devices), saved);
        let wrong = json!({"root":"https://a.example/","input":"https://b.example/?token=secret"});
        assert_eq!(
            edit(&mut devices, &wrong, "login").unwrap()["status"],
            "mismatch"
        );
        assert_eq!(json!(devices), saved);
        for invalid in [
            "https://a.example/path?token=a",
            "https://user@a.example/",
            "https://a.example/?token=a&token=b",
            "http://a.example/?token=a",
        ] {
            assert!(parse(invalid).is_err());
        }
    }
}
