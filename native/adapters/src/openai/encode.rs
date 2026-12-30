//! Validate message order and each call/result association before rendering either
//! wire format. JSON is quoted exactly once, preserving even a string-valued result.
use super::{
    Invalid, Limit, MAX_CALLS, REPLY, Result, WIRE, charge, identifier, json, name, valid_image,
};
use dalapp_kernel::chat::{Message, Request, Settings, Temperature, ToolSpec};
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::HashSet;

pub(super) struct Call<'a> {
    pub id: &'a str,
    pub name: &'a str,
    pub arguments: String,
}

pub(super) enum Entry<'a> {
    User(&'a str),
    Summary(&'a str),
    Image(String),
    Assistant {
        text: &'a str,
        reasoning: Option<&'a str>,
        calls: Vec<Call<'a>>,
    },
    Tool {
        id: &'a str,
        content: String,
    },
}

pub(super) fn prepare(request: &Request) -> Result<Vec<Entry<'_>>> {
    if !identifier(&request.model) || !crate::rules::has_input(&request.messages) {
        return Err(Invalid);
    }
    if request.messages.len() > 16384 || request.tools.len() > MAX_CALLS {
        return Err(Limit);
    }
    let mut bytes = WIRE;
    charge(&mut bytes, request.system.len())?;
    let mut names = HashSet::new();
    for tool in &request.tools {
        if !name(&tool.name)
            || !names.insert(&tool.name)
            || !tool.parameters.is_object()
            || tool.parameters.get("type").is_some_and(|v| v != "object")
        {
            return Err(Invalid);
        }
        json::check(&tool.parameters)?;
        charge(&mut bytes, tool.name.len() + tool.description.len())?;
        let size = json::bytes(&tool.parameters, bytes)?.len();
        charge(&mut bytes, size)?;
    }
    let mut pending = HashSet::new();
    let mut entries = Vec::new();
    for message in &request.messages {
        if !pending.is_empty() && !matches!(message, Message::Tool { .. }) {
            return Err(Invalid);
        }
        entries.push(match message {
            Message::User(content) | Message::Summary(content) => {
                charge(&mut bytes, content.len())?;
                if content.trim().is_empty() {
                    return Err(Invalid);
                }
                if matches!(message, Message::Summary(_)) {
                    Entry::Summary(content)
                } else {
                    Entry::User(content)
                }
            }
            Message::Image { mime, data } => {
                charge(&mut bytes, data.len())?;
                if !valid_image(mime, data) {
                    return Err(Invalid);
                }
                Entry::Image(format!("data:{mime};base64,{data}"))
            }
            Message::Assistant {
                text,
                reasoning,
                calls,
            } => {
                if calls.len() > MAX_CALLS {
                    return Err(Limit);
                }
                if calls.is_empty() && text.trim().is_empty() {
                    return Err(Invalid);
                }
                let mut left = REPLY.min(bytes);
                let before = left;
                charge(
                    &mut left,
                    text.len() + reasoning.as_ref().map_or(0, String::len),
                )?;
                let mut batch = Vec::new();
                for call in calls {
                    if !identifier(&call.id)
                        || !name(&call.name)
                        || !pending.insert(call.id.as_str())
                        || !call.arguments.is_object()
                    {
                        return Err(Invalid);
                    }
                    charge(&mut left, call.id.len() + call.name.len())?;
                    let arguments = json::string(&call.arguments, left)?;
                    charge(&mut left, arguments.len())?;
                    batch.push(Call {
                        id: &call.id,
                        name: &call.name,
                        arguments,
                    });
                }
                charge(&mut bytes, before - left)?;
                Entry::Assistant {
                    text,
                    reasoning: reasoning.as_deref(),
                    calls: batch,
                }
            }
            Message::Tool { id, value } => {
                if !identifier(id) || !pending.remove(id.as_str()) {
                    return Err(Invalid);
                }
                let content = json::string(value, bytes)?;
                charge(&mut bytes, content.len())?;
                Entry::Tool { id, content }
            }
        });
    }
    if !pending.is_empty() {
        return Err(Invalid);
    }
    Ok(entries)
}

