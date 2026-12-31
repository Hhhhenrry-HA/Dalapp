//! Anthropic Messages protocol. The caller owns dispatch and receives the operation key separately.
use crate::openai::{
    MAX_CALLS, ProtocolError, REPLY, Usage, WIRE, charge, dispatch, identifier, json, name,
    sse::Events, valid_image,
};
use dalapp_kernel::{
    Error, Result,
    chat::{ChatModel, Delta, Message, Request, Temperature, ToolCall, ToolSpec, Turn},
};
use serde::Serialize;
use serde_json::Value;
use std::{collections::HashSet, io::BufRead};

const MAX_TOKENS: u32 = 4096;
const MAX_MESSAGES: usize = 16384;
const MAX_BLOCKS: usize = 1024;

/// Inject a Messages SSE transport. `Invalid` and `Retryable` from the transport denote a
/// confirmed rejection; other transport errors leave the dispatched outcome unknown.
pub struct Messages<F, U = fn(&str, Usage)> {
    send: F,
    usage: Option<U>,
}

impl<F, R> Messages<F>
where
    F: Fn(&str, &[u8]) -> Result<R>,
    R: BufRead,
{
    pub fn new(send: F) -> Self {
        Self { send, usage: None }
    }

    /// Observe provider counts only after a complete, accepted turn. No usage is invented.
    pub fn with_usage<U: Fn(&str, Usage)>(self, report: U) -> Messages<F, U> {
        Messages {
            send: self.send,
            usage: Some(report),
        }
    }
}

impl<F, R, U: Fn(&str, Usage)> ChatModel for Messages<F, U>
where
    F: Fn(&str, &[u8]) -> Result<R>,
    R: BufRead,
{
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        self.step(operation, request, None, progress)
            .map(|(turn, _, _)| turn)
    }

    fn generate_step(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>)> {
        self.step(operation, request, Some(replay), progress)
            .map(|(turn, native, _)| (turn, native))
    }

    fn generate_reported(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        self.step(operation, request, Some(replay), progress)
    }
}

impl<F, R, U: Fn(&str, Usage)> Messages<F, U>
where
    F: Fn(&str, &[u8]) -> Result<R>,
    R: BufRead,
{
    fn step(
        &self,
        operation: &str,
        request: &Request,
        replay: Option<&[Option<Value>]>,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<(Turn, Option<Value>, Option<Usage>)> {
        let body = encode(request, replay)?;
        let input = dispatch(&self.send, operation, &body)?;
        let (turn, native, usage) = read(input, request, progress)?;
        let usage = usage.filter(|u| !u.is_empty());
        if let (Some(report), Some(usage)) = (&self.usage, usage) {
            report(operation, usage);
        }
        let replay = (!turn.calls.is_empty()).then_some(native);
        Ok((turn, replay, usage))
    }
}

#[derive(Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum GeneratedBlock<'a> {
    Thinking {
        thinking: &'a str,
    },
    Text {
        text: &'a str,
    },
    Image {
        source: ImageSource<'a>,
    },
    ToolUse {
        id: &'a str,
        name: &'a str,
        input: &'a Value,
    },
    ToolResult {
        tool_use_id: &'a str,
        content: String,
    },
}

#[derive(Serialize)]
struct ImageSource<'a> {
    r#type: &'static str,
    media_type: &'a str,
    data: &'a str,
}

#[derive(Serialize)]
#[serde(untagged)]
enum WireBlock<'a> {
    Generated(GeneratedBlock<'a>),
    Native(&'a Value),
}

impl<'a> From<GeneratedBlock<'a>> for WireBlock<'a> {
    fn from(block: GeneratedBlock<'a>) -> Self {
        Self::Generated(block)
    }
}

#[derive(Serialize)]
struct WireMessage<'a> {
    role: &'static str,
    content: Vec<WireBlock<'a>>,
}

#[derive(Serialize)]
struct WireTool<'a> {
    name: &'a str,
    description: &'a str,
    input_schema: &'a Value,
}

