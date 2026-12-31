//! Keep the provider's explanation separate from dispatch/billing decisions.
//! Only a bounded error projection reaches the owner, never the wire envelope.
use super::{Connection, HttpBody};
use crate::stream::ResponseInfo;
use serde_json::Value;
use std::{
    collections::VecDeque,
    io::{self, BufReader, Read},
    sync::{Arc, atomic::Ordering},
};

const LIMIT: usize = 32 * 1024;

pub(super) fn observe(
    info: &Arc<ResponseInfo>,
    connection: &Arc<Connection>,
    code: u16,
    mut body: HttpBody,
) -> HttpBody {
    info.status.store(code, Ordering::Release);
    if !(200..300).contains(&code) {
        let mut bytes = Vec::new();
        // A short or unreadable error body does not change a known HTTP rejection.
        if body
            .by_ref()
            .take(LIMIT as u64)
            .read_to_end(&mut bytes)
            .is_ok()
        {
            record(info, connection, &bytes, false);
        }
        return body;
    }
    Box::new(BufReader::new(Stream {
        body,
        info: info.clone(),
        connection: connection.clone(),
        tail: VecDeque::new(),
    }))
}

// A gateway can return HTTP 200 and then a terminal SSE error. Observe the
// bytes already read by the adapter, never drain the stream on cancellation.
struct Stream {
    body: HttpBody,
    info: Arc<ResponseInfo>,
    connection: Arc<Connection>,
    tail: VecDeque<u8>,
}

impl Read for Stream {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let n = self.body.read(buf).inspect_err(|error| {
            let message = match error.kind() {
                io::ErrorKind::TimedOut => "等待模型继续回复超时，未收到完整结果。",
                io::ErrorKind::ConnectionAborted => "读取回复被中断，未收到完整结果。",
                _ => "读取回复时连接中断，未收到完整结果。",
            };
            *self.info.detail.lock().unwrap_or_else(|p| p.into_inner()) = Some(message.into());
        })?;
        let bytes = &buf[n.saturating_sub(LIMIT)..n];
        let excess = (self.tail.len() + bytes.len()).saturating_sub(LIMIT);
        self.tail.drain(..excess);
        self.tail.extend(bytes);
        Ok(n)
    }
}

impl Drop for Stream {
    fn drop(&mut self) {
        record(
            &self.info,
            &self.connection,
            self.tail.make_contiguous(),
            true,
        );
    }
}

fn record(info: &ResponseInfo, connection: &Connection, bytes: &[u8], stream: bool) {
    if let Some(message) = explanation(bytes, stream, &connection.credential) {
        *info.detail.lock().unwrap_or_else(|p| p.into_inner()) = Some(message);
    }
}

fn field(value: &Value) -> Option<String> {
    match value {
        Value::String(s) if !s.trim().is_empty() => Some(s.trim().to_owned()),
        Value::Number(n) => Some(n.to_string()),
        _ => None,
    }
}

// Some services end a 200 stream early with a structured stop reason but no
// error envelope. Project only known codes, never assistant text or tool data.
fn stopped(value: &Value) -> Option<&'static str> {
    [
        &value["choices"][0]["finish_reason"],
        &value["incomplete_details"]["reason"],
        &value["response"]["incomplete_details"]["reason"],
        &value["stop_reason"],
        &value["delta"]["stop_reason"],
        &value["candidates"][0]["finishReason"],
        &value["promptFeedback"]["blockReason"],
    ]
    .into_iter()
    .find_map(|field| match field.as_str()? {
        "length" | "max_tokens" | "max_output_tokens" | "MAX_TOKENS" => {
            Some("模型已达到本次回复的长度上限，答复中途结束。")
        }
        "model_context_window_exceeded" => Some("对话已超过模型的上下文上限，请先压缩上下文。"),
        "content_filter"
        | "refusal"
        | "SAFETY"
        | "BLOCKLIST"
        | "PROHIBITED_CONTENT"
        | "SPII"
        | "IMAGE_SAFETY"
        | "IMAGE_PROHIBITED_CONTENT" => Some("模型服务因内容限制停止了回复。"),
        _ => None,
    })
}

fn project(value: &Value, stream: bool) -> Option<String> {
    let error = [
        &value["error"],
        &value["response"]["error"],
        &value["choices"][0]["error"],
    ]
    .into_iter()
    .find(|e| !e.is_null());
    if stream && error.is_none() && value["type"] != "error" {
        return stopped(value).map(str::to_owned);
    }
    let cause = error.unwrap_or(value);
    let mut fields = vec![];
    for key in ["code", "type", "status", "param"] {
        if let Some(part) = field(&cause[key])
            && !fields.contains(&part)
        {
            fields.push(part);
        }
    }
    if let Some(message) = field(cause)
        .or_else(|| field(&cause["message"]))
        .or_else(|| field(&cause["detail"]))
        .or_else(|| field(&value["message"]))
    {
        fields.push(message);
    }
    (!fields.is_empty()).then(|| fields.join(" · "))
}

fn explanation(bytes: &[u8], stream: bool, credential: &str) -> Option<String> {
    let raw = String::from_utf8_lossy(bytes);
    let raw = raw.trim_start_matches('\u{feff}').trim();
    let mut message = if let Ok(value) = serde_json::from_str::<Value>(raw) {
        project(&value, stream)?
    } else if stream || raw.starts_with("event:") || raw.starts_with("data:") {
        raw.lines()
            .rev()
            .filter_map(|s| s.strip_prefix("data:"))
            .find_map(|line| project(&serde_json::from_str::<Value>(line).ok()?, true))?
    } else if raw.starts_with(['{', '[', '<']) {
        // Never display a truncated JSON request echo or an HTML proxy page.
        return None;
    } else {
        raw.to_owned()
    };
    if !credential.is_empty() {
        message = message.replace(credential, "[…]");
    }
    message.retain(|ch| !ch.is_control() || ch == '\n' || ch == '\t');
    if message.trim().is_empty() {
        return None;
    }
    if let Some((end, _)) = message.char_indices().nth(2048) {
        message.truncate(end);
        message.push('…');
    }
    Some(message)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn provider_explanation_excludes_credentials_and_unrelated_echoes() {
        let body=br#"{"error":{"message":"missing reasoning_content at messages[7] (test-key)","code":"bad_input","param":"tool_calls"},"request":{"content":"secret transcript"}}"#;
        let msg = explanation(body, false, "test-key").unwrap();
        for field in [
            "bad_input",
            "tool_calls",
            "reasoning_content",
            "messages[7]",
        ] {
            assert!(msg.contains(field));
        }
        assert!(!msg.contains("test-key") && !msg.contains("secret transcript"));
        let frame=b"data: {\"choices\":[]}\n\nevent: error\ndata: {\"error\":{\"message\":\"bad signature\"}}\n\n";
        assert_eq!(
            explanation(frame, true, "").as_deref(),
            Some("bad signature")
        );
        assert!(explanation(br#"{"message":"normal reply"}"#, true, "").is_none());
        for frame in [
            r#"data: {"choices":[{"finish_reason":"length","delta":{"content":"secret"}}]}"#,
            r#"{"response":{"incomplete_details":{"reason":"max_output_tokens"}}}"#,
            r#"data: {"delta":{"stop_reason":"max_tokens"}}"#,
            r#"{"candidates":[{"finishReason":"SAFETY"}]}"#,
        ] {
            let detail = explanation(frame.as_bytes(), true, "").unwrap();
            assert!(!detail.is_empty() && !detail.contains("secret"));
        }
        assert!(explanation(br#"{"choices":[{"finish_reason":"stop"}]}"#, true, "").is_none());
    }
}
