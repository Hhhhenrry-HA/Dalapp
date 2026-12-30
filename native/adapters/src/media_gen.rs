//! Bounded media generation codecs (OpenAI-compatible images & audio, and
//! raw verified binary media responses). Never retries on unconfirmed transport
//! errors, and validates decoded output bytes through `formats::inspect`.
use crate::{formats, openai::json::event, search::WireReply};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Kind, MAX_FILE_BYTES, Outcome},
};
use serde_json::{Value, json};

const MAX_SPEC_BYTES: usize = 32 << 10;
const MAX_JSON_BODY: usize = MAX_FILE_BYTES * 2;

/// Single-shot media generator over an injected transport closure.
pub struct MediaGen<F> {
    kind: Kind,
    model: String,
    transport: F,
}

impl<F: Fn(&[u8]) -> Result<WireReply>> MediaGen<F> {
    pub fn new(kind: Kind, model: String, transport: F) -> Result<Self> {
        if !matches!(kind, Kind::Image | Kind::Audio | Kind::Video)
            || model.trim().is_empty()
            || model.len() > 256
            || model.chars().any(char::is_control)
        {
            return Err(Error::Invalid);
        }
        Ok(Self {
            kind,
            model,
            transport,
        })
    }

    pub fn invoke(&self, spec: &Value, control: &Control<'_>) -> Result<Outcome> {
        let Some(obj) = spec.as_object() else {
            return Ok(Outcome::NotSent);
        };
        let body = match self.kind {
            Kind::Image => {
                let Some(prompt) = obj
                    .get("prompt")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                else {
                    return Ok(Outcome::NotSent);
                };
                let mut payload = serde_json::Map::new();
                payload.insert("model".into(), json!(self.model));
                payload.insert("prompt".into(), json!(prompt));
                payload.insert("n".into(), json!(1));
                payload.insert("response_format".into(), json!("b64_json"));
                if let Some(size) = obj.get("size").and_then(Value::as_str) {
                    payload.insert("size".into(), json!(size));
                }
                Value::Object(payload)
            }
            Kind::Audio => {
                let Some(input) = obj
                    .get("input")
                    .or_else(|| obj.get("text"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                else {
                    return Ok(Outcome::NotSent);
                };
                let voice = obj
                    .get("voice")
                    .and_then(Value::as_str)
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or("alloy");
                let format = obj
                    .get("response_format")
                    .or_else(|| obj.get("format"))
                    .and_then(Value::as_str)
                    .filter(|s| matches!(*s, "wav" | "mp3" | "ogg" | "flac"))
                    .unwrap_or("wav");
                json!({
                    "model": self.model,
                    "input": input,
                    "voice": voice,
                    "response_format": format,
                })
            }
            Kind::Video => {
                let Some(prompt) = obj
                    .get("prompt")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                else {
                    return Ok(Outcome::NotSent);
                };
                let mut payload = obj.clone();
                payload.insert("model".into(), json!(self.model));
                payload.insert("prompt".into(), json!(prompt));
                Value::Object(payload)
            }
            _ => return Ok(Outcome::NotSent),
        };
        let wire = serde_json::to_vec(&body).map_err(|_| Error::Invalid)?;
        if wire.len() > MAX_SPEC_BYTES || control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        let WireReply {
            status,
            receipt,
            body,
        } = (self.transport)(&wire)?;
        if !(200..300).contains(&status) {
            return Ok(Outcome::Failed { receipt });
        }
        let decoded = match self.kind {
            Kind::Image => {
                if body.len() <= MAX_FILE_BYTES && formats::inspect("image", &body).is_ok() {
                    body
                } else if body.len() <= MAX_JSON_BODY {
                    let Some(b64) = std::str::from_utf8(&body)
                        .ok()
                        .and_then(|s| event(s).ok())
                        .and_then(|v| {
                            v.get("data")?
                                .as_array()?
                                .first()?
                                .get("b64_json")?
                                .as_str()
                                .map(str::to_owned)
                        })
                    else {
                        return Ok(Outcome::Failed { receipt });
                    };
                    let Ok(raw) = decode_base64(&b64, MAX_FILE_BYTES) else {
                        return Ok(Outcome::Failed { receipt });
                    };
                    raw
                } else {
                    return Ok(Outcome::Failed { receipt });
                }
            }
            Kind::Audio | Kind::Video => {
                if body.len() > MAX_FILE_BYTES {
                    return Ok(Outcome::Failed { receipt });
                }
                body
            }
            _ => return Ok(Outcome::Failed { receipt }),
        };
        let kind_name = match self.kind {
            Kind::Image => "image",
            Kind::Audio => "audio",
            Kind::Video => "video",
            _ => return Ok(Outcome::Failed { receipt }),
        };
        if decoded.is_empty()
            || decoded.len() > MAX_FILE_BYTES
            || formats::inspect(kind_name, &decoded).is_err()
        {
            return Ok(Outcome::Failed { receipt });
        }
        Ok(Outcome::Bytes {
            receipt,
            bytes: decoded,
        })
    }
}

pub(crate) fn decode_base64(input: &str, max_bytes: usize) -> Result<Vec<u8>> {
    let mut clean = Vec::with_capacity(input.len());
    for b in input.bytes() {
        if !b.is_ascii_whitespace() {
            clean.push(b);
        }
    }
    if clean.is_empty() || !clean.len().is_multiple_of(4) {
        return Err(Error::Content);
    }
    let out_cap = (clean.len() / 4) * 3;
    if out_cap > max_bytes + 2 {
        return Err(Error::Budget);
    }
    let mut out = Vec::with_capacity(out_cap);
    for (idx, chunk) in clean.as_chunks::<4>().0.iter().enumerate() {
        let last = (idx + 1) * 4 == clean.len();
        let val = |c: u8| -> Result<u8> {
            match c {
                b'A'..=b'Z' => Ok(c - b'A'),
                b'a'..=b'z' => Ok(c - b'a' + 26),
                b'0'..=b'9' => Ok(c - b'0' + 52),
                b'+' => Ok(62),
                b'/' => Ok(63),
                _ => Err(Error::Content),
            }
        };
        let a = val(chunk[0])?;
        let b = val(chunk[1])?;
        out.push((a << 2) | (b >> 4));
        if chunk[2] == b'=' {
            if !last || chunk[3] != b'=' {
                return Err(Error::Content);
            }
            break;
        }
        let c = val(chunk[2])?;
        out.push((b << 4) | (c >> 2));
        if chunk[3] == b'=' {
            if !last {
                return Err(Error::Content);
            }
            break;
        }
        let d = val(chunk[3])?;
        out.push((c << 6) | d);
        if out.len() > max_bytes {
            return Err(Error::Budget);
        }
    }
    if out.len() > max_bytes {
        return Err(Error::Budget);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn base64_decoder_roundtrips_and_rejects_malformed() {
        assert_eq!(decode_base64("SGVsbG8=", 64).unwrap(), b"Hello");
        assert_eq!(decode_base64("YWJjZA==", 64).unwrap(), b"abcd");
        assert!(decode_base64("!!!=", 64).is_err());
        assert!(decode_base64("SGVsbG8=", 2).is_err());
    }
}