impl<'a> From<&'a ToolSpec> for WireTool<'a> {
    fn from(spec: &'a ToolSpec) -> Self {
        Self {
            name: &spec.name,
            description: &spec.description,
            input_schema: &spec.parameters,
        }
    }
}

#[derive(Serialize)]
struct Thinking {
    r#type: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    budget_tokens: Option<u32>,
    #[serde(skip_serializing_if = "Option::is_none")]
    display: Option<&'static str>,
}

#[derive(Serialize)]
struct OutputConfig {
    effort: &'static str,
}

#[derive(Serialize)]
struct Body<'a> {
    model: &'a str,
    stream: bool,
    max_tokens: u32,
    #[serde(skip_serializing_if = "str::is_empty")]
    system: &'a str,
    messages: Vec<WireMessage<'a>>,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    tools: Vec<WireTool<'a>>,
    #[serde(skip_serializing_if = "Option::is_none")]
    temperature: Option<f64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    thinking: Option<Thinking>,
    #[serde(skip_serializing_if = "Option::is_none")]
    output_config: Option<OutputConfig>,
}

fn encode(request: &Request, replay: Option<&[Option<Value>]>) -> Result<Vec<u8>> {
    if !identifier(&request.model)
        || !matches!(
            request.messages.first(),
            Some(Message::User(_) | Message::Summary(_) | Message::Image { .. })
        )
        || !crate::rules::has_input(&request.messages)
        || replay.is_some_and(|r| r.len() != request.messages.len())
        || request.messages.len() > MAX_MESSAGES
        || request.tools.len() > MAX_CALLS
    {
        return Err(Error::Invalid);
    }
    let mut names = HashSet::new();
    let mut tools = Vec::new();
    for spec in &request.tools {
        if !name(&spec.name)
            || !names.insert(&spec.name)
            || !spec.parameters.is_object()
            || spec.parameters.get("type").and_then(Value::as_str) != Some("object")
        {
            return Err(Error::Invalid);
        }
        json::check(&spec.parameters)?;
        tools.push(WireTool::from(spec));
    }
    let mut messages = Vec::new();
    let tool_thinking = request
        .settings
        .needs_tool_thinking(&request.model, !request.tools.is_empty());
    let mut history = request.messages.iter().enumerate().peekable();
    let mut receipt_budget = WIRE;
    let native_at = |index: usize| replay.and_then(|slots| slots[index].as_ref());
    while let Some((index, message)) = history.next() {
        let native = native_at(index);
        match message {
            // A summary is supplied conversation data, never a system instruction.
            Message::User(text) | Message::Summary(text)
                if native.is_none() && !text.trim().is_empty() =>
            {
                push(
                    &mut messages,
                    "user",
                    vec![GeneratedBlock::Text { text }.into()],
                );
            }
            Message::Image { mime, data } if native.is_none() && valid_image(mime, data) => {
                let source = ImageSource {
                    r#type: "base64",
                    media_type: mime,
                    data,
                };
                push(
                    &mut messages,
                    "user",
                    vec![GeneratedBlock::Image { source }.into()],
                );
            }
            Message::Assistant {
                text,
                reasoning,
                calls,
            } if calls.len() <= MAX_CALLS => {
                let mut blocks = Vec::new();
                if native.is_none() && tool_thinking && !calls.is_empty() {
                    let thinking = reasoning
                        .as_deref()
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or(text);
                    if thinking.trim().is_empty() {
                        return Err(Error::Invalid);
                    }
                    blocks.push(GeneratedBlock::Thinking { thinking }.into());
                }
                if !text.trim().is_empty() {
                    blocks.push(GeneratedBlock::Text { text }.into());
                }
                let mut ids = HashSet::new();
                for call in calls {
                    if !identifier(&call.id)
                        || !ids.insert(call.id.as_str())
                        || !name(&call.name)
                        || !call.arguments.is_object()
                    {
                        return Err(Error::Invalid);
                    }
                    json::check(&call.arguments)?;
                    blocks.push(
                        GeneratedBlock::ToolUse {
                            id: &call.id,
                            name: &call.name,
                            input: &call.arguments,
                        }
                        .into(),
                    );
                }
                if let Some(value) = native {
                    if calls.is_empty() {
                        return Err(Error::Invalid);
                    }
                    blocks = validate_native(
                        value,
                        text,
                        reasoning.as_deref(),
                        calls,
                        dalapp_kernel::chat::is_deepseek(&request.model),
                    )?;
                }
                if blocks.is_empty() {
                    return Err(Error::Invalid);
                }
                push(&mut messages, "assistant", blocks);
                if !calls.is_empty() {
                    let mut results = std::collections::HashMap::new();
                    while let Some((at, Message::Tool { id, value })) = history.peek().copied() {
                        if native_at(at).is_some()
                            || !ids.contains(id.as_str())
                            || results.insert(id.as_str(), value).is_some()
                        {
                            return Err(Error::Invalid);
                        }
                        history.next();
                    }
                    let mut blocks = Vec::new();
                    for call in calls {
                        let value = results.remove(call.id.as_str()).ok_or(Error::Invalid)?;
                        let content = json::string(value, receipt_budget)?;
                        charge(&mut receipt_budget, content.len())?;
                        blocks.push(
                            GeneratedBlock::ToolResult {
                                tool_use_id: &call.id,
                                content,
                            }
                            .into(),
                        );
                    }
                    push(&mut messages, "user", blocks);
                }
            }
            _ => return Err(Error::Invalid),
        }
    }
    charge(&mut receipt_budget, request.system.len())?;
    use crate::rules::{self, AnthropicThinking, ClaudeThinkingOff, ReasoningMode};
    let mode = rules::reasoning_mode(&request.settings);
    let kind = rules::anthropic_thinking(&request.model);
    let mut max_tokens = request.settings.max_output.unwrap_or(MAX_TOKENS);
    let mut output_config = None;
    let thinking = match mode {
        ReasoningMode::Inherit => None,
        ReasoningMode::Off => match rules::claude_thinking_off(&request.model) {
            ClaudeThinkingOff::Disabled => Some(Thinking {
                r#type: "disabled",
                budget_tokens: None,
                display: None,
            }),
            ClaudeThinkingOff::BetweenTools => Some(Thinking {
                r#type: "between_tools",
                budget_tokens: None,
                display: None,
            }),
            ClaudeThinkingOff::Unsupported => return Err(Error::Invalid),
        },
        ReasoningMode::On(level) if kind == AnthropicThinking::Adaptive => {
            output_config = Some(OutputConfig {
                effort: rules::effort(level, rules::claude_efforts(&request.model)),
            });
            Some(Thinking {
                r#type: "adaptive",
                budget_tokens: None,
                display: Some("summarized"),
            })
        }
        ReasoningMode::On(level) => {
            let (effective_max, budget) =
                rules::anthropic_manual_limits(request.settings.max_output, level);
            max_tokens = effective_max;
            Some(Thinking {
                r#type: "enabled",
                budget_tokens: Some(budget),
                display: None,
            })
        }
    };
    let temperature = if rules::anthropic_accepts_temperature(&request.model, mode) {
        request.settings.temperature.map(Temperature::as_f64)
    } else {
        None
    };
    Ok(json::bytes(
        &Body {
            model: &request.model,
            stream: true,
            max_tokens,
            system: &request.system,
            messages,
            tools,
            temperature,
            thinking,
            output_config,
        },
        WIRE,
    )?)
}

