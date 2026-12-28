//! One coalescing wake channel; SQLite owns the actual queue and all claims.
//! Timers and Android callbacks are hints, not durable work records.
use super::Core;
use dalapp_kernel::{
    Error, Phase, Ready, Result,
    channels::ChannelTools,
    chat::{Delta, Progress, Runtime},
};
use serde::Serialize;
use std::{
    panic::{AssertUnwindSafe, catch_unwind},
    sync::{
        Arc,
        atomic::Ordering,
        mpsc::{Receiver, RecvTimeoutError},
    },
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

const MAX_WORKERS: usize = 4;
const RECHECK_CLOCK: Duration = Duration::from_secs(60);
#[derive(Default, Serialize)]
pub(super) struct Live {
    #[serde(skip)]
    cancel: Arc<std::sync::atomic::AtomicBool>,
    #[serde(skip)]
    yield_task: Arc<std::sync::atomic::AtomicBool>,
    text: String,
    #[serde(skip)]
    reasoning: String,
    confirmed_tools: usize,
}
impl Live {
    fn observe(&mut self, change: Progress) {
        match change {
            Progress::Reset => {
                self.text.clear();
                self.reasoning.clear();
            }
            Progress::Draft(Delta::Text(t)) => self.text.push_str(&t),
            Progress::Draft(Delta::Reasoning(r)) => self.reasoning.push_str(&r),
            Progress::ToolConfirmed { .. } => {
                self.confirmed_tools += 1;
                self.text.clear();
                self.reasoning.clear();
            }
        }
    }
    pub(super) fn thought(&self) -> Option<&str> {
        (!self.reasoning.is_empty()).then_some(self.reasoning.as_str())
    }
    pub(super) fn request_yield(&self) {
        self.yield_task.store(true, Ordering::Release);
    }
}

pub(super) fn now() -> Result<i64> {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_err(|_| Error::Invalid)?
        .as_millis()
        .try_into()
        .map_err(|_| Error::Invalid)
}

impl Core {
    fn due(&self) -> Result<Duration> {
        let now = now()?;
        let plans = self
            .home
            .wake_plans(&self.owner, &self.models()?.installed(), 32)?;
        let mut timeout = RECHECK_CLOCK;
        for plan in plans {
            let due = plan.due.ok_or(Error::Storage)?;
            if due > now {
                timeout = timeout.min(Duration::from_millis((due - now) as u64));
                break;
            }
            match self
                .home
                .claim_due(&self.owner, &plan, now, &*self.ports.zones)
            {
                Ok(_) | Err(Error::Busy | Error::Stale | Error::Missing) => (),
                Err(error) => return Err(error),
            }
        }
        Ok(timeout)
    }

    fn followups(&self) -> Result<()> {
        let mut after = 0;
        loop {
            let sources = self.home.waiting_sources(&self.owner, after)?;
            if sources.is_empty() {
                return Ok(());
            }
            for source in sources {
                after = source;
                match self.home.claim_followup(&self.owner, source) {
                    Ok(_)
                    | Err(
                        Error::Busy
                        | Error::Stale
                        | Error::Unconfirmed
                        | Error::Denied
                        | Error::Missing,
                    ) => (),
                    Err(error) => return Err(error),
                }
            }
        }
    }

    fn run(&self, ready: &Ready) -> Result<Phase> {
        let adapter = self
            .models()?
            .models
            .get(&ready.service)
            .filter(|b| b.revision == ready.revision)
            .cloned()
            .ok_or(Error::Missing)?;
        let resources = self.resources();
        resources.route(&ready.target, ready.run, ready.recipient)?;
        let channels = ChannelTools::new(&self.home, &self.owner);
        let observe = |change| {
            if let Ok(mut live) = self.live.lock()
                && let Some(slot) = live.get_mut(&ready.run)
            {
                slot.observe(change);
            }
        };
        let (cancel, yield_task) = {
            let live = self.live.lock().map_err(|_| Error::Poisoned)?;
            let slot = live.get(&ready.run).ok_or(Error::Stale)?;
            (slot.cancel.clone(), slot.yield_task.clone())
        };
        let model = (adapter.open)(cancel);
        let yield_check =
            || yield_task.load(Ordering::Acquire) || self.closing.load(Ordering::Acquire);
        let mut runtime = Runtime::new(&ready.service, &*model)
            .with_tools(&resources)
            .with_tools(&channels)
            .observe(&observe)
            .yield_when(&yield_check);
        if adapter.preset_vision {
            runtime = runtime.with_preset_vision();
        }
        if let Some(vision) = adapter.vision.as_deref() {
            runtime = runtime.with_vision(vision);
        }
        if let Some(place) = self.ports.place.as_deref() {
            runtime = runtime.at(place);
        }
        if let Some(delays) = self.ports.retry.as_deref() {
            runtime = runtime.retry_delays(delays);
        }
        self.home.converse(ready.run, &runtime)
    }

    fn execute(&self, ready: &Ready) -> Result<()> {
        if self.closing.load(Ordering::Acquire) {
            return Ok(());
        }
        if let Err(error) = self.run(ready) {
            // The runner commits its own terminal state once claimed. Only a
            // pre-claim failure here needs to free admission, never a sent effect.
            if matches!(
                error,
                Error::Database(_) | Error::Storage | Error::Poisoned | Error::Io(_)
            ) {
                return Err(error);
            }
            // Retryable is emitted after the model step was recorded and
            // marked resumable. An immediate Resume may already have claimed
            // the next generation under this same run id.
            if matches!(error, Error::Retryable) {
                return Ok(());
            }
            match self.home.fail_admission(&self.owner, ready.run) {
                Ok(()) | Err(Error::Stale) => (),
                Err(e) => return Err(e),
            }
        }
        Ok(())
    }

    pub(super) fn stop_run(&self, run: i64) -> Result<Phase> {
        // Commit the stop before interrupting I/O. Losing the stream can
        // leave an unknown operation; it is never proof of remote cancellation.
        let phase = self.home.stop(&self.owner, run)?;
        if matches!(phase, Phase::Stopping | Phase::Stopped)
            && let Some(worker) = self.live.lock().map_err(|_| Error::Poisoned)?.get(&run)
        {
            worker.cancel.store(true, Ordering::Release);
        }
        Ok(phase)
    }

    /// After a kernel decision stopped runs in its own transaction (group stop,
    /// member removal, withdrawn handoff), interrupt their live model I/O too.
    pub(super) fn interrupt_stopping(&self) -> Result<()> {
        let live = self.live.lock().map_err(|_| Error::Poisoned)?;
        for (&run, worker) in live.iter() {
            let phase = match self.home.status(&self.owner, run) {
                Ok(status) => status.phase,
                Err(Error::Missing) => continue,
                Err(error) => return Err(error),
            };
            if matches!(phase, Phase::Stopping | Phase::Stopped) {
                worker.cancel.store(true, Ordering::Release);
            }
        }
        Ok(())
    }

    fn stop_active(&self) -> Result<()> {
        let entries: Vec<(i64, Arc<std::sync::atomic::AtomicBool>)> = self
            .live
            .lock()
            .map_err(|_| Error::Poisoned)?
            .iter()
            .map(|(&id, worker)| (id, Arc::clone(&worker.cancel)))
            .collect();
        for (id, cancel) in entries {
            let _ = self.stop_run(id);
            cancel.store(true, Ordering::Release);
        }
        Ok(())
    }
}

pub(super) fn supervise(core: Arc<Core>, rx: Receiver<()>) -> Result<()> {
    let failed = std::sync::Mutex::new(None);
    thread::scope(|scope| {
        let service = || -> Result<()> {
            while !core.closing.load(Ordering::Acquire) {
                let guard = core.gate.read().map_err(|_| Error::Poisoned)?;
                if core.closing.load(Ordering::Acquire) {
                    break;
                }
                let timeout = core.due()?;
                core.followups()?;
                for ready in core.home.ready(&core.owner, MAX_WORKERS)? {
                    let run = ready.run;
                    let mut live = core.live.lock().map_err(|_| Error::Poisoned)?;
                    if live.len() >= MAX_WORKERS {
                        break;
                    }
                    if live.contains_key(&run) {
                        continue;
                    }
                    live.insert(run, Live::default());
                    drop(live);
                    let worker = core.clone();
                    let error = &failed;
                    thread::Builder::new()
                        .name(format!("dalapp-run-{run}"))
                        .spawn_scoped(scope, move || {
                            let result = catch_unwind(AssertUnwindSafe(|| worker.execute(&ready)))
                                .unwrap_or(Err(Error::Poisoned));
                            if let Err(e) = result {
                                *error.lock().unwrap_or_else(|e| e.into_inner()) = Some(e);
                                worker.closing.store(true, Ordering::Release);
                            }
                            worker
                                .live
                                .lock()
                                .unwrap_or_else(|e| e.into_inner())
                                .remove(&run);
                            // Once the receiver is gone shutdown already owns the writer.
                            let _ = worker.signal();
                        })?;
                }
                drop(guard);
                match rx.recv_timeout(timeout) {
                    Ok(()) | Err(RecvTimeoutError::Timeout) => (),
                    Err(RecvTimeoutError::Disconnected) => return Err(Error::Poisoned),
                }
            }
            Ok(())
        };
        let result = service();
        core.closing.store(true, Ordering::Release);
        core.stop_active()?;
        result
    })?;
    match failed.into_inner().map_err(|_| Error::Poisoned)? {
        Some(error) => Err(error),
        None => Ok(()),
    }
}
