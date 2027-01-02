//! Windows and Linux serve exactly the same versioned web build.
use contract::Request;
pub use dalapp_resident::generated::web as contract;
include!(concat!(env!("OUT_DIR"), "/web.rs"));
const HTML: &str = include_str!("../../../../web/dist/index.html");
pub const CSP: &str = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";

/// Session paths do not allow payloads. A normal use case can never
/// execute a native window action, even if a caller bypasses the page.
pub fn request(path: &str, body: &[u8]) -> Option<Request> {
    let empty = || serde_json::from_slice::<contract::Empty>(body).ok();
    match path {
        "/api/session" => Some(Request::Session(empty()?)),
        "/api/start" => Some(Request::Start(empty()?)),
        "/api/logout" => Some(Request::Logout(empty()?)),
        "/api/use" | "/api/shell" => {
            let command: Request = serde_json::from_slice(body).ok()?;
            match (path, command.operation().mode()) {
                ("/api/use", "read" | "write") | ("/api/shell", "shell") => Some(command),
                _ => None,
            }
        }
        _ => None,
    }
}

pub fn version() -> &'static str {
    VERSION
}
pub fn asset(path: &str) -> Option<(&'static str, &'static str)> {
    if path == "/" {
        return Some(("text/html; charset=utf-8", HTML));
    }
    FILES
        .iter()
        .find(|(key, _, _)| *key == path)
        .map(|(_, kind, body)| (*kind, *body))
}
