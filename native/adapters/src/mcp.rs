//! A transport-neutral MCP JSON-RPC client for the resource host's approved registry.
//! No endpoint, credentials, process, or authorization comes from a JSON-RPC argument.
use crate::openai::{identifier, json};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Item, Kind, McpTool, Outcome, Request},
};
use serde::Serialize;
use serde_json::{Value, json};
use std::{collections::HashSet, io::Read};

const VERSION: &str = "2025-06-18";
pub fn negotiated(hello: &Value) -> Result<&'static str> {
    ["2025-03-26", VERSION, "2025-11-25"]
        .into_iter()
        .find(|version| hello["protocolVersion"].as_str() == Some(*version))
        .ok_or(Error::Invalid)
}
const MESSAGE_BYTES: usize = 256 * 1024;
const CATALOG_BYTES: usize = 2 * 1024 * 1024;
const PAGE_LIMIT: usize = 64;
const TOOL_LIMIT: usize = 512;
const CURSOR_BYTES: usize = 1024;
const TOOL_NAME_BYTES: usize = 128;

/// Transport evidence for one JSON-RPC message. A returned error does not prove that
/// a request was never sent. `Accepted` acknowledges a notification, not a tool call.
pub enum Exchange<R> {
    NotSent,
    Accepted,
    Reply(R),
}

/// `open` resolves an already authorized `Item.body` to a fresh, transport-owned
/// session. The returned stateful closure handles one JSON message at a time and
/// is responsible for its deadlines, framing and cancellation while waiting.
/// The adapter doesn't retry a call or retain a session beyond the operation.
pub struct Mcp<F> {
    open: F,
    stdio: bool,
}

