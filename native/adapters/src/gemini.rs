//! Gemini API and Vertex use the same generateContent wire format. The probe owns
//! no HTTP client: endpoint selection, authentication and I/O belong to its caller.
use crate::openai::{
    MAX_CALLS, REPLY, Usage, WIRE, charge, dispatch, identifier, json as strict, sse::Events,
    valid_image,
};
use dalapp_kernel::{
    Error, Result,
    chat::{ChatModel, Delta, Message, ReasoningEffort, Request, Temperature, ToolCall, Turn},
};
use serde_json::{Map, Value, json};
use std::{collections::HashSet, io::BufRead};

const MAX_PARTS: usize = 8192;
const MAX_MESSAGES: usize = 16384;

/// The selected model belongs in the transport's resource path, not the JSON body.
/// The operation is passed independently to the transport for reconciliation.
pub struct GenerateContent<'a> {
    pub model: &'a str,
    pub body: &'a [u8],
}

pub struct Gemini<F, U = fn(&str, Usage)> {
    send: F,
    usage: U,
}

impl<F, R> Gemini<F>
where
    F: Fn(&str, &GenerateContent<'_>) -> Result<R>,
    R: BufRead,
{
    pub fn new(send: F) -> Self {
        Self {
            send,
            usage: |_, _| {},
        }
    }

    pub fn with_usage<U>(self, usage: U) -> Gemini<F, U>
    where
        U: Fn(&str, Usage),
    {
        Gemini {
            send: self.send,
            usage,
        }
    }
}

impl<F, U, R> Gemini<F, U>
where
    F: Fn(&str, &GenerateContent<'_>) -> Result<R>,
    U: Fn(&str, Usage),
    R: BufRead,
{
    fn run(
        &self,
        operation: &str,
        request: &Request,
        replay: Option<&[Option<Value>]>,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        if !identifier(operation) || operation.len() > 252 {
            return Err(Error::Invalid);
        }
        let body = encode(request, replay)?;
        let input = dispatch(
            &|operation, body| {
                (self.send)(
                    operation,
                    &GenerateContent {
                        model: &request.model,
                        body,
                    },
                )
            },
            operation,
            &body,
        )?;
        let after_tools = matches!(request.messages.last(), Some(Message::Tool { .. }));
        let stream = read(input, after_tools, progress)?;
        let calls = stream.calls(operation);
        if calls
            .iter()
            .any(|call| !request.tools.iter().any(|tool| tool.name == call.name))
        {
            return Err(Error::Format);
        }
        let native = if calls.is_empty() {
            None
        } else {
            let native = json!({"operation":operation,"parts":stream.parts.iter().map(Part::wire).collect::<Vec<_>>()});
            strict::check(&native)?;
            strict::bytes(&native, REPLY)?;
            Some(native)
        };
        let usage = stream.counts.usage().filter(|u| !u.is_empty());
        if let Some(usage) = usage {
            (self.usage)(operation, usage);
        }
        Ok((
            Turn {
                text: stream.text,
                reasoning: optional_text(stream.reasoning),
                calls,
                receipt: stream.receipt.ok_or(Error::Unconfirmed)?,
            },
            native,
            usage,
        ))
    }
}

impl<F, U, R> ChatModel for Gemini<F, U>
where
    F: Fn(&str, &GenerateContent<'_>) -> Result<R>,
    U: Fn(&str, Usage),
    R: BufRead,
{
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        self.run(operation, request, None, progress)
            .map(|(turn, _, _)| turn)
    }

    fn generate_step(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>)> {
        self.run(operation, request, Some(replay), progress)
            .map(|(turn, native, _)| (turn, native))
    }

    fn generate_reported(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        self.run(operation, request, Some(replay), progress)
    }
}

fn optional_text(text: String) -> Option<String> {
    (!text.is_empty()).then_some(text)
}

fn model_path(value: &str) -> bool {
    identifier(value)
        && value.split('/').all(|segment| {
            !segment.is_empty()
                && segment != "."
                && segment != ".."
                && segment
                    .bytes()
                    .all(|ch| ch.is_ascii_alphanumeric() || matches!(ch, b'_' | b'-' | b'.' | b'@'))
        })
}

fn encode(request: &Request, replay: Option<&[Option<Value>]>) -> Result<Vec<u8>> {
    let messages = request.messages.as_slice();
    if !model_path(&request.model)
        || request.tools.len() > MAX_CALLS
        || messages.len() > MAX_MESSAGES
        || replay.is_some_and(|r| r.len() != messages.len())
        || !crate::rules::has_input(messages)
    {
        return Err(Error::Invalid);
    }
    let mut remaining = WIRE;
    let mut declared = HashSet::new();
    let mut tools = Vec::new();
    for tool in &request.tools {
        if !function_name(&tool.name)
            || !declared.insert(&tool.name)
            || !tool.parameters.is_object()
            || tool.parameters.get("type").is_some_and(|v| v != "object")
        {
            return Err(Error::Invalid);
        }
        strict::check(&tool.parameters)?;
        let size = strict::bytes(&tool.parameters, remaining)?.len();
        charge(&mut remaining, size)?;
        charge(&mut remaining, tool.description.len() + tool.name.len())?;
        // The JSON Schema field preserves the supplied semantics (including constraints
        // that cannot be losslessly translated to Google's legacy Schema subset).
        tools.push(json!({"name":tool.name,"description":tool.description,"parametersJsonSchema":tool.parameters}));
    }
    let mut contents = Vec::new();
    let mut user = Vec::new();
    let mut i = 0;
    while i < messages.len() {
        let native = replay.and_then(|r| r[i].as_ref());
        match &messages[i] {
            Message::User(text) | Message::Summary(text) if native.is_none() => {
                charge(&mut remaining, text.len())?;
                if text.trim().is_empty() {
                    return Err(Error::Invalid);
                }
                user.push(json!({"text":text}));
                i += 1;
            }
            Message::Image { mime, data } if native.is_none() => {
                charge(&mut remaining, data.len())?;
                if !matches!(mime.as_str(), "image/png" | "image/jpeg" | "image/webp")
                    || !valid_image(mime, data)
                {
                    return Err(Error::Invalid);
                }
                user.push(json!({"inlineData":{"mimeType":mime,"data":data}}));
                i += 1;
            }
            Message::Assistant {
                text,
                reasoning,
                calls,
            } => {
                if !user.is_empty() {
                    contents.push(content("user", std::mem::take(&mut user)));
                }
                i += 1;
                let parts = replay_parts(text, reasoning, calls, native, &mut remaining)?;
                let mut native_ids = parts.iter().filter_map(|p| match p {
                    Part::Call { native_id, .. } => Some(native_id.as_deref()),
                    _ => None,
                });
                let mut paired = Vec::new();
                let mut seen = HashSet::new();
                for call in calls {
                    if !identifier(&call.id) || !seen.insert(call.id.as_str()) {
                        return Err(Error::Invalid);
                    }
                    paired.push((call, native_ids.next().ok_or(Error::Invalid)?, None));
                }
                for _ in 0..calls.len() {
                    let Some(Message::Tool { id, value }) = messages.get(i) else {
                        return Err(Error::Invalid);
                    };
                    if replay.is_some_and(|r| r[i].is_some()) {
                        return Err(Error::Invalid);
                    }
                    let slot = paired
                        .iter_mut()
                        .find(|(call, _, _)| call.id == *id)
                        .ok_or(Error::Invalid)?;
                    if slot.2.replace(value).is_some() {
                        return Err(Error::Invalid);
                    }
                    i += 1;
                }
                contents.push(content("model", parts.iter().map(Part::wire).collect()));
                if !paired.is_empty() {
                    let mut responses = Vec::new();
                    for (call, native_id, value) in paired {
                        let value = value.ok_or(Error::Invalid)?;
                        strict::check(value)?;
                        let encoded = strict::string(value, remaining)?;
                        charge(&mut remaining, encoded.len())?;
                        let response = if contains_ref(value) {
                            json!({"output":encoded})
                        } else if value.is_object() {
                            value.clone()
                        } else {
                            json!({"output":value})
                        };
                        let mut part =
                            json!({"functionResponse":{"name":call.name,"response":response}});
                        if let Some(id) = native_id {
                            part["functionResponse"]["id"] = id.into();
                        }
                        responses.push(part);
                    }
                    contents.push(content("user", responses));
                }
            }
            _ => return Err(Error::Invalid),
        }
    }
    if !user.is_empty() {
        contents.push(content("user", user));
    }
    let mut body = json!({"contents":contents});
    if !request.system.is_empty() {
        charge(&mut remaining, request.system.len())?;
        body["systemInstruction"] = json!({"parts":[{"text":request.system}]});
    }
    if !tools.is_empty() {
        body["tools"] = json!([{"functionDeclarations":tools}]);
    }
    let mut generation = Map::new();
    if let Some(max_output) = request.settings.max_output {
        generation.insert("maxOutputTokens".into(), json!(max_output));
    }
    if let Some(temp) = request.settings.temperature {
        generation.insert("temperature".into(), json!(Temperature::as_f64(temp)));
    }
    use crate::rules::{self, ReasoningMode};
    let mode = rules::reasoning_mode(&request.settings);
    match mode {
        ReasoningMode::Inherit => {}
        ReasoningMode::Off | ReasoningMode::On(_) => {
            let lower = request.model.to_ascii_lowercase();
            let is_25 = lower.contains("2.5");
            if mode == ReasoningMode::Off && is_25 && lower.contains("2.5-pro") {
                return Err(Error::Invalid);
            }
            let enabled = matches!(mode, ReasoningMode::On(_));
            let mut tc = Map::new();
            tc.insert("includeThoughts".into(), json!(enabled));
            if is_25 {
                let budget = match mode {
                    ReasoningMode::Off => 0,
                    ReasoningMode::On(ReasoningEffort::Low) => 2_048,
                    ReasoningMode::On(ReasoningEffort::Medium) => 8_192,
                    ReasoningMode::On(ReasoningEffort::High) => 16_384,
                    ReasoningMode::On(ReasoningEffort::Xhigh) => 24_576,
                    _ => -1,
                };
                tc.insert("thinkingBudget".into(), json!(budget));
            } else if let ReasoningMode::On(level) = mode {
                let wire = match level {
                    ReasoningEffort::Low => "LOW",
                    ReasoningEffort::Medium => "MEDIUM",
                    ReasoningEffort::High => "HIGH",
                    ReasoningEffort::Xhigh => "XHIGH",
                    _ => "MEDIUM",
                };
                tc.insert("thinkingLevel".into(), json!(wire));
            }
            generation.insert("thinkingConfig".into(), Value::Object(tc));
        }
    }
    if !generation.is_empty() {
        body["generationConfig"] = Value::Object(generation);
    }
    Ok(strict::bytes(&body, WIRE)?)
}

fn content(role: &str, parts: Vec<Value>) -> Value {
    json!({"role":role,"parts":parts})
}

fn contains_ref(value: &Value) -> bool {
    match value {
        Value::Object(o) => o.contains_key("$ref") || o.values().any(contains_ref),
        Value::Array(a) => a.iter().any(contains_ref),
        _ => false,
    }
}

fn replay_parts(
    text: &str,
    reasoning: &Option<String>,
    calls: &[ToolCall],
    native: Option<&Value>,
    remaining: &mut usize,
) -> Result<Vec<Part>> {
    if calls.len() > MAX_CALLS || calls.is_empty() && text.trim().is_empty() {
        return Err(Error::Invalid);
    }
    if let Some(native) = native {
        if calls.is_empty() {
            return Err(Error::Invalid);
        }
        let mut replay = Stream::default();
        strict::check(native)?;
        strict::fields(native, &["operation", "parts"])?;
        let operation = native["operation"]
            .as_str()
            .filter(|id| identifier(id) && id.len() <= 252)
            .ok_or(Error::Invalid)?;
        let size = strict::bytes(native, *remaining)?.len();
        charge(remaining, size)?;
        for part in native["parts"].as_array().ok_or(Error::Invalid)? {
            replay
                .part(part, &mut |_| true)
                .map_err(|_| Error::Invalid)?;
        }
        if replay.calls(operation) != calls
            || replay.text != text
            || optional_text(replay.reasoning) != *reasoning
        {
            return Err(Error::Invalid);
        }
        return Ok(replay.parts);
    }
    // History without native provenance cannot safely supply a Gemini signature,
    // a Gemini thought part or a Gemini call ID; keep visible text and paired results.
    let mut parts = Vec::new();
    charge(remaining, text.len())?;
    if !text.is_empty() {
        parts.push(Part::Text {
            text: text.to_owned(),
            thought: false,
            signed_wire: None,
        });
    }
    for call in calls {
        if !function_name(&call.name) || !call.arguments.is_object() {
            return Err(Error::Invalid);
        }
        strict::check(&call.arguments)?;
        let size = strict::bytes(&call.arguments, *remaining)?.len();
        charge(remaining, size + call.name.len())?;
        parts.push(Part::Call {
            name: call.name.clone(),
            args: call.arguments.clone(),
            native_id: None,
            signed_wire: None,
        });
    }
    Ok(parts)
}

fn function_name(name: &str) -> bool {
    name.len() <= 64
        && name
            .bytes()
            .next()
            .is_some_and(|c| c.is_ascii_alphabetic() || c == b'_')
        && name
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'.' | b'-' | b':'))
}

