use super::{Bridge, Code, access::Access, operation::address};
use crate::network::Network;
use dalapp_resident::HttpRequest;
use serde_json::{Value, json};
use std::{io::Read, sync::Arc};
use url::Url;

const PUBLIC_CSP: &str = "default-src 'none'; worker-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'; style-src 'unsafe-inline' http: https:; img-src http: https: data:; font-src http: https: data:";

fn headers(fields: &Value, scripts: bool) -> Value {
    let mut policies = fields["policies"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .flat_map(|p| p.split(','))
        .map(|policy| {
            policy
                .split(';')
                .map(str::trim)
                .filter(|d| {
                    !matches!(
                        d.split_ascii_whitespace()
                            .next()
                            .unwrap_or_default()
                            .to_ascii_lowercase()
                            .as_str(),
                        "report-uri" | "report-to"
                    )
                })
                .collect::<Vec<_>>()
                .join("; ")
        })
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>();
    let sandbox = if scripts {
        "sandbox allow-scripts; script-src 'unsafe-inline' https:; connect-src https:"
    } else {
        "script-src 'none'; connect-src 'none'"
    };
    policies.push(format!("{PUBLIC_CSP}; {sandbox}"));
    let mut headers = json!({"Content-Security-Policy":policies.join(", "),
        "X-Content-Type-Options":"nosniff", "Cache-Control":"no-store", "Referrer-Policy":"no-referrer"});
    if let Some(disposition) = fields["disposition"].as_str() {
        headers["Content-Disposition"] = json!(disposition);
    }
    headers
}

fn redirect(from: &Url, location: &str) -> Bridge<Url> {
    if location.contains('\\')
        || location.chars().any(char::is_control)
        || location.split_once("//").is_some_and(|(_, s)| {
            s.split(['/', '?', '#'])
                .next()
                .is_some_and(|authority| authority.contains(['@', '%']))
        })
    {
        return Err(Code::Denied);
    }
    let mut next = from.join(location).map_err(|_| Code::Invalid)?;
    if from.scheme() == "https" && next.scheme() != "https" {
        return Err(Code::Denied);
    }
    if next.fragment().is_none() {
        next.set_fragment(from.fragment());
    }
    address(next.as_str(), false).map_err(Code::from)
}

fn parse_ip(value: &Value) -> Bridge<std::net::IpAddr> {
    value
        .as_str()
        .ok_or(Code::Invalid)?
        .parse::<std::net::IpAddr>()
        .map(|ip| ip.to_canonical())
        .map_err(|_| Code::Invalid)
}

impl Access {
    // The only route back to Chromium's own network is a confirmed native
    // page. Anonymous pages get a bounded response and never supply cookies.
    pub(super) fn fetch(&self, network: &Arc<Network>, request: &Value) -> Bridge<Vec<u8>> {
        self.fetch_with_metadata(network, request)
            .map(|(bytes, _)| bytes)
    }

    pub(super) fn fetch_with_metadata(
        &self,
        network: &Arc<Network>,
        request: &Value,
    ) -> Bridge<(Vec<u8>, Value)> {
        let head = request["method"] == "HEAD";
        let initial = request["initial"] == true;
        let mut url = address(request["url"].as_str().ok_or(Code::Invalid)?, self.private)
            .map_err(Code::from)?;
        let mut query = request.clone();
        for hop in 0..=5 {
            query["url"] = json!(url.as_str());
            let mut route = self.resolve(network, &query, hop != 0)?;
            if route["private"] != true {
                let addresses = network.channel()?.device_addresses()?;
                let local = addresses.as_array().ok_or(Code::Invalid)?;
                for address in route["addresses"].as_array().ok_or(Code::Invalid)? {
                    let ip = parse_ip(address)?;
                    for device in local {
                        if ip == parse_ip(device)? {
                            return Err(Code::Denied);
                        }
                    }
                }
            }
            if route["native"] == true {
                return Ok((frame(&route, &[])?, Value::Null));
            }
            if !matches!(request["method"].as_str(), Some("GET" | "HEAD")) {
                return Err(Code::Denied);
            }
            route["timeoutMs"] = json!(20_000);
            let mut sent = vec![];
            if let Some(agent) = request["agent"]
                .as_str()
                .filter(|v| v.is_ascii() && v.len() <= 1024)
            {
                sent.push(("User-Agent", agent.to_string()));
            }
            let (status, fields, stream) = network.channel()?.web(
                head,
                &HttpRequest {
                    url: url.as_str(),
                    headers: &sent,
                    proxy: Some(&route.to_string()),
                    body: &[],
                    cancel: &self.cancelled,
                },
                (network, self.route_epoch),
            )?;
            if matches!(status, 301 | 302 | 303 | 307 | 308) {
                // Only the prepared document (loaded under its final URL) and
                // downloads can follow redirects. A subresource callback would
                // otherwise present a different site's response as the original.
                if hop == 5 || !initial {
                    return Err(Code::WebRedirect);
                }
                url = redirect(&url, fields["location"].as_str().ok_or(Code::WebRedirect)?)
                    .map_err(|_| Code::WebRedirect)?;
                continue;
            }
            if status == 206
                || (300..400).contains(&status)
                || ((initial || self.download) && !(200..300).contains(&status))
            {
                return Err(Code::WebHttp(status));
            }
            let limit = if initial && !self.download {
                2 << 20
            } else {
                dalapp_kernel::resources::MAX_INPUT_BYTES
            };
            let mut bytes = Vec::new();
            stream
                .take(limit as u64 + 1)
                .read_to_end(&mut bytes)
                .map_err(|e| crate::http::web_error(e.kind()))?;
            if bytes.len() > limit {
                return Err(Code::Budget);
            }
            if self.download {
                if bytes.is_empty() {
                    return Err(Code::Content);
                }
                return Ok((bytes, fields));
            }
            let info = json!({"url":url.as_str(),"status":status,"encoding":fields["encoding"],
                "mime":fields["mime"].as_str().unwrap_or("application/octet-stream"),
                "headers":headers(&fields,self.scripts)});
            return Ok((frame(&info, &bytes)?, Value::Null));
        }
        Err(Code::Denied)
    }
}

// A length-prefixed metadata block followed by unchanged response bytes.
// No base64 expansion and no binary data in tool output or page diagnostics.
fn frame(info: &Value, bytes: &[u8]) -> Bridge<Vec<u8>> {
    let data = serde_json::to_vec(info).map_err(|_| Code::Content)?;
    let mut out = Vec::with_capacity(4 + data.len() + bytes.len());
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(&data);
    out.extend_from_slice(bytes);
    Ok(out)
}
