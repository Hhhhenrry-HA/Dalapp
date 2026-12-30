//! Domain classification precedes resolution. No overseas hostname enters
//! this resolver. The original host remains the TLS identity and Host header.
use dalapp_resident::{
    Dispatch::{self, NotSent},
    HttpRequest,
};
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    io::Read,
    net::{IpAddr, ToSocketAddrs},
    sync::{Arc, atomic::AtomicBool},
};

pub(crate) fn lan(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(ip) => ip.is_private(),
        IpAddr::V6(ip) => {
            ip.is_unique_local()
                && !matches!(
                    ip.segments(),
                    [0xfd00, 0xec2, 0, 0, 0, 0, 0, 0x254] | [0xfd20, 0xce, 0, 0, 0, 0, 0, 0x254]
                )
        }
    }
}

pub(crate) fn browser_address(ip: IpAddr, private: bool) -> bool {
    let ip = ip.to_canonical();
    public(ip) || private && (lan(ip) || ip.is_loopback())
}

pub(crate) fn public(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(ip) => {
            !ip.is_private()
                && !ip.is_loopback()
                && !ip.is_link_local()
                && !ip.is_documentation()
                && !matches!(
                    ip.octets(),
                    [0 | 224..=255, ..]
                        | [100, 64..=127, ..]
                        | [168, 63, 129, 16]
                        | [192, 0, 0, _]
                        | [192, 88, 99, _]
                        | [198, 18..=19, ..]
                )
        }
        IpAddr::V6(ip) => {
            matches!(ip.segments()[0], 0x2000..=0x3fff)
                && !matches!(
                    ip.segments(),
                    [0x2002, ..] | [0x2001, 0..=0x1ff | 0xdb8, ..] | [0x3fff, 0..=0x0fff, ..]
                )
        }
    }
}

pub(super) fn pinned(host: &str, addresses: &[IpAddr], timeout: Option<u32>) -> String {
    json!({"mode":"direct","host":host,"addresses":addresses,"timeoutMs":timeout}).to_string()
}

fn name(input: &str) -> Result<String, Dispatch> {
    let host = input
        .strip_suffix('.')
        .unwrap_or(input)
        .to_ascii_lowercase();
    let (_, tld) = host.rsplit_once('.').ok_or(NotSent)?;
    if host.len() > 253
        || matches!(tld, "local" | "localhost" | "internal" | "onion")
        || !tld.bytes().any(|c| c.is_ascii_lowercase())
        || host.split('.').any(|s| {
            s.is_empty()
                || s.len() > 63
                || s.starts_with('-')
                || s.ends_with('-')
                || !s.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
        })
    {
        return Err(NotSent);
    }
    Ok(host)
}

pub(super) fn answers(host: &str, kind: u16, body: &[u8]) -> Result<Vec<IpAddr>, Dispatch> {
    let reply: Value = serde_json::from_slice(body).map_err(|_| NotSent)?;
    // AliDNS returns an object; DNS JSON from Cloudflare wraps the same
    // question in a single-element array. Never blend multiple questions.
    let question = match &reply["Question"] {
        Value::Array(items) if items.len() == 1 => &items[0],
        item @ Value::Object(_) => item,
        _ => return Err(NotSent),
    };
    if reply["Status"] != 0
        || reply["TC"] != false
        || question["type"] != kind
        || name(question["name"].as_str().ok_or(NotSent)?)? != host
    {
        return Err(NotSent);
    }
    let Some(section) = reply.get("Answer") else {
        return Ok(vec![]);
    };
    let entries = section
        .as_array()
        .filter(|a| a.len() <= 128)
        .ok_or(NotSent)?;
    let mut aliases = HashMap::new();
    let mut records = Vec::new();
    for entry in entries {
        let owner = name(entry["name"].as_str().ok_or(NotSent)?)?;
        let data = entry["data"].as_str().ok_or(NotSent)?;
        if entry["type"] == 5 {
            let target = name(data)?;
            if aliases
                .insert(owner, target.clone())
                .is_some_and(|prev| prev != target)
            {
                return Err(NotSent);
            }
        } else if entry["type"] == kind {
            let ip: IpAddr = data.parse().map_err(|_| NotSent)?;
            if ip.is_ipv4() != (kind == 1) {
                return Err(NotSent);
            }
            records.push((owner, ip));
        } else {
            return Err(NotSent);
        }
    }
    let mut seen = HashSet::new();
    let mut last = host;
    while let Some(next) = aliases.get(last) {
        if !seen.insert(last) {
            return Err(NotSent);
        }
        last = next;
    }
    if aliases.len() != seen.len() || records.iter().any(|(owner, _)| owner != last) {
        return Err(NotSent);
    }
    Ok(records.into_iter().map(|(_, ip)| ip).collect())
}

pub(super) fn resolve(
    network: &super::Network,
    epoch: u64,
    host: &str,
    cancel: &Arc<AtomicBool>,
) -> Result<Vec<IpAddr>, Dispatch> {
    let mut result = Vec::new();
    if host.ends_with(".local") {
        for addr in (host, 0).to_socket_addrs().map_err(|_| NotSent)? {
            if !lan(addr.ip()) {
                return Err(NotSent);
            }
            result.push(addr.ip());
        }
    } else {
        const MAX: usize = 32768;
        let host = name(host)?;
        let resolver = "dns.alidns.com";
        let route = pinned(
            resolver,
            &[
                IpAddr::from([223, 5, 5, 5]),
                IpAddr::from([0x2400u16, 0x3200, 0, 0, 0, 0, 0, 1]),
            ],
            Some(4000),
        );
        for kind in [1, 28] {
            let url = format!("https://{resolver}/resolve?name={host}&type={kind}");
            let (status, meta, body) = network
                .channel()
                .map_err(|_| NotSent)?
                .web(
                    false,
                    &HttpRequest {
                        url: &url,
                        headers: &[("Accept", "application/json".into())],
                        body: &[],
                        proxy: Some(&route),
                        cancel,
                    },
                    (network, epoch),
                )
                .map_err(|_| NotSent)?;
            if status != 200 || meta["mime"] != "application/json" {
                return Err(NotSent);
            }
            let mut bytes = Vec::new();
            body.take(MAX as u64 + 1)
                .read_to_end(&mut bytes)
                .map_err(|_| NotSent)?;
            if bytes.len() > MAX {
                return Err(NotSent);
            }
            let records = answers(&host, kind, &bytes)?;
            if !records.iter().all(|ip| public(*ip)) {
                return Err(NotSent);
            }
            result.extend(records);
        }
    }
    if result.is_empty() {
        return Err(NotSent);
    }
    Ok(result)
}
