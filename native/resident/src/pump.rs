//! One coalescing wake channel; SQLite owns the actual queue and all claims.
//! Timers and Android callbacks are hints, not durable work records.
use super::Core;
mod maintenance;
use dalapp_kernel::{
    Error, Phase, Ready, Result,
    channels::ChannelTools,
    chat::{ContextMeter, Delta, Progress, Runtime},
};
pub(super) use maintenance::Maintenance;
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
/// The live reply text since the last confirmed tool batch.
#[derive(Serialize)]
pub struct LiveDraft {
    text: String,
    confirmed_tools: usize,
}

#[derive(Default)]
pub(super) struct Live {
    maintenance: bool,
    background: bool,
    cancel: Arc<std::sync::atomic::AtomicBool>,
    yield_task: Arc<std::sync::atomic::AtomicBool>,
    text: String,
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
    pub(super) fn draft(&self) -> LiveDraft {
        LiveDraft {
            text: self.text.clone(),
            confirmed_tools: self.confirmed_tools,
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

impl dalapp_kernel::channels::WorkHost for Core {
    fn external(&self) -> Option<&dyn dalapp_kernel::channels::RemoteJobs> {
        self.ports.jobs.as_deref()
    }
    fn wake(&self) -> Result<()> {
        self.signal()
    }
    fn stop(&self, run: i64) -> Result<Phase> {
        self.stop_run(run)
    }
}

impl Core {
    fn due(&self) -> Result<Duration> {
        let now = now()?;
        let plans = self
            .home
            .wake_plans(&self.owner, &self.models()?.installed(), 32)?;
        let mut timeout = RECHECK_CLOCK;
        if let Some(next) = self
            .home
            .tick_timers(&self.owner, now, &*self.ports.zones)?
        {
            timeout = timeout.min(Duration::from_millis(next.saturating_sub(now).max(0) as u64));
        }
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

    pub(super) fn context_meter(&self) -> ContextMeter<'_> {
        ContextMeter {
            resources: self.resources(),
            channels: ChannelTools::new(&self.home, &self.owner).with_background(self),
            place: self.ports.place.as_deref(),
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
        let inputs = self.context_meter();
        inputs
            .resources
            .route(&ready.target, ready.run, ready.recipient)?;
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
        let model = (adapter.open)(cancel.clone());
        let target = ready.compaction.as_ref().and_then(|p| p.summary.as_ref());
        let summary = if let Some(t) = target {
            self.models()?
                .models
                .get(&t.service)
                .filter(|b| b.revision == t.revision)
                .map(|b| (b.open)(cancel.clone()))
        } else {
            None
        };
        let yield_check =
            || yield_task.load(Ordering::Acquire) || self.closing.load(Ordering::Acquire);
        let mut runtime = Runtime::new(&ready.service, &*model)
            .with_context_meter(&inputs)
            .interactive(cancel)
            .with_tools(&inputs.resources)
            .with_tools(&inputs.channels)
            .observe(&observe)
            .yield_when(&yield_check);
        if let (Some(t), Some(writer)) = (target, summary.as_deref()) {
            runtime = runtime.with_summary(&t.service, t.revision, writer);
        }
        if adapter.preset_vision {
            runtime = runtime.with_preset_vision();
        }
        if let Some(vision) = adapter.vision.as_deref() {
            runtime = runtime.with_vision(vision);
        }
        if let Some(place) = inputs.place {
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
        let result = self.run(ready);
        if !matches!(&result, Ok(Phase::Suspended)) {
            self.ports.resources.host().release_pages(ready.run);
        }
        if let Err(error) = result {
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
        // Suspended tasks have no worker left to release their foreground pages.
        if phase == Phase::Stopped {
            self.ports.resources.host().release_pages(run);
        }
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
        self.maintenance.stop()?;
        let entries: Vec<(i64, Arc<std::sync::atomic::AtomicBool>)> = self
            .live
            .lock()
            .map_err(|_| Error::Poisoned)?
            .iter()
            .map(|(&id, worker)| (id, Arc::clone(&worker.cancel)))
            .collect();
        let mut result = Ok(());
        for (id, cancel) in entries {
            if let Err(e) = self.stop_run(id)
                && !matches!(e, Error::Missing)
            {
                result = Err(e);
            }
            cancel.store(true, Ordering::Release);
        }
        result
    }
}

pub(super) fn supervise(core: Arc<Core>, rx: Receiver<()>) -> Result<()> {
    let failed = std::sync::Mutex::new(None);
    let reading = std::sync::atomic::AtomicBool::new(false);
    thread::scope(|scope| {
        let service = || -> Result<()> {
            while !core.closing.load(Ordering::Acquire) {
                let guard = core.gate.read().map_err(|_| Error::Poisoned)?;
                if core.closing.load(Ordering::Acquire) {
                    break;
                }
                let mut timeout = core.due()?;
                // The public feed has a single bounded lane independent from chat.
                if !reading.load(Ordering::Acquire)
                    && let Some(read) = core.home.next_release(&core.owner)?
                {
                    reading.store(true, Ordering::Release);
                    let (worker, busy, error) = (core.clone(), &reading, &failed);
                    thread::Builder::new()
                        .name("dalapp-public-feed".into())
                        .spawn_scoped(scope, move || {
                            let result = catch_unwind(AssertUnwindSafe(|| {
                                let value = worker.latest(&read.project);
                                worker.home.record_release(
                                    &worker.owner,
                                    read.id,
                                    value.as_deref().map_err(|e| *e),
                                )
                            }))
                            .unwrap_or(Err(Error::Poisoned));
                            if let Err(e) = result {
                                *error.lock().unwrap_or_else(|e| e.into_inner()) = Some(e);
                                worker.closing.store(true, Ordering::Release);
                            }
                            busy.store(false, Ordering::Release);
                            let _ = worker.signal();
                        })?;
                }
                core.followups()?;
                core.home
                    .claim_group_rounds(&core.owner, &core.models()?.installed())?;
                // Preserve normal concurrency and keep one bounded execution
                // lane for children even if every primary is waiting on one.
                let spare = {
                    let live = core.live.lock().map_err(|_| Error::Poisoned)?;
                    live.values().filter(|s| !s.maintenance).count() >= MAX_WORKERS
                        && !live.values().any(|s| s.background)
                };
                for ready in core.home.ready_lanes(&core.owner, MAX_WORKERS, spare)? {
                    let run = ready.run;
                    let mut live = core.live.lock().map_err(|_| Error::Poisoned)?;
                    let background =
                        matches!(ready.recipient, dalapp_kernel::resources::Audience::Work(_));
                    if live.values().filter(|s| !s.maintenance).count() >= MAX_WORKERS
                        && (!background || live.values().any(|s| s.background))
                    {
                        break;
                    }
                    if live.contains_key(&run) {
                        continue;
                    }
                    live.insert(
                        run,
                        Live {
                            background,
                            ..Live::default()
                        },
                    );
                    drop(live);
                    let worker = core.clone();
                    let error = &failed;
                    thread::Builder::new()
                        .name(format!("dalapp-run-{run}"))
                        .spawn_scoped(scope, move || {
                            let result = catch_unwind(AssertUnwindSafe(|| {
                                worker.execute(&ready)?;
                                if ready.recipient == dalapp_kernel::resources::Audience::Private {
                                    worker.home.note_finished(
                                        &worker.owner,
                                        &ready.target,
                                        now()?,
                                    )?;
                                }
                                Ok(())
                            }))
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
                // Run maintenance only after admitting interactive work.
                // A full pool wakes on completion rather than polling at 0ms.
                while let Some((job, cancel)) = core.reserve_maintenance(&mut timeout)? {
                    let worker = core.clone();
                    let error = &failed;
                    thread::Builder::new()
                        .name("dalapp-maintenance".into())
                        .spawn_scoped(scope, move || {
                            let result =
                                catch_unwind(AssertUnwindSafe(|| worker.maintain(&job, cancel)))
                                    .unwrap_or(Err(Error::Poisoned));
                            if let Err(e) = worker.maintenance.finish(job, result) {
                                *error.lock().unwrap_or_else(|e| e.into_inner()) = Some(e);
                                worker.closing.store(true, Ordering::Release);
                            }
                            let _ = worker.signal();
                        })?;
                }
                if core.live.lock().map_err(|_| Error::Poisoned)?.is_empty()
                    && core.home.reduce_history(&core.owner)? > 0
                {
                    timeout = timeout.min(Duration::from_secs(1));
                }
                drop(guard);
                match rx.recv_timeout(timeout) {
                    Ok(()) | Err(RecvTimeoutError::Timeout) => (),
                    Err(RecvTimeoutError::Disconnected) => return Err(Error::Poisoned),
                }
            }
            Ok(())
        };
        // Wake the listeners and release workers even if the clock itself
        // unwinds. A failed supervisor must never leave a healthy-looking API.
        let result = catch_unwind(AssertUnwindSafe(service)).unwrap_or(Err(Error::Poisoned));
        core.closing.store(true, Ordering::Release);
        core.stop_active()?;
        result
    })?;
    match failed.into_inner().map_err(|_| Error::Poisoned)? {
        Some(error) => Err(error),
        None => Ok(()),
    }
}
