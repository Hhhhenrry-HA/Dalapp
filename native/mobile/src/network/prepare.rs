//! A first connection and a manual test can share one non-billable request.
//! Nothing here receives a model URL, headers, or body.
use super::{Bridge, Code, KEY, MAX, Network, Node, TEST, stage};
use dalapp_resident::{Http, HttpRequest};
use serde_json::{Value, json};
use std::{
    sync::{
        Arc, Condvar, Mutex, Weak,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

const PQ: &str = "support-x25519mlkem768";

impl Node {
    pub(super) fn negotiable(&self) -> bool {
        self.config["reality-opts"]
            .as_object()
            .is_some_and(|opts| !opts.contains_key(PQ))
            && self.config.get("client-fingerprint").is_none_or(|value| {
                value
                    .as_str()
                    .is_some_and(|fp| fp.eq_ignore_ascii_case("chrome"))
            })
    }

    // The OS chooses a free loopback socket and generates its one-use password.
    // Neither belongs in the saved node or in a command line.
    pub(super) fn core(&self, learned: Option<bool>) -> Value {
        let mut outbound = self.config.clone();
        outbound["name"] = json!("selected");
        if let Some(mode) = learned {
            outbound["reality-opts"][PQ] = json!(mode);
            outbound["client-fingerprint"] = json!("chrome");
        }
        Self::listener(Some(outbound))
    }

    pub(super) fn listener(outbound: Option<Value>) -> Value {
        let target = if outbound.is_some() {
            "selected"
        } else {
            "DIRECT"
        };
        json!({
            "mode":"rule", "log-level":"silent", "find-process-mode":"off",
            "geo-auto-update":false, "profile":{"store-selected":false},
            "listeners":[{"name":"local","type":"http","proxy":target,
                "users":[{"username":"app"}]}],
            "proxies":outbound.into_iter().collect::<Vec<_>>(), "rules":[format!("MATCH,{target}")]
        })
    }
}

type Check = Bridge<Option<bool>>;
type Reply = Arc<(Mutex<Option<Check>>, Condvar)>;

struct Waiters {
    epoch: u64,
    reply: Reply,
    stop: Arc<AtomicBool>,
}
impl Drop for Waiters {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::Release);
    }
}

#[derive(Default)]
pub(super) struct Probes(Mutex<Weak<Waiters>>);

impl Probes {
    pub(super) fn retire(&self, epoch: u64) {
        if let Ok(slot) = self.0.lock()
            && let Some(active) = slot.upgrade()
            && active.epoch < epoch
        {
            active.stop.store(true, Ordering::Release);
        }
    }
}

impl Network {
    pub(super) fn negotiate(
        self: &Arc<Self>,
        node: &Node,
        epoch: u64,
        cancel: &AtomicBool,
    ) -> Check {
        let mut slot = self.probes.0.lock().map_err(|_| Code::Storage)?;
        if self.route_epoch()? != epoch {
            return Err(Code::Stale);
        }
        let waiting = match slot.upgrade().filter(|a| a.epoch == epoch) {
            Some(active) => active,
            None => {
                let reply = Reply::default();
                let stop = Arc::<AtomicBool>::default();
                let waiting = Arc::new(Waiters {
                    epoch,
                    reply: reply.clone(),
                    stop: stop.clone(),
                });
                let network = self.clone();
                let expected = node.clone();
                std::thread::Builder::new()
                    .name("dalapp-route-check".into())
                    .spawn(move || {
                        let result = network.check_modes(&expected, epoch, &stop);
                        if let Ok(mut done) = reply.0.lock() {
                            *done = Some(result);
                            reply.1.notify_all();
                        }
                    })
                    .map_err(|_| Code::Unavailable)?;
                *slot = Arc::downgrade(&waiting);
                waiting
            }
        };
        drop(slot);
        let (lock, signal) = &*waiting.reply;
        let mut status = lock.lock().map_err(|_| Code::Storage)?;
        while !cancel.load(Ordering::Acquire) {
            if let Some(answer) = *status {
                return answer;
            }
            status = signal
                .wait_timeout(status, Duration::from_millis(40))
                .map_err(|_| Code::Storage)?
                .0;
        }
        Err(Code::Unavailable)
    }

    fn check_modes(&self, expected: &Node, epoch: u64, stop: &Arc<AtomicBool>) -> Check {
        let first = expected.reality_pq.unwrap_or(false);
        for mode in [first, !first] {
            let current = {
                let state = self.state.read().map_err(|_| Code::Storage)?;
                state
                    .as_ref()
                    .filter(|s| s.enabled && s.route_epoch == epoch)
                    .and_then(|s| s.selected())
                    .ok_or(Code::Stale)?
                    .reality_pq
            };
            if current != expected.reality_pq {
                return Ok(current);
            }
            if stop.load(Ordering::Acquire) {
                return Err(Code::Unavailable);
            }
            let route = expected
                .transport(Some(mode), Some(8000))
                .and_then(|r| r.encode())
                .map_err(|_| Code::Invalid)?;
            if !self.connected(&route, stop) {
                continue;
            }
            if stop.load(Ordering::Acquire) {
                return Err(Code::Unavailable);
            }
            if current != Some(mode) {
                self.remember(expected, epoch, mode)?;
            }
            return Ok(Some(mode));
        }
        // A blocked test origin says nothing about the real destination. The
        // caller may use the original node once, never a different route.
        Ok(None)
    }

    fn connected(&self, route: &str, cancel: &Arc<AtomicBool>) -> bool {
        let Some(http) = &self.raw else {
            return false;
        };
        matches!(
            http.get(&HttpRequest {
                url: TEST,
                headers: &[],
                proxy: Some(route),
                body: &[],
                cancel,
            }),
            Ok((204, _))
        )
    }

    pub(super) fn test(self: &Arc<Self>, node: &Node, epoch: u64) -> Bridge<()> {
        let passed = if node.negotiable() {
            self.negotiate(node, epoch, &AtomicBool::new(false))?
                .is_some()
        } else {
            let route = node
                .transport(None, Some(20_000))
                .and_then(|r| r.encode())
                .map_err(|_| Code::Invalid)?;
            self.connected(&route, &Arc::default())
        };
        passed.then_some(()).ok_or(Code::Unavailable)
    }

    fn remember(&self, node: &Node, epoch: u64, mode: bool) -> Bridge<()> {
        let mut env = self.vm.attach_current_thread().map_err(|_| Code::Storage)?;
        let mut live = self.state.write().map_err(|_| Code::Storage)?;
        let mut next = live
            .as_ref()
            .filter(|s| {
                s.route_epoch == epoch
                    && s.enabled
                    && s.selected_id.as_deref() == Some(node.id.as_str())
            })
            .ok_or(Code::Stale)?
            .clone();
        let selected = next
            .nodes
            .iter_mut()
            .find(|n| n.id == node.id)
            .ok_or(Code::Stale)?;
        selected.reality_pq = Some(mode);
        let bytes = serde_json::to_vec(&next).map_err(|_| Code::Storage)?;
        if bytes.len() > MAX {
            return Err(Code::Budget);
        }
        stage(
            &mut env,
            self.vault.as_ref().ok_or(Code::Storage)?.as_obj(),
            KEY,
            &bytes,
        )
        .map_err(Code::from)?;
        *live = Some(next);
        Ok(())
    }
}
