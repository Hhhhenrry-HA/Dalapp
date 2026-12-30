//! Read only the official GitHub release and its named asset. No account,
//! application token, cookies or page-provided download URL.
use super::*;
use crate::platform::wide;
use std::{
    ffi::c_void,
    io::Write,
    ptr::{null, null_mut},
};
use windows_sys::Win32::Networking::WinHttp::*;

const REPO: &str = "Hhhhenrry-HA/Dalapp";

struct Handle(*mut c_void);
impl Handle {
    fn open(raw: *mut c_void) -> io::Result<Self> {
        if raw.is_null() {
            Err(io::Error::last_os_error())
        } else {
            Ok(Self(raw))
        }
    }
}
impl Drop for Handle {
    fn drop(&mut self) {
        unsafe {
            WinHttpCloseHandle(self.0);
        }
    }
}

fn get(server: &str, path: &str, mut sink: impl FnMut(&[u8]) -> io::Result<()>) -> io::Result<()> {
    // SAFETY: synchronous WinHTTP, handles are owned in dependency order.
    // System HTTPS validation and no HTTPS->HTTP redirects are the defaults.
    unsafe {
        let session = Handle::open(WinHttpOpen(
            wide("Dalapp").as_ptr(),
            WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
            null(),
            null(),
            0,
        ))?;
        if WinHttpSetTimeouts(session.0, 10000, 10000, 10000, 20000) == 0 {
            return Err(io::Error::last_os_error());
        }
        let connection = Handle::open(WinHttpConnect(session.0, wide(server).as_ptr(), 443, 0))?;
        let request = Handle::open(WinHttpOpenRequest(
            connection.0,
            wide("GET").as_ptr(),
            wide(path).as_ptr(),
            null(),
            null(),
            null(),
            WINHTTP_FLAG_SECURE,
        ))?;
        if WinHttpSendRequest(request.0, null(), 0, null(), 0, 0, 0) == 0
            || WinHttpReceiveResponse(request.0, null_mut()) == 0
        {
            return Err(io::Error::last_os_error());
        }
        let mut status = 0u32;
        let mut size = 4;
        if WinHttpQueryHeaders(
            request.0,
            WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
            null(),
            (&mut status as *mut u32).cast(),
            &mut size,
            null_mut(),
        ) == 0
            || status != 200
        {
            return Err(io::ErrorKind::NotConnected.into());
        }
        let mut buf = vec![0u8; 65536];
        loop {
            let mut read = 0;
            if WinHttpReadData(
                request.0,
                buf.as_mut_ptr().cast(),
                buf.len() as u32,
                &mut read,
            ) == 0
            {
                return Err(io::Error::last_os_error());
            }
            if read == 0 {
                return Ok(());
            }
            sink(&buf[..read as usize])?
        }
    }
}

pub(super) fn check(current: &Version) -> io::Result<Option<Release>> {
    let mut response = Vec::new();
    get(
        "api.github.com",
        &format!("/repos/{REPO}/releases/latest"),
        |chunk| {
            if response.len() + chunk.len() > 2 << 20 {
                return Err(invalid());
            }
            response.extend_from_slice(chunk);
            Ok(())
        },
    )?;
    let data: Value = serde_json::from_slice(&response)?;
    if data["prerelease"] != false || data["draft"] != false {
        return Err(invalid());
    }
    let tag = data["tag_name"].as_str().ok_or_else(invalid)?;
    let version =
        Version::parse(tag.strip_prefix('v').ok_or_else(invalid)?).map_err(|_| invalid())?;
    if !version.pre.is_empty() || !version.build.is_empty() {
        return Err(invalid());
    }
    if version <= *current {
        return Ok(None);
    }
    let name = format!("dalapp-{tag}-windows-x64.msi");
    let asset = data["assets"]
        .as_array()
        .and_then(|items| items.iter().find(|v| v["name"] == name))
        .ok_or_else(invalid)?;
    let path = format!("/{REPO}/releases/download/{tag}/{name}");
    if asset["browser_download_url"] != format!("https://github.com{path}") {
        return Err(invalid());
    }
    let size = asset["size"]
        .as_u64()
        .filter(|s| *s > 0)
        .ok_or_else(invalid)?;
    let sha = asset["digest"]
        .as_str()
        .and_then(|s| s.strip_prefix("sha256:"))
        .filter(|s| s.len() == 64 && s.bytes().all(|b| b.is_ascii_hexdigit()))
        .ok_or_else(invalid)?;
    Ok(Some(Release {
        version: version.to_string(),
        path,
        size,
        digest: sha.to_ascii_lowercase(),
    }))
}

pub(super) fn fetch(release: &Release, progress: &Progress, path: &Path) -> io::Result<()> {
    let mut file = fs::File::create_new(path)?;
    let mut hash = Sha256::new();
    let mut total = 0;
    get("github.com", &release.path, |chunk| {
        if progress.cancel.load(Ordering::Acquire) {
            return Err(io::ErrorKind::Interrupted.into());
        }
        total += chunk.len() as u64;
        if total > release.size {
            return Err(invalid());
        }
        file.write_all(chunk)?;
        hash.update(chunk);
        progress.bytes.store(total, Ordering::Release);
        Ok(())
    })?;
    file.sync_all()?;
    drop(file);
    if total != release.size || hex(hash) != release.digest {
        return Err(invalid());
    }
    installer::verify(path, release)
}
