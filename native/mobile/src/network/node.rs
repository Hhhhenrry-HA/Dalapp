use super::{Bridge, Code, Node};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};
use percent_encoding::percent_decode_str;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::collections::{BTreeMap, HashSet};
use url::Url;

// Only a single outbound may enter the core, never imported listeners, scripts,
// provider references, local paths, rules or routing instructions.
const ALLOWED: &str = "name type server port uuid password username cipher alterId udp tls skip-cert-verify servername sni network flow client-fingerprint ip-version fingerprint alpn tfo congestion-controller ws-opts grpc-opts reality-opts packet-encoding udp-relay-mode disable-sni reduce-rtt obfs obfs-password up down ports hop-interval plugin plugin-opts smux http-opts h2-opts xudp packet-addr encryption global-padding authenticated-length token headers udp-over-tcp udp-over-tcp-version dialer-ip-version";
const LIMIT: usize = 65536;
fn safe(value: &Value, depth: u8) -> bool {
    if depth > 5 {
        return false;
    }
    match value {
        Value::Object(o) => o.iter().all(|(key, v)| {
            !matches!(
                key.to_ascii_lowercase().as_str(),
                "private-key" | "certificate" | "dialer-proxy" | "path-file"
            ) && safe(v, depth + 1)
        }),
        Value::Array(a) => a.iter().all(|v| safe(v, depth + 1)),
        Value::String(s) => !s.chars().any(char::is_control),
        Value::Bool(_) | Value::Number(_) => true,
        _ => false,
    }
}

pub(super) fn node(source: &str, mut config: Value) -> Option<Node> {
    let object = config.as_object_mut()?;
    if !object
        .keys()
        .all(|k| ALLOWED.split_ascii_whitespace().any(|f| f == k))
    {
        return None;
    }
    let name = object.remove("name");
    if !safe(&config, 0) {
        return None;
    }
    let present = |k: &str| config[k].as_str().is_some_and(|s| !s.trim().is_empty());
    let valid = match config["type"].as_str()? {
        "ss" => present("cipher") && present("password"),
        "vmess" | "vless" => present("uuid"),
        "trojan" | "hysteria2" => present("password"),
        "tuic" => present("token") || (present("uuid") && present("password")),
        "http" | "socks5" => true,
        _ => false,
    };
    let host = config["server"].as_str()?;
    let port = config["port"]
        .as_u64()
        .or_else(|| config["port"].as_str()?.parse().ok())?;
    if !valid
        || host.is_empty()
        || host
            .chars()
            .any(|c| c.is_whitespace() || "/@?#\\".contains(c))
        || !(1..=65535).contains(&port)
        || (host.contains(':') && host.parse::<std::net::Ipv6Addr>().is_err())
    {
        return None;
    }
    let encoded = serde_json::to_vec(&config).ok()?;
    if encoded.len() > LIMIT {
        return None;
    }
    let digest = URL_SAFE_NO_PAD.encode(Sha256::digest(encoded));
    let name = name
        .as_ref()
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| s.chars().take(256).collect())
        .unwrap_or_else(|| format!("{host}:{port}"));
    Some(Node {
        id: format!("{source}:{digest}"),
        name,
        source_id: source.into(),
        reality_pq: None,
        config,
    })
}

fn decode(s: &str) -> Option<String> {
    Some(percent_decode_str(s).decode_utf8().ok()?.into_owned())
}
fn base64(s: &str) -> Option<String> {
    let ascii = s.trim_end_matches('=').replace('+', "-").replace('/', "_");
    String::from_utf8(URL_SAFE_NO_PAD.decode(ascii).ok()?).ok()
}
fn transport(
    c: &mut Value,
    kind: Option<&str>,
    host: Option<&str>,
    path: Option<&str>,
    service: Option<&str>,
) -> Option<()> {
    match kind {
        None | Some("" | "tcp") => return Some(()),
        Some("ws") => {
            c["ws-opts"] = json!({});
            if let Some(path) = path {
                c["ws-opts"]["path"] = json!(path);
            }
            if let Some(host) = host {
                c["ws-opts"]["headers"] = json!({"Host":host});
            }
        }
        Some("grpc") => c["grpc-opts"] = json!({"grpc-service-name":service.unwrap_or_default()}),
        _ => return None,
    }
    c["network"] = json!(kind);
    Some(())
}
fn vmess(data: &str, label: &str) -> Option<Value> {
    let doc: Value = serde_json::from_str(&base64(data)?).ok()?;
    let field = |key: &str| doc[key].as_str().filter(|s| !s.is_empty());
    let port = doc["port"]
        .as_u64()
        .or_else(|| field("port")?.parse().ok())?;
    let mut c = json!({"type":"vmess","name":if label.is_empty(){field("ps").unwrap_or("")}else{label},
        "server":field("add")?,"port":port,"uuid":field("id")?,"cipher":field("scy").unwrap_or("auto"),
        "tls":matches!(field("tls"),Some("tls"|"true")),"alterId":doc["aid"].as_u64().or_else(||field("aid")?.parse().ok()).unwrap_or(0)});
    if let Some(sni) = field("sni") {
        c["servername"] = json!(sni);
    }
    if let Some(fp) = field("fp") {
        c["client-fingerprint"] = json!(fp);
    }
    transport(
        &mut c,
        field("net"),
        field("host"),
        field("path"),
        field("path"),
    )?;
    Some(c)
}

