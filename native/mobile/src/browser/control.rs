//! The Android view can display many pages, but each gesture is addressed
//! to one live document in one foreground window.
use super::{
    Bridge, Code, Desk, Pending,
    protocol::{BrowserGesture, PageGesture},
};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

impl Pending {
    pub(super) fn handoff(&self) -> bool {
        matches!(
            self.work.native,
            Some(super::operation::NativeAction::Handoff | super::operation::NativeAction::Upload)
        )
    }
}

impl Desk {
    pub(super) fn stamp(&self, id: Option<&str>) -> Result<(u64, u64)> {
        let token = self.window.as_ref().ok_or(Error::Stale)?.token;
        let revision = match id {
            None => 0,
            Some(id) => {
                self.pages
                    .get(id)
                    .filter(|p| !p.manual)
                    .ok_or(Error::Stale)?
                    .revision
            }
        };
        Ok((token, revision))
    }

    pub(super) fn gesture(&mut self, input: &PageGesture) -> Bridge<Value> {
        use BrowserGesture::*;
        let id = input.page.as_str();
        let op = input.kind;
        let page = self.pages.get(id).ok_or(Code::Stale)?;
        if input.assistant != page.assistant || input.run != page.run {
            return Err(Code::Stale);
        }
        if matches!(op, ClosePage | CloseTask) {
            let mut ids: Vec<_> = self
                .pages
                .iter()
                .filter(|(key, other)| {
                    key.as_str() == id
                        || (op == CloseTask
                            && other.run == page.run
                            && other.assistant == page.assistant)
                })
                .map(|(key, _)| key.clone())
                .collect();
            if op == CloseTask {
                self.profiles
                    .release(|who, run| who == page.assistant && run == page.run);
                // A newly opened view may still be between claim and its first
                // receipt. Closing the task must not let that tab reappear.
                for work in &mut self.pending {
                    if work.work.create
                        && !work.work.download
                        && (work.result.is_none() || work.work.tool == "browser_open")
                        && work.work.assistant == page.assistant
                        && work.work.run == page.run
                    {
                        ids.push(work.work.page.clone());
                        work.close();
                    }
                }
            }
            for key in &ids {
                self.pages.remove(key);
            }
            return Ok(json!(ids));
        }
        if !page.mode.native() {
            return Err(Code::Denied);
        }
        let pending = self.pending.iter_mut().find(|p| p.work.page == id);
        match &pending {
            Some(p)
                if p.handoff()
                    && p.claimed
                    && p.result.is_none()
                    && !p.returned
                    && input.operation.as_ref() == Some(&p.operation) => {}
            None if input.operation.is_none() => (),
            _ => return Err(Code::Stale),
        }
        let revision = input.revision;
        let page = self.pages.get_mut(id).ok_or(Code::Stale)?;
        if revision < page.revision {
            return Err(Code::Stale);
        }
        match op {
            Take if !page.manual => {
                if let Some(waiting) = pending
                    && waiting.work.revision != revision
                {
                    return Err(Code::Stale);
                }
                page.manual = true;
                page.revision = revision.checked_add(1).ok_or(Code::Stale)?;
                return Ok(json!(page.revision));
            }
            Give if page.manual => {
                page.manual = false;
                if let Some(waiting) = pending {
                    waiting.returned = true;
                }
            }
            Upload if page.manual => (),
            _ => return Err(Code::Stale),
        }
        page.revision = revision;
        Ok(Value::Null)
    }
}
