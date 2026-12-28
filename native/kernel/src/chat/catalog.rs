//! Capability routing for this request only. The host can compose domain catalogs;
//! there is no fallback if a tool is ambiguous, revoked, or no longer installed.
use super::{Message, Request, ToolCall, ToolSpec, Tools, runner::Active};
use crate::{Error, Result};
use serde_json::Value;
use std::collections::HashMap;

#[derive(Default)]
pub(super) struct Catalog<'a>(HashMap<String, &'a dyn Tools>);
impl<'a> Catalog<'a> {
    pub fn install(
        &mut self,
        host: &'a dyn Tools,
        specs: Vec<ToolSpec>,
        list: &mut Vec<ToolSpec>,
    ) -> Result<()> {
        for spec in specs {
            if list.len() >= super::MAX_TOOLS {
                return Err(Error::Budget);
            }
            if spec.name.is_empty()
                || !spec.parameters.is_object()
                || self.0.insert(spec.name.clone(), host).is_some()
            {
                return Err(Error::Invalid);
            }
            list.push(spec);
        }
        Ok(())
    }

    pub fn owner(&self, call: &ToolCall) -> Result<&'a dyn Tools> {
        self.0.get(&call.name).copied().ok_or(Error::Denied)
    }

    /// Recreate visual input from its authorized immutable version. Never stash
    /// pixels in the paired batch, and never split a tool group with a user part.
    pub fn visual_request(
        &self,
        active: &Active,
        request: &Request,
        replay: &[Option<Value>],
    ) -> Result<(Request, Vec<Option<Value>>)> {
        let mut visual = Request {
            model: request.model.clone(),
            system: request.system.clone(),
            tools: request.tools.clone(),
            messages: vec![],
            settings: request.settings,
        };
        let mut native = Vec::new();
        let mut pending: &[ToolCall] = &[];
        for (index, msg) in request.messages.iter().enumerate() {
            visual.messages.push(msg.clone());
            native.push(replay[index].clone());
            if let Message::Assistant { calls, .. } = msg {
                pending = calls;
            }
            if let Message::Tool { id, .. } = msg
                && pending.last().is_some_and(|c| c.id == *id)
            {
                for call in pending.iter().filter(|c| c.name != super::plan::NAME) {
                    if let Some(image) =
                        self.owner(call)?.visual(&active.target, active.run, call)?
                    {
                        if !matches!(image, Message::Image { .. }) {
                            return Err(Error::Invalid);
                        }
                        visual.messages.push(image);
                        native.push(None);
                        super::context::fits(&visual, &active.chosen)?;
                    }
                }
                pending = &[];
            }
        }
        Ok((visual, native))
    }
}
