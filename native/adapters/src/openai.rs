//! Wire adapters only. The host supplies one stream per operation and owns its lifetime.
//! Neither protocol chooses a model, retries a dispatch, executes a call or stores a draft.
mod completions;
mod encode;
pub(crate) mod json;
pub(crate) mod sse;

use dalapp_kernel::{
    Error,
    chat::{ChatModel, Delta, Request, Turn},
};
use std::io::BufRead;

pub(crate) const WIRE: usize = 8 << 20;
const EVENT: usize = 256 << 10;
pub(crate) const REPLY: usize = 1 << 20;
pub(crate) const MAX_CALLS: usize = 128;
const MAX_NAME: usize = 64;

#[derive(Debug)]
pub(crate) enum ProtocolError {
    Invalid,
    Limit,
    Cancelled,
    Eof,
    Incomplete,
    Format,
}
use ProtocolError::*;
pub(crate) type Result<T> = std::result::Result<T, ProtocolError>;

impl From<ProtocolError> for Error {
    fn from(error: ProtocolError) -> Self {
        match error {
            Cancelled | Eof | Incomplete => Error::Unconfirmed,
            Limit | Invalid => Error::Invalid,
            Format => Error::Format,
        }
    }
}

pub(crate) fn charge(remaining: &mut usize, bytes: usize) -> Result<()> {
    *remaining = remaining.checked_sub(bytes).ok_or(Limit)?;
    Ok(())
}

pub(crate) fn identifier(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 256
        && !value.contains(|c: char| c.is_control() || c.is_whitespace())
}

pub(crate) fn name(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= MAX_NAME
        && value
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
}

pub(crate) fn valid_image(mime: &str, data: &str) -> bool {
    if !matches!(
        mime,
        "image/png" | "image/jpeg" | "image/webp" | "image/gif"
    ) || data.is_empty()
        || data.len() > WIRE
        || data.len() % 4 != 0
    {
        return false;
    }
    let body = data.trim_end_matches('=');
    if !body
        .bytes()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'+' | b'/'))
    {
        return false;
    }
    match data.len() - body.len() {
        0 => true,
        1 => body.ends_with(|c| "AEIMQUYcgkosw048".contains(c)),
        2 => body.ends_with(|c| "AQgw".contains(c)),
        _ => false,
    }
}

pub(crate) fn dispatch<F, R>(send: &F, operation: &str, body: &[u8]) -> dalapp_kernel::Result<R>
where
    F: Fn(&str, &[u8]) -> dalapp_kernel::Result<R>,
{
    if !identifier(operation) || body.len() > WIRE {
        return Err(Error::Invalid);
    }
    // Only the host can explicitly attest that the failed send had no billable effect.
    // No transport error can certify a malformed model batch.
    send(operation, body).map_err(|err| match err {
        Error::Invalid | Error::Retryable => err,
        _ => Error::Unconfirmed,
    })
}

mod reply;
mod responses;
mod service;
use reply::Reply;
use serde_json::Value;
pub use service::{Usage, model_ids};

