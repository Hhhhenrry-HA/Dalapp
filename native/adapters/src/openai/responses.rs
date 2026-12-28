//! Responses is a separate protocol. The terminal output is authoritative only if
//! it agrees with the streamed item identities, deltas and any completed snapshots.
use super::{
    Incomplete, Invalid, Limit, MAX_CALLS, Protocol, REPLY, Reply, Result, WIRE, charge, encode,
    identifier, json, reply::RawCall, sse::Events,
};
use dalapp_kernel::chat::{Delta, Message, Request, Temperature, ToolSpec};
use serde::Serialize;
use serde_json::Value;
use std::{
    collections::{BTreeMap, HashSet},
    io::BufRead,
};

const ITEMS: usize = 512;
pub struct Responses;

impl Protocol for Responses {
    fn encode(request: &Request, replay: &[Option<Value>]) -> dalapp_kernel::Result<Vec<u8>> {
        #[derive(Serialize)]
        struct Tool<'a> {
            r#type: &'static str,
            #[serde(flatten)]
            spec: &'a ToolSpec,
            strict: bool,
        }
        #[derive(Serialize)]
        struct Reasoning<'a> {
            #[serde(skip_serializing_if = "Option::is_none")]
            effort: Option<&'a str>,
            #[serde(skip_serializing_if = "Option::is_none")]
            summary: Option<&'a str>,
        }
        #[derive(Serialize)]
        struct Body<'a> {
            model: &'a str,
            #[serde(skip_serializing_if = "str::is_empty")]
            instructions: &'a str,
            input: Vec<Value>,
            stream: bool,
            store: bool,
            include: [&'static str; 1],
            #[serde(skip_serializing_if = "Vec::is_empty")]
            tools: Vec<Tool<'a>>,
            #[serde(skip_serializing_if = "Option::is_none")]
            max_output_tokens: Option<u32>,
            #[serde(skip_serializing_if = "Option::is_none")]
            temperature: Option<f64>,
            #[serde(skip_serializing_if = "Option::is_none")]
            reasoning: Option<Reasoning<'static>>,
        }
        use encode::Entry;
        use serde_json::json;
        let mut input = Vec::new();
        let mut remaining = WIRE;
        for (index, entry) in encode::prepare(request)?.into_iter().enumerate() {
            if let Some(native) = replay.get(index).and_then(Option::as_ref) {
                verify_replay(&request.messages[index], native)
                    .map_err(|_| dalapp_kernel::Error::Stale)?;
                let size = json::bytes(native, remaining.min(REPLY))?.len();
                charge(&mut remaining, size)?;
                input.extend_from_slice(native.as_array().ok_or(Invalid)?);
                continue;
            }
            match entry {
                Entry::User(content) => input.push(json!({"role":"user","content":content})),
                Entry::Summary(text) => {
                    input.push(json!({"role":"user","content":[{"type":"input_text","text":text}]}))
                }
                Entry::Image(url) => input.push(
                    json!({"role":"user","content":[{"type":"input_image","image_url":url}]}),
                ),
                Entry::Tool { id, content } => {
                    input.push(json!({"type":"function_call_output","call_id":id,"output":content}))
                }
                Entry::Assistant {
                    text,
                    reasoning,
                    calls,
                } => {
                    if reasoning.is_some() {
                        return Err(dalapp_kernel::Error::Stale);
                    }
                    if !text.is_empty() {
                        input.push(json!({"role":"assistant","content":text}));
                    }
                    for call in calls {
                        input.push(json!({"type":"function_call","call_id":call.id,"name":call.name,"arguments":call.arguments,"status":"completed"}));
                    }
                }
            }
        }
        use crate::rules::{self, ReasoningMode};
        let mode = rules::reasoning_mode(&request.settings);
        let reasoning = match mode {
            ReasoningMode::Off => Some(Reasoning {
                effort: Some("none"),
                summary: None,
            }),
            ReasoningMode::On(level) => Some(Reasoning {
                effort: Some(rules::effort(level, rules::OPENAI_EFFORTS)),
                summary: Some("auto"),
            }),
            ReasoningMode::Inherit if request.settings.reasoning => Some(Reasoning {
                effort: None,
                summary: Some("auto"),
            }),
            ReasoningMode::Inherit => None,
        };
        let temperature = if rules::omit_temperature_responses(mode, request.settings.reasoning) {
            None
        } else {
            request.settings.temperature.map(Temperature::as_f64)
        };
        let body = Body {
            model: &request.model,
            instructions: &request.system,
            input,
            stream: true,
            store: false,
            // Stateless continuation uses the provider's opaque replay block, never its contents.
            include: ["reasoning.encrypted_content"],
            tools: request
                .tools
                .iter()
                .map(|spec| Tool {
                    r#type: "function",
                    spec,
                    strict: false,
                })
                .collect(),
            max_output_tokens: request.settings.max_output,
            temperature,
            reasoning,
        };
        Ok(json::bytes(&body, WIRE)?)
    }

    fn decode(
        input: impl BufRead,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Reply> {
        let mut events = Events::new(input);
        let mut trace = Trace::default();
        let mut reply = Reply::default();
        let mut left = REPLY;
        loop {
            let frame = events.next()?;
            let mut event = json::event(&frame.data)?;
            let kind = event["type"].as_str().ok_or(Invalid)?;
            if frame
                .name
                .as_deref()
                .is_some_and(|s| s != "message" && s != kind)
                || !event["error"].is_null()
            {
                return Err(Invalid);
            }
            if let Some(n) = event.get("sequence_number") {
                let n = n.as_u64().ok_or(Invalid)?;
                if trace
                    .sequence
                    .replace(n)
                    .is_some_and(|prev| prev.checked_add(1) != Some(n))
                {
                    return Err(Invalid);
                }
            }
            match kind {
                "response.created" | "response.in_progress" => {
                    if !trace.items.is_empty() || (kind == "response.created" && reply.id.is_some())
                    {
                        return Err(Invalid);
                    }
                    let response = &event["response"];
                    if !response["error"].is_null()
                        || json::optional(&response["status"])?.is_some_and(|s| s != "in_progress")
                    {
                        return Err(Invalid);
                    }
                    reply.receipt(response["id"].as_str().ok_or(Incomplete)?)?;
                }
                "response.completed" => {
                    let response = &mut event["response"];
                    if response["status"] != "completed"
                        || !response["error"].is_null()
                        || !response["incomplete_details"].is_null()
                    {
                        return Err(Invalid);
                    }
                    reply.receipt(response["id"].as_str().ok_or(Incomplete)?)?;
                    if !response["usage"].is_null() {
                        if !response["usage"].is_object() {
                            return Err(Invalid);
                        }
                        reply.usage = Some(super::service::responses_usage(&response["usage"]));
                    }
                    let output = response["output"].take();
                    let snapshot = snapshot(&output)?;
                    trace.verify(&output)?;
                    if (!reply.text.is_empty() && reply.text != snapshot.text)
                        || (reply.reasoning.is_some() && reply.reasoning != snapshot.reasoning)
                    {
                        return Err(Invalid);
                    }
                    reply.text = snapshot.text;
                    reply.reasoning = snapshot.reasoning;
                    reply.native = (!snapshot.calls.is_empty()).then_some(output);
                    return reply.finish(Some(request), snapshot.calls);
                }
                "response.failed"
                | "response.incomplete"
                | "response.refusal.delta"
                | "response.refusal.done"
                | "error" => return Err(Invalid),
                _ => trace.accept(kind, &event, &mut reply, &mut left, progress)?,
            }
        }
    }
}

