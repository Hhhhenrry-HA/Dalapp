//! SQLite supplies the work. Only worker ownership, the last measured idle
//! window and retry delays belong to this process.
use super::{Core, Live, now};
use dalapp_kernel::{
    Error, Result,
    chat::{IdleJob, MemoryJob},
};
use std::{
    collections::BTreeMap,
    sync::{
        Arc, Condvar, Mutex, MutexGuard,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};

const SLOTS: usize = 2;
const RETRY_MS: i64 = 300_000;

#[derive(Default)]
pub(crate) struct Maintenance {
    queue: Mutex<Queue>,
    changed: Condvar,
}

#[derive(Default)]
struct Queue {
    active: BTreeMap<String, (bool, Arc<AtomicBool>)>,
    admitting: BTreeMap<String, usize>,
    measured: BTreeMap<String, IdleJob>,
    delayed: BTreeMap<String, (MemoryJob, i64)>,
}

pub(crate) struct Admission<'a> {
    maintenance: &'a Maintenance,
    who: String,
}

impl Drop for Admission<'_> {
    fn drop(&mut self) {
        let mut queue = self
            .maintenance
            .queue
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if let Some(count) = queue.admitting.get_mut(&self.who) {
            *count -= 1;
            if *count == 0 {
                queue.admitting.remove(&self.who);
            }
        }
    }
}

pub(super) enum Job {
    Idle(IdleJob),
    Memory(MemoryJob),
}

impl Job {
    fn assistant(&self) -> &str {
        match self {
            Self::Idle(job) => &job.target.assistant,
            Self::Memory(job) => &job.assistant,
        }
    }
}

impl Maintenance {
    fn lock(&self) -> Result<MutexGuard<'_, Queue>> {
        self.queue.lock().map_err(|_| Error::Poisoned)
    }

    // Register before acquiring the resident gate so shutdown can cancel a
    // slow summary and other assistants remain usable during the wait.
    pub(crate) fn sending(&self, who: &str, closing: &AtomicBool) -> Result<Admission<'_>> {
        let mut queue = self.lock()?;
        while queue.active.get(who).is_some_and(|(idle, _)| *idle)
            && !closing.load(Ordering::Acquire)
        {
            queue = self.changed.wait(queue).map_err(|_| Error::Poisoned)?;
        }
        if closing.load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        *queue.admitting.entry(who.to_owned()).or_default() += 1;
        Ok(Admission {
            maintenance: self,
            who: who.to_owned(),
        })
    }

    pub(super) fn stop(&self) -> Result<()> {
        for (_, cancel) in self.lock()?.active.values() {
            cancel.store(true, Ordering::Release);
        }
        self.changed.notify_all();
        Ok(())
    }

    pub(super) fn finish(&self, job: Job, result: Result<()>) -> Result<()> {
        let mut queue = self.lock()?;
        let who = job.assistant().to_owned();
        queue.active.remove(&who);
        self.changed.notify_all();
        if let Err(e @ (Error::Poisoned | Error::Storage | Error::Database(_) | Error::Io(_))) =
            result
        {
            return Err(e);
        }
        match job {
            Job::Idle(item) => {
                // New activity, a changed selection or a new checkpoint gives
                // a different identity. Never buy another call on a clock tick.
                if !matches!(result, Err(Error::Stale | Error::Busy)) {
                    queue.measured.insert(who, item);
                }
            }
            Job::Memory(item) => {
                if matches!(result, Ok(()) | Err(Error::Unconfirmed)) {
                    queue.delayed.remove(&who);
                } else {
                    // Unconfirmed dispatches are blocked in the journal itself.
                    queue
                        .delayed
                        .insert(who, (item, now()?.saturating_add(RETRY_MS)));
                }
            }
        }
        Ok(())
    }
}

