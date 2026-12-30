//! Public pages and returned media are untrusted destinations. Validate every
//! address libcurl is about to dial, rather than resolving twice or trusting
//! the text of a URL. The original host remains the TLS identity.
use super::{Transport, curl::Ptr, parse};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, PublicReader},
};
use dalapp_resident::{Dispatch, HttpRequest, ToolHost, public_ip, web_text};
use std::{
    ffi::{c_int, c_uint},
    net::{IpAddr, Ipv4Addr, Ipv6Addr},
};

impl Transport {
    fn anonymous(&self, url: &str, control: &Control<'_>, media: bool) -> Result<Vec<u8>> {
        match ToolHost::fetch_public(self, url, None, control, media) {
            Ok((200..=299, body)) => Ok(body),
            Err(Dispatch::NotSent) => Err(Error::Denied),
            _ => Err(Error::Content),
        }
    }
}

impl PublicReader for Transport {
    fn download(&self, url: &str, control: &Control<'_>) -> Result<Vec<u8>> {
        self.anonymous(url, control, true)
    }

    fn read_page(&self, url: &str, control: &Control<'_>) -> Result<String> {
        let bytes = self.anonymous(url, control, false)?;
        Ok(web_text(
            std::str::from_utf8(&bytes).map_err(|_| Error::Content)?,
        ))
    }
}

pub(super) fn permitted(url: &str, request: &HttpRequest<'_>) -> bool {
    // An HTTP proxy would resolve the final host itself and hide the address
    // from open_socket. Never silently bypass a configured proxy either.
    if request.proxy.is_some()
        || !request.body.is_empty()
        || !request
            .headers
            .iter()
            .all(|(key, _)| key.eq_ignore_ascii_case("Accept"))
    {
        return false;
    }
    let Ok(target) = parse(url.split_once('?').map_or(url, |(u, _)| u)) else {
        return false;
    };
    let host = target.host.trim_end_matches('.');
    if let Ok(ip) = host.parse::<IpAddr>() {
        return public_ip(ip.to_canonical());
    }
    host.rsplit_once('.').is_some_and(|(_, suffix)| {
        !matches!(
            suffix.to_ascii_lowercase().as_str(),
            "local" | "localhost" | "internal" | "onion"
        )
    })
}

// libcurl's curl_sockaddr. The trailing address extends to addrlen bytes.
#[repr(C)]
pub(super) struct Address {
    family: c_int,
    kind: c_int,
    protocol: c_int,
    len: c_uint,
    addr: libc::sockaddr,
}

pub(super) type Open = unsafe extern "C" fn(Ptr, c_int, *mut Address) -> c_int;

pub(super) unsafe extern "C" fn open_socket(_: Ptr, purpose: c_int, raw: *mut Address) -> c_int {
    // SAFETY: CURLOPT_OPENSOCKETFUNCTION supplies the resolved address;
    // check the family and byte count before reading the corresponding form.
    let addr = unsafe { &*raw };
    let data = unsafe { &raw const (*raw).addr };
    if purpose != 0 || addr.kind != libc::SOCK_STREAM {
        return -1;
    }
    let ip = match addr.family {
        libc::AF_INET if addr.len as usize >= size_of::<libc::sockaddr_in>() => {
            let remote = unsafe { data.cast::<libc::sockaddr_in>().read_unaligned() };
            IpAddr::V4(Ipv4Addr::from(remote.sin_addr.s_addr.to_ne_bytes()))
        }
        libc::AF_INET6 if addr.len as usize >= size_of::<libc::sockaddr_in6>() => {
            let remote = unsafe { data.cast::<libc::sockaddr_in6>().read_unaligned() };
            IpAddr::V6(Ipv6Addr::from(remote.sin6_addr.s6_addr))
        }
        _ => return -1,
    };
    if !public_ip(ip.to_canonical()) {
        return -1;
    }
    // SAFETY: return an unconnected socket for precisely this address family.
    // libcurl owns it from here and connects to the address just checked.
    unsafe { libc::socket(addr.family, addr.kind | libc::SOCK_CLOEXEC, addr.protocol) }
}