fn validate_native<'a>(
    value: &'a Value,
    mut text: &str,
    reasoning: Option<&str>,
    calls: &[ToolCall],
    deepseek: bool,
) -> Result<Vec<WireBlock<'a>>> {
    // Each accepted `input` must equal the already bounded call argument; all other
    // replay members are scalar. Avoid imposing a second, smaller batch-wide node cap.
    let blocks = value
        .as_array()
        .filter(|b| b.len() <= MAX_BLOCKS)
        .ok_or(Error::Invalid)?;
    let mut reasoning = reasoning.unwrap_or("");
    let mut calls = calls.iter();
    for block in blocks {
        match field(block, "type")? {
            "text" => {
                json::fields(block, &["type", "text"])?;
                text = text
                    .strip_prefix(nonempty(block, "text")?)
                    .ok_or(Error::Invalid)?;
            }
            "thinking" => {
                json::fields(block, &["type", "thinking", "signature"])?;
                if !deepseek || block.get("signature").is_some() {
                    nonempty(block, "signature")?;
                } else {
                    nonempty(block, "thinking")?;
                }
                reasoning = reasoning
                    .strip_prefix(field(block, "thinking")?)
                    .ok_or(Error::Invalid)?;
            }
            "redacted_thinking" => {
                json::fields(block, &["type", "data"])?;
                nonempty(block, "data")?;
            }
            "tool_use" => {
                json::fields(block, &["type", "id", "name", "input"])?;
                let call = calls.next().ok_or(Error::Invalid)?;
                if block["id"] != call.id
                    || block["name"] != call.name
                    || block["input"] != call.arguments
                {
                    return Err(Error::Invalid);
                }
            }
            _ => return Err(Error::Invalid),
        }
    }
    if !text.is_empty() || !reasoning.is_empty() || calls.next().is_some() {
        return Err(Error::Invalid);
    }
    Ok(blocks.iter().map(WireBlock::Native).collect())
}

