//! Completed provider outputs, in order. An invalid sibling does not erase
//! a valid image; previews and unfinished streams are never publishable.
use super::{Engine, Profile, novel};
use crate::{media_gen::decode_base64, openai::sse::Events, search::WireReply};
use dalapp_kernel::resources::{MAX_FILE_BYTES, MAX_REPLY_FILES, Outcome};
use serde_json::Value;
use std::io::{BufRead, Read};

#[derive(Default)]
struct Batch {
    images: Vec<Vec<u8>>,
    unavailable: usize,
}

impl Batch {
    fn add(&mut self, data: &Value, valid: &impl Fn(&[u8]) -> bool) {
        if self.images.len() < MAX_REPLY_FILES
            && let Some(bytes) = data
                .as_str()
                .and_then(|s| decode_base64(s, MAX_FILE_BYTES).ok())
            && valid(&bytes)
        {
            self.images.push(bytes);
        } else {
            self.unavailable += 1;
        }
    }

    fn finish(mut self, receipt: String) -> Outcome {
        match (self.images.len(), self.unavailable) {
            (0, _) => Outcome::Failed { receipt },
            (1, 0) => Outcome::Bytes {
                receipt,
                bytes: self.images.remove(0),
            },
            _ => Outcome::Images {
                receipt,
                images: self.images,
                unavailable: self.unavailable,
            },
        }
    }

    fn item(&mut self, item: &Value, valid: &impl Fn(&[u8]) -> bool) {
        if item["type"] == "image_generation_call" {
            if completed(item) {
                self.add(&item["result"], valid);
            } else {
                self.unavailable += 1;
            }
        }
    }
}

fn completed(doc: &Value) -> bool {
    doc.is_object() && doc["error"].is_null() && doc.get("status").is_none_or(|s| s == "completed")
}

fn finish_response(
    response: &Value,
    mut pending: Batch,
    valid: &impl Fn(&[u8]) -> bool,
) -> Option<Batch> {
    if !completed(response) {
        return None;
    }
    if let Some(output) = response.get("output") {
        // Terminal output replaces the streamed list, even if it is empty.
        pending = Batch::default();
        for item in output.as_array()? {
            pending.item(item, valid);
        }
    }
    Some(pending)
}

fn responses(mut input: impl BufRead, valid: &impl Fn(&[u8]) -> bool) -> Option<Batch> {
    let mut pending = Batch::default();
    let limit = Profile::RESPONSE_LIMIT;
    let mut remaining = limit;
    loop {
        let buf = input.fill_buf().ok()?;
        if buf.is_empty() {
            return None;
        }
        let spaces = buf.iter().take_while(|c| c.is_ascii_whitespace()).count();
        if spaces == 0 {
            break;
        }
        remaining = remaining.checked_sub(spaces)?;
        input.consume(spaces);
    }
    if input.fill_buf().ok()?.first() == Some(&b'{') {
        let mut bytes = vec![];
        input
            .take(remaining as u64 + 1)
            .read_to_end(&mut bytes)
            .ok()?;
        if bytes.len() > remaining {
            return None;
        }
        let doc: Value = serde_json::from_slice(&bytes).ok()?;
        return finish_response(doc.get("response").unwrap_or(&doc), pending, valid);
    }
    let mut stream = Events::bounded(input, remaining, remaining);
    loop {
        let event = stream.next().ok()?;
        let doc: Value = serde_json::from_str(&event.data).ok()?;
        let failed = |name: Option<&str>| {
            matches!(
                name,
                Some("error" | "response.failed" | "response.incomplete" | "response.cancelled")
            )
        };
        let kind = doc["type"].as_str().or(event.name.as_deref());
        if failed(kind)
            || failed(event.name.as_deref())
            || [&doc, &doc["response"]].iter().any(|v| {
                !v["error"].is_null()
                    || matches!(
                        v["status"].as_str(),
                        Some("failed" | "incomplete" | "cancelled")
                    )
            })
        {
            return Some(Batch::default());
        }
        match kind {
            Some("response.output_item.done") => pending.item(&doc["item"], valid),
            Some("response.completed") => return finish_response(&doc["response"], pending, valid),
            _ => {}
        }
    }
}