fn object(value: &Value) -> Result<&Map<String, Value>> {
    value.as_object().ok_or(Error::Unconfirmed)
}

fn token_count(report: &Map<String, Value>, key: &str) -> Option<u32> {
    let count = report.get(key)?.as_u64()?;
    (count <= i32::MAX as u64).then_some(count as u32)
}

#[derive(Default)]
struct Counts {
    input: Option<u32>,
    candidates: Option<u32>,
    cached: Option<u32>,
    reasoning: Option<u32>,
}

impl Counts {
    fn usage(&self) -> Option<Usage> {
        if self.input.is_none() && self.candidates.is_none() && self.reasoning.is_none() {
            return None;
        }
        Some(Usage {
            input: self.input,
            // In Gemini the candidate count excludes thoughts; both contribute to output.
            output: self
                .candidates
                .and_then(|n| n.checked_add(self.reasoning.unwrap_or(0))),
            cached: self
                .cached
                .filter(|&n| self.input.is_some_and(|input| input > 0 && n <= input)),
            reasoning: self.reasoning,
        })
    }

    fn update(&mut self, report: &Map<String, Value>) {
        for (target, key) in [
            (&mut self.input, "promptTokenCount"),
            (&mut self.candidates, "candidatesTokenCount"),
            (&mut self.cached, "cachedContentTokenCount"),
            (&mut self.reasoning, "thoughtsTokenCount"),
        ] {
            if report.contains_key(key) {
                *target = token_count(report, key);
            }
        }
    }
}

