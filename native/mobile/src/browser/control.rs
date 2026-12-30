//! The Android view can display many pages, but each gesture is addressed
//! to one live document in one foreground window.
use super::{Bridge, Code, Desk, Pending};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

impl Pending {
    pub(super) fn handoff(&self) -> bool {
        matches!(self.payload["native"].as_str(), Some("handoff" | "upload"))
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

    pub(super) fn gesture(&mut self, op: &str, input: &Value) -> Bridge<Value> {
        let id = input["page"].as_str().ok_or(Code::Invalid)?;
        let page = self.pages.get(id).ok_or(Code::Stale)?;
        if input["assistant"] != page.assistant || input["run"] != page.run {
            return Err(Code::Stale);
        }
        if matches!(op, "close_page" | "close_task") {
            let mut ids: Vec<_> = self
                .pages
                .iter()
                .filter(|(key, other)| {
                    key.as_str() == id
                        || (op == "close_task"
                            && other.run == page.run
                            && other.assistant == page.assistant)
                })
                .map(|(key, _)| key.clone())
                .collect();
            if op == "close_task" {
                self.profiles
                    .release(|who, run| who == page.assistant && run == page.run);
                // A newly opened view may still be between claim and its first
                // receipt. Closing the task must not let that tab reappear.
                for work in &mut self.pending {
                    if work.payload["create"] == true
                        && work.payload["download"] != true
                        && (work.result.is_none() || work.payload["tool"] == "browser_open")
                        && work.payload["assistant"] == page.assistant
                        && work.payload["run"] == page.run
                    {
                        if let Some(id) = work.payload["page"].as_str() {
                            ids.push(id.to_owned());
                        }
                        work.close();
                    }
                }
            }
            for key in &ids {
                self.pages.remove(key);
            }
            return Ok(json!(ids));
        }
        if !matches!(page.mode.as_str(), "interactive" | "incognito") {
            return Err(Code::Denied);
        }
        let pending = self.pending.iter_mut().find(|p| p.payload["page"] == id);
        match &pending {
            Some(p)
                if p.handoff()
                    && p.claimed
                    && p.result.is_none()
                    && !p.returned
                    && input["operation"] == p.operation => {}
            None if input.get("operation").is_none() => (),
            _ => return Err(Code::Stale),
        }
        let revision = input["revision"].as_u64().ok_or(Code::Invalid)?;
        let page = self.pages.get_mut(id).ok_or(Code::Stale)?;
        if revision < page.revision {
            return Err(Code::Stale);
        }
        match op {
            "take" if !page.manual => {
                if let Some(waiting) = pending
                    && waiting.payload["revision"] != revision
                {
                    return Err(Code::Stale);
                }
                page.manual = true;
                page.revision = revision.checked_add(1).ok_or(Code::Stale)?;
                return Ok(json!(page.revision));
            }
            "give" if page.manual => {
                page.manual = false;
                if let Some(waiting) = pending {
                    waiting.returned = true;
                }
            }
            "upload" if page.manual => (),
            _ => return Err(Code::Stale),
        }
        page.revision = revision;
        Ok(Value::Null)
    }
}