impl Profile {
    // A streamed item can be repeated in full in the terminal event.
    pub const RESPONSE_LIMIT: usize = MAX_FILE_BYTES * 4;

    pub fn decode_responses(
        input: impl BufRead,
        receipt: String,
        valid: impl Fn(&[u8]) -> bool,
    ) -> Option<Outcome> {
        responses(input, &valid).map(|batch| batch.finish(receipt))
    }

    pub fn decode(
        &self,
        download: impl Fn(&str) -> Option<Vec<u8>>,
        valid: impl Fn(&[u8]) -> bool,
        reply: WireReply,
    ) -> Outcome {
        let WireReply {
            status,
            receipt,
            body,
        } = reply;
        if !(200..300).contains(&status) {
            return Outcome::Failed { receipt };
        }
        if body.len() <= MAX_FILE_BYTES && valid(&body) {
            return Outcome::Bytes {
                receipt,
                bytes: body,
            };
        }
        let mut batch = Batch::default();
        match self.engine {
            Engine::Responses => {
                return Self::decode_responses(body.as_slice(), receipt.clone(), valid)
                    .unwrap_or(Outcome::Failed { receipt });
            }
            Engine::Novelai => {
                let bytes = if self.stream() {
                    novel::stream(&body)
                } else {
                    novel::archive(&body)
                };
                if let Some(image) = bytes.filter(|b| b.len() <= MAX_FILE_BYTES && valid(b)) {
                    batch.images.push(image);
                }
            }
            Engine::Comfly => {}
            Engine::Gemini | Engine::Images => {
                let Ok(doc) = serde_json::from_slice::<Value>(&body) else {
                    return Outcome::Failed { receipt };
                };
                if !doc["error"].is_null() {
                    return Outcome::Failed { receipt };
                }
                if self.engine == Engine::Images {
                    let mut downloads = 0;
                    for item in doc["data"].as_array().into_iter().flatten() {
                        if !item["error"].is_null() || batch.images.len() >= MAX_REPLY_FILES {
                            batch.unavailable += 1;
                        } else if item["b64_json"]
                            .as_str()
                            .is_some_and(|s| !s.trim().is_empty())
                        {
                            batch.add(&item["b64_json"], &valid);
                        } else if let Some(url) = item["url"].as_str()
                            && downloads < MAX_REPLY_FILES
                        {
                            downloads += 1;
                            match download(url) {
                                Some(bytes) if bytes.len() <= MAX_FILE_BYTES && valid(&bytes) => {
                                    batch.images.push(bytes)
                                }
                                _ => batch.unavailable += 1,
                            }
                        } else {
                            batch.unavailable += 1;
                        }
                    }
                } else {
                    if doc["promptFeedback"]["blockReason"]
                        .as_str()
                        .is_some_and(|s| !s.trim().is_empty() && s != "BLOCK_REASON_UNSPECIFIED")
                    {
                        return Outcome::Failed { receipt };
                    }
                    for candidate in doc["candidates"].as_array().into_iter().flatten() {
                        if candidate.get("finishReason").is_some_and(|s| {
                            !matches!(s.as_str(), Some("STOP" | "FINISH_REASON_UNSPECIFIED"))
                        }) {
                            continue;
                        }
                        for part in candidate["content"]["parts"]
                            .as_array()
                            .into_iter()
                            .flatten()
                        {
                            if part.get("thought").is_some_and(|v| v != false) {
                                continue;
                            }
                            if let Some(inline) =
                                part.get("inlineData").or_else(|| part.get("inline_data"))
                            {
                                batch.add(&inline["data"], &valid);
                            }
                        }
                    }
                }
            }
        }
        batch.finish(receipt)
    }
}