#[derive(Debug)]
enum Part {
    Text {
        text: String,
        thought: bool,
        signed_wire: Option<Value>,
    },
    Call {
        name: String,
        args: Value,
        native_id: Option<String>,
        signed_wire: Option<Value>,
    },
}

impl Part {
    fn wire(&self) -> Value {
        match self {
            Self::Text {
                signed_wire: Some(part),
                ..
            }
            | Self::Call {
                signed_wire: Some(part),
                ..
            } => part.clone(),
            Self::Text { text, thought, .. } => {
                let mut part = json!({"text":text});
                if *thought {
                    part["thought"] = true.into();
                }
                part
            }
            Self::Call {
                name,
                args,
                native_id,
                ..
            } => {
                let mut part = json!({"functionCall":{"name":name,"args":args}});
                if let Some(id) = native_id {
                    part["functionCall"]["id"] = id.as_str().into();
                }
                part
            }
        }
    }
}

#[derive(Clone, Copy)]
enum Finish {
    Stop,
    PromptBlocked,
    Invalid,
    MalformedCall,
    Unknown,
}

impl Finish {
    fn parse(reason: &str) -> Self {
        match reason {
            "STOP" => Self::Stop,
            "MALFORMED_FUNCTION_CALL" | "UNEXPECTED_TOOL_CALL" => Self::MalformedCall,
            "MAX_TOKENS"
            | "SAFETY"
            | "RECITATION"
            | "BLOCKLIST"
            | "PROHIBITED_CONTENT"
            | "SPII"
            | "IMAGE_SAFETY"
            | "IMAGE_PROHIBITED_CONTENT"
            | "IMAGE_RECITATION"
            | "NO_IMAGE"
            | "IMAGE_OTHER"
            | "TOO_MANY_TOOL_CALLS"
            | "MISSING_THOUGHT_SIGNATURE" => Self::Invalid,
            _ => Self::Unknown,
        }
    }
}

