//! Count only fields belonging to the selected wire protocol. Missing is not zero.
use super::{Invalid, Result, WIRE, identifier, json};
use dalapp_kernel::Error;
pub use dalapp_kernel::chat::Usage;
use serde_json::Value;
use std::{collections::BTreeSet, io::Read};

fn count(value: &Value) -> Option<u32> {
    let n = value.as_u64()?;
    (n <= i32::MAX as u64).then_some(n as u32)
}

pub(super) fn chat_usage(report: &Value, model: &str) -> Usage {
    let standard = count(&report["prompt_tokens_details"]["cached_tokens"]);
    let hit = count(&report["prompt_cache_hit_tokens"]);
    let deepseek = model
        .rsplit('/')
        .next()
        .is_some_and(|m| m.to_ascii_lowercase().starts_with("deepseek"));
    let cached = if deepseek {
        [hit, standard]
    } else {
        [standard, hit]
    };
    read_usage(
        &report["prompt_tokens"],
        &report["completion_tokens"],
        cached,
        &report["completion_tokens_details"]["reasoning_tokens"],
    )
}

pub(super) fn responses_usage(report: &Value) -> Usage {
    read_usage(
        &report["input_tokens"],
        &report["output_tokens"],
        [
            count(&report["input_tokens_details"]["cached_tokens"]),
            None,
        ],
        &report["output_tokens_details"]["reasoning_tokens"],
    )
}

fn read_usage(input: &Value, output: &Value, cached: [Option<u32>; 2], reasoning: &Value) -> Usage {
    let input = count(input);
    let output = count(output);
    let cached = cached
        .into_iter()
        .flatten()
        .find(|n| input.is_some_and(|i| i > 0 && *n <= i));
    let reasoning = count(reasoning).filter(|n| output.is_none_or(|o| *n <= o));
    Usage {
        input,
        output,
        cached,
        reasoning,
    }
}

/// Collect a bounded, deduplicated catalog from the host's page reader. It receives
/// `after_id` (Anthropic) or `pageToken` (Google) as an opaque value, never a URL.
pub fn model_ids<R: Read>(
    mut page: impl FnMut(Option<&str>) -> dalapp_kernel::Result<R>,
) -> dalapp_kernel::Result<Vec<String>> {
    let mut cursors = BTreeSet::new();
    let mut ids = BTreeSet::new();
    let mut token: Option<String> = None;
    let mut remaining = WIRE;
    let mut google = None;
    for _ in 0..128 {
        let mut buf = Vec::new();
        page(token.as_deref())?
            .take((remaining + 1) as u64)
            .read_to_end(&mut buf)
            .map_err(|_| Error::Unconfirmed)?;
        remaining = remaining.checked_sub(buf.len()).ok_or(Error::Invalid)?;
        let root = json::event(std::str::from_utf8(&buf).map_err(|_| Error::Invalid)?)?;
        let is_google = root.get("models").is_some();
        if !root["error"].is_null()
            || google
                .replace(is_google)
                .is_some_and(|old| old != is_google)
            || is_google == root.get("data").is_some()
        {
            return Err(Error::Invalid);
        }
        let list = root[if is_google { "models" } else { "data" }]
            .as_array()
            .ok_or(Error::Invalid)?;
        for item in list {
            let id = match json::optional(&item["id"])? {
                Some(id) => id,
                None if is_google => {
                    let name = item["name"].as_str().ok_or(Error::Invalid)?;
                    name.strip_prefix("models/").unwrap_or(name)
                }
                _ => return Err(Error::Invalid),
            };
            if !identifier(id) {
                return Err(Error::Invalid);
            }
            ids.insert(id.to_owned());
            if ids.len() > 1024 {
                return Err(Error::Invalid);
            }
        }
        let Some(cursor) = next_cursor(&root, list, is_google)? else {
            if ids.is_empty() {
                return Err(Error::Invalid);
            }
            return Ok(ids.into_iter().collect());
        };
        if cursor.len() > 4096
            || cursor.trim().is_empty()
            || cursor.contains(char::is_control)
            || !cursors.insert(cursor.to_owned())
        {
            return Err(Error::Invalid);
        }
        token = Some(cursor.to_owned());
    }
    Err(Error::Invalid)
}

fn next_cursor<'a>(root: &'a Value, list: &'a [Value], google: bool) -> Result<Option<&'a str>> {
    if google {
        if !root["has_more"].is_null() {
            return Err(Invalid);
        }
        return json::optional(&root["nextPageToken"]);
    }
    if !root["nextPageToken"].is_null() {
        return Err(Invalid);
    }
    match root["has_more"] {
        Value::Null | Value::Bool(false) => Ok(None),
        Value::Bool(true) => {
            let last = list.last().ok_or(Invalid)?;
            let cursor = json::optional(&root["last_id"])?
                .or_else(|| last["id"].as_str())
                .ok_or(Invalid)?;
            if !identifier(cursor) {
                return Err(Invalid);
            }
            Ok(Some(cursor))
        }
        _ => Err(Invalid),
    }
}
