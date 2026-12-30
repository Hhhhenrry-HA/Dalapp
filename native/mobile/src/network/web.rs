//! WebView and anonymous resource loads share the selected phone route.
//! A tab cannot change its outbound under an existing site approval.
use super::{Bridge, Code, Network, Node, dns};
use dalapp_resident::HttpRequest;
use serde_json::{Value, json};
use std::{
    io::Read,
    net::{IpAddr, ToSocketAddrs},
    sync::{Arc, atomic::AtomicBool},
};
use url::Url;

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
    fn system_route(&self, url: &Url, host: &str, native: bool, private: bool) -> Bridge<Value> {
        let system = self.channel()?.web_system(url.as_str())?;
        let proxy = match system["type"].as_str() {
            Some("DIRECT") => false,
            Some("HTTP") => true,
            Some("SOCKS") if native => true,
            Some("SOCKS") => return Err(Code::WebSocks),
            _ => return Err(Code::Denied),
        };
        let public = host.parse::<IpAddr>().is_err()
            && system["registrable"] == true
            && public_name(host.trim_end_matches('.'));
        let synthetic = public && (proxy || system["vpn"] == true);
        let ips: Vec<IpAddr> =
            serde_json::from_value(system["addresses"].clone()).map_err(|_| Code::Content)?;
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
        let identity = json!([
            "system",
            system["network"],
            system["vpn"],
            system["type"],
            system["server"],
            system["port"]
        ]);
        let mut result = json!({"mode":if native{"system"}else if proxy{"system_http"}else{"direct"},
            "id":identity.to_string(),"host":host,"addresses":ips,"network":system["network"]});
        if proxy && !native {
            let server = system["server"]
                .as_str()
                .filter(|s| !s.is_empty())
                .ok_or(Code::Invalid)?;
            let port = system["port"]
                .as_u64()
                .filter(|p| (1..=65535).contains(p))
                .ok_or(Code::Invalid)?;
            result["config"] = json!({"server":server,"port":port});
        }
        Ok(result)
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
    ) -> Bridge<Value> {
        if self.route_epoch()? != route_epoch {
            return Err(Code::Stale);
        }
        let host = url
            .host_str()
            .ok_or(Code::Invalid)?
            .trim_matches(['[', ']']);
        let route = self
            .proxy(url.as_str(), None, cancel)
            .map_err(|_| Code::Unavailable)?;
        let Some(route) = route else {
            let result = self.system_route(url, host, native, private)?;
            if self.route_epoch()? != route_epoch {
                return Err(Code::Stale);
            }
            return Ok(result);
        };
        let mut target: Value = serde_json::from_str(&route).map_err(|_| Code::Invalid)?;
        let direct = target["mode"] == "direct";
        let ips: Vec<IpAddr> = if let Ok(ip) = host.parse() {
            vec![ip]
        } else if !direct {
            let mut resolver = target.clone();
            resolver["timeoutMs"] = json!(20_000);
            self.remote_ips(
                host.trim_end_matches('.'),
                &resolver.to_string(),
                route_epoch,
                cancel,
            )
            .map_err(|e| match e {
                Code::Unavailable => Code::WebDns,
                other => other,
            })?
        } else if target["addresses"].is_array() {
            serde_json::from_value(target["addresses"].clone()).map_err(|_| Code::Invalid)?
        } else {
            (host, 0)
                .to_socket_addrs()
                .map_err(|_| Code::WebDns)?
                .map(|a| a.ip())
                .collect()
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
        if direct && !native {
            return Ok(json!({"mode":"direct","host":host,"addresses":ips}));
        }
        // A single selected gateway serves all anonymous origins. Their sockets
        // CONNECT by IP; Chromium's native stack uses the approved override.
        let mut config = match target["mode"].as_str() {
            Some("core") => target["config"].take(),
            Some("direct") => Node::listener(None),
            Some("http" | "socks") => {
                let mut node = target["config"].take();
                node["name"] = json!("selected");
                Node::listener(Some(node))
            }
            _ => return Err(Code::Denied),
        };
        let id = if direct {
            if host.parse::<IpAddr>().is_err() {
                config["hosts"] = json!({(host):ips});
            }
            format!("web:direct:{host}:{ips:?}")
        } else {
            target["id"].as_str().ok_or(Code::Invalid)?.to_owned()
        };
        Ok(json!({"mode":"core","config":config,"id":id,"host":host,"addresses":ips}))
    }
}
