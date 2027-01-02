//! WebView and anonymous resource loads share the selected phone route.
//! A tab cannot change its outbound under an existing site approval.
use super::{
    Bridge, Code, Network, Node, TransportRoute, WebGateway, WebRoute, dns, route::Selection,
    transport::ProxyServer,
};
use dalapp_resident::HttpRequest;
use serde_json::json;
use std::{
    io::Read,
    net::{IpAddr, ToSocketAddrs},
    sync::{Arc, atomic::AtomicBool},
};
use url::Url;

const TIMEOUT_MS: u32 = 20_000;

fn public_name(host: &str) -> bool {
    host.contains('.')
        && !matches!(
            host.rsplit('.').next(),
            Some(
                "arpa"
                    | "example"
                    | "home"
                    | "internal"
                    | "invalid"
                    | "lan"
                    | "local"
                    | "localhost"
                    | "onion"
                    | "test"
            )
        )
        && host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-')
}

impl Network {
    /// Validate the entire answer before accepting any address. Only Android's
    /// own proxy or VPN may supply synthetic addresses for public DNS names.
    fn system_route(&self, url: &Url, host: &str, native: bool, private: bool) -> Bridge<WebRoute> {
        let system = self.channel()?.web_system(url.as_str())?;
        let proxy = match system.r#type.as_str() {
            "DIRECT" => false,
            "HTTP" => true,
            "SOCKS" if native => true,
            "SOCKS" => return Err(Code::WebSocks),
            _ => return Err(Code::Denied),
        };
        let public = host.parse::<IpAddr>().is_err()
            && system.registrable
            && public_name(host.trim_end_matches('.'));
        let synthetic = public && (proxy || system.vpn);
        let ips = system.addresses;
        if ips.is_empty() && !(proxy && public) {
            return Err(Code::WebDns);
        }
        for ip in &ips {
            let ip = ip.to_canonical();
            if dns::browser_address(ip, private) {
                continue;
            }
            if synthetic && matches!(ip,IpAddr::V4(v) if matches!(v.octets(),[198,18..=19,..])) {
                continue;
            }
            return Err(Code::Denied);
        }
        // The network identity, including explicit nulls, is also the WebView
        // sharing key. Never replace it with a display name or just a server.
        let id = json!([
            "system",
            system.network,
            system.vpn,
            system.r#type,
            system.server,
            system.port
        ])
        .to_string();
        let host = host.to_owned();
        let network = system.network;
        if native {
            return Ok(WebRoute::Native(WebGateway::System {
                id,
                host,
                addresses: ips,
                network,
            }));
        }
        Ok(WebRoute::Anonymous(if proxy {
            let server = system
                .server
                .filter(|s| !s.is_empty())
                .ok_or(Code::Invalid)?;
            let port = system
                .port
                .and_then(|v| u16::try_from(v).ok())
                .filter(|&p| p != 0)
                .ok_or(Code::Invalid)?;
            TransportRoute::SystemHttp {
                id,
                host,
                network,
                addresses: ips,
                timeout_ms: TIMEOUT_MS,
                config: ProxyServer {
                    server,
                    port,
                    username: None,
                    password: None,
                },
            }
        } else {
            TransportRoute::SystemDirect {
                id,
                host,
                network,
                addresses: ips,
                timeout_ms: TIMEOUT_MS,
            }
        }))
    }

    pub(crate) fn route_epoch(&self) -> Bridge<u64> {
        self.state
            .read()
            .map_err(|_| Code::Storage)?
            .as_ref()
            .map(|s| s.route_epoch)
            .ok_or(Code::Unavailable)
    }

    fn remote_ips(
        &self,
        host: &str,
        route: &str,
        epoch: u64,
        cancel: &Arc<AtomicBool>,
    ) -> Bridge<Vec<IpAddr>> {
        if !public_name(host) {
            return Err(Code::Denied);
        }
        let mut ips = Vec::new();
        for kind in [1, 28] {
            let url = format!("https://1.1.1.1/dns-query?name={host}&type={kind}");
            let (status, _, body) = self.channel()?.web(
                false,
                &HttpRequest {
                    url: &url,
                    headers: &[("Accept", "application/dns-json".into())],
                    proxy: Some(route),
                    body: &[],
                    cancel,
                },
                (self, epoch),
            )?;
            if status != 200 {
                return Err(Code::Unavailable);
            }
            let mut data = Vec::new();
            body.take(65537)
                .read_to_end(&mut data)
                .map_err(|_| Code::Unavailable)?;
            if data.len() > 65536 {
                return Err(Code::Budget);
            }
            ips.extend(dns::answers(host, kind, &data).map_err(|_| Code::WebDns)?);
        }
        Ok(ips)
    }

    pub(crate) fn web_route(
        self: &Arc<Self>,
        url: &Url,
        private: bool,
        native: bool,
        route_epoch: u64,
        cancel: &Arc<AtomicBool>,
    ) -> Bridge<WebRoute> {
        if self.route_epoch()? != route_epoch {
            return Err(Code::Stale);
        }
        let host = url
            .host_str()
            .ok_or(Code::Invalid)?
            .trim_matches(['[', ']']);
        let route = self
            .select(url.as_str(), cancel)
            .map_err(|_| Code::Unavailable)?;
        let Some(route) = route else {
            let result = self.system_route(url, host, native, private)?;
            if self.route_epoch()? != route_epoch {
                return Err(Code::Stale);
            }
            return Ok(result);
        };
        let ips = if let Ok(ip) = host.parse::<IpAddr>() {
            vec![ip]
        } else {
            match &route {
                Selection::Node(node, learned) => {
                    let resolver = node
                        .transport(*learned, Some(TIMEOUT_MS))
                        .and_then(|r| r.encode())
                        .map_err(|_| Code::Invalid)?;
                    self.remote_ips(host.trim_end_matches('.'), &resolver, route_epoch, cancel)
                        .map_err(|e| match e {
                            Code::Unavailable => Code::WebDns,
                            other => other,
                        })?
                }
                Selection::Direct(Some((_, addresses))) => addresses.clone(),
                Selection::Direct(None) => (host, 0)
                    .to_socket_addrs()
                    .map_err(|_| Code::WebDns)?
                    .map(|a| a.ip())
                    .collect(),
            }
        };
        if ips.is_empty() {
            return Err(Code::WebDns);
        }
        if !ips.iter().all(|&ip| dns::browser_address(ip, private)) {
            return Err(Code::Denied);
        }
        if self.route_epoch()? != route_epoch {
            return Err(Code::Stale);
        }
        // Anonymous calls pin the destination and CONNECT by IP. Chromium can
        // only use the exact gateway approved for the initial native document.
        let (id, config) = match route {
            Selection::Direct(_) if !native => {
                return Ok(WebRoute::Anonymous(TransportRoute::Direct {
                    host: Some(host.to_owned()),
                    addresses: Some(ips),
                    timeout_ms: Some(TIMEOUT_MS),
                }));
            }
            Selection::Direct(_) => {
                let mut config = Node::listener(None);
                if host.parse::<IpAddr>().is_err() {
                    config["hosts"] = json!({(host):ips});
                }
                (format!("web:direct:{host}:{ips:?}"), config)
            }
            Selection::Node(node, learned) => (node.route_id(learned), node.core(learned)),
        };
        if native {
            Ok(WebRoute::Native(WebGateway::Core {
                id,
                config,
                host: host.into(),
                addresses: ips,
            }))
        } else {
            Ok(WebRoute::Anonymous(TransportRoute::Core {
                id,
                config,
                host: Some(host.into()),
                addresses: Some(ips),
                timeout_ms: Some(TIMEOUT_MS),
            }))
        }
    }
}
