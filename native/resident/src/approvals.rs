//! In-process tool reviews. The request remains tied to the exact operation
//! journaled by the kernel. A dismissal/disconnect is never an approval.
use super::Core;
use dalapp_kernel::{
    Error, Result, Target,
    resources::{Control, Decision, Item, McpTool, Outcome, Request, ResourceHost, Review},
};
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    sync::{Arc, Condvar, Mutex, atomic::Ordering},
    time::Duration,
};

struct Waiting {
    view: Arc<Review>,
    answer: Option<bool>,
}
impl Waiting {
    fn check(&self, target: &Target, run: i64) -> Result<()> {
        if self.view.run != run || &self.view.target != target {
            return Err(Error::Denied);
        }
        if self.answer.is_some() {
            return Err(Error::Stale);
        }
        Ok(())
    }
}
#[derive(Default)]
pub(super) struct Inbox {
    entries: Mutex<BTreeMap<String, Waiting>>,
    changed: Condvar,
}
impl Inbox {
    pub fn pending(&self) -> Result<Vec<Value>> {
        let views: Vec<_> = self
            .entries
            .lock()
            .map_err(|_| Error::Poisoned)?
            .values()
            .filter(|v| v.answer.is_none())
            .map(|v| v.view.clone())
            .collect();
        Ok(views.iter().map(|view| {
            let resources: Vec<_> = view.resources.iter()
                .map(|v| json!({"id":v.id,"revision":v.revision,"name":v.name,"kind":v.kind}))
                .collect();
            json!({"operation":view.operation,"target":view.target,"run":view.run,"call":view.call,
                "recipient":view.audience,"resources":resources,"previous":view.previous,"source":view.source})
        }).collect())
    }
    // Only return the operation id during polling. Resolve the exact review on
    // demand; never send the entire owner's inbox to one conversation.
    pub fn operation(&self, target: &Target, run: i64) -> Result<Option<String>> {
        let entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        Ok(entries
            .iter()
            .find(|(_, v)| v.view.private && v.check(target, run).is_ok())
            .map(|(id, _)| id.clone()))
    }
    pub fn inspect(&self, target: &Target, run: i64, id: &str) -> Result<Arc<Review>> {
        let entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        let item = entries.get(id).ok_or(Error::Stale)?;
        item.check(target, run)?;
        if !item.view.private {
            return Err(Error::Denied);
        }
        Ok(item.view.clone())
    }
    pub fn decide(&self, target: &Target, run: i64, id: &str, approve: bool) -> Result<()> {
        let mut entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        let item = entries.get_mut(id).ok_or(Error::Stale)?;
        item.check(target, run)?;
        item.answer = Some(approve);
        self.changed.notify_all();
        Ok(())
    }
    fn wait(&self, view: &Review, cancelled: &dyn Fn() -> bool) -> Result<bool> {
        let view = Arc::new(view.clone());
        let mut entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        if entries.contains_key(&view.operation) {
            return Err(Error::Conflict);
        }
        entries.insert(
            view.operation.clone(),
            Waiting {
                view: view.clone(),
                answer: None,
            },
        );
        loop {
            // Never hold the review lock while re-entering the kernel.
            drop(entries);
            let stale = cancelled();
            entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
            let answer = entries.get(&view.operation).ok_or(Error::Stale)?.answer;
            if stale || answer.is_some() {
                entries.remove(&view.operation);
                return if stale {
                    Err(Error::Stale)
                } else {
                    answer.ok_or(Error::Stale)
                };
            }
            entries = self
                .changed
                .wait_timeout(entries, Duration::from_millis(100))
                .map_err(|_| Error::Poisoned)?
                .0;
        }
    }
}

impl ResourceHost for Core {
    fn available(&self, item: &Item) -> bool {
        (matches!(item.kind, dalapp_kernel::resources::Kind::Office) && item.body == super::OFFICE)
            || (matches!(item.kind, dalapp_kernel::resources::Kind::Vision)
                && item.body == super::MEDIA)
            || self.ports.resources.available(item)
    }
    fn review(&self, view: &Review, cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        let approved = self.inbox.wait(view, &|| {
            self.closing.load(Ordering::Acquire) || cancelled()
        })?;
        Ok(if approved {
            Decision::Approve(&self.owner)
        } else {
            Decision::Reject(&self.owner)
        })
    }
    fn discover(&self, item: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        self.ports.resources.discover(item, cancelled)
    }
    fn invoke(
        &self,
        id: &str,
        item: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        self.ports.resources.invoke(id, item, request, control)
    }
    fn render(&self, kind: &str, spec: &Value, source: Option<&[u8]>) -> Result<Vec<u8>> {
        dalapp_adapters::formats::render(kind, spec, source)
    }
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<Value> {
        dalapp_adapters::formats::inspect(kind, bytes)
    }
}
