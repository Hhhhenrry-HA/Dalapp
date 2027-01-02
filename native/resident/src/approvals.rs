//! In-process tool reviews. The request remains tied to the exact operation
//! journaled by the kernel. A dismissal/disconnect is never an approval.
use super::Core;
use dalapp_kernel::{
    Error, Result, Target,
    resources::{Control, Decision, Item, McpTool, Outcome, Request, ResourceHost, Review},
};
use serde::Serialize;
use serde_json::Value;
use std::{
    collections::BTreeMap,
    sync::{Arc, Condvar, Mutex, atomic::Ordering},
    time::Duration,
};

/// A resource the reviewed call would read, named for the owner.
#[derive(Serialize)]
pub struct ReviewResource {
    id: String,
    revision: i64,
    name: String,
    kind: dalapp_kernel::resources::Kind,
}

/// A tool call waiting for the owner. The preview itself is fetched on demand.
#[derive(Serialize)]
pub struct PendingTool {
    operation: String,
    target: Target,
    pub run: i64,
    call: dalapp_kernel::chat::ToolCall,
    recipient: Option<dalapp_kernel::resources::Audience>,
    /// Releasing a reply to a recipient, not an ordinary tool.
    delivery: bool,
    resources: Vec<ReviewResource>,
    previous: Option<dalapp_kernel::resources::FileVersion>,
    source: Option<dalapp_kernel::resources::FileVersion>,
}

struct Waiting {
    view: Arc<Review>,
    answer: Option<bool>,
}
pub(super) enum Answer {
    Allow,
    AcceptChange,
    Refuse,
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
    pub fn pending(&self) -> Result<Vec<PendingTool>> {
        let views: Vec<_> = self
            .entries
            .lock()
            .map_err(|_| Error::Poisoned)?
            .values()
            .filter(|v| v.answer.is_none())
            .map(|v| v.view.clone())
            .collect();
        Ok(views
            .iter()
            .map(|view| PendingTool {
                operation: view.operation.clone(),
                target: view.target.clone(),
                run: view.run,
                call: view.call.clone(),
                recipient: view.audience.clone(),
                delivery: view.delivery(),
                resources: view
                    .resources
                    .iter()
                    .map(|v| ReviewResource {
                        id: v.id.clone(),
                        revision: v.revision,
                        name: v.name.clone(),
                        kind: v.kind,
                    })
                    .collect(),
                previous: view.previous.clone(),
                source: view.source.clone(),
            })
            .collect())
    }
    // Only return the operation id during polling. Resolve the exact review on
    // demand; never send the entire owner's inbox to one conversation.
    pub fn operation(&self, target: &Target, run: i64) -> Result<Option<String>> {
        let entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        Ok(entries
            .iter()
            .find(|(_, v)| v.view.personal && v.check(target, run).is_ok())
            .map(|(id, _)| id.clone()))
    }
    pub fn inspect(&self, target: &Target, run: i64, id: &str) -> Result<Arc<Review>> {
        let entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        let item = entries.get(id).ok_or(Error::Stale)?;
        item.check(target, run)?;
        Ok(item.view.clone())
    }
    pub fn decide(&self, target: &Target, run: i64, id: &str, answer: Answer) -> Result<()> {
        let mut entries = self.entries.lock().map_err(|_| Error::Poisoned)?;
        let item = entries.get_mut(id).ok_or(Error::Stale)?;
        item.check(target, run)?;
        item.answer = Some(match answer {
            Answer::Refuse => false,
            Answer::Allow if item.view.owner_change() => return Err(Error::Denied),
            Answer::AcceptChange if !item.view.owner_change() => return Err(Error::Invalid),
            Answer::Allow | Answer::AcceptChange => true,
        });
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
    fn shell(&self, item: &Item) -> Option<&dyn dalapp_kernel::resources::RemoteShell> {
        self.ports.resources.host().shell(item)
    }
    fn portrait_policy(&self, item: &Item) -> dalapp_kernel::resources::PortraitPolicy {
        self.ports.resources.host().portrait_policy(item)
    }
    fn image_output(&self, item: &Item, spec: &Value) -> Result<Value> {
        self.ports.resources.host().image_output(item, spec)
    }
    fn image_reference_limit(&self, item: &Item) -> usize {
        self.ports.resources.host().image_reference_limit(item)
    }
    fn image_parameters(&self, item: &Item) -> Option<Value> {
        self.ports.resources.host().image_parameters(item)
    }
    fn public_reader(&self) -> Option<&dyn dalapp_kernel::resources::PublicReader> {
        self.ports.resources.host().public_reader()
    }
    fn voice_generator(&self) -> Option<&dyn dalapp_kernel::resources::VoiceGenerator> {
        self.ports.resources.host().voice_generator()
    }
    fn anonymous_page(&self, target: &Target, args: &Value) -> bool {
        self.ports.resources.host().anonymous_page(target, args)
    }
    fn browser_attached(
        &self,
        target: &Target,
        audience: dalapp_kernel::resources::Audience,
    ) -> bool {
        self.ports
            .resources
            .host()
            .browser_attached(target, audience)
    }
    fn browser_stamp(&self, page: Option<&str>) -> Result<Option<(u64, u64)>> {
        self.ports.resources.host().browser_stamp(page)
    }
    fn browser(&self, review: &Review, control: &Control<'_>) -> Result<Outcome> {
        self.ports.resources.host().browser(review, control)
    }
    fn available(&self, item: &Item) -> bool {
        (matches!(item.kind, dalapp_kernel::resources::Kind::Office) && item.body == super::OFFICE)
            || (matches!(item.kind, dalapp_kernel::resources::Kind::Vision)
                && item.body == super::MEDIA)
            || self.ports.resources.host().available(item)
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
    fn mcp_destination(
        &self,
        item: &Item,
    ) -> Result<Option<dalapp_kernel::resources::ReviewedDevice>> {
        self.ports.resources.host().mcp_destination(item)
    }
    fn group_mcp(&self, item: &Item) -> bool {
        self.ports.resources.host().group_mcp(item)
    }
    fn known_mcp(&self, item: &Item) -> Result<Option<dalapp_kernel::resources::McpCost>> {
        self.ports.resources.host().known_mcp(item)
    }
    fn discover(&self, item: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        self.ports.resources.host().discover(item, cancelled)
    }
    fn invoke(
        &self,
        id: &str,
        item: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        self.ports
            .resources
            .host()
            .invoke(id, item, request, control)
    }
    fn render(&self, kind: &str, spec: &Value, source: Option<&[u8]>) -> Result<Vec<u8>> {
        dalapp_adapters::formats::render(kind, spec, source)
    }
    fn document_text(&self, bytes: &[u8]) -> Result<String> {
        crate::document_text(bytes)
    }
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<Value> {
        match &self.ports.resources {
            super::ResourcePort::Editable(host) => host.inspect(kind, bytes),
            _ => dalapp_adapters::formats::inspect(kind, bytes),
        }
    }
}
