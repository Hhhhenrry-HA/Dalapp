//! A fixed public endpoint; no service keys, model headers or private proxy.
use super::{Core, HttpRequest};
use dalapp_kernel::channels::ReleaseIssue;
use std::io::Read;

const LIMIT: u64 = 2 * 1024 * 1024;

impl Core {
    pub(super) fn latest(&self, project: &str) -> Result<String, ReleaseIssue> {
        use ReleaseIssue::*;
        let http = self.ports.public_http.as_ref().ok_or(Unavailable)?;
        let url = format!("https://api.github.com/repos/{project}/releases/latest");
        let (code, body) = http
            .get(&HttpRequest {
                url: &url,
                headers: &[("Accept", "application/vnd.github+json".to_owned())],
                body: &[],
                proxy: None,
                cancel: &self.closing,
            })
            .map_err(|_| Network)?;
        match code {
            200..=299 => (),
            404 => return Err(Missing),
            403 | 429 => return Err(Limited),
            _ => return Err(Network),
        }
        let mut buffer = Vec::new();
        body.take(LIMIT + 1)
            .read_to_end(&mut buffer)
            .map_err(|_| Network)?;
        if buffer.len() as u64 > LIMIT {
            return Err(Oversize);
        }
        #[derive(serde::Deserialize)]
        struct Release {
            tag_name: String,
        }
        serde_json::from_slice::<Release>(&buffer)
            .map(|v| v.tag_name)
            .map_err(|_| Malformed)
    }
}