#[derive(Default)]
struct Snapshot {
    text: String,
    reasoning: Option<String>,
    calls: Vec<RawCall>,
}

fn snapshot(output: &Value) -> Result<Snapshot> {
    let items = output.as_array().ok_or(Invalid)?;
    if items.len() > ITEMS {
        return Err(Limit);
    }
    let mut ids = HashSet::new();
    let mut out = Snapshot::default();
    let mut left = REPLY;
    for item in items {
        if let Some(id) = json::optional(&item["id"])?
            && (!identifier(id) || !ids.insert(id))
        {
            return Err(Invalid);
        }
        if json::optional(&item["status"])?.is_some_and(|s| s != "completed") {
            return Err(Invalid);
        }
        match item["type"].as_str().ok_or(Invalid)? {
            "message" => {
                json::fields(item, &["type", "id", "status", "role", "content", "phase"])?;
                if item["role"] != "assistant" {
                    return Err(Invalid);
                }
                for part in item["content"].as_array().ok_or(Invalid)? {
                    json::fields(part, &["type", "text", "annotations", "logprobs"])?;
                    if part["type"] != "output_text" {
                        return Err(Invalid);
                    }
                    let text = part["text"].as_str().ok_or(Invalid)?;
                    charge(&mut left, text.len())?;
                    out.text.push_str(text);
                }
            }
            "reasoning" => {
                json::fields(
                    item,
                    &[
                        "type",
                        "id",
                        "status",
                        "summary",
                        "content",
                        "encrypted_content",
                    ],
                )?;
                if json::optional(&item["encrypted_content"])?.is_some_and(str::is_empty) {
                    return Err(Invalid);
                }
                for (field, ty) in [("summary", "summary_text"), ("content", "reasoning_text")] {
                    if item[field].is_null() {
                        continue;
                    }
                    for part in item[field].as_array().ok_or(Invalid)? {
                        json::fields(part, &["type", "text"])?;
                        if part["type"] != ty {
                            return Err(Invalid);
                        }
                        let text = part["text"].as_str().ok_or(Invalid)?;
                        charge(&mut left, text.len())?;
                        out.reasoning.get_or_insert_default().push_str(text);
                    }
                }
            }
            "function_call" => {
                json::fields(
                    item,
                    &["type", "id", "status", "call_id", "name", "arguments"],
                )?;
                if out.calls.len() == MAX_CALLS {
                    return Err(Limit);
                }
                let id = item["call_id"].as_str().ok_or(Invalid)?;
                let name = item["name"].as_str().ok_or(Invalid)?;
                let arguments = item["arguments"].as_str().ok_or(Invalid)?;
                charge(&mut left, id.len() + name.len() + arguments.len())?;
                out.calls.push(RawCall {
                    id: id.into(),
                    name: name.into(),
                    arguments: arguments.into(),
                });
            }
            _ => return Err(Invalid),
        }
    }
    Ok(out)
}