struct Stream {
    receipt: Option<String>,
    finish: Option<Finish>,
    text: String,
    reasoning: String,
    parts: Vec<Part>,
    ids: HashSet<String>,
    calls: usize,
    remaining: usize,
    part_error: Option<Error>,
    saw_candidate: bool,
    counts: Counts,
}

impl Default for Stream {
    fn default() -> Self {
        Self {
            receipt: None,
            finish: None,
            text: String::new(),
            reasoning: String::new(),
            parts: Vec::new(),
            ids: HashSet::new(),
            calls: 0,
            remaining: REPLY,
            part_error: None,
            saw_candidate: false,
            counts: Counts::default(),
        }
    }
}

impl Stream {
    fn calls(&self, operation: &str) -> Vec<ToolCall> {
        self.parts
            .iter()
            .filter_map(|part| match part {
                Part::Call { name, args, .. } => Some((name, args)),
                _ => None,
            })
            .enumerate()
            .map(|(index, (name, args))| ToolCall {
                id: format!("{operation}:{}", index + 1),
                name: name.clone(),
                arguments: args.clone(),
            })
            .collect()
    }
    fn event(&mut self, root: &Value, progress: &mut dyn FnMut(Delta) -> bool) -> Result<()> {
        let envelope = object(root)?;
        if envelope.contains_key("error") {
            // A relay/upstream error frame is not a generateContent completion.
            return Err(Error::Unconfirmed);
        }
        if let Some(value) = envelope.get("responseId") {
            let id = value
                .as_str()
                .filter(|s| identifier(s))
                .ok_or(Error::Unconfirmed)?;
            match &self.receipt {
                Some(known) if known != id => return Err(Error::Unconfirmed),
                None => self.receipt = Some(id.to_owned()),
                _ => {}
            }
        }
        if let Some(feedback) = envelope.get("promptFeedback")
            && let Some(reason) = object(feedback)?.get("blockReason")
        {
            match reason.as_str() {
                Some("BLOCK_REASON_UNSPECIFIED") => {}
                Some("SAFETY" | "OTHER" | "BLOCKLIST" | "PROHIBITED_CONTENT" | "IMAGE_SAFETY")
                    if !self.saw_candidate
                        && self.finish.is_none()
                        && envelope
                            .get("candidates")
                            .is_none_or(|c| c.as_array().is_some_and(Vec::is_empty)) =>
                {
                    self.finish = Some(Finish::PromptBlocked);
                }
                _ => return Err(Error::Unconfirmed),
            }
        }
        if let Some(report) = envelope.get("usageMetadata") {
            self.counts.update(object(report)?);
        }
        if let Some(candidates) = envelope.get("candidates") {
            match candidates.as_array().map(Vec::as_slice) {
                Some([]) => {}
                Some([candidate]) if self.finish.is_none() => {
                    self.saw_candidate = true;
                    self.candidate(candidate, progress)?
                }
                _ => return Err(Error::Unconfirmed),
            }
        }
        Ok(())
    }