pub(super) fn share(input: &str) -> Option<Value> {
    if input.len() > LIMIT || input.chars().any(char::is_control) {
        return None;
    }
    let (scheme, raw) = input.split_once("://")?;
    let lower = scheme.to_ascii_lowercase();
    let kind = match lower.as_str() {
        "socks" => "socks5",
        "hy2" => "hysteria2",
        "https" => "http",
        s => s,
    };
    let (body, label) = raw.split_once('#').unwrap_or((raw, ""));
    let label = decode(label)?;
    if kind == "vmess" {
        return vmess(body, &label);
    }
    let (authority, query) = body.split_once('?').unwrap_or((body, ""));
    let legacy = kind == "ss" && !authority.contains('@');
    let decoded = if legacy {
        base64(authority)?
    } else {
        authority.to_owned()
    };
    let (user, server) = decoded.rsplit_once('@').unwrap_or(("", &decoded));
    let url = Url::parse(&format!("node://{server}")).ok()?;
    if !matches!(url.path(), "" | "/") || !url.username().is_empty() {
        return None;
    }
    let address = url.host_str()?.trim_matches(['[', ']']);
    let (account, password) = user.split_once(':').unwrap_or((user, ""));
    let mut c = json!({"type":kind,"server":address,"port":url.port()?,"name":label});
    let params: BTreeMap<_, _> = query
        .split('&')
        .filter_map(|p| p.split_once('='))
        .map(|(k, v)| Some((decode(k)?, decode(v)?)))
        .collect::<Option<_>>()?;
    let get = |k: &str| params.get(k).map(String::as_str);
    if let Some(sni) = get("sni") {
        c[if kind == "vless" { "servername" } else { "sni" }] = json!(sni);
    }
    if let Some(alpn) = get("alpn") {
        c["alpn"] = json!(alpn.split(',').collect::<Vec<_>>());
    }
    if get("insecure") == Some("1") || get("allowInsecure") == Some("1") {
        c["skip-cert-verify"] = json!(true);
    }
    match kind {
        "http" | "socks5" => {
            if !account.is_empty() {
                c["username"] = json!(decode(account)?);
            }
            if !password.is_empty() {
                c["password"] = json!(decode(password)?);
            }
            if lower == "https" || get("tls") == Some("true") {
                c["tls"] = json!(true);
            }
        }
        "vless" | "trojan" => {
            c[if kind == "vless" { "uuid" } else { "password" }] = json!(decode(account)?);
            if let Some(flow) = get("flow") {
                c["flow"] = json!(flow);
            }
            if let Some(fp) = get("fp") {
                c["client-fingerprint"] = json!(fp);
            }
            if kind == "vless" {
                c["tls"] = json!(matches!(get("security"), Some("tls" | "reality")));
            }
            if get("security") == Some("reality") {
                c["reality-opts"] = json!({"public-key":get("pbk").filter(|s|!s.is_empty())?,"short-id":get("sid").unwrap_or("")});
                if get("fp").is_none() {
                    c["client-fingerprint"] = json!("chrome");
                }
            }
            transport(
                &mut c,
                get("type"),
                get("host"),
                get("path"),
                get("serviceName"),
            )?;
        }
        "ss" => {
            if get("plugin").is_some() {
                return None;
            }
            let pair = if legacy {
                user.into()
            } else if user.contains(':') {
                decode(user)?
            } else {
                base64(user)?
            };
            let (cipher, password) = pair.split_once(':')?;
            c["cipher"] = json!(cipher);
            c["password"] = json!(password);
        }
        "hysteria2" => {
            c["password"] = json!(decode(user)?);
            for k in ["obfs", "obfs-password"] {
                if let Some(v) = get(k) {
                    c[k] = json!(v);
                }
            }
        }
        "tuic" => {
            c["uuid"] = json!(decode(account)?);
            c["password"] = json!(decode(password)?);
            if let Some(v) = get("congestion_control") {
                c["congestion-controller"] = json!(v);
            }
            if let Some(v) = get("udp_relay_mode") {
                c["udp-relay-mode"] = json!(v);
            }
        }
        _ => return None,
    }
    Some(c)
}