trait Protocol {
    fn encode(request: &Request, replay: &[Option<Value>]) -> dalapp_kernel::Result<Vec<u8>>;
    fn decode(
        input: impl BufRead,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Reply>;
}

/// `send` receives the operation separately from the JSON body. Return `Invalid` for
/// confirmed rejection, `Retryable` only for a confirmed no-effect failure, and
/// `Unconfirmed` for an unknown dispatch. Never retry here.
pub struct Adapter<F, P, U> {
    send: F,
    usage: Option<U>,
    protocol: std::marker::PhantomData<P>,
}

pub type ChatCompletions<F, U = fn(&str, Usage)> = Adapter<F, completions::Chat, U>;
pub type Responses<F, U = fn(&str, Usage)> = Adapter<F, responses::Responses, U>;

impl<F, P, R> Adapter<F, P, fn(&str, Usage)>
where
    F: Fn(&str, &[u8]) -> dalapp_kernel::Result<R>,
    R: BufRead,
{
    pub fn new(send: F) -> Self {
        Self {
            send,
            usage: None,
            protocol: std::marker::PhantomData,
        }
    }

    /// Report measured counts, if any, only for a confirmed turn.
    pub fn with_usage<U: Fn(&str, Usage)>(self, observe: U) -> Adapter<F, P, U> {
        Adapter {
            send: self.send,
            usage: Some(observe),
            protocol: self.protocol,
        }
    }
}

impl<F, P: Protocol, R, U: Fn(&str, Usage)> ChatModel for Adapter<F, P, U>
where
    F: Fn(&str, &[u8]) -> dalapp_kernel::Result<R>,
    R: BufRead,
{
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<Turn> {
        self.run(operation, request, &[], progress)
            .map(|(turn, _, _)| turn)
    }

    fn generate_step(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<(Turn, Option<Value>)> {
        if replay.len() != request.messages.len() {
            return Err(Error::Stale);
        }
        self.run(operation, request, replay, progress)
            .map(|(turn, native, _)| (turn, native))
    }

    fn generate_reported(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<(Turn, Option<Value>, Option<Usage>)> {
        if replay.len() != request.messages.len() {
            return Err(Error::Stale);
        }
        self.run(operation, request, replay, progress)
    }
}

impl<F, P, U> Adapter<F, P, U> {
    fn run<R>(
        &self,
        operation: &str,
        request: &Request,
        replay: &[Option<Value>],
        progress: &mut dyn FnMut(Delta) -> bool,
    ) -> dalapp_kernel::Result<(Turn, Option<Value>, Option<Usage>)>
    where
        F: Fn(&str, &[u8]) -> dalapp_kernel::Result<R>,
        R: BufRead,
        P: Protocol,
        U: Fn(&str, Usage),
    {
        let body = P::encode(request, replay)?;
        let input = dispatch(&self.send, operation, &body)?;
        let reply = P::decode(input, request, progress)?;
        let receipt = reply.id.ok_or(Error::Unconfirmed)?;
        let usage = reply.usage.filter(|u| *u != Usage::default());
        if let (Some(observe), Some(usage)) = (&self.usage, usage) {
            observe(operation, usage);
        }
        Ok((
            Turn {
                text: reply.text,
                reasoning: reply.reasoning,
                calls: reply.calls,
                receipt,
            },
            reply.native,
            usage,
        ))
    }
}

// The local P1 service uses a smaller projection and has no remote receipt.
#[cfg(feature = "document-probe")]
mod document {
    use super::*;
    #[derive(Debug, Clone, serde::Serialize, serde::Deserialize, PartialEq, Eq)]
    pub struct Message {
        pub role: String,
        pub content: String,
    }

    pub fn request(model: &str, messages: &[Message]) -> dalapp_kernel::Result<Vec<u8>> {
        if messages
            .iter()
            .any(|m| !matches!(m.role.as_str(), "user" | "assistant"))
        {
            return Err(Error::Invalid);
        }
        Ok(encode::body(
            model,
            messages,
            &[],
            &dalapp_kernel::chat::Settings::default(),
        )?)
    }

    pub fn read_reply(
        input: impl BufRead,
        mut on_delta: impl FnMut(&str) -> bool,
    ) -> dalapp_kernel::Result<String> {
        Ok(super::read_text(input, &mut on_delta)?)
    }
}
#[cfg(feature = "document-probe")]
pub use document::{Message, read_reply, request};

#[cfg(any(test, feature = "document-probe"))]
fn read_text(input: impl BufRead, mut on_delta: impl FnMut(&str) -> bool) -> Result<String> {
    let reply = completions::read(input, None, &mut |part| match part {
        Delta::Text(text) => on_delta(&text),
        Delta::Reasoning(_) => false,
    })?;
    Ok(reply.text)
}

#[cfg(test)]
mod tests {
    use super::{read_text as read_reply, *};
    use std::io::BufReader;
    const PART: &str =
        ": ping\r\n\r\ndata: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"雪\"}}]}\r\n\r\n";
    const STOP: &str =
        "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";
    const DONE: &str = "data: [DONE]\n\n";
    #[test]
    fn byte_splits_comments_usage_and_cancellation() {
        let s = format!("{PART}{STOP}data: {{\"choices\":[],\"usage\":{{}}}}\n\n{DONE}");
        let mut seen = String::new();
        let text = read_reply(BufReader::with_capacity(1, s.as_bytes()), |part| {
            seen.push_str(part);
            true
        })
        .unwrap();
        assert_eq!(text, "雪");
        assert_eq!(text, seen);
        assert!(matches!(
            read_reply(s.as_bytes(), |_| false),
            Err(Cancelled)
        ));
    }
    #[test]
    fn missing_end_partial_or_non_text_replies_are_not_success() {
        for s in [
            format!("{PART}{STOP}"),
            format!("{PART}{DONE}"),
            format!("{STOP}{DONE}"),
            format!("{PART}{STOP}{PART}{DONE}"),
            format!("{PART}{}{DONE}", STOP.replace("stop", "length")),
            format!("{PART}{}{DONE}", STOP.replace("{}", r#"{"tool_calls":[]}"#)),
            format!(
                "{PART}{}{DONE}",
                STOP.replace("{}", r#"{"reasoning_content":"r"}"#)
            ),
            format!(
                "{PART}{}{DONE}",
                STOP.replace("{}", r#"{"function_call":{}}"#)
            ),
            format!("{PART}{}{DONE}", STOP.replace("{}", r#"{"refusal":"no"}"#)),
            format!("{PART}event: error\n\n{STOP}{DONE}"),
            format!("{PART}data: {{\"error\":{{}}}}\n\n{STOP}{DONE}"),
            format!("{PART}data: x\n\n{STOP}{DONE}"),
        ] {
            assert!(read_reply(s.as_bytes(), |_| true).is_err());
        }
        let huge = vec![b'x'; EVENT + 1];
        assert!(matches!(read_reply(huge.as_slice(), |_| true), Err(Limit)));
    }
}
