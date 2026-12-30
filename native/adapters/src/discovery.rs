//! Paginated model-list response parsing for OpenAI, Anthropic, Google, and
//! Vertex endpoints. The adapter owns no network client or credential; the host
//! executes each page request and hands back the response body.
use dalapp_kernel::{Error, Result};
use serde_json::Value;
use std::collections::{BTreeSet, HashSet};

const MAX_BODY: usize = 4 << 20;
const MAX_PAGES: usize = 64;
const MAX_MODELS: usize = 16_384;

/// `/v1`, `/v1beta`, `/v2alpha1`... as a path segment.
pub fn is_version_segment(segment: &str) -> bool {
    let segment = segment.to_ascii_lowercase();
    let Some(rest) = segment.strip_prefix('v') else {
        return false;
    };
    let digits = rest.bytes().take_while(u8::is_ascii_digit).count();
    if digits == 0 {
        return false;
    }
    let tail = &rest[digits..];
    let suffix = tail
        .strip_prefix("alpha")
        .or_else(|| tail.strip_prefix("beta"))
        .unwrap_or(tail);
    tail.is_empty() || (suffix.len() < tail.len() && suffix.bytes().all(|b| b.is_ascii_digit()))
}

/// Query parameter name used to fetch the next page of models.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CursorParam {
    /// Anthropic `/v1/models?after_id=...`
    AfterId,
    /// Google `/v1beta/models?pageToken=...`
    PageToken,
}

impl CursorParam {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::AfterId => "after_id",
            Self::PageToken => "pageToken",
        }
    }
}

/// One decoded page of model identifiers and its optional continuation cursor.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ModelPage {
    pub ids: Vec<String>,
    pub next: Option<(CursorParam, String)>,
}

/// Parse one JSON page returned by OpenAI, Anthropic, Google, or Vertex model
/// discovery endpoints.
pub fn parse_page(body: &[u8]) -> Result<ModelPage> {
    if body.len() > MAX_BODY {
        return Err(Error::Budget);
    }
    let root: Value = serde_json::from_slice(body).map_err(|_| Error::Format)?;
    let obj = root.as_object().ok_or(Error::Format)?;
    let mut ids = Vec::new();
    let data = obj.get("data").and_then(Value::as_array);
    if let Some(items) = data {
        for item in items {
            if ids.len() >= MAX_MODELS {
                return Err(Error::Budget);
            }
            if let Some(id) = item
                .as_object()
                .and_then(|o| o.get("id"))
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty() && !s.chars().any(char::is_control))
            {
                ids.push(id.to_owned());
            }
        }
    }
    if let Some(items) = obj.get("models").and_then(Value::as_array) {
        for item in items {
            if ids.len() >= MAX_MODELS {
                return Err(Error::Budget);
            }
            let Some(entry) = item.as_object() else {
                continue;
            };
            let raw = entry
                .get("id")
                .and_then(Value::as_str)
                .or_else(|| {
                    entry
                        .get("name")
                        .and_then(Value::as_str)
                        .map(|n| n.strip_prefix("models/").unwrap_or(n))
                })
                .map(str::trim)
                .filter(|s| !s.is_empty() && !s.chars().any(char::is_control));
            if let Some(id) = raw {
                ids.push(id.to_owned());
            }
        }
    }
    let next = if let Some(token) = obj
        .get("nextPageToken")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty() && !s.chars().any(char::is_control))
    {
        Some((CursorParam::PageToken, token.to_owned()))
    } else if obj.get("has_more").and_then(Value::as_bool) == Some(true) {
        let cursor = obj
            .get("last_id")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.chars().any(char::is_control))
            .or_else(|| {
                data.and_then(|items| items.last())
                    .and_then(Value::as_object)
                    .and_then(|o| o.get("id"))
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty() && !s.chars().any(char::is_control))
            });
        cursor.map(|c| (CursorParam::AfterId, c.to_owned()))
    } else {
        None
    };
    Ok(ModelPage { ids, next })
}

/// Follow pagination cursors until exhausted, rejecting cursor loops, excess
/// pages, or an empty model catalog.
pub fn collect(
    mut fetch: impl FnMut(Option<(CursorParam, &str)>) -> Result<Vec<u8>>,
) -> Result<Vec<String>> {
    let mut models = BTreeSet::new();
    let mut seen_cursors = HashSet::new();
    let mut cursor: Option<(CursorParam, String)> = None;
    for _ in 0..MAX_PAGES {
        let body = fetch(cursor.as_ref().map(|(p, c)| (*p, c.as_str())))?;
        let page = parse_page(&body)?;
        for id in page.ids {
            if models.len() >= MAX_MODELS {
                return Err(Error::Budget);
            }
            models.insert(id);
        }
        match page.next {
            None => {
                if models.is_empty() {
                    return Err(Error::Missing);
                }
                return Ok(models.into_iter().collect());
            }
            Some((param, next)) => {
                if !seen_cursors.insert(next.clone()) {
                    return Err(Error::Format);
                }
                cursor = Some((param, next));
            }
        }
    }
    Err(Error::Budget)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn collects_paginated_anthropic_and_google_model_lists_and_rejects_loops() {
        let mut calls = Vec::new();
        let anthropic = collect(|cursor| {
            calls.push(cursor.map(|(p, c)| (p, c.to_owned())));
            match cursor {
                None => Ok(br#"{"data":[{"id":"claude-b"},{"id":"claude-a"}],"has_more":true,"last_id":"claude-a"}"#.to_vec()),
                Some((CursorParam::AfterId, "claude-a")) => {
                    Ok(br#"{"data":[{"id":"claude-c"}],"has_more":false}"#.to_vec())
                }
                other => panic!("unexpected cursor {other:?}"),
            }
        })
        .unwrap();
        assert_eq!(anthropic, vec!["claude-a", "claude-b", "claude-c"]);
        assert_eq!(calls.len(), 2);

        let google = collect(|cursor| match cursor {
            None => Ok(
                br#"{"models":[{"name":"models/gemini-2.5-pro"}],"nextPageToken":"p2"}"#.to_vec(),
            ),
            Some((CursorParam::PageToken, "p2")) => {
                Ok(br#"{"models":[{"name":"models/gemini-2.5-flash"}]}"#.to_vec())
            }
            other => panic!("unexpected cursor {other:?}"),
        })
        .unwrap();
        assert_eq!(google, vec!["gemini-2.5-flash", "gemini-2.5-pro"]);

        let loop_err =
            collect(|_| Ok(br#"{"data":[{"id":"m1"}],"has_more":true,"last_id":"same"}"#.to_vec()));
        assert!(matches!(loop_err, Err(Error::Format)));
        assert!(matches!(
            collect(|_| Ok(br#"{"data":[]}"#.to_vec())),
            Err(Error::Missing)
        ));
    }
}
