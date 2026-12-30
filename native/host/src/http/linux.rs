//! A fresh, single-use transfer for both HTTP and HTTPS. No subprocess ever
//! sees the request, including its authorization headers and private body.
mod curl;
mod public;
#[cfg(test)]
mod tests;
mod transfer;

use super::parse;
use curl::Api;
use dalapp_kernel::Error;
use dalapp_resident::{Dispatch, Http, HttpBody, HttpRequest};
use std::{
    ffi::{CString, OsStr},
    fs::File,
    os::unix::ffi::OsStrExt,
    sync::atomic::Ordering,
};

const HEAD: usize = 64 << 10;
const MAX_REQUEST: usize = dalapp_kernel::resources::MAX_INPUT_BYTES.div_ceil(3) * 4 + HEAD;

pub(super) struct Transport {
    api: Option<&'static Api>,
    roots: CString,
}

pub(super) fn check_runtime() -> dalapp_kernel::Result<()> {
    let http = Transport::new();
    http.api.ok_or(Error::Missing)?;
    http.check_roots()
}

impl Transport {
    pub(super) fn new() -> Self {
        Self {
            api: Api::system(),
            roots: c"/etc/ssl/certs/ca-certificates.crt".to_owned(),
        }
    }

    fn check_roots(&self) -> dalapp_kernel::Result<()> {
        let file = File::open(OsStr::from_bytes(self.roots.as_bytes()))?.metadata()?;
        if file.is_file() && file.len() > 0 {
            Ok(())
        } else {
            Err(Error::Missing)
        }
    }

    fn exchange(
        &self,
        request: &HttpRequest<'_>,
        method: Method,
    ) -> Result<(u16, HttpBody, Option<String>), Dispatch> {
        if request.cancel.load(Ordering::Acquire)
            || request.body.len() > MAX_REQUEST
            || !self.supports(request.url)
        {
            return Err(Dispatch::NotSent);
        }
        transfer::Exchange::open(
            self.api.ok_or(Dispatch::NotSent)?,
            &self.roots,
            request,
            method,
        )
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Method {
    Get,
    Public,
    Post,
    Mcp,
}

impl Http for Transport {
    fn supports(&self, url: &str) -> bool {
        if self.api.is_none()
            || url.len() > 8192
            || url.contains(['\\', '#'])
            || url.chars().any(|c| c.is_control() || c.is_whitespace())
        {
            return false;
        }
        let endpoint = url.split_once('?').map_or(url, |(endpoint, _)| endpoint);
        parse(endpoint).is_ok_and(|u| !u.secure || self.check_roots().is_ok())
    }

    fn get(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.exchange(request, Method::Get).map(|(s, b, _)| (s, b))
    }

    fn get_public(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        let url = request.url.split_once('#').map_or(request.url, |(u, _)| u);
        if !public::permitted(url, request) {
            return Err(Dispatch::NotSent);
        }
        self.exchange(&HttpRequest { url, ..*request }, Method::Public)
            .map(|(s, b, _)| (s, b))
    }

    fn public_reader(&self) -> Option<&dyn dalapp_kernel::resources::PublicReader> {
        self.api
            .map(|_| self as &dyn dalapp_kernel::resources::PublicReader)
    }

    fn post(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.exchange(request, Method::Post).map(|(s, b, _)| (s, b))
    }

    fn mcp_post(
        &self,
        request: &HttpRequest<'_>,
    ) -> Result<(u16, HttpBody, Option<String>), Dispatch> {
        self.exchange(request, Method::Mcp)
    }
}

/// Only an explicitly selected HTTP proxy. An empty CURLOPT_PROXY prevents
/// environment variables from rerouting private requests and loopback calls.
fn proxy(input: Option<&str>) -> Option<CString> {
    let Some(value) = input else {
        return Some(CString::default());
    };
    let value = value.strip_prefix("http://").unwrap_or(value);
    let (host, port) = value.rsplit_once(':')?;
    if host.is_empty()
        || host.contains(['@', '/', '\\', '#', '?'])
        || host.chars().any(|c| c.is_control() || c.is_whitespace())
        || host.contains(':') && !(host.starts_with('[') && host.ends_with(']'))
        || port.parse::<u16>().ok()? == 0
    {
        return None;
    }
    CString::new(format!("http://{value}")).ok()
}