impl<F, T, R> Mcp<F>
where
    F: Fn(&str) -> Result<T>,
    T: FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<R>>,
    R: Read,
{
    pub fn new(open: F) -> Self {
        Self { open, stdio: false }
    }

    pub fn stdio(open: F) -> Self {
        Self { open, stdio: true }
    }

    pub fn discover(&self, service: &Item, cancelled: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
        if service.kind != Kind::Mcp {
            return Err(Error::Denied);
        }
        live(cancelled)?;
        let mut session = (self.open)(&service.body)?;
        let mut remaining = CATALOG_BYTES;
        initialize(&mut session, cancelled, &mut remaining, self.stdio)?;
        Self::catalog(&mut session, cancelled, &mut remaining)
    }

    fn catalog(
        session: &mut T,
        cancelled: &dyn Fn() -> bool,
        remaining: &mut usize,
    ) -> Result<Vec<McpTool>> {
        let mut tools = Vec::new();
        let mut names = HashSet::new();
        let mut cursors = HashSet::new();
        let mut cursor = None;
        for page in 0..PAGE_LIMIT {
            let id: Value = (page + 2).into();
            let params = cursor
                .as_ref()
                .map_or_else(|| json!({}), |cursor| json!({"cursor":cursor}));
            let response = exchange(session, &id, "tools/list", &params, cancelled, remaining)?;
            for row in response["tools"].as_array().ok_or(Error::Invalid)? {
                if tools.len() == TOOL_LIMIT {
                    return Err(Error::Budget);
                }
                let name = row["name"]
                    .as_str()
                    .filter(|name| tool_name(name))
                    .ok_or(Error::Invalid)?;
                if !names.insert(name.to_owned()) {
                    return Err(Error::Invalid);
                }
                let description = match row.get("description") {
                    Some(value) => value.as_str().ok_or(Error::Invalid)?,
                    None => "",
                };
                let schema = &row["inputSchema"];
                if schema["type"] != "object" {
                    return Err(Error::Invalid);
                }
                tools.push(McpTool {
                    name: name.to_owned(),
                    description: description.to_owned(),
                    input_schema: schema.clone(),
                });
            }
            live(cancelled)?;
            match response.get("nextCursor") {
                None => return Ok(tools),
                Some(value) => {
                    let next = value
                        .as_str()
                        .filter(|s| !s.is_empty() && s.len() <= CURSOR_BYTES)
                        .ok_or(Error::Invalid)?;
                    if !cursors.insert(next.to_owned()) {
                        return Err(Error::Invalid);
                    }
                    cursor = Some(next.to_owned());
                }
            }
        }
        Err(Error::Budget)
    }

    pub fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        self.invoke_checked(operation, service, request, control, None)
    }

    /// A newly spawned stdio process must advertise the approved definition
    /// on the very connection about to receive tools/call.
    pub fn invoke_checked(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
        expected: Option<&McpTool>,
    ) -> Result<Outcome> {
        let Request::Mcp { remote, arguments } = request else {
            return Ok(Outcome::NotSent);
        };
        if service.kind != Kind::Mcp
            || !identifier(operation)
            || !tool_name(remote)
            || !arguments.is_object()
            || json::check(arguments).is_err()
            || control.cancelled()
        {
            return Ok(Outcome::NotSent);
        }
        let id = Value::String(operation.to_owned());
        let params = Call {
            name: remote,
            arguments,
        };
        let Ok(body) = encode(Some(&id), "tools/call", Some(&params)) else {
            return Ok(Outcome::NotSent);
        };
        // Failure to negotiate this session cannot have dispatched the requested effect.
        let cancelled = || control.cancelled();
        let Ok(mut session) = (self.open)(&service.body) else {
            return Ok(Outcome::NotSent);
        };
        let mut handshake_budget = MESSAGE_BYTES;
        if initialize(&mut session, &cancelled, &mut handshake_budget, self.stdio).is_err()
            || cancelled()
        {
            return Ok(Outcome::NotSent);
        }
        if let Some(tool) = expected {
            let mut budget = CATALOG_BYTES;
            if !Self::catalog(&mut session, &cancelled, &mut budget).is_ok_and(|tools| {
                tools.iter().any(|t| {
                    t.name == remote
                        && t.name == tool.name
                        && t.description == tool.description
                        && t.input_schema == tool.input_schema
                })
            }) || cancelled()
            {
                return Ok(Outcome::NotSent);
            }
        }
        let mut remaining = MESSAGE_BYTES;
        let response = match session(&body, &cancelled).map_err(|_| Error::Unconfirmed)? {
            Exchange::NotSent => return Ok(Outcome::NotSent),
            Exchange::Accepted => return Err(Error::Unconfirmed),
            Exchange::Reply(reader) => {
                decode(reader, &id, &mut remaining).map_err(|_| Error::Unconfirmed)?
            }
        };
        // A matching, valid terminal response certifies this ID; a locally derived
        // receipt is never created for an ack-only, missing or mismatched response.
        let receipt = format!("mcp:{operation}");
        match response {
            Rpc::Rejected(detail) => Ok(Outcome::ToolError { receipt, detail }),
            Rpc::Result(result) => {
                let detail = result["content"]
                    .as_array()
                    .into_iter()
                    .flatten()
                    .filter_map(|b| b["text"].as_str())
                    .collect::<Vec<_>>()
                    .join("\n");
                match tool_result(result).map_err(|_| Error::Unconfirmed)? {
                    Some(value) => Ok(Outcome::Data { receipt, value }),
                    None => Ok(Outcome::ToolError {
                        receipt,
                        detail: json!({"message":detail.chars().take(4096).collect::<String>()}),
                    }),
                }
            }
        }
    }
}

#[derive(Serialize)]
struct Call<'a> {
    name: &'a str,
    arguments: &'a Value,
}

#[derive(Serialize)]
struct Message<'a, P> {
    jsonrpc: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    id: Option<&'a Value>,
    method: &'static str,
    #[serde(skip_serializing_if = "Option::is_none")]
    params: Option<&'a P>,
}

fn encode<P: Serialize>(
    id: Option<&Value>,
    method: &'static str,
    params: Option<&P>,
) -> Result<Vec<u8>> {
    Ok(json::bytes(
        &Message {
            jsonrpc: "2.0",
            id,
            method,
            params,
        },
        MESSAGE_BYTES,
    )?)
}

fn initialize<R: Read>(
    session: &mut impl FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<R>>,
    cancelled: &dyn Fn() -> bool,
    remaining: &mut usize,
    stdio: bool,
) -> Result<()> {
    let hello = exchange(
        session,
        &json!(1),
        "initialize",
        &json!({
            "protocolVersion":VERSION, "capabilities":{}, "clientInfo":{"name":"Dalapp","version":env!("CARGO_PKG_VERSION")}
        }),
        cancelled,
        remaining,
    )?;
    // The original device transport also supports the pre-HTTP stdio revision.
    if !stdio || hello["protocolVersion"] != "2024-11-05" {
        negotiated(&hello)?;
    }
    if hello
        .get("capabilities")
        .is_some_and(|c| !c["tools"].is_object())
        || hello.get("serverInfo").is_some_and(|info| {
            ["name", "version"]
                .iter()
                .any(|k| info[*k].as_str().is_none_or(str::is_empty))
        })
    {
        return Err(Error::Invalid);
    }
    live(cancelled)?;
    let body = encode::<Value>(None, "notifications/initialized", None)?;
    if !matches!(session(&body, cancelled)?, Exchange::Accepted) {
        return Err(Error::Invalid);
    }
    live(cancelled)
}

