//! Host transport for models and tools: one exchange, no redirects or retries.
//! Windows uses WinHTTP; Linux uses the system libcurl and its trusted roots.
use dalapp_kernel::{Error, Result};
use dalapp_resident::Http;
use std::sync::Arc;

#[cfg(target_os = "linux")]
mod linux;
#[cfg(windows)]
mod windows;

pub(crate) const CONNECT_MS: u32 = 30_000;
pub(crate) const SEND_MS: u32 = 60_000;
/// Longest silence while waiting for the first byte or between chunks.
pub(crate) const IDLE_MS: u32 = 180_000;

pub fn platform() -> Arc<dyn Http> {
    #[cfg(windows)]
    return Arc::new(windows::WinHttp);
    #[cfg(target_os = "linux")]
    return Arc::new(linux::Transport::new());
}

/// Offline installation check. A missing HTTP runtime disables that port,
/// not the resident, its local engines or its non-network tools.
#[cfg(target_os = "linux")]
pub fn check_runtime() -> Result<()> {
    linux::check_runtime()
}

#[derive(Debug, PartialEq, Eq)]
pub(crate) struct Url<'a> {
    pub secure: bool,
    pub host: &'a str,
    pub port: u16,
    /// Path and query, starting with '/'.
    pub path: &'a str,
}

pub(crate) fn parse(url: &str) -> Result<Url<'_>> {
    let (secure, rest) = if let Some(rest) = url.strip_prefix("https://") {
        (true, rest)
    } else if let Some(rest) = url.strip_prefix("http://") {
        (false, rest)
    } else {
        return Err(Error::Invalid);
    };
    let split = rest.find('/').unwrap_or(rest.len());
    let (authority, path) = rest.split_at(split);
    let path = if path.is_empty() { "/" } else { path };
    let (host, port) = if let Some(inner) = authority.strip_prefix('[') {
        let end = inner.find(']').ok_or(Error::Invalid)?;
        (&inner[..end], inner[end + 1..].strip_prefix(':'))
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) => (host, Some(port)),
            None => (authority, None),
        }
    };
    let port = match port {
        Some(p) => p.parse().map_err(|_| Error::Invalid)?,
        None if secure => 443,
        None => 80,
    };
    if host.is_empty() || port == 0 || authority.contains('@') {
        return Err(Error::Invalid);
    }
    Ok(Url {
        secure,
        host,
        port,
        path,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn addresses_split_into_the_parts_the_platform_stack_needs() {
        let url = parse("https://api.example.test/v1/chat/completions").unwrap();
        assert_eq!(
            url,
            Url {
                secure: true,
                host: "api.example.test",
                port: 443,
                path: "/v1/chat/completions"
            }
        );
        let url = parse("http://[::1]:8080/m:x?alt=sse").unwrap();
        assert_eq!(
            (url.host, url.port, url.path),
            ("::1", 8080, "/m:x?alt=sse")
        );
        for bad in [
            "ftp://h/x",
            "https://u:p@h/x",
            "https://:443/x",
            "http://h:0/",
        ] {
            assert!(parse(bad).is_err(), "{bad}");
        }
    }
}
