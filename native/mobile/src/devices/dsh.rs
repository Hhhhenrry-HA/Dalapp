//! DSH owns its sessions. The phone owns only shortcuts to official web pages.
use super::{field, fingerprint, load_bytes, permission_host, save};
mod events;
use crate::{
    Bridge,
    network::{WebGateway, WebRoute},
};
use dalapp_kernel::{Error, Result};
use dalapp_resident::Code;
pub(super) use events::Watch;
use jni::{JNIEnv, objects::JObject};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{
    net::Ipv4Addr,
    sync::{Arc, atomic::AtomicBool},
};
use url::Url;

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub(crate) enum DshCommand {
    List,
    Notice {
        device: String,
    },
    Open {
        root: String,
    },
    Add {
        name: String,
        input: String,
    },
    Login {
        root: String,
        input: String,
    },
    Rename {
        root: String,
        name: String,
    },
    Remove {
        root: String,
    },
    Route {
        root: String,
        lan: bool,
    },
    Watch {
        root: String,
        watch: String,
    },
    Detach {
        watch: String,
    },
    Event {
        watch: String,
        foreground: bool,
        packet: Option<String>,
    },
}

#[derive(Clone, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Device {
    root: String,
    name: String,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum DshDeviceStatus {
    Ok,
    Token,
    Mismatch,
    Name,
}

#[derive(Serialize)]
struct DshDeviceReply {
    status: DshDeviceStatus,
    #[serde(skip_serializing_if = "Option::is_none")]
    devices: Option<Vec<Device>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    selected: Option<Device>,
    #[serde(skip_serializing_if = "Option::is_none")]
    initial: Option<String>,
}

impl DshDeviceReply {
    fn new(status: DshDeviceStatus, devices: Option<Vec<Device>>) -> Self {
        Self {
            status,
            devices,
            selected: None,
            initial: None,
        }
    }

    fn output(self, nullable: Option<&str>) -> Bridge<Value> {
        let mut value = serde_json::to_value(self).map_err(|_| Code::Invalid)?;
        // Notice and launch replies include their own nullable field; other operations omit it.
        if let Some(key) = nullable
            && value.get(key).is_none()
        {
            value[key] = Value::Null;
        }
        Ok(value)
    }
}

#[derive(Serialize)]
#[serde(tag = "status", rename_all = "snake_case")]
enum DshRouteReply {
    Permission { host: String },
    Ok { route: WebGateway },
}

enum DeviceEdit {
    Saved,
    Launch(Option<String>),
    Rejected(DshDeviceStatus),
}

