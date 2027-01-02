use super::{Network, Node, TEST, TransportRoute, dns, transport::ProxyServer};
use dalapp_resident::Dispatch;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::{collections::HashSet, net::IpAddr, sync::LazyLock};
use url::Url;

// These are the versioned Android assets shipped with their original notices.
// No DNS query to the system resolver just to decide whether to use a proxy.
struct Rules {
    names: HashSet<&'static str>,
    blocks: Vec<(u128, u32, bool)>,
}
static RULES: LazyLock<Option<Rules>> = LazyLock::new(|| {
    let domains = include_str!("../../product/src/main/assets/china-rules/domains.txt");
    let prefixes = include_str!("../../product/src/main/assets/china-rules/cidr.txt");
    // Pin the canonical, LF-normalized snapshots, not a partial list.
    let signature = |text: &str| crate::fingerprint(&text.replace("\r\n", "\n"));
    if signature(domains) != "4da5aadbd4b50dda93443018650a8cdfc4fa1a03063826f3dc3d51a013da4c87"
        || signature(prefixes) != "d4e42235fe50d2ee20ed60522776d99ad055ae4175a5ee485720214ed645bfe9"
    {
        return None;
    }
    let names = domains.lines().collect();
    let blocks = prefixes
        .lines()
        .map(|line| {
            let (raw, len) = line.split_once('/')?;
            let address: IpAddr = raw.parse().ok()?;
            let width = if address.is_ipv4() { 32_u32 } else { 128 };
            let shift = width.checked_sub(len.parse().ok()?)?;
            Some((bits(address).checked_shr(shift)?, shift, address.is_ipv4()))
        })
        .collect::<Option<Vec<_>>>()?;
    Some(Rules { names, blocks })
});

pub(super) fn available() -> bool {
    RULES.is_some()
}
fn bits(addr: IpAddr) -> u128 {
    match addr {
        IpAddr::V4(a) => u32::from(a).into(),
        IpAddr::V6(a) => u128::from(a),
    }
}
fn domestic(host: &str) -> bool {
    let Some(rules) = RULES.as_ref() else {
        return false;
    };
    let host = host.trim_matches(['[', ']']).trim_end_matches('.');
    if let Ok(ip) = host.parse::<IpAddr>() {
        let ip = ip.to_canonical();
        return rules
            .blocks
            .iter()
            .any(|&(base, shift, v4)| v4 == ip.is_ipv4() && bits(ip) >> shift == base);
    }
    if !host.contains('.') {
        return false;
    }
    if rules.names.contains(format!("F {host}").as_str()) {
        return true;
    }
    let mut name = host;
    loop {
        if rules.names.contains(format!("D {name}").as_str()) {
            return true;
        }
        let Some((_, tail)) = name.split_once('.') else {
            break;
        };
        name = tail;
    }
    false
}

pub(super) enum Selection {
    Direct(Option<(String, Vec<IpAddr>)>),
    Node(Node, Option<bool>),
}

#[derive(PartialEq)]
enum Mode {
    Http,
    Socks,
    Core,
}

impl Node {
    fn mode(&self) -> Mode {
        let c = &self.config;
        // Only a plain HTTP/SOCKS endpoint with no additional TLS or protocol
        // options is equivalent to the platform proxy. Never drop other fields.
        let simple = c.as_object().is_some_and(|o| {
            o.keys().all(|k| {
                matches!(
                    k.as_str(),
                    "type" | "server" | "port" | "username" | "password" | "tls"
                )
            })
        }) && (c["tls"].is_null() || c["tls"] == false);
        match c["type"].as_str() {
            Some("http") if simple => Mode::Http,
            Some("socks5") if simple && c["username"].is_null() && c["password"].is_null() => {
                Mode::Socks
            }
            _ => Mode::Core,
        }
    }
    pub(super) fn requires_core(&self) -> bool {
        self.mode() == Mode::Core
    }
    pub(super) fn route_id(&self, learned: Option<bool>) -> String {
        if self.requires_core() {
            format!("{}:{learned:?}", self.id)
        } else {
            self.id.clone()
        }
    }
    pub(super) fn transport(
        &self,
        learned: Option<bool>,
        timeout_ms: Option<u32>,
    ) -> Result<TransportRoute, Dispatch> {
        let id = self.route_id(learned);
        Ok(match self.mode() {
            Mode::Core => TransportRoute::Core {
                id,
                config: self.core(learned),
                host: None,
                addresses: None,
                timeout_ms,
            },
            Mode::Http => TransportRoute::Http {
                id,
                config: ProxyServer::from_node(self)?,
                timeout_ms,
            },
            Mode::Socks => TransportRoute::Socks {
                id,
                config: ProxyServer::from_node(self)?,
                timeout_ms,
            },
        })
    }
}