pub(super) fn chat(request: &Request) -> Result<Vec<u8>> {
    let entries = prepare(request)?;
    let deepseek = dalapp_kernel::chat::is_deepseek(&request.model);
    let thinking = request
        .settings
        .needs_tool_thinking(&request.model, !request.tools.is_empty());
    let system =
        (!request.system.is_empty()).then(|| json!({"role":"system", "content": request.system}));
    let messages:Vec<_> = system.into_iter().chain(entries.into_iter().map(|entry| match entry {
        Entry::User(content) => json!({"role":"user", "content": content}),
        Entry::Summary(content) => json!({"role":"user", "name":"summary", "content":content}),
        Entry::Image(url) => json!({"role":"user", "content":[{"type":"image_url", "image_url":{"url":url}}]}),
        Entry::Tool { id, content } => json!({"role":"tool", "tool_call_id":id,"content":content}),
        Entry::Assistant { text, reasoning, calls } => {
            let mut value = json!({"role":"assistant", "content":text});
            let thought = if deepseek && !calls.is_empty() {
                // Caller-built tools (including the delivery prelude) only have
                // their stated intent. Preserve genuine reasoning byte for byte.
                Some(reasoning.filter(|r| !r.trim().is_empty()).unwrap_or(
                    if thinking && !text.trim().is_empty() {text} else {""}
                ))
            } else { reasoning };
            if let Some(part) = thought { value["reasoning_content"] = part.into(); }
            if !calls.is_empty() {
                value["tool_calls"] = Value::Array(calls.into_iter().map(|call| {
                    json!({"id":call.id,"type":"function","function":{"name":call.name,"arguments":call.arguments}})
                }).collect());
            }
            value
        }
    })).collect();
    body(&request.model, &messages, &request.tools, &request.settings)
}

pub(super) fn body<M: Serialize>(
    model: &str,
    messages: &[M],
    tools: &[ToolSpec],
    settings: &Settings,
) -> Result<Vec<u8>> {
    #[derive(Serialize)]
    struct Function<'a> {
        r#type: &'static str,
        function: &'a ToolSpec,
    }
    #[derive(Serialize)]
    struct ThinkingSwitch {
        r#type: &'static str,
    }
    #[derive(Serialize)]
    struct Body<'a, M> {
        model: &'a str,
        messages: &'a [M],
        stream: bool,
        stream_options: Value,
        #[serde(skip_serializing_if = "Vec::is_empty")]
        tools: Vec<Function<'a>>,
        #[serde(skip_serializing_if = "Option::is_none")]
        max_tokens: Option<u32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        max_completion_tokens: Option<u32>,
        #[serde(skip_serializing_if = "Option::is_none")]
        temperature: Option<f64>,
        #[serde(skip_serializing_if = "Option::is_none")]
        reasoning_effort: Option<&'static str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        thinking: Option<ThinkingSwitch>,
    }
    if !identifier(model) || messages.is_empty() {
        return Err(Invalid);
    }
    use crate::rules::{self, ModelFamily, ReasoningMode};
    let family = ModelFamily::resolve(model);
    let mode = rules::reasoning_mode(settings);
    let (reasoning_effort, thinking) = match mode {
        ReasoningMode::Inherit => (None, None),
        ReasoningMode::Off => match family {
            ModelFamily::Kimi => (Some("off"), None),
            ModelFamily::DeepSeek => (None, Some(ThinkingSwitch { r#type: "disabled" })),
            _ => (Some("none"), None),
        },
        ReasoningMode::On(level) => {
            let supported = if family == ModelFamily::Claude {
                rules::claude_efforts(model)
            } else {
                rules::openai_compatible_efforts(family)
            };
            let eff = rules::effort(level, supported);
            match family {
                ModelFamily::DeepSeek => (Some(eff), Some(ThinkingSwitch { r#type: "enabled" })),
                _ => (Some(eff), None),
            }
        }
    };
    let temperature = if rules::omit_temperature_openai_chat(family, mode, settings.reasoning) {
        None
    } else {
        settings.temperature.map(Temperature::as_f64)
    };
    let (max_tokens, max_completion_tokens) = if rules::uses_max_completion_tokens(family) {
        (None, settings.max_output)
    } else {
        (settings.max_output, None)
    };
    json::bytes(
        &Body {
            model,
            messages,
            stream: true,
            stream_options: json!({"include_usage": true}),
            tools: tools
                .iter()
                .map(|function| Function {
                    r#type: "function",
                    function,
                })
                .collect(),
            max_tokens,
            max_completion_tokens,
            temperature,
            reasoning_effort,
            thinking,
        },
        WIRE,
    )
}
