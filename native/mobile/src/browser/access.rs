use super::{Bridge, Code, Error, Result};
use serde_json::{Value, json};
use std::sync::{
    Arc, OnceLock,
    atomic::{AtomicBool, Ordering},
};

#[derive(Clone)]
pub(super) struct Access {
    origin: String,
    pub(super) private: bool,
    pub(super) scripts: bool,
    pub(super) download: bool,
    shared: bool,
    native_route: Option<Arc<OnceLock<String>>>,
    consent: bool,
    pub(super) route_epoch: u64,
    pub(super) cancelled: Arc<AtomicBool>,
}

impl Access {
    pub(super) fn public(
        url: &str,
        network: &crate::network::Network,
        cancelled: Arc<AtomicBool>,
    ) -> Result<Self> {
        Ok(Self {
            origin: super::operation::address(url, false)?
                .origin()
                .ascii_serialization(),
            private: false,
            scripts: false,
            download: true,
            shared: false,
            native_route: None,
            consent: true,
            route_epoch: network.route_epoch().map_err(|_| Error::Storage)?,
            cancelled,
        })
    }

    pub(super) fn new(payload: &Value, network: &crate::network::Network) -> Result<Option<Self>> {
        let Some(origin) = payload["site"]["origin"].as_str() else {
            return Ok(None);
        };
        Ok(Some(Self {
            origin: origin.into(),
            download: payload["download"] == true,
            scripts: payload["mode"] == "public",
            private: payload["args"]["privateNetwork"] == true,
            shared: payload["shared"] == true,
            native_route: matches!(payload["mode"].as_str(), Some("incognito" | "interactive"))
                .then(Arc::default),
            consent: payload["consent"] != true,
            route_epoch: network.route_epoch().map_err(|_| Error::Storage)?,
            cancelled: Arc::default(),
        }))
    }

    pub(super) fn destination(&self, request: &Value, main: bool) -> Bridge<(url::Url, bool)> {
        if !self.consent || self.cancelled.load(Ordering::Acquire) {
            return Err(Code::Denied);
        }
        let url =
            super::operation::address(request["url"].as_str().ok_or(Code::Invalid)?, self.private)
                .map_err(Code::from)?;
        let same = self.origin == url.origin().ascii_serialization();
        if self.shared && !same && main {
            return Err(Code::Denied);
        }
        Ok((url, same))
    }

    pub(super) fn resolve(
        &self,
        network: &Arc<crate::network::Network>,
        request: &Value,
        redirected: bool,
    ) -> Bridge<Value> {
        let (url, same) = self.destination(request, request["main"] == true)?;
        // The WebView callback refers to the original URL. Once Rust has
        // fetched anonymously, a redirect cannot hand it back to Chromium.
        let binding = self
            .native_route
            .as_ref()
            .filter(|_| !redirected && (!self.shared || same));
        let native = binding.is_some();
        if !native && !matches!(request["method"].as_str(), Some("GET" | "HEAD")) {
            return Err(Code::Denied);
        }
        let mut route = network.web_route(
            &url,
            self.private && native,
            native,
            self.route_epoch,
            &self.cancelled,
        )?;
        if self.cancelled.load(Ordering::Acquire) {
            return Err(Code::Stale);
        }
        if let Some(binding) = binding {
            let id = route["id"].as_str().ok_or(Code::Invalid)?;
            if request["initial"] == true && request["main"] == true {
                binding.get_or_init(|| id.to_owned());
            }
            if binding.get().map(String::as_str) != Some(id) {
                return Err(Code::Stale);
            }
        }
        route["native"] = json!(native);
        route["private"] = json!(self.private && native);
        Ok(route)
    }

    pub(super) fn require_consent(&mut self) {
        self.consent = false;
    }
    pub(super) fn allow(&mut self) {
        self.consent = true;
    }
    pub(super) fn stop(&self) {
        self.cancelled.store(true, Ordering::Release);
    }
}

impl super::Browser {
    pub(crate) fn retire_routes(&self, epoch: u64) {
        let mut desk = self.0.0.lock().unwrap_or_else(|err| err.into_inner());
        desk.pages
            .retain(|_, page| page.access.as_ref().is_none_or(|a| a.route_epoch >= epoch));
        for pending in &mut desk.pending {
            if pending
                .access
                .as_ref()
                .is_some_and(|a| a.route_epoch < epoch)
            {
                pending.close();
            }
        }
        self.0.1.notify_all();
    }

    pub(super) fn access(&self, request: &Value) -> Bridge<Access> {
        let access = {
            let desk = self.0.0.lock().map_err(|_| Code::Storage)?;
            desk.check(request["window"].as_u64().ok_or(Code::Invalid)?)?;
            let page = request["page"].as_str().ok_or(Code::Invalid)?;
            if let Some(open) = desk.pages.get(page) {
                open.access.clone()
            } else {
                desk.pending
                    .iter()
                    .find(|n| {
                        n.claimed
                            && (n.result.is_none()
                                || matches!(&n.result, Some(super::Outcome::Data { .. })))
                            && n.payload["page"] == page
                            && n.payload["create"] == true
                    })
                    .and_then(|n| n.access.clone())
            }
            .ok_or(Code::Stale)?
        };
        if access.route_epoch != self.1.route_epoch()? {
            return Err(Code::Stale);
        }
        Ok(access)
    }

    pub(crate) fn resource(&self, request: &Value) -> Bridge<Vec<u8>> {
        let access = self.access(request)?;
        if access.download {
            return Err(Code::Denied);
        }
        access.fetch(&self.1, request)
    }
}