impl Network {
    pub(crate) fn proxy(
        self: &Arc<Self>,
        url: &str,
        explicit: Option<&str>,
        cancel: &Arc<AtomicBool>,
    ) -> Result<Option<String>, Dispatch> {
        // An explicit service proxy is an external host:port, never a route
        // document. It cannot override a phone-managed outbound.
        if let Some(endpoint) = explicit {
            let state = self.state.read().map_err(|_| Dispatch::NotSent)?;
            if state.as_ref().ok_or(Dispatch::NotSent)?.enabled {
                return Err(Dispatch::NotSent);
            }
            return validate_proxy(endpoint).map(Some);
        }
        self.transport(url, cancel)?
            .map(|route| route.encode())
            .transpose()
    }

    pub(crate) fn transport(
        self: &Arc<Self>,
        url: &str,
        cancel: &Arc<AtomicBool>,
    ) -> Result<Option<TransportRoute>, Dispatch> {
        let route = match self.select(url, cancel)? {
            None => return Ok(None),
            Some(Selection::Node(node, learned)) => node.transport(learned, None)?,
            Some(Selection::Direct(pins)) => {
                let (host, addresses) = pins.unzip();
                TransportRoute::Direct {
                    host,
                    addresses,
                    timeout_ms: None,
                }
            }
        };
        Ok(Some(route))
    }

    pub(super) fn select(
        self: &Arc<Self>,
        url: &str,
        cancel: &Arc<AtomicBool>,
    ) -> Result<Option<Selection>, Dispatch> {
        let (node, route_epoch, split) = {
            let state = self.state.read().map_err(|_| Dispatch::NotSent)?;
            let state = state.as_ref().ok_or(Dispatch::NotSent)?;
            if !state.enabled {
                return Ok(None);
            }
            (
                state.selected().ok_or(Dispatch::NotSent)?.clone(),
                state.route_epoch,
                state.domestic_direct,
            )
        };
        // No state lock over DNS or a handshake. Routing a stale request to
        // either the old or the newly selected node would be surprising.
        let direct = if split && available() {
            let parsed = Url::parse(url).map_err(|_| Dispatch::NotSent)?;
            let host = parsed
                .host_str()
                .ok_or(Dispatch::NotSent)?
                .trim_matches(['[', ']']);
            let name = host.trim_end_matches('.');
            let test = Url::parse(TEST).map_err(|_| Dispatch::NotSent)?;
            if test.host_str() == Some(name) {
                None
            } else if let Ok(ip) = name.parse::<IpAddr>() {
                (dns::lan(ip) || dns::public(ip) && domestic(name))
                    .then_some(Selection::Direct(None))
            } else if name.ends_with(".local") || domestic(name) {
                let addresses = dns::resolve(self, route_epoch, name, cancel)?;
                Some(Selection::Direct(Some((host.to_owned(), addresses))))
            } else {
                None
            }
        } else {
            None
        };
        let route = if let Some(route) = direct {
            route
        } else {
            let learned = if node.negotiable() && node.reality_pq.is_none() {
                self.negotiate(&node, route_epoch, cancel)
                    .map_err(|_| Dispatch::NotSent)?
            } else {
                node.reality_pq
            };
            Selection::Node(node, learned)
        };
        if cancel.load(Ordering::Acquire)
            || self
                .state
                .read()
                .map_err(|_| Dispatch::NotSent)?
                .as_ref()
                .map(|s| s.route_epoch)
                != Some(route_epoch)
        {
            return Err(Dispatch::NotSent);
        }
        Ok(Some(route))
    }
}

fn validate_proxy(endpoint: &str) -> Result<String, Dispatch> {
    let target = Url::parse(&format!("http://{endpoint}")).map_err(|_| Dispatch::NotSent)?;
    if !target.username().is_empty()
        || target.password().is_some()
        || target.path() != "/"
        || target.query().is_some()
        || target.fragment().is_some()
        || endpoint.starts_with('{')
    {
        return Err(Dispatch::NotSent);
    }
    Ok(endpoint.into())
}
