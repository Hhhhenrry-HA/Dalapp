use super::fetch::ResourceRequest;
use super::{Bridge, Code, Error, Result};
use crate::network::WebRoute;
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

    pub(super) fn new(
        work: &super::BrowserWork,
        network: &crate::network::Network,
    ) -> Result<Option<Self>> {
        let Some(site) = &work.site else {
            return Ok(None);
        };
        Ok(Some(Self {
            origin: site.origin.clone(),
            download: work.download,
            scripts: work.mode == super::BrowserMode::Public,
            private: work.private_network,
            shared: work.shared,
            native_route: work.mode.native().then(Arc::default),
            consent: !work.consent,
            route_epoch: network.route_epoch().map_err(|_| Error::Storage)?,
            cancelled: Arc::default(),
        }))
    }

    pub(super) fn destination(&self, address: &str, main: bool) -> Bridge<(url::Url, bool)> {
        if !self.consent || self.cancelled.load(Ordering::Acquire) {
            return Err(Code::Denied);
        }
        let url = super::operation::address(address, self.private).map_err(Code::from)?;
        let same = self.origin == url.origin().ascii_serialization();
        if self.shared && !same && main {
            return Err(Code::Denied);
        }
        Ok((url, same))
    }

    pub(super) fn ensure_current(&self, network: &crate::network::Network) -> Bridge<()> {
        if self.cancelled.load(Ordering::Acquire) || network.route_epoch()? != self.route_epoch {
            return Err(Code::Stale);
        }
        Ok(())
    }

    pub(super) fn resolve(
        &self,
        network: &Arc<crate::network::Network>,
        request: &ResourceRequest<'_>,
        url: &str,
        redirected: bool,
    ) -> Bridge<WebRoute> {
        let (url, same) = self.destination(url, request.main)?;
        // The WebView callback refers to the original URL. Once Rust has
        // fetched anonymously, a redirect cannot hand it back to Chromium.
        let binding = self
            .native_route
            .as_ref()
            .filter(|_| !redirected && (!self.shared || same));
        let native = binding.is_some();
        if !native && !matches!(request.method, "GET" | "HEAD") {
            return Err(Code::Denied);
        }
        let route = network.web_route(
            &url,
            self.private && native,
            native,
            self.route_epoch,
            &self.cancelled,
        )?;
        self.ensure_current(network)?;
        if let WebRoute::Native(gateway) = &route {
            let binding = binding.ok_or(Code::Denied)?;
            let id = gateway.id();
            if request.initial && request.main {
                binding.get_or_init(|| id.to_owned());
            }
            if binding.get().map(String::as_str) != Some(id) {
                return Err(Code::Stale);
            }
        }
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

    pub(super) fn access(&self, window: u64, page: &str) -> Bridge<Access> {
        let access = {
            let desk = self.0.0.lock().map_err(|_| Code::Storage)?;
            desk.check(window)?;
            if let Some(open) = desk.pages.get(page) {
                open.access.clone()
            } else {
                desk.pending
                    .iter()
                    .find(|n| {
                        n.claimed
                            && (n.result.is_none()
                                || matches!(&n.result, Some(super::Outcome::Data { .. })))
                            && n.work.page == page
                            && n.work.create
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
}