fn push<'a>(messages: &mut Vec<WireMessage<'a>>, role: &'static str, content: Vec<WireBlock<'a>>) {
    match messages.last_mut() {
        Some(last) if last.role == role => last.content.extend(content),
        _ => messages.push(WireMessage { role, content }),
    }
}

#[derive(Default)]
enum Count {
    #[default]
    Missing,
    Exact(u32),
    Invalid,
}

impl Count {
    fn exact(&self) -> Option<u32> {
        match self {
            Self::Exact(n) => Some(*n),
            _ => None,
        }
    }
}

#[derive(Default)]
struct Counts {
    base: Count,
    read: Count,
    write: Count,
    output: Count,
}

impl Counts {
    fn update(&mut self, value: &Value) -> Result<()> {
        if value.is_null() {
            return Ok(());
        }
        let fields = value.as_object().ok_or(Error::Invalid)?;
        for (key, slot) in [
            ("input_tokens", &mut self.base),
            ("cache_read_input_tokens", &mut self.read),
            ("cache_creation_input_tokens", &mut self.write),
            ("output_tokens", &mut self.output),
        ] {
            if let Some(v) = fields.get(key) {
                *slot = match v {
                    Value::Null => Count::Missing,
                    _ => v
                        .as_u64()
                        .and_then(|n| u32::try_from(n).ok())
                        .map_or(Count::Invalid, Count::Exact),
                };
            }
        }
        Ok(())
    }

    fn usage(self) -> Option<Usage> {
        let components = [&self.base, &self.read, &self.write];
        // Cache reads and writes count toward the total input. A bad component or an
        // overflowing sum cannot be substituted with an apparent zero.
        let input = if components.iter().all(|c| !matches!(c, Count::Invalid))
            && components.iter().any(|c| c.exact().is_some())
        {
            components
                .iter()
                .filter_map(|c| c.exact())
                .try_fold(0u32, u32::checked_add)
        } else {
            None
        };
        let cached = self
            .read
            .exact()
            .filter(|read| input.is_some_and(|n| n > 0 && *read <= n));
        let output = self.output.exact();
        (input.is_some() || output.is_some()).then_some(Usage {
            input,
            output,
            cached,
            reasoning: None,
        })
    }
}

struct PendingTool {
    id: String,
    name: String,
    input: Value,
    fragments: Option<String>,
}

enum Block {
    Text {
        start: usize,
    },
    Thinking {
        start: usize,
        signature: Option<String>,
    },
    RedactedThinking(String),
    Tool(PendingTool),
}

enum Closed {
    Native(Value),
    Tool(PendingTool),
}

struct Reply {
    id: Option<String>,
    started: bool,
    message_delta: bool,
    stop: Option<String>,
    index: usize,
    active: Option<Block>,
    text: String,
    reasoning: String,
    blocks: Vec<Closed>,
    ids: HashSet<String>,
    left: usize,
    counts: Counts,
}