fn verify_replay(message: &Message, native: &Value) -> Result<()> {
    let Message::Assistant {
        text,
        reasoning,
        calls,
    } = message
    else {
        return Err(Invalid);
    };
    if calls.is_empty() {
        return Err(Invalid);
    }
    json::check(native)?;
    json::bytes(native, REPLY)?;
    let saved = snapshot(native)?;
    if text != &saved.text || reasoning != &saved.reasoning || calls.len() != saved.calls.len() {
        return Err(Invalid);
    }
    for (call, original) in calls.iter().zip(saved.calls) {
        if call.id != original.id
            || call.name != original.name
            || call.arguments != json::arguments(&original.arguments)?
        {
            return Err(Invalid);
        }
    }
    Ok(())
}

#[derive(Default)]
struct Trace {
    sequence: Option<u64>,
    items: BTreeMap<usize, Item>,
}
#[derive(Default)]
struct Item {
    id: Option<String>,
    function: Option<String>,
    start: Option<Value>,
    done: Option<Value>,
    parts: BTreeMap<(Field, usize), Part>,
}
#[derive(PartialOrd, Ord, PartialEq, Eq, Clone, Copy)]
enum Field {
    Text,
    Summary,
    Reasoning,
    Arguments,
}
#[derive(Default)]
struct Part {
    streamed: String,
    started: bool,
    closed: bool,
    done: bool,
}

fn index(value: &Value) -> Result<usize> {
    Ok(value
        .as_u64()
        .filter(|n| *n < ITEMS as u64)
        .ok_or(Invalid)? as usize)
}

