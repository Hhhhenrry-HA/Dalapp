//! The same byte-for-byte application is available to both hosts.
use sha2::{Digest, Sha256};
use std::sync::LazyLock;

const HTML: &str = include_str!("index.html");
pub const CSP: &str = "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' blob: data:; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'";
const CSS: &str = "text/css; charset=utf-8";
const JS: &str = "text/javascript; charset=utf-8";
const FILES: &[(&str, &str, &str)] = &[
    ("/desk.css", CSS, include_str!("desk.css")),
    ("/app.js", JS, include_str!("app.js")),
    ("/desktop.js", JS, include_str!("desktop.js")),
    ("/conversation.js", JS, include_str!("conversation.js")),
    ("/tasks.js", JS, include_str!("tasks.js")),
    ("/state.js", JS, include_str!("state.js")),
    ("/view.js", JS, include_str!("view.js")),
    ("/session.js", JS, include_str!("session.js")),
    ("/workspace.js", JS, include_str!("workspace.js")),
    ("/settings.js", JS, include_str!("settings.js")),
    ("/strings.js", JS, include_str!("strings.js")),
];
static VERSION: LazyLock<String> = LazyLock::new(|| {
    let mut hash = Sha256::new();
    hash.update(HTML);
    for (path, _, body) in FILES {
        hash.update(path.as_bytes());
        hash.update(body.as_bytes());
    }
    crate::hex_digest(&hash.finalize())
});
static PAGE: LazyLock<String> = LazyLock::new(|| HTML.replace("@VERSION@", version()));
pub fn version() -> &'static str {
    VERSION.as_str()
}
pub fn asset(path: &str) -> Option<(&'static str, &'static str)> {
    if path == "/" {
        return Some(("text/html; charset=utf-8", PAGE.as_str()));
    }
    let file = path.strip_prefix('/')?.strip_prefix(version())?;
    FILES
        .iter()
        .find(|(key, _, _)| *key == file)
        .map(|(_, kind, body)| (*kind, *body))
}
