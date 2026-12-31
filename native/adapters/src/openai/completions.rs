//! Chat Completions has two distinct end signals: the choice closes its content,
//! then [DONE] closes the stream (optionally after one usage-only chunk).
use super::{
    Incomplete, Invalid, Limit, MAX_CALLS, MAX_NAME, Protocol, REPLY, Reply, Result, charge,
    encode, identifier, json, reply::RawCall, service, sse::Events,
};
use dalapp_kernel::chat::{Delta, Request};
use serde_json::Value;
use std::{
    collections::{BTreeMap, HashSet},
    io::BufRead,
};

pub struct Chat;
impl Protocol for Chat {
    fn encode(request: &Request, replay: &[Option<Value>]) -> dalapp_kernel::Result<Vec<u8>> {
        if replay.iter().any(Option::is_some) {
            return Err(dalapp_kernel::Error::Stale);
        }
        Ok(encode::chat(request)?)
    }
    fn decode(
        input: impl BufRead,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Reply> {
        read(input, Some(request), progress)
    }
}

pub(super) fn read(
    input: impl BufRead,
    request: Option<&Request>,
    progress: &mut dyn FnMut(Delta) -> bool,
) -> Result<Reply> {
    let mut events = Events::new(input);
    let mut document = events.document()?;
    let mut reply = Reply::default();
    let mut calls = BTreeMap::new();
    let mut left = REPLY;
    let mut finished = false;
    let mut role = false;
    loop {
        let whole = document.is_some();
        let chunk = if let Some(mut body) = document.take() {
            normalize_message(&mut body)?;
            body
        } else {
            let event = events.next()?;
            if event.name.as_deref().is_some_and(|name| name != "message") {
                return Err(Invalid);
            }
            if event.data.trim() == "[DONE]" {
                if !finished || calls.keys().copied().ne(0..calls.len()) {
                    return Err(Invalid);
                }
                return reply.finish(request, calls.into_values().collect());
            }
            json::event(&event.data)?
        };
        if !chunk["error"].is_null() || !chunk["refusal"].is_null() {
            return Err(Invalid);
        }
        if let Some(id) = json::optional(&chunk["id"])? {
            reply.receipt(id)?;
        }
        let choices = chunk["choices"].as_array().ok_or(Invalid)?;
        let usage = &chunk["usage"];
        if !usage.is_null() {
            if !usage.is_object() || reply.usage.is_some() {
                return Err(Invalid);
            }
            reply.usage = Some(service::chat_usage(
                usage,
                request.map_or("", |req| &req.model),
            ));
            if choices.is_empty() && finished {
                continue;
            }
        }
        let [choice] = choices.as_slice() else {
            return Err(Invalid);
        };
        if finished
            || choice["index"].as_u64() != Some(0)
            || !choice["error"].is_null()
            || !choice["message"].is_null()
            || !choice["refusal"].is_null()
        {
            return Err(Invalid);
        }
        let delta = &choice["delta"];
        json::fields(
            delta,
            &[
                "role",
                "content",
                "reasoning_content",
                "reasoning",
                "tool_calls",
                "refusal",
                "function_call",
            ],
        )?;
        if !delta["function_call"].is_null() || !delta["refusal"].is_null() {
            return Err(Invalid);
        }
        if let Some(r) = json::optional(&delta["role"])? {
            if role || r != "assistant" {
                return Err(Invalid);
            }
            role = true;
        }
        let mut reasoning = json::optional(&delta["reasoning_content"])?;
        if let Some(other) = json::optional(&delta["reasoning"])? {
            if reasoning.is_some_and(|value| value != other) {
                return Err(Invalid);
            }
            reasoning = Some(other);
        }
        let text = json::optional(&delta["content"])?;
        if reasoning.is_some() && request.is_none() {
            return Err(Invalid);
        }
        if !delta["tool_calls"].is_null() {
            if request.is_none_or(|req| req.tools.is_empty()) {
                return Err(Invalid);
            }
            fragments(&delta["tool_calls"], &mut calls, &mut left)?;
        }
        finished = match json::optional(&choice["finish_reason"])? {
            Some("stop") if calls.is_empty() => true,
            Some("tool_calls") if !calls.is_empty() => true,
            None if usage.is_null() => false,
            _ => return Err(Invalid),
        };
        reply.emit(reasoning, text, &mut left, progress)?;
        if whole {
            if !finished {
                return Err(Incomplete);
            }
            return reply.finish(request, calls.into_values().collect());
        }
    }
}

// A non-streaming completion has a single assistant message, not partial
// deltas. Tool identity comes from the ordered array, never from a guessed id.
fn normalize_message(body: &mut Value) -> Result<()> {
    let [choice] = body["choices"]
        .as_array_mut()
        .ok_or(Invalid)?
        .as_mut_slice()
    else {
        return Err(Invalid);
    };
    if !choice["delta"].is_null() || choice["message"]["role"] != "assistant" {
        return Err(Invalid);
    }
    let mut message = choice["message"].take();
    for key in ["annotations", "tool_calls"] {
        if message[key].as_array().is_some_and(Vec::is_empty) {
            message.as_object_mut().ok_or(Invalid)?.remove(key);
        }
    }
    if let Some(calls) = message["tool_calls"].as_array_mut() {
        for (index, call) in calls.iter_mut().enumerate() {
            if call["type"] != "function"
                || call
                    .get("index")
                    .is_some_and(|v| v.as_u64() != Some(index as u64))
                || !call["function"]["arguments"].is_string()
            {
                return Err(Invalid);
            }
            call["index"] = index.into();
        }
    }
    choice["delta"] = message;
    Ok(())
}

fn fragments(value: &Value, calls: &mut BTreeMap<usize, RawCall>, left: &mut usize) -> Result<()> {
    let fragments = value.as_array().ok_or(Invalid)?;
    if fragments.is_empty() || fragments.len() > MAX_CALLS {
        return Err(Invalid);
    }
    let mut seen = HashSet::new();
    for fragment in fragments {
        json::fields(fragment, &["index", "id", "type", "function"])?;
        let index = fragment["index"]
            .as_u64()
            .filter(|i| *i < MAX_CALLS as u64)
            .ok_or(Invalid)? as usize;
        if !seen.insert(index)
            || json::optional(&fragment["type"])?.is_some_and(|ty| ty != "function")
        {
            return Err(Invalid);
        }
        let call = calls.entry(index).or_default();
        let id = json::optional(&fragment["id"])?;
        if let Some(id) = id {
            if call.id.is_empty() {
                if !identifier(id) {
                    return Err(Invalid);
                }
                charge(left, id.len())?;
                call.id.push_str(id);
            } else if !id.is_empty() && call.id != id {
                return Err(Invalid);
            }
        }
        let function = &fragment["function"];
        if function.is_null() && id.is_some() {
            continue;
        }
        json::fields(function, &["name", "arguments"])?;
        let name = json::optional(&function["name"])?;
        let args = json::optional(&function["arguments"])?;
        if name.is_none() && args.is_none() {
            return Err(Invalid);
        }
        if let Some(part) = name {
            if part.len() + call.name.len() > MAX_NAME {
                return Err(Limit);
            }
            charge(left, part.len())?;
            call.name.push_str(part);
        }
        if let Some(part) = args {
            charge(left, part.len())?;
            call.arguments.push_str(part);
        }
    }
    Ok(())
}