impl Reply {
    fn new() -> Self {
        Self {
            id: None,
            started: false,
            message_delta: false,
            stop: None,
            index: 0,
            active: None,
            text: String::new(),
            reasoning: String::new(),
            blocks: Vec::new(),
            ids: HashSet::new(),
            left: REPLY,
            counts: Counts::default(),
        }
    }

    fn start(&mut self, msg: &Value) -> Result<()> {
        if self.started
            || msg["type"] != "message"
            || msg["role"] != "assistant"
            || !matches!(msg["content"].as_array(), Some(blocks) if blocks.is_empty())
            || !msg["stop_reason"].is_null()
            || !msg["stop_sequence"].is_null()
        {
            return Err(Error::Invalid);
        }
        if let Some(id) = json::optional(&msg["id"])? {
            if !identifier(id) {
                return Err(Error::Invalid);
            }
            self.id = Some(id.to_owned());
        }
        self.counts.update(&msg["usage"])?;
        self.started = true;
        Ok(())
    }

    fn check_index(&self, event: &Value) -> Result<()> {
        if !self.started
            || self.message_delta
            || self.index >= MAX_BLOCKS
            || event["index"].as_u64() != Some(self.index as u64)
        {
            return Err(Error::Invalid);
        }
        Ok(())
    }