impl Trace {
    fn accept(
        &mut self,
        kind: &str,
        event: &Value,
        reply: &mut Reply,
        left: &mut usize,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<()> {
        let index_out = index(&event["output_index"])?;
        let item = self.items.entry(index_out).or_default();
        if item.done.is_some() {
            return Err(Invalid);
        }
        if let Some(id) = json::optional(&event["item_id"])? {
            if !identifier(id) || item.id.as_deref().is_some_and(|old| old != id) {
                return Err(Invalid);
            }
            item.id.get_or_insert_with(|| id.into());
        }
        if matches!(
            kind,
            "response.output_item.added" | "response.output_item.done"
        ) {
            let value = &event["item"];
            if !matches!(
                value["type"].as_str(),
                Some("function_call" | "message" | "reasoning")
            ) {
                return Err(Invalid);
            }
            if kind == "response.output_item.added" {
                if item.start.is_some()
                    || !item.parts.is_empty()
                    || json::optional(&value["status"])?.is_some_and(|s| s != "in_progress")
                    || !value["error"].is_null()
                    || !value["refusal"].is_null()
                    || ["content", "summary"].iter().any(|key| {
                        !value[*key].is_null() && !value[*key].as_array().is_some_and(Vec::is_empty)
                    })
                {
                    return Err(Invalid);
                }
                item.start = Some(value.clone());
            } else {
                item.done = Some(value.clone());
            }
            return Ok(());
        }
        let (prefix, phase) = kind.rsplit_once('.').ok_or(Invalid)?;
        let (field, part_index, key) = match prefix {
            "response.output_text" => (Field::Text, index(&event["content_index"])?, "text"),
            "response.reasoning_text" => {
                (Field::Reasoning, index(&event["content_index"])?, "text")
            }
            "response.reasoning_summary_text" => {
                (Field::Summary, index(&event["summary_index"])?, "text")
            }
            "response.function_call_arguments" => {
                if let Some(name) = json::optional(&event["name"])? {
                    if !super::name(name) || item.function.as_deref().is_some_and(|old| old != name)
                    {
                        return Err(Invalid);
                    }
                    item.function.get_or_insert_with(|| name.into());
                }
                (Field::Arguments, 0, "arguments")
            }
            "response.content_part" | "response.reasoning_summary_part" => {
                let part = &event["part"];
                let (field, key) = match (prefix, part["type"].as_str()) {
                    ("response.content_part", Some("output_text")) => {
                        (Field::Text, "content_index")
                    }
                    ("response.content_part", Some("reasoning_text")) => {
                        (Field::Reasoning, "content_index")
                    }
                    ("response.reasoning_summary_part", Some("summary_text")) => {
                        (Field::Summary, "summary_index")
                    }
                    _ => return Err(Invalid),
                };
                let entry = item.parts.entry((field, index(&event[key])?)).or_default();
                let text = part["text"].as_str().ok_or(Invalid)?;
                match phase {
                    "added"
                        if !entry.started
                            && !entry.closed
                            && !entry.done
                            && entry.streamed.is_empty()
                            && text.is_empty() =>
                    {
                        entry.started = true
                    }
                    "done" if !entry.done && text == entry.streamed => entry.done = true,
                    _ => return Err(Invalid),
                }
                return Ok(());
            }
            _ => return Err(Invalid),
        };
        let entry = item.parts.entry((field, part_index)).or_default();
        if entry.closed || entry.done {
            return Err(Invalid);
        }
        match phase {
            "delta" => {
                let part = event["delta"].as_str().ok_or(Invalid)?;
                match field {
                    Field::Text => reply.emit(None, Some(part), left, progress)?,
                    Field::Reasoning | Field::Summary => {
                        reply.emit(Some(part), None, left, progress)?
                    }
                    Field::Arguments => charge(left, part.len())?,
                }
                entry.streamed.push_str(part);
            }
            "done" => {
                let full = event[key].as_str().ok_or(Invalid)?;
                if entry.streamed.is_empty() {
                    entry.streamed.push_str(full);
                }
                if full != entry.streamed {
                    return Err(Invalid);
                }
                entry.closed = true;
            }
            _ => return Err(Invalid),
        }
        Ok(())
    }

    fn verify(self, output: &Value) -> Result<()> {
        // A terminal-only snapshot has no trace. Once any item has streamed, the
        // snapshot cannot introduce another, previously unobserved operation.
        if !self.items.is_empty() && self.items.len() != output.as_array().ok_or(Invalid)?.len() {
            return Err(Invalid);
        }
        for (i, item) in self.items {
            let terminal = output.get(i).ok_or(Invalid)?;
            if item.id.is_some_and(|id| terminal["id"] != id)
                || item.function.is_some_and(|name| terminal["name"] != name)
                || item.done.as_ref().is_some_and(|done| done != terminal)
            {
                return Err(Invalid);
            }
            if let Some(start) = item.start {
                for key in ["type", "role", "id", "call_id", "name"] {
                    if !start[key].is_null() && start[key] != terminal[key] {
                        return Err(Invalid);
                    }
                }
                if !start["arguments"].is_null()
                    && start["arguments"] != ""
                    && start["arguments"] != terminal["arguments"]
                {
                    return Err(Invalid);
                }
            }
            for ((field, n), part) in item.parts {
                let value = match field {
                    Field::Text if terminal["type"] == "message" => &terminal["content"][n]["text"],
                    Field::Summary if terminal["type"] == "reasoning" => {
                        &terminal["summary"][n]["text"]
                    }
                    Field::Reasoning if terminal["type"] == "reasoning" => {
                        &terminal["content"][n]["text"]
                    }
                    Field::Arguments if terminal["type"] == "function_call" => {
                        &terminal["arguments"]
                    }
                    _ => return Err(Invalid),
                };
                if value != &part.streamed {
                    return Err(Invalid);
                }
            }
        }
        Ok(())
    }
}
