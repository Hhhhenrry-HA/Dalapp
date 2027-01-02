use super::super::Session;
use super::*;
use crate::webui::{self, contract::Request};

const COOKIE: &str = "__Host-dalapp";
const HEAD: usize = 16384;
const MAX: usize = 1 << 20;

fn respond(
    peer: &mut dyn Session,
    status: &str,
    kind: &str,
    data: &[u8],
    cookie: Option<&str>,
) -> io::Result<()> {
    peer.reply_deadline(Duration::from_secs(15), false);
    write!(
        peer,
        "HTTP/1.1 {status}\r\nContent-Type: {kind}\r\nContent-Length: {}\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: same-origin\r\nX-Frame-Options: DENY\r\nCross-Origin-Opener-Policy: same-origin\r\nCross-Origin-Resource-Policy: same-origin\r\nContent-Security-Policy: {}\r\n",
        data.len(),
        webui::CSP
    )?;
    if let Some(secret) = cookie {
        let age = if secret.is_empty() { 0 } else { 30 * 86400 };
        write!(
            peer,
            "Set-Cookie: {COOKIE}={secret}; Path=/; Secure; HttpOnly; SameSite=Strict; Max-Age={age}\r\n"
        )?;
    }
    peer.write_all(b"\r\n")?;
    peer.write_all(data)
}
fn fail(peer: &mut dyn Session, status: &str) -> io::Result<()> {
    respond(
        peer,
        status,
        "application/json",
        br#"{"error":"denied"}"#,
        None,
    )
}

impl Portal {
    pub(super) fn http(&self, resident: &Resident, peer: &mut dyn Session) -> io::Result<()> {
        peer.reply_deadline(Duration::from_secs(10), false);
        let mut buf = [0; HEAD];
        let mut used = 0;
        let (len, path, secret, label, origin, expected) = loop {
            let n = peer.read(&mut buf[used..])?;
            if n == 0 {
                return Ok(());
            }
            used += n;
            let mut headers = [httparse::EMPTY_HEADER; 64];
            let mut req = httparse::Request::new(&mut headers);
            let end = match req.parse(&buf[..used]) {
                Ok(httparse::Status::Complete(k)) => k,
                Ok(httparse::Status::Partial) if used < HEAD => continue,
                _ => return fail(peer, "400 Bad Request"),
            };
            let mut fields = BTreeMap::new();
            for header in req.headers.iter() {
                let Ok(v) = std::str::from_utf8(header.value) else {
                    return fail(peer, "400 Bad Request");
                };
                if fields.insert(header.name.to_ascii_lowercase(), v).is_some() {
                    return fail(peer, "400 Bad Request");
                }
            }
            let get = |k: &str| fields.get(k).copied().unwrap_or_default();
            let home_page = req.method == Some("GET") && req.path == Some("/");
            let Ok(state) = self.load(resident.identity()) else {
                if home_page {
                    return respond(
                        peer,
                        "503 Service Unavailable",
                        "text/plain; charset=utf-8",
                        "暂时无法核对网页授权，请稍后刷新。".as_bytes(),
                        None,
                    );
                }
                return fail(peer, "503 Service Unavailable");
            };
            if state.origin.is_empty()
                || state.origin != format!("https://{}", get("host"))
                || get("x-forwarded-proto") != "https"
                || fields.contains_key("transfer-encoding")
                || fields.contains_key("content-encoding")
            {
                if home_page {
                    return respond(
                        peer,
                        "403 Forbidden",
                        "text/plain; charset=utf-8",
                        "这个网址尚未开放，请在管理手机的「网页访问」中核对站点。".as_bytes(),
                        None,
                    );
                }
                return fail(peer, "403 Forbidden");
            }
            let path = req.path.unwrap_or_default();
            if req.method == Some("GET") {
                if let Some((kind, body)) = webui::asset(path) {
                    return respond(peer, "200 OK", kind, body.as_bytes(), None);
                }
                return fail(peer, "404 Not Found");
            }
            if req.method != Some("POST")
                || get("origin") != state.origin
                || get("content-type") != "application/json"
                || !matches!(get("sec-fetch-site"), "" | "same-origin")
            {
                return fail(peer, "403 Forbidden");
            }
            if get("x-dalapp-ui") != webui::version() {
                return fail(peer, "409 Conflict");
            }
            let Some(size) = get("content-length")
                .parse::<usize>()
                .ok()
                .filter(|n| *n <= MAX && *n >= used - end)
            else {
                return fail(peer, "413 Content Too Large");
            };
            let token = get("cookie")
                .split(';')
                .filter_map(|pair| pair.trim().split_once('='))
                .find(|(k, _)| *k == COOKIE)
                .map(|(_, v)| v)
                .unwrap_or_default();
            break (
                (size, end),
                path.to_owned(),
                digest(token.as_bytes()),
                get("user-agent").to_owned(),
                state.origin,
                get("x-dalapp-grant").to_owned(),
            );
        };
        let (size, end) = len;
        let mut body = buf[end..used].to_vec();
        let received = body.len();
        body.resize(size, 0);
        peer.read_exact(&mut body[received..])?;
        let Some(data) = webui::request(&path, &body) else {
            return fail(peer, "400 Bad Request");
        };
        let home = resident.identity();
        let Ok(state) = self.load(home) else {
            return fail(peer, "503 Service Unavailable");
        };
        if state.origin != origin {
            return fail(peer, "403 Forbidden");
        }
        let mut cookie = None;
        let grant = state.sessions.get(&secret);
        if matches!(path.as_str(), "/api/use" | "/api/logout")
            && !grant.is_some_and(|g| g.id == expected)
        {
            return fail(peer, "401 Unauthorized");
        }
        let result = (|| -> Result<Value> {
            let operation = data.operation();
            let value = match data {
                Request::Session(_) => {
                    if let Some(g) = grant {
                        json!({"grant":g,"home":home})
                    } else if self.waiting(&secret)? {
                        json!({"waiting":true})
                    } else {
                        Value::Null
                    }
                }
                Request::Start(_) if grant.is_none() && !state.origin.is_empty() => {
                    let (token, qr) = self.start(home, &state, &label, &secret)?;
                    cookie = Some(token);
                    qr
                }
                Request::Logout(_) => {
                    self.logout(home, &secret)?;
                    cookie = Some(String::new());
                    Value::Null
                }
                request if path == "/api/use" => {
                    let permission = grant.ok_or(Error::Denied)?;
                    return actions::use_case(resident, permission, request);
                }
                _ => return Err(Error::Denied),
            };
            operation.check_output(&value).map_err(|_| Error::Format)?;
            Ok(value)
        })();
        if path == "/api/use" {
            let Ok(latest) = self.load(home) else {
                return fail(peer, "503 Service Unavailable");
            };
            if !latest.sessions.contains_key(&secret) {
                return fail(peer, "401 Unauthorized");
            }
        }
        let response = match result {
            Ok(v) => Response::Ok(v),
            Err(e) => Response::Error(crate::error_code(e)),
        };
        respond(
            peer,
            "200 OK",
            "application/json; charset=utf-8",
            &response.encode(),
            cookie.as_deref(),
        )
    }
}