    fn start_block(
        &mut self,
        event: &Value,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<()> {
        self.check_index(event)?;
        if self.active.is_some() {
            return Err(Error::Invalid);
        }
        let value = &event["content_block"];
        self.active = Some(match field(value, "type")? {
            "text" => {
                if !matches!(&value["citations"], Value::Null)
                    && !matches!(value["citations"].as_array(), Some(v) if v.is_empty())
                {
                    return Err(Error::Invalid);
                }
                let start = self.text.len();
                append(
                    &mut self.left,
                    &mut self.text,
                    field(value, "text")?,
                    Delta::Text,
                    progress,
                )?;
                Block::Text { start }
            }
            "thinking" => {
                let start = self.reasoning.len();
                append(
                    &mut self.left,
                    &mut self.reasoning,
                    field(value, "thinking")?,
                    Delta::Reasoning,
                    progress,
                )?;
                let signature = json::optional(&value["signature"])?.filter(|s| !s.is_empty());
                if let Some(part) = signature {
                    charge(&mut self.left, part.len())?;
                }
                Block::Thinking {
                    start,
                    signature: signature.map(str::to_owned),
                }
            }
            "redacted_thinking" => {
                let data = nonempty(value, "data")?;
                charge(&mut self.left, data.len())?;
                Block::RedactedThinking(data.to_owned())
            }
            "tool_use" => {
                let id = field(value, "id")?;
                let tool_name = field(value, "name")?;
                let input = &value["input"];
                if self.ids.len() >= MAX_CALLS
                    || !identifier(id)
                    || !name(tool_name)
                    || !input.is_object()
                    || !self.ids.insert(id.to_owned())
                {
                    return Err(Error::Invalid);
                }
                charge(&mut self.left, id.len() + tool_name.len())?;
                // Empty start inputs are protocol placeholders; charge nonempty inputs at once.
                if !input.as_object().is_some_and(|fields| fields.is_empty()) {
                    let bytes = json::bytes(input, self.left)?;
                    charge(&mut self.left, bytes.len())?;
                }
                Block::Tool(PendingTool {
                    id: id.into(),
                    name: tool_name.into(),
                    input: input.clone(),
                    fragments: None,
                })
            }
            _ => return Err(Error::Invalid),
        });
        Ok(())
    }

    fn delta(&mut self, event: &Value, progress: &mut dyn FnMut(Delta) -> bool) -> Result<()> {
        self.check_index(event)?;
        let value = &event["delta"];
        match (self.active.as_mut(), field(value, "type")?) {
            (Some(Block::Text { .. }), "text_delta") => append(
                &mut self.left,
                &mut self.text,
                field(value, "text")?,
                Delta::Text,
                progress,
            ),
            (
                Some(Block::Thinking {
                    signature: None, ..
                }),
                "thinking_delta",
            ) => append(
                &mut self.left,
                &mut self.reasoning,
                field(value, "thinking")?,
                Delta::Reasoning,
                progress,
            ),
            (Some(Block::Thinking { signature, .. }), "signature_delta") if signature.is_none() => {
                let value = nonempty(value, "signature")?;
                charge(&mut self.left, value.len())?;
                *signature = Some(value.to_owned());
                Ok(())
            }
            (Some(Block::Tool(tool)), "input_json_delta") => {
                if !tool
                    .input
                    .as_object()
                    .is_some_and(|fields| fields.is_empty())
                {
                    return Err(Error::Invalid);
                }
                let part = field(value, "partial_json")?;
                charge(&mut self.left, part.len())?;
                tool.fragments
                    .get_or_insert_with(String::new)
                    .push_str(part);
                Ok(())
            }
            _ => Err(Error::Invalid),
        }
    }

    fn stop_block(&mut self, event: &Value, deepseek: bool) -> Result<()> {
        self.check_index(event)?;
        let block = match self.active.take().ok_or(Error::Invalid)? {
            Block::Text { start } if start == self.text.len() => None,
            Block::Text { start } => Some(Closed::Native(serde_json::json!({
                "type": "text", "text": &self.text[start..]
            }))),
            Block::Thinking {
                start,
                signature: Some(signature),
            } => Some(Closed::Native(serde_json::json!({
                "type": "thinking", "thinking": &self.reasoning[start..], "signature": signature
            }))),
            Block::Thinking {
                start,
                signature: None,
            } if deepseek && start < self.reasoning.len() => {
                Some(Closed::Native(serde_json::json!({
                    "type":"thinking","thinking":&self.reasoning[start..]
                })))
            }
            Block::Thinking {
                signature: None, ..
            } => return Err(Error::Invalid),
            Block::RedactedThinking(data) => Some(Closed::Native(serde_json::json!({
                "type": "redacted_thinking", "data": data
            }))),
            Block::Tool(tool) => Some(Closed::Tool(tool)),
        };
        if let Some(block) = block {
            self.blocks.push(block);
        }
        self.index += 1;
        Ok(())
    }

    fn message_delta(&mut self, event: &Value) -> Result<()> {
        if !self.started || self.active.is_some() || !event["delta"].is_object() {
            return Err(Error::Invalid);
        }
        let reason = json::optional(&event["delta"]["stop_reason"])?;
        let sequence = json::optional(&event["delta"]["stop_sequence"])?;
        if sequence.is_some() && reason != Some("stop_sequence") {
            return Err(Error::Invalid);
        }
        if let Some(reason) = reason {
            if self.stop.is_some() {
                return Err(Error::Invalid);
            }
            self.stop = Some(reason.to_owned());
        }
        self.counts.update(&event["usage"])?;
        self.message_delta = true;
        Ok(())
    }

    fn finish(self, request: &Request) -> Result<(Turn, Value, Option<Usage>)> {
        if !self.started || self.active.is_some() {
            return Err(Error::Invalid);
        }
        let receipt = self.id.ok_or(Error::Unconfirmed)?;
        let answered_tool = request
            .messages
            .iter()
            .rev()
            .take_while(|msg| !matches!(msg, Message::User(_) | Message::Summary(_)))
            .any(|msg| matches!(msg, Message::Tool { .. }));
        match self.stop.as_deref().ok_or(Error::Unconfirmed)? {
            "end_turn" | "stop_sequence"
                if self.ids.is_empty() && (!self.text.trim().is_empty() || answered_tool) => {}
            "tool_use" if !self.ids.is_empty() => {}
            "model_context_window_exceeded" => return Err(Error::Budget),
            _ => return Err(Error::Invalid),
        }
        let mut calls = Vec::with_capacity(self.ids.len());
        let mut native = Vec::with_capacity(self.blocks.len());
        let mut malformed = false;
        for block in self.blocks {
            let tool = match block {
                Closed::Native(value) => {
                    native.push(value);
                    continue;
                }
                Closed::Tool(tool) => tool,
            };
            if !request.tools.iter().any(|spec| spec.name == tool.name) {
                return Err(Error::Invalid);
            }
            let arguments = match tool.fragments {
                Some(raw) => match json::arguments(&raw) {
                    Ok(value) => value,
                    Err(ProtocolError::Format) => {
                        malformed = true;
                        continue;
                    }
                    Err(other) => return Err(other.into()),
                },
                None => tool.input,
            };
            native.push(serde_json::json!({
                "type": "tool_use", "id": &tool.id, "name": &tool.name, "input": &arguments
            }));
            calls.push(ToolCall {
                id: tool.id,
                name: tool.name,
                arguments,
            });
        }
        if malformed {
            return Err(Error::Format);
        }
        Ok((
            Turn {
                text: self.text,
                reasoning: (!self.reasoning.is_empty()).then_some(self.reasoning),
                calls,
                receipt,
            },
            Value::Array(native),
            self.counts.usage(),
        ))
    }
}

fn read(
    input: impl BufRead,
    request: &Request,
    progress: &mut dyn FnMut(Delta) -> bool,
) -> Result<(Turn, Value, Option<Usage>)> {
    let mut events = Events::new(input);
    let mut reply = Reply::new();
    let deepseek = dalapp_kernel::chat::is_deepseek(&request.model);
    if let Some(mut message) = events.document()? {
        if message["type"] != "message" || !message["error"].is_null() {
            return Err(Error::Invalid);
        }
        // A full message has the same ordered, signed content blocks. Reuse
        // the streaming checks and retain those blocks for tool continuation.
        let Value::Array(blocks) = std::mem::replace(&mut message["content"], Value::Array(vec![]))
        else {
            return Err(Error::Invalid);
        };
        let stop = message["stop_reason"].take();
        let sequence = message["stop_sequence"].take();
        reply.start(&message)?;
        for (index, block) in blocks.into_iter().enumerate() {
            let frame = serde_json::json!({"index":index,"content_block":block});
            reply.start_block(&frame, progress)?;
            reply.stop_block(&frame, deepseek)?;
        }
        reply.message_delta(
            &serde_json::json!({"delta":{"stop_reason":stop,"stop_sequence":sequence}}),
        )?;
        return reply.finish(request);
    }
    loop {
        let event = events.next()?;
        let value = json::event(&event.data)?;
        let kind = field(&value, "type")?;
        if event
            .name
            .as_deref()
            .is_some_and(|name| name != kind && name != "message")
        {
            return Err(Error::Invalid);
        }
        match kind {
            "ping" => {}
            "message_start" => reply.start(&value["message"])?,
            "content_block_start" => reply.start_block(&value, progress)?,
            "content_block_delta" => reply.delta(&value, progress)?,
            "content_block_stop" => reply.stop_block(&value, deepseek)?,
            "message_delta" => reply.message_delta(&value)?,
            "message_stop" => return reply.finish(request),
            // The provider explicitly terminated the stream with an error envelope.
            "error" => {
                let detail = &value["error"];
                field(detail, "message")?;
                return Err(match nonempty(detail, "type")? {
                    "overloaded_error" | "rate_limit_error" if !reply.started => Error::Retryable,
                    "overloaded_error" | "rate_limit_error" => Error::Unconfirmed,
                    _ => Error::Invalid,
                });
            }
            _ => return Err(Error::Invalid),
        }
    }
}

fn field<'a>(value: &'a Value, key: &str) -> Result<&'a str> {
    value[key].as_str().ok_or(Error::Invalid)
}

fn nonempty<'a>(value: &'a Value, key: &str) -> Result<&'a str> {
    let text = field(value, key)?;
    if text.is_empty() {
        return Err(Error::Invalid);
    }
    Ok(text)
}

fn append(
    left: &mut usize,
    text: &mut String,
    fragment: &str,
    delta: fn(String) -> Delta,
    progress: &mut dyn FnMut(Delta) -> bool,
) -> Result<()> {
    charge(left, fragment.len())?;
    text.push_str(fragment);
    if !fragment.is_empty() && !progress(delta(fragment.to_owned())) {
        return Err(Error::Unconfirmed);
    }
    Ok(())
}