const FIELDS: &[(&str, &str, &str)] = &[
    ("SERVER", "", "server"),
    ("PORT", "", "port"),
    ("USERNAME", "", "username"),
    ("PASSWORD", "", "password"),
    ("UUID", "", "uuid"),
    ("TOKEN", "", "token"),
    ("CIPHER", "", "cipher"),
    ("SNI", "", "sni"),
    ("SERVER_NAME", "", "servername"),
    ("FLOW", "", "flow"),
    ("FINGERPRINT", "", "client-fingerprint"),
    ("PUBLIC_KEY", "reality-opts", "public-key"),
    ("SHORT_ID", "reality-opts", "short-id"),
    ("WS_PATH", "ws-opts", "path"),
    ("GRPC_SERVICE", "grpc-opts", "grpc-service-name"),
    ("OBFS_PASSWORD", "", "obfs-password"),
];
pub(super) fn fields(c: &Value) -> BTreeMap<String, String> {
    let mut out = BTreeMap::new();
    for &(name, group, key) in FIELDS {
        let value = if group.is_empty() {
            &c[key]
        } else {
            &c[group][key]
        };
        let kind = c["type"].as_str().unwrap_or_default();
        if name == "SNI" && kind == "vmess" {
            continue;
        }
        if value.is_null()
            && !match name {
                "USERNAME" | "PASSWORD" => matches!(kind, "http" | "socks5"),
                "SERVER_NAME" => {
                    (kind == "vless" && c["sni"].is_null())
                        || (kind == "vmess" && (c["tls"] == true || !c["sni"].is_null()))
                }
                "SNI" => {
                    kind != "vless"
                        && c["servername"].is_null()
                        && (c["tls"] == true || matches!(kind, "trojan" | "tuic" | "hysteria2"))
                }
                "WS_PATH" => c["network"] == "ws",
                "PUBLIC_KEY" | "SHORT_ID" | "FINGERPRINT" => c["reality-opts"].is_object(),
                _ => false,
            }
        {
            continue;
        }
        let text = match value {
            Value::Null => String::new(),
            Value::String(text) => text.clone(),
            Value::Number(n) => n.to_string(),
            _ => continue,
        };
        out.insert(name.to_owned(), text);
    }
    out
}
pub(super) fn edited(
    original: &Value,
    edit: &BTreeMap<String, String>,
    link: Option<&str>,
) -> Bridge<Value> {
    if let Some(link) = link {
        return share(link.trim()).ok_or(Code::Invalid);
    }
    let mut next = original.clone();
    let available = fields(original);
    for (k, text) in edit {
        if !available.contains_key(k) {
            return Err(Code::Invalid);
        }
        let &(_, group, key) = FIELDS
            .iter()
            .find(|(id, _, _)| id == k)
            .ok_or(Code::Invalid)?;
        let parent = if group.is_empty() {
            &mut next
        } else {
            &mut next[group]
        };
        if text.is_empty() {
            if let Some(obj) = parent.as_object_mut() {
                obj.remove(key);
            }
        } else if key == "port" {
            parent[key] = json!(text.parse::<u16>().map_err(|_| Code::Invalid)?);
        } else {
            parent[key] = json!(text);
        }
    }
    Ok(next)
}
pub(super) fn import(
    source: &str,
    input: &str,
    yaml: impl FnOnce(&str) -> Bridge<Value>,
) -> Bridge<(Vec<Node>, usize)> {
    let text = input.trim().trim_start_matches('\u{feff}');
    let decoded;
    let raw = if text.contains(':') {
        text
    } else {
        decoded = base64(&text.split_whitespace().collect::<String>()).ok_or(Code::Invalid)?;
        &decoded
    };
    let entries: Vec<_> =
        if raw.starts_with('{') || raw.lines().any(|l| l.trim_start().starts_with("proxies:")) {
            let mut root = if raw.starts_with('{') {
                serde_json::from_str(raw).or_else(|_| yaml(raw))?
            } else {
                yaml(raw)?
            };
            root["proxies"]
                .take()
                .as_array()
                .ok_or(Code::Invalid)?
                .iter()
                .take(257)
                .cloned()
                .collect()
        } else {
            raw.lines()
                .map(str::trim)
                .filter(|s| !s.is_empty() && !s.starts_with('#'))
                .take(257)
                .map(|s| share(s).unwrap_or_default())
                .collect()
        };
    if entries.len() > 256 {
        return Err(Code::Budget);
    }
    let mut seen = HashSet::new();
    let count = entries.len();
    let nodes: Vec<_> = entries
        .into_iter()
        .filter_map(|v| node(source, v))
        .filter(|node| seen.insert(node.id.clone()))
        .collect();
    if nodes.is_empty() {
        return Err(Code::Invalid);
    }
    let skipped = count - nodes.len();
    Ok((nodes, skipped))
}
