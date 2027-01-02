use super::{Bridge, Code, access::Access, operation::address};
use crate::{
    http::WebMetadata,
    network::{Network, WebGateway, WebRoute},
};
use dalapp_resident::HttpRequest;
use serde::Serialize;
use std::{collections::BTreeMap, io::Read, sync::Arc};
use url::Url;

const PUBLIC_CSP: &str = "default-src 'none'; worker-src 'none'; object-src 'none'; frame-src 'none'; base-uri 'none'; form-action 'none'; style-src 'unsafe-inline' http: https:; img-src http: https: data:; font-src http: https: data:";

pub(super) struct ResourceRequest<'a> {
    pub url: &'a str,
    pub method: &'a str,
    pub main: bool,
    pub initial: bool,
    pub agent: Option<&'a str>,
}

impl<'a> ResourceRequest<'a> {
    pub(super) fn download(url: &'a str) -> Self {
        Self {
            url,
            method: "GET",
            main: true,
            initial: true,
            agent: None,
        }
    }
}

// The bytes after the header are an opaque response body. A response cannot
// delegate to Chromium by omitting a field or supplying a misleading URL.
#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum WebResourceHeader {
    Native {
        route: WebGateway,
        private: bool,
    },
    Response {
        url: String,
        status: u16,
        encoding: Option<String>,
        mime: String,
        headers: BTreeMap<String, String>,
    },
}

fn headers(fields: &WebMetadata, scripts: bool) -> BTreeMap<String, String> {
    let mut policies = fields
        .policies
        .iter()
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
    let mut headers = BTreeMap::from([
        ("Content-Security-Policy".into(), policies.join(", ")),
        ("X-Content-Type-Options".into(), "nosniff".into()),
        ("Cache-Control".into(), "no-store".into()),
        ("Referrer-Policy".into(), "no-referrer".into()),
    ]);
    if let Some(disposition) = &fields.disposition {
        headers.insert("Content-Disposition".into(), disposition.clone());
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

impl Access {
    // The only route back to Chromium's own network is a confirmed native
    // page. Anonymous pages get a bounded response and never supply cookies.
    pub(super) fn fetch(
        &self,
        network: &Arc<Network>,
        request: &ResourceRequest<'_>,
    ) -> Bridge<Vec<u8>> {
        self.fetch_with_metadata(network, request)
            .map(|(bytes, _)| bytes)
    }

    pub(super) fn fetch_with_metadata(
        &self,
        network: &Arc<Network>,
        request: &ResourceRequest<'_>,
    ) -> Bridge<(Vec<u8>, Option<WebMetadata>)> {
        let head = request.method == "HEAD";
        let initial = request.initial;
        let mut url = address(request.url, self.private).map_err(Code::from)?;
        for hop in 0..=5 {
            self.ensure_current(network)?;
            let route = self.resolve(network, request, url.as_str(), hop != 0)?;
            if !(self.private && matches!(&route, WebRoute::Native(_))) {
                let local = network.channel()?.device_addresses()?;
                for ip in route.addresses()? {
                    if local
                        .iter()
                        .any(|device| ip.to_canonical() == device.to_canonical())
                    {
                        return Err(Code::Denied);
                    }
                }
            }
            self.ensure_current(network)?;
            let route = match route {
                WebRoute::Native(route) => {
                    let info = WebResourceHeader::Native {
                        route,
                        private: self.private,
                    };
                    return Ok((frame(&info, &[])?, None));
                }
                WebRoute::Anonymous(route) => route.encode().map_err(|_| Code::Invalid)?,
            };
            if !matches!(request.method, "GET" | "HEAD") {
                return Err(Code::Denied);
            }
            let mut sent = vec![];
            if let Some(agent) = request.agent.filter(|v| v.is_ascii() && v.len() <= 1024) {
                sent.push(("User-Agent", agent.to_string()));
            }
            let response = network.channel()?.web(
                head,
                &HttpRequest {
                    url: url.as_str(),
                    headers: &sent,
                    proxy: Some(&route),
                    body: &[],
                    cancel: &self.cancelled,
                },
                (network, self.route_epoch),
            );
            self.ensure_current(network)?;
            let (status, fields, stream) = response?;
            if matches!(status, 301 | 302 | 303 | 307 | 308) {
                // Only the prepared document (loaded under its final URL) and
                // downloads can follow redirects. A subresource callback would
                // otherwise present a different site's response as the original.
                if hop == 5 || !initial {
                    return Err(Code::WebRedirect);
                }
                url = redirect(&url, fields.location.as_deref().ok_or(Code::WebRedirect)?)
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
            let read = stream.take(limit as u64 + 1).read_to_end(&mut bytes);
            self.ensure_current(network)?;
            read.map_err(|e| crate::http::web_error(e.kind()))?;
            if bytes.len() > limit {
                return Err(Code::Budget);
            }
            if self.download {
                if bytes.is_empty() {
                    return Err(Code::Content);
                }
                return Ok((bytes, Some(fields)));
            }
            let info = WebResourceHeader::Response {
                url: url.into(),
                status,
                headers: headers(&fields, self.scripts),
                encoding: fields.encoding,
                mime: fields
                    .mime
                    .unwrap_or_else(|| "application/octet-stream".into()),
            };
            return Ok((frame(&info, &bytes)?, None));
        }
        Err(Code::Denied)
    }
}

// A length-prefixed metadata block followed by unchanged response bytes.
// No base64 expansion and no binary data in tool output or page diagnostics.
fn frame(info: &WebResourceHeader, bytes: &[u8]) -> Bridge<Vec<u8>> {
    let data = serde_json::to_vec(info).map_err(|_| Code::Content)?;
    let mut out = Vec::with_capacity(4 + data.len() + bytes.len());
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(&data);
    out.extend_from_slice(bytes);
    Ok(out)
}