    fn candidate(
        &mut self,
        candidate: &Value,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<()> {
        let candidate = object(candidate)?;
        if candidate
            .get("index")
            .is_some_and(|i| i.as_u64() != Some(0))
        {
            return Err(Error::Unconfirmed);
        }
        if let Some(content) = candidate.get("content") {
            let content = object(content)?;
            if content.get("role").is_some_and(|role| role != "model") {
                return Err(Error::Unconfirmed);
            }
            if let Some(parts) = content.get("parts") {
                for part in parts.as_array().ok_or(Error::Unconfirmed)? {
                    if self.part_error.is_some() {
                        break;
                    }
                    match self.part(part, progress) {
                        Ok(()) => {}
                        Err(error @ (Error::Format | Error::Invalid)) => {
                            self.part_error = Some(error)
                        }
                        Err(other) => return Err(other),
                    }
                }
            }
        }
        if let Some(reason) = candidate.get("finishReason") {
            match reason.as_str().ok_or(Error::Unconfirmed)? {
                "FINISH_REASON_UNSPECIFIED" => {}
                reason => self.finish = Some(Finish::parse(reason)),
            }
        }
        Ok(())
    }

    fn part(&mut self, part: &Value, progress: &mut dyn FnMut(Delta) -> bool) -> Result<()> {
        strict::fields(
            part,
            &["text", "thought", "thoughtSignature", "functionCall"],
        )
        .map_err(|_| Error::Invalid)?;
        let thought = part
            .get("thought")
            .map(Value::as_bool)
            .unwrap_or(Some(false))
            .ok_or(Error::Format)?;
        let signature = part
            .get("thoughtSignature")
            .map(|v| {
                v.as_str()
                    .filter(|s| {
                        !s.is_empty() && !s.contains(|c: char| c.is_control() || c.is_whitespace())
                    })
                    .ok_or(Error::Format)
            })
            .transpose()?;
        if let Some(signature) = signature {
            self.spend(signature.len())?;
        }
        let signed_wire = || signature.map(|_| part.clone());
        match (part.get("text"), part.get("functionCall")) {
            (Some(text), None) => {
                let text = text.as_str().ok_or(Error::Format)?;
                self.spend(text.len())?;
                if !text.is_empty() {
                    let (buffer, delta) = if thought {
                        (&mut self.reasoning, Delta::Reasoning(text.to_owned()))
                    } else {
                        (&mut self.text, Delta::Text(text.to_owned()))
                    };
                    if !progress(delta) {
                        return Err(Error::Unconfirmed);
                    }
                    buffer.push_str(text);
                }
                if signature.is_some() {
                    self.push(Part::Text {
                        text: text.to_owned(),
                        thought,
                        signed_wire: signed_wire(),
                    })?;
                } else if !text.is_empty() {
                    if let Some(Part::Text {
                        text: previous,
                        thought: same,
                        signed_wire: None,
                    }) = self.parts.last_mut()
                        && *same == thought
                    {
                        previous.push_str(text);
                    } else {
                        self.push(Part::Text {
                            text: text.to_owned(),
                            thought,
                            signed_wire: None,
                        })?;
                    }
                }
            }
            (None, Some(call)) if !thought => {
                if call.get("partialArgs").is_some() || call.get("willContinue").is_some() {
                    return Err(Error::Invalid);
                }
                strict::fields(call, &["name", "args", "id"]).map_err(|_| Error::Format)?;
                let name = call
                    .get("name")
                    .and_then(Value::as_str)
                    .filter(|name| function_name(name))
                    .ok_or(Error::Format)?;
                let native_id = call
                    .get("id")
                    .map(|v| {
                        v.as_str()
                            .filter(|id| identifier(id))
                            .map(str::to_owned)
                            .ok_or(Error::Format)
                    })
                    .transpose()?;
                if let Some(id) = &native_id {
                    self.spend(id.len())?;
                    if !self.ids.insert(id.clone()) {
                        return Err(Error::Format);
                    }
                }
                self.spend(name.len())?;
                let args = call.get("args").cloned().unwrap_or_else(|| json!({}));
                if !args.is_object() || self.calls == MAX_CALLS {
                    return Err(Error::Format);
                }
                let encoded = strict::bytes(&args, self.remaining).map_err(|_| Error::Format)?;
                self.spend(encoded.len())?;
                self.calls += 1;
                self.push(Part::Call {
                    name: name.to_owned(),
                    args,
                    native_id,
                    signed_wire: signed_wire(),
                })?;
            }
            (None, None) if signature.is_none() => {}
            _ => return Err(Error::Format),
        }
        Ok(())
    }

    fn push(&mut self, part: Part) -> Result<()> {
        if self.parts.len() >= MAX_PARTS {
            return Err(Error::Format);
        }
        self.parts.push(part);
        Ok(())
    }

    fn spend(&mut self, bytes: usize) -> Result<()> {
        charge(&mut self.remaining, bytes).map_err(|_| Error::Invalid)
    }
}

fn read(
    input: impl BufRead,
    after_tools: bool,
    progress: &mut dyn FnMut(Delta) -> bool,
) -> Result<Stream> {
    let mut events = Events::new(input);
    let mut stream = Stream::default();
    if let Some(body) = events.document().map_err(|_| Error::Unconfirmed)? {
        stream.event(&body, progress)?;
        return finish(stream, after_tools);
    }
    loop {
        let event = match events.next() {
            Ok(event) => event,
            Err(crate::openai::ProtocolError::Eof) => break,
            Err(_) => return Err(Error::Unconfirmed),
        };
        if !matches!(event.name.as_deref(), None | Some("message")) {
            return Err(Error::Unconfirmed);
        }
        if event.data.trim() == "[DONE]" && stream.finish.is_some() {
            break;
        }
        let value = strict::event(&event.data).map_err(|_| Error::Unconfirmed)?;
        stream.event(&value, progress)?;
        // Vertex can send the final usage in a separate event after STOP.
        // Never wait for HTTP teardown once both terminal facts are present.
        if stream.finish.is_some()
            && stream.receipt.is_some()
            && value["usageMetadata"]["candidatesTokenCount"]
                .as_u64()
                .is_some()
        {
            break;
        }
    }
    finish(stream, after_tools)
}

fn finish(stream: Stream, after_tools: bool) -> Result<Stream> {
    if matches!(stream.finish, Some(Finish::PromptBlocked)) {
        return Err(Error::Invalid);
    }
    if stream.receipt.is_none() {
        return Err(Error::Unconfirmed);
    }
    match stream.finish {
        Some(Finish::Stop) => {
            if let Some(error) = stream.part_error {
                return Err(error);
            }
            if after_tools || !stream.text.trim().is_empty() || stream.calls > 0 {
                Ok(stream)
            } else {
                Err(Error::Invalid)
            }
        }
        Some(Finish::MalformedCall) => Err(Error::Format),
        Some(Finish::Invalid) => Err(Error::Invalid),
        None | Some(Finish::Unknown | Finish::PromptBlocked) => Err(Error::Unconfirmed),
    }
}
