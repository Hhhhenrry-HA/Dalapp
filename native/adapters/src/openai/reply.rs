use super::{
    Cancelled, Format, Incomplete, Invalid, MAX_CALLS, REPLY, Result, Usage, charge, identifier,
    json, name,
};
use dalapp_kernel::chat::{Delta, Request, ToolCall};
use serde_json::Value;
use std::collections::HashSet;

#[derive(Default)]
pub(super) struct RawCall {
    pub id: String,
    pub name: String,
    pub arguments: String,
}

#[derive(Default)]
pub(super) struct Reply {
    pub id: Option<String>,
    pub text: String,
    pub reasoning: Option<String>,
    pub calls: Vec<ToolCall>,
    pub usage: Option<Usage>,
    pub native: Option<Value>,
}

impl Reply {
    pub fn receipt(&mut self, id: &str) -> Result<()> {
        if !identifier(id) || self.id.as_deref().is_some_and(|previous| previous != id) {
            return Err(Invalid);
        }
        self.id.get_or_insert_with(|| id.into());
        Ok(())
    }

    pub fn emit(
        &mut self,
        reasoning: Option<&str>,
        text: Option<&str>,
        left: &mut usize,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<()> {
        charge(
            left,
            reasoning.map_or(0, str::len) + text.map_or(0, str::len),
        )?;
        if let Some(part) = reasoning.filter(|v| !v.is_empty()) {
            if !progress(Delta::Reasoning(part.into())) {
                return Err(Cancelled);
            }
            self.reasoning.get_or_insert_default().push_str(part);
        }
        if let Some(part) = text
            && !part.is_empty()
        {
            if !progress(Delta::Text(part.into())) {
                return Err(Cancelled);
            }
            self.text.push_str(part);
        }
        Ok(())
    }

    // The batch is indivisible. A format retry is safe only after a terminal receipt,
    // and never takes precedence over another call's structural or identity defect.
    pub fn finish(mut self, request: Option<&Request>, calls: Vec<RawCall>) -> Result<Self> {
        if request.is_some() && self.id.is_none() {
            return Err(Incomplete);
        }
        if calls.is_empty() {
            let tool_result = request.is_some_and(|req| {
                matches!(
                    req.messages
                        .iter()
                        .rev()
                        .find(|entry| !matches!(entry, dalapp_kernel::chat::Message::Image { .. })),
                    Some(dalapp_kernel::chat::Message::Tool { .. })
                )
            });
            return if self.text.trim().is_empty() && !tool_result {
                Err(Invalid)
            } else {
                Ok(self)
            };
        }
        let request = request.ok_or(Invalid)?;
        let mut ids = HashSet::new();
        if calls.len() > MAX_CALLS
            || calls.iter().any(|call| {
                !identifier(&call.id)
                    || !ids.insert(&call.id)
                    || !name(&call.name)
                    || !request.tools.iter().any(|tool| tool.name == call.name)
            })
        {
            return Err(Invalid);
        }
        let mut left = REPLY;
        charge(
            &mut left,
            self.text.len() + self.reasoning.as_ref().map_or(0, String::len),
        )?;
        let mut malformed = false;
        for call in calls {
            charge(&mut left, call.id.len() + call.name.len())?;
            let arguments = match json::arguments(&call.arguments) {
                Ok(value) => value,
                Err(Format) => {
                    malformed = true;
                    continue;
                }
                Err(error) => return Err(error),
            };
            // A compact incoming exponent, for example, can expand when replayed.
            let size = json::string(&arguments, left)?.len();
            charge(&mut left, size)?;
            self.calls.push(ToolCall {
                id: call.id,
                name: call.name,
                arguments,
            });
        }
        if malformed {
            return Err(Format);
        }
        Ok(self)
    }
}
