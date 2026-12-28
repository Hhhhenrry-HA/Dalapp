//! In-memory Chat Completions service for the probe only. The model has no access to
//! fixture answers, the directory, credentials or the Home. Its only input is the wire request.
use crate::openai::{self, Message};
use dalapp_kernel::{Error, Model, ModelInput, ModelReply, Result};
use serde::Deserialize;
use serde_json::json;
use std::{
    io::{BufReader, Cursor},
    sync::atomic::{AtomicUsize, Ordering},
};

#[derive(Default)]
pub struct Service {
    calls: AtomicUsize,
}

impl Service {
    pub fn count(&self) -> usize {
        self.calls.load(Ordering::SeqCst)
    }
}

#[derive(Deserialize)]
struct Request {
    stream: bool,
    messages: Vec<Message>,
}

fn render(bytes: &[u8]) -> Option<String> {
    let Request {
        stream,
        mut messages,
    } = serde_json::from_slice(bytes).ok()?;
    let question = messages.pop()?;
    if !stream || question.role != "user" {
        return None;
    }
    let attachment = messages.pop()?;
    if attachment.role != "user" {
        return None;
    }
    // This deterministic service consumes only the actual source and conversation.
    // A revision must reference both an existing assistant response and that exact copy.
    if attachment.content.starts_with("# ") {
        let previous = messages
            .iter()
            .rev()
            .find(|m| m.role == "assistant" && m.content == attachment.content)?;
        let (header, body) = previous.content.split_once('\n')?;
        let (first, rest) = body.split_once('\n')?;
        let (short, _) = first.split_once('，')?;
        return Some(format!("{header}\n{short}。\n{rest}"));
    }
    let (a, b) = messages
        .iter()
        .find(|m| m.role == "user" && m.content.contains(" / "))?
        .content
        .split_once('：')?
        .1
        .split_once(" / ")?;
    let (first, second) = attachment.content.split_once('\n')?;
    Some(format!("# {a}\n{first}\n\n# {b}\n{second}\n"))
}

fn response(document: &str) -> Vec<u8> {
    let mut output = Vec::new();
    for line in document.split_inclusive('\n') {
        let part = json!({"choices":[{"index":0,"delta":{"content":line},"finish_reason":null}]});
        output.extend_from_slice(format!("data: {part}\n\n").as_bytes());
    }
    output.extend_from_slice(b"data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n");
    output
}

impl Model for Service {
    fn generate(
        &self,
        operation: &str,
        input: ModelInput,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ModelReply> {
        let mut messages: Vec<Message> = input
            .history
            .into_iter()
            .map(|(reply, content)| Message {
                role: if reply { "assistant" } else { "user" }.into(),
                content,
            })
            .collect();
        messages.push(Message {
            role: "user".into(),
            content: input.previous.unwrap_or(input.source),
        });
        messages.push(Message {
            role: "user".into(),
            content: input.question,
        });
        let request = openai::request("local-fixture", &messages).map_err(|_| Error::Invalid)?;
        self.calls.fetch_add(1, Ordering::SeqCst);
        let output = render(&request).ok_or(Error::Unconfirmed)?;
        let stream = BufReader::with_capacity(257, Cursor::new(response(&output)));
        let document =
            openai::read_reply(stream, |_| !cancelled()).map_err(|_| Error::Unconfirmed)?;
        Ok(ModelReply {
            document,
            receipt: format!("local:{operation}"),
        })
    }
}