fn exchange<R: Read>(
    session: &mut impl FnMut(&[u8], &dyn Fn() -> bool) -> Result<Exchange<R>>,
    id: &Value,
    method: &'static str,
    params: &Value,
    cancelled: &dyn Fn() -> bool,
    remaining: &mut usize,
) -> Result<Value> {
    live(cancelled)?;
    let body = encode(Some(id), method, Some(params))?;
    match session(&body, cancelled)? {
        Exchange::Reply(reader) => match decode(reader, id, remaining)? {
            Rpc::Result(value) => Ok(value),
            Rpc::Rejected(_) => Err(Error::Denied),
        },
        Exchange::NotSent => Err(Error::Denied),
        Exchange::Accepted => Err(Error::Unconfirmed),
    }
}

enum Rpc {
    Result(Value),
    Rejected(Value),
}

fn decode(reader: impl Read, expected: &Value, remaining: &mut usize) -> Result<Rpc> {
    let mut bytes = Vec::new();
    let limit = (*remaining).min(MESSAGE_BYTES);
    reader
        .take((limit + 1) as u64)
        .read_to_end(&mut bytes)
        .map_err(|_| Error::Unconfirmed)?;
    if bytes.len() > limit {
        return Err(Error::Budget);
    }
    *remaining -= bytes.len();
    let mut root = json::event(std::str::from_utf8(&bytes).map_err(|_| Error::Invalid)?)?;
    json::fields(&root, &["jsonrpc", "id", "error", "result"])?;
    if root["jsonrpc"] != "2.0" || root.get("id") != Some(expected) {
        return Err(Error::Invalid);
    }
    match (root.get("error"), root.get("result")) {
        (Some(error), None) => {
            json::fields(error, &["code", "message", "data"])?;
            if error["code"].as_i64().is_none() || !error["message"].is_string() {
                return Err(Error::Invalid);
            }
            Ok(Rpc::Rejected(
                json!({"code":error["code"],"message":error["message"].as_str().unwrap_or_default().chars().take(4096).collect::<String>()}),
            ))
        }
        (None, Some(value)) if value.is_object() => Ok(Rpc::Result(root["result"].take())),
        _ => Err(Error::Invalid),
    }
}

fn tool_result(mut result: Value) -> Result<Option<Value>> {
    let is_error = match result.get("isError") {
        Some(value) => value.as_bool().ok_or(Error::Invalid)?,
        None => false,
    };
    let content = result["content"].as_array_mut().ok_or(Error::Invalid)?;
    for block in content {
        let valid = match block["type"].as_str() {
            Some("text") => block["text"].is_string(),
            Some("image" | "audio") => block["data"].is_string() && block["mimeType"].is_string(),
            Some("resource_link") => block["uri"].is_string() && block["name"].is_string(),
            Some("resource") => {
                let r = &block["resource"];
                r["uri"].is_string() && (r["text"].is_string() ^ r["blob"].is_string())
            }
            _ => false,
        };
        if !valid {
            return Err(Error::Invalid);
        }
        // Protocol metadata is not a tool result for the model.
        block.as_object_mut().ok_or(Error::Invalid)?.remove("_meta");
        if let Some(resource) = block.get_mut("resource").and_then(Value::as_object_mut) {
            resource.remove("_meta");
        }
    }
    if is_error {
        return Ok(None);
    }
    let mut value = json!({"content":result["content"].take()});
    if let Some(structured) = result
        .as_object_mut()
        .ok_or(Error::Invalid)?
        .remove("structuredContent")
    {
        if !structured.is_object() {
            return Err(Error::Invalid);
        }
        value["structuredContent"] = structured;
    }
    Ok(Some(value))
}

fn live(cancelled: &dyn Fn() -> bool) -> Result<()> {
    if cancelled() {
        Err(Error::Stale)
    } else {
        Ok(())
    }
}

fn tool_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= TOOL_NAME_BYTES
        && name
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"_.-".contains(&c))
}