#[derive(Serialize)]
struct DshWatchReply {
    device: String,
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

fn edit(devices: &mut Vec<Device>, op: DshCommand) -> Result<DeviceEdit> {
    use DshCommand::*;
    match op {
        Remove { root } => {
            let entry = devices
                .iter()
                .position(|d| d.root == root)
                .ok_or(Error::Stale)?;
            devices.remove(entry);
        }
        Rename { root, name } => {
            let name = name.trim();
            if !valid_name(name) {
                return Ok(DeviceEdit::Rejected(DshDeviceStatus::Name));
            }
            devices
                .iter_mut()
                .find(|d| d.root == root)
                .ok_or(Error::Stale)?
                .name = name.to_owned();
        }
        Add { ref input, .. } | Login { ref input, .. } | Open { root: ref input } => {
            let launch = parse(input)?;
            if let Login { root, .. } | Open { root } = &op {
                if root != launch.root.as_str() {
                    return Ok(DeviceEdit::Rejected(DshDeviceStatus::Mismatch));
                }
                if !devices.iter().any(|d| d.root == *root) {
                    return Err(Error::Stale);
                }
                if matches!(op, Login { .. }) && launch.initial.is_none() {
                    return Ok(DeviceEdit::Rejected(DshDeviceStatus::Token));
                }
            }
            let device =
                if let Some(i) = devices.iter().position(|d| d.root == launch.root.as_str()) {
                    devices.remove(i)
                } else {
                    let Add { name, .. } = &op else {
                        return Err(Error::Stale);
                    };
                    let input = name.trim();
                    let name = if input.is_empty() {
                        launch.root[url::Position::BeforeHost..url::Position::AfterPort]
                            .chars()
                            .take(40)
                            .collect()
                    } else {
                        input.to_owned()
                    };
                    if !valid_name(&name) {
                        return Ok(DeviceEdit::Rejected(DshDeviceStatus::Name));
                    }
                    Device {
                        root: launch.root.to_string(),
                        name,
                    }
                };
            devices.insert(0, device);
            return Ok(DeviceEdit::Launch(launch.initial));
        }
        _ => return Err(Error::Invalid),
    }
    Ok(DeviceEdit::Saved)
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
    op: DshCommand,
) -> Bridge<Value> {
    let slot = crate::slot()?;
    if slot.resident(handle)?.identity() != home {
        return Err(Code::Denied);
    }
    if let DshCommand::Event { watch, .. } | DshCommand::Detach { watch } = &op {
        let devices = slot.devices.as_ref().ok_or(Code::Unavailable)?;
        let mut watches = devices.0.notifications.lock().map_err(|_| Code::Storage)?;
        let actions = if let DshCommand::Event {
            foreground, packet, ..
        } = &op
        {
            let state = watches.get_mut(watch).ok_or(Code::Stale)?;
            state.receive(*foreground, packet.as_deref())?
        } else {
            match watches.remove(watch) {
                Some(mut state) => state.close(),
                None => events::DshNoticeActions::default(),
            }
        };
        return serde_json::to_value(actions).map_err(|_| Code::Invalid);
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
    if let DshCommand::Watch { root, watch: token } = &op {
        let root = root.as_str();
        if !devices.iter().any(|d| d.root == root) || token.len() != 36 {
            return Err(Code::Stale);
        }
        let state = slot.devices.as_ref().ok_or(Code::Unavailable)?;
        let mut watches = state.0.notifications.lock().map_err(|_| Code::Storage)?;
        let watch = Watch::new(root);
        let reply = DshWatchReply {
            device: watch.device().to_owned(),
        };
        watches.insert(token.to_owned(), watch);
        return serde_json::to_value(reply).map_err(|_| Code::Invalid);
    }
    if let DshCommand::Notice { device } = &op {
        let key = device.as_str();
        let target = devices
            .iter()
            .find(|d| fingerprint(&d.root) == key)
            .cloned();
        let mut reply = DshDeviceReply::new(DshDeviceStatus::Ok, Some(devices));
        reply.selected = target;
        return reply.output(Some("selected"));
    }
    if let DshCommand::Route { root, lan } = &op {
        let root = root.as_str();
        if !devices.iter().any(|d| d.root == root) {
            return Err(Code::Stale);
        }
        let url = checked_root(root)?;
        if !*lan && let Some(host) = permission_host(url.host_str().ok_or(Code::Invalid)?) {
            return serde_json::to_value(DshRouteReply::Permission { host })
                .map_err(|_| Code::Invalid);
        }
        let network = slot.network.clone().ok_or(Code::Unavailable)?;
        drop(slot);
        network.channel()?;
        let WebRoute::Native(route) = network.web_route(
            &url,
            true,
            true,
            network.route_epoch()?,
            &Arc::new(AtomicBool::new(false)),
        )?
        else {
            return Err(Code::Denied);
        };
        return serde_json::to_value(DshRouteReply::Ok { route }).map_err(|_| Code::Invalid);
    }
    if matches!(op, DshCommand::List) {
        return DshDeviceReply::new(DshDeviceStatus::Ok, Some(devices)).output(None);
    }
    let initial = match edit(&mut devices, op)? {
        DeviceEdit::Rejected(status) => return DshDeviceReply::new(status, None).output(None),
        DeviceEdit::Launch(initial) => Some(initial),
        DeviceEdit::Saved => None,
    };
    save(env, vault, &key, &devices)?;
    let mut reply = DshDeviceReply::new(DshDeviceStatus::Ok, Some(devices));
    match initial {
        Some(url) => {
            reply.initial = url;
            reply.output(Some("initial"))
        }
        None => reply.output(None),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn signed_launch_is_not_a_saved_device_or_a_cross_server_login() {
        let mut devices = vec![];
        for token in ["first-secret", "second-secret"] {
            let input = format!("https://a.example/?token={token}");
            let result = edit(
                &mut devices,
                DshCommand::Add {
                    input: input.clone(),
                    name: "A".into(),
                },
            )
            .unwrap();
            let DeviceEdit::Launch(initial) = result else {
                panic!("expected a launch reply");
            };
            assert_eq!(initial.as_deref(), Some(input.as_str()));
        }
        let saved = json!([{"name":"A","root":"https://a.example/"}]);
        assert_eq!(json!(devices), saved);
        let wrong = DshCommand::Login {
            root: "https://a.example/".into(),
            input: "https://b.example/?token=secret".into(),
        };
        assert!(matches!(
            edit(&mut devices, wrong).unwrap(),
            DeviceEdit::Rejected(DshDeviceStatus::Mismatch)
        ));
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