impl Core {
    fn next_job(&self, queue: &Queue, at: i64) -> Result<Option<(i64, Job)>> {
        let mut next = self
            .home
            .next_idle(&self.owner, &self.models()?.installed(), |item| {
                let who = &item.target.assistant;
                queue.active.contains_key(who)
                    || queue.admitting.contains_key(who)
                    || queue.measured.get(who) == Some(item)
            })?
            .map(|item| (item.due, Job::Idle(item)));
        for item in self.home.memory_jobs(&self.owner)? {
            if queue.active.contains_key(&item.assistant) {
                continue;
            }
            // Configuration changes wake the resident. No alarm can enable
            // tools or install a missing service, so don't schedule one.
            match self.home.memory_model(&self.owner, &item) {
                Ok((service, revision)) if self.models()?.usable(&service, revision) => (),
                Ok(_) | Err(Error::Invalid | Error::Missing | Error::Stale) => continue,
                Err(error) => return Err(error),
            }
            let due = queue
                .delayed
                .get(&item.assistant)
                .filter(|(prior, _)| prior == &item)
                .map_or(at, |(_, due)| *due);
            if next.as_ref().is_none_or(|(other, _)| due < *other) {
                next = Some((due, Job::Memory(item)));
            }
        }
        Ok(next)
    }

    pub(crate) fn maintenance_due(&self) -> Result<Option<i64>> {
        let queue = self.maintenance.lock()?;
        let at = now()?;
        if !queue.active.is_empty() {
            return Ok(Some(at));
        }
        Ok(self.next_job(&queue, at)?.map(|(due, _)| due))
    }

    pub(super) fn reserve_maintenance(
        &self,
        timeout: &mut Duration,
    ) -> Result<Option<(Job, Arc<AtomicBool>)>> {
        let mut queue = self.maintenance.lock()?;
        if queue.active.len() >= SLOTS {
            return Ok(None);
        }
        let at = now()?;
        let Some((due, job)) = self.next_job(&queue, at)? else {
            return Ok(None);
        };
        if due > at {
            *timeout = (*timeout).min(Duration::from_millis((due - at) as u64));
            return Ok(None);
        }
        let cancel = Arc::<AtomicBool>::default();
        queue.active.insert(
            job.assistant().to_owned(),
            (matches!(&job, Job::Idle(_)), cancel.clone()),
        );
        Ok(Some((job, cancel)))
    }

    pub(super) fn maintain(&self, job: &Job, cancel: Arc<AtomicBool>) -> Result<()> {
        if self.closing.load(Ordering::Acquire) {
            return Err(Error::Stale);
        }
        match job {
            Job::Idle(item) => {
                let installed: Vec<_> = self
                    .models()?
                    .installed()
                    .into_iter()
                    .map(|(id, rev)| (id.to_owned(), rev))
                    .collect();
                let refs: Vec<_> = installed
                    .iter()
                    .map(|(id, rev)| (id.as_str(), *rev))
                    .collect();
                let Some(ready) = self.home.claim_idle(
                    &self.owner,
                    item,
                    now()?,
                    &refs,
                    &self.context_meter(),
                )?
                else {
                    return Ok(());
                };
                self.live.lock().map_err(|_| Error::Poisoned)?.insert(
                    ready.run,
                    Live {
                        cancel,
                        maintenance: true,
                        ..Live::default()
                    },
                );
                let result = self.execute(&ready);
                self.live
                    .lock()
                    .map_err(|_| Error::Poisoned)?
                    .remove(&ready.run);
                result
            }
            Job::Memory(item) => {
                let (service, revision) = self.home.memory_model(&self.owner, item)?;
                let binding = {
                    let models = self.models()?;
                    if !models.usable(&service, revision) {
                        return Err(Error::Missing);
                    }
                    models.models.get(&service).cloned().ok_or(Error::Missing)?
                };
                let model = (binding.open)(cancel.clone());
                self.home
                    .consolidate(&self.owner, item, &service, revision, &*model, &|| {
                        cancel.load(Ordering::Acquire)
                    })
                    .map(|_| ())
            }
        }
    }
}
