//! An intercepted WebView2 origin, never a TCP server. There are no Tauri
//! command capabilities, generic filesystem APIs or script-to-pipe bridge.
use crate::{MAIN, host::Host, platform, snap::Caption, update::Updates, words};
use dalapp_host::{
    local::desktop::{Call, LOCAL},
    webui::{
        self,
        contract::{Operation, Request as WebRequest},
    },
};
use serde_json::{Value, json};
use std::io;
use tauri::{
    AppHandle, Manager,
    http::{Method, Request, Response},
};

pub const SCHEME: &str = "dalapp";
pub const PAGE: &str = "dalapp://localhost/";
const ORIGIN: &str = "https://dalapp.localhost";
pub fn navigation(url: &tauri::Url) -> bool {
    url.as_str() == PAGE || url.as_str().strip_suffix('/') == Some(ORIGIN)
}
fn response(status: u16, kind: &str, data: Vec<u8>) -> Response<Vec<u8>> {
    Response::builder()
        .status(status)
        .header("Content-Type", kind)
        .header("X-Content-Type-Options", "nosniff")
        .header("Cache-Control", "no-store")
        .header("Referrer-Policy", "no-referrer")
        .header("Content-Security-Policy", webui::CSP)
        .header("Cross-Origin-Resource-Policy", "same-origin")
        .body(data)
        .expect("fixed response headers")
}
fn empty(status: u16) -> Response<Vec<u8>> {
    response(status, "text/plain", vec![])
}

pub fn serve(app: &AppHandle, main: bool, req: Request<Vec<u8>>) -> Response<Vec<u8>> {
    let uri = req.uri();
    if !main
        || uri.scheme_str() != Some(SCHEME)
        || uri.authority().map(|a| a.as_str()) != Some("localhost")
        || uri.query().is_some()
    {
        return empty(403);
    }
    let path = uri.path();
    let host = app.state::<Host>();
    if req.method() == Method::GET {
        let Ok(reply) = host.call(Call::Asset { path: path.into() }) else {
            return empty(503);
        };
        let doc = &reply["ok"];
        if let (Some(kind), Some(body)) = (doc["kind"].as_str(), doc["body"].as_str()) {
            return response(200, kind, body.as_bytes().to_vec());
        }
        return empty(404);
    }
    let header = |key: &str| req.headers().get(key).and_then(|v| v.to_str().ok());
    if req.method() != Method::POST
        || header("origin") != Some(ORIGIN)
        || header("content-type") != Some("application/json")
    {
        return empty(403);
    }
    if header("x-dalapp-ui") != Some(webui::version()) {
        return empty(409);
    }
    if path != "/api/session" && header("x-dalapp-grant") != Some(LOCAL) {
        return empty(403);
    }
    if req.body().len() > (1 << 20) - 1024 {
        return empty(413);
    }
    let Some(data) = webui::request(path, req.body()) else {
        return empty(400);
    };
    let operation = data.operation();
    let reply = match path {
        "/api/session" => host.call(Call::Session),
        "/api/use" => host.call(Call::Use { data }),
        "/api/shell" => control(app, &host, data),
        _ => return empty(404),
    };
    let reply = match reply {
        Ok(value)
            if value
                .get("ok")
                .is_some_and(|v| operation.check_output(v).is_err()) =>
        {
            json!({"error":"format"})
        }
        Ok(value) => value,
        Err(e) if e.kind() == io::ErrorKind::Unsupported => return empty(409),
        Err(e) if e.kind() == io::ErrorKind::InvalidInput => json!({"error":"invalid"}),
        Err(_) => json!({"error":if path=="/api/shell"{"desktop"}else{"network"}}),
    };
    response(200, "application/json", reply.to_string().into_bytes())
}

fn control(app: &AppHandle, host: &Host, data: WebRequest) -> io::Result<Value> {
    let window = app
        .get_webview_window(MAIN)
        .ok_or(io::ErrorKind::NotConnected)?;
    let owner = window.hwnd().map_err(io::Error::other)?;
    let updates = app.state::<Updates>();
    let op = data.operation();
    match data {
        WebRequest::Activation(_) => {
            return Ok(json!({"ok":app.state::<crate::notices::Activation>().take()?}));
        }
        WebRequest::Window(d) => {
            app.try_state::<Caption>()
                .ok_or(io::ErrorKind::NotConnected)?
                .place(d.right, d.width, d.height)?;
            return Ok(
                json!({"ok":{"maximized":window.is_maximized().map_err(io::Error::other)?}}),
            );
        }
        WebRequest::Minimize(_) => window.minimize().map_err(io::Error::other)?,
        WebRequest::Maximize(_) => if window.is_maximized().map_err(io::Error::other)? {
            window.unmaximize()
        } else {
            window.maximize()
        }
        .map_err(io::Error::other)?,
        WebRequest::Hide(_) => crate::hide(&window).map_err(io::Error::other)?,
        WebRequest::Status(_) => {
            return Ok(
                json!({"ok":{"visible":window.is_visible().map_err(io::Error::other)? && !window.is_minimized().map_err(io::Error::other)?,
            "version":app.package_info().version.to_string(),
            "startup":platform::enabled(platform::START)?,"notifications":platform::enabled(platform::NOTIFY)?,
            "update":updates.status()?}}),
            );
        }
        WebRequest::Startup(d) | WebRequest::Notifications(d) => {
            let on = d.on;
            if op == Operation::Startup
                && !platform::confirm(
                    owner,
                    if on {
                        words::STARTUP
                    } else {
                        words::DISABLE_STARTUP
                    },
                )
            {
                return Ok(json!({"error":"cancelled"}));
            }
            platform::set(
                if op == Operation::Startup {
                    platform::START
                } else {
                    platform::NOTIFY
                },
                on,
            )?;
        }
        WebRequest::Register(_) | WebRequest::Forget(_) => {
            return platform::authorize(host, owner, data);
        }
        WebRequest::Check(d)
        | WebRequest::DownloadUpdate(d)
        | WebRequest::Cancel(d)
        | WebRequest::Install(d) => return updates.action(app, op, &d.version),
        _ => return Ok(json!({"error":"denied"})),
    }
    Ok(json!({"ok":null}))
}
