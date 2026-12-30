//! Offline ResourceHost adapters. The embedding host owns registration, authorization,
//! and selection of the immutable corpus or injected transport for each resource.
use crate::openai::json::event;
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Outcome},
};
use serde_json::{Value, json};
use std::collections::HashSet;

const MAX_DOCUMENTS: usize = 128;
const MAX_CORPUS_BYTES: usize = 2 << 20;
const MAX_DOCUMENT_BYTES: usize = 128 << 10;
const MAX_SOURCE_BYTES: usize = 512;
const MAX_QUERY_BYTES: usize = 512;
const SNIPPET_CHARS: usize = 256;
const MAX_QUERY_CHARS: usize = SNIPPET_CHARS / 2;
use dalapp_kernel::resources::MAX_WEB_RESULTS as MAX_RESULTS;
const MAX_WEB_BYTES: usize = 256 << 10;
const MAX_URL_BYTES: usize = 2048;
const WEB_SNIPPET_CHARS: usize = 800;
const WEB_TITLE_CHARS: usize = 256;

pub struct Document {
    /// Stable, unique locator within this host corpus; not a path opened by this adapter.
    pub source: String,
    pub text: String,
}

pub struct Corpus(Vec<(Document, String)>);

impl Corpus {
    pub fn new(documents: Vec<Document>) -> Result<Self> {
        if documents.len() > MAX_DOCUMENTS {
            return Err(Error::Budget);
        }
        let mut left = MAX_CORPUS_BYTES;
        let mut sources = HashSet::new();
        for doc in &documents {
            if doc.text.len() > MAX_DOCUMENT_BYTES || doc.source.len() > MAX_SOURCE_BYTES {
                return Err(Error::Budget);
            }
            left = left
                .checked_sub(doc.text.len() + doc.source.len())
                .ok_or(Error::Budget)?;
            if doc.source.trim().is_empty() || doc.source.contains(char::is_control) {
                return Err(Error::Invalid);
            }
            if !sources.insert(doc.source.as_str()) {
                return Err(Error::Conflict);
            }
        }
        Ok(Self(
            documents
                .into_iter()
                .map(|doc| {
                    let folded = fold(&doc.text);
                    (doc, folded)
                })
                .collect(),
        ))
    }

    /// Literal phrase (with Unicode lowercase matching), first occurrence per document,
    /// in corpus order. All offsets are UTF-8 byte offsets into the original text.
    pub fn invoke(&self, query: &str, receipt: String, control: &Control<'_>) -> Outcome {
        let Some(query) = clean_query(query) else {
            return Outcome::NotSent;
        };
        let query = fold(query);
        if query.chars().count() > MAX_QUERY_CHARS || control.cancelled() {
            return Outcome::NotSent;
        }
        let results: Vec<_> = self.0.iter().filter_map(|(doc, folded)| {
            let start = folded.find(&query)?;
            let (start, end) = original_span(&doc.text, start, start + query.len());
            let snippet_start = doc.text[..start].char_indices().rev().take(SNIPPET_CHARS / 4)
                .last().map_or(start, |(i, _)| i);
            let snippet_end = doc.text[snippet_start..].char_indices().nth(SNIPPET_CHARS)
                .map_or(doc.text.len(), |(i, _)| snippet_start + i);
            Some(json!({"source":doc.source,"snippet":&doc.text[snippet_start..snippet_end],
                "snippet_start":snippet_start,"snippet_end":snippet_end,"match_start":start,"match_end":end}))
        }).take(MAX_RESULTS).collect();
        Outcome::Data {
            receipt,
            value: json!({"results":results}),
        }
    }
}

fn fold(value: &str) -> String {
    value.chars().flat_map(char::to_lowercase).collect()
}

// A single original scalar can expand during lowercase conversion (e.g. İ).
// Keep source offsets in the original string, including the whole source scalar.
fn original_span(text: &str, start: usize, end: usize) -> (usize, usize) {
    let mut folded_end = 0;
    let mut original_start = None;
    for (i, ch) in text.char_indices() {
        folded_end += ch.to_lowercase().map(char::len_utf8).sum::<usize>();
        if start < folded_end {
            let at = *original_start.get_or_insert(i);
            if end <= folded_end {
                return (at, i + ch.len_utf8());
            }
        }
    }
    unreachable!("match span came from folded source text")
}

fn clean_query(query: &str) -> Option<&str> {
    let trimmed = query.trim();
    (!trimmed.is_empty()
        && query.len() <= MAX_QUERY_BYTES
        && trimmed.chars().count() <= MAX_QUERY_CHARS
        && !trimmed.contains(char::is_control))
    .then_some(trimmed)
}

/// A completed injected exchange. The receipt comes from the host transport, not
/// the provider body. Transport errors mean the outcome cannot be confirmed.
pub struct WireReply {
    pub status: u16,
    pub receipt: String,
    pub body: Vec<u8>,
}

/// Tavily /search JSON request and response bodies only. No endpoint, credential,
/// network client or retry is present here; the closure is called at most once.
pub struct Tavily<F> {
    max_results: usize,
    transport: F,
}

impl<F: Fn(&[u8]) -> Result<WireReply>> Tavily<F> {
    pub fn new(max_results: usize, transport: F) -> Result<Self> {
        if !(1..=MAX_RESULTS).contains(&max_results) {
            return Err(Error::Invalid);
        }
        Ok(Self {
            max_results,
            transport,
        })
    }

    pub fn invoke(&self, query: &str, control: &Control<'_>) -> Result<Outcome> {
        self.search(query, control, false)
    }

    pub fn search(&self, query: &str, control: &Control<'_>, exa: bool) -> Result<Outcome> {
        let Some(query) = clean_query(query) else {
            return Ok(Outcome::NotSent);
        };
        let body = if exa {
            json!({"query":query,"numResults":self.max_results,"contents":{"highlights":{"maxCharacters":WEB_SNIPPET_CHARS}}})
        } else {
            json!({"query":query,"max_results":self.max_results,"search_depth":"basic","chunks_per_source":1})
        };
        let request = serde_json::to_vec(&body).map_err(|_| Error::Invalid)?;
        if control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        let WireReply {
            status,
            receipt,
            body,
        } = (self.transport)(&request)?;
        let results = ((200..300).contains(&status) && body.len() <= MAX_WEB_BYTES)
            .then(|| std::str::from_utf8(&body).ok().and_then(|s| event(s).ok()))
            .flatten()
            .and_then(|v| project_results(&v, self.max_results, exa));
        // A confirmed exchange with an unusable body is a failure, not an empty
        // success. The kernel validates the receipt and rechecks access at release.
        Ok(match results {
            Some(results) => Outcome::Data {
                receipt,
                value: json!({"query":query,"results":results}),
            },
            None => Outcome::Failed { receipt },
        })
    }
}

fn project_results(value: &Value, limit: usize, exa: bool) -> Option<Vec<Value>> {
    Some(
        value
            .get("results")?
            .as_array()?
            .iter()
            .filter_map(|item| {
                let url = item.get("url")?.as_str()?.trim();
                if !source_url(url) {
                    return None;
                }
                let title = item
                    .get("title")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty());
                let title = title.map_or_else(
                    || url.to_owned(),
                    |s| s.chars().take(WEB_TITLE_CHARS).collect(),
                );
                let highlights;
                let excerpt = if exa {
                    highlights = item["highlights"]
                        .as_array()
                        .into_iter()
                        .flatten()
                        .filter_map(Value::as_str)
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .collect::<Vec<_>>()
                        .join("\n");
                    highlights.as_str()
                } else {
                    item["content"].as_str().unwrap_or_default()
                };
                let snippet: String = excerpt.trim().chars().take(WEB_SNIPPET_CHARS).collect();
                Some(json!({"title":title,"url":url,"snippet":snippet}))
            })
            .take(limit)
            .collect(),
    )
}

// A source is returned as a locator only, never resolved or fetched.
fn source_url(url: &str) -> bool {
    url.len() <= MAX_URL_BYTES
        && !url.contains(|c: char| c.is_control() || c.is_whitespace() || c == '\\')
        && url
            .strip_prefix("https://")
            .or_else(|| url.strip_prefix("http://"))
            .and_then(|tail| tail.split(['/', '?', '#']).next())
            .is_some_and(|authority| !authority.is_empty() && !authority.contains('@'))
}

const MAX_FETCH_CHARS: usize = 16_000;

/// Public-URL sanity check before calling a host HTTP transport. Rejects
/// credentials, loopback, link-local, and RFC 1918 literal addresses.
pub fn fetchable_url(url: &str) -> bool {
    if !source_url(url) {
        return false;
    }
    let Some(authority) = url
        .strip_prefix("https://")
        .or_else(|| url.strip_prefix("http://"))
        .and_then(|tail| tail.split(['/', '?', '#']).next())
    else {
        return false;
    };
    let host = if let Some(bracketed) = authority.strip_prefix('[') {
        let Some((inner, _)) = bracketed.split_once(']') else {
            return false;
        };
        inner
    } else {
        authority.split(':').next().unwrap_or("")
    };
    let lower = host.to_ascii_lowercase();
    if lower.is_empty()
        || lower == "localhost"
        || lower.ends_with(".localhost")
        || lower.ends_with(".local")
        || lower.ends_with(".internal")
        || lower == "::1"
        || lower == "0:0:0:0:0:0:0:1"
        || lower.starts_with("fe80:")
        || lower.starts_with("fc")
        || lower.starts_with("fd")
    {
        return false;
    }
    if let Ok(ip) = lower.parse::<std::net::Ipv4Addr>() {
        let [a, b, _, _] = ip.octets();
        if a == 0
            || a == 10
            || a == 127
            || (a == 169 && b == 254)
            || (a == 172 && (16..=31).contains(&b))
            || (a == 192 && b == 168)
            || (a == 100 && (64..=127).contains(&b))
        {
            return false;
        }
    }
    true
}

/// Bounded HTTP GET page fetcher. Transport executes at most once; HTML is
/// reduced to plain bounded text without executing scripts or following data URLs.
pub struct WebFetch<F>(F);

impl<F: Fn(&str) -> Result<WireReply>> WebFetch<F> {
    pub fn new(transport: F) -> Self {
        Self(transport)
    }

    pub fn invoke(&self, url: &str, control: &Control<'_>) -> Result<Outcome> {
        let url = url.trim();
        if !fetchable_url(url) || control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        let WireReply {
            status,
            receipt,
            body,
        } = (self.0)(url)?;
        if !(200..300).contains(&status) || body.len() > MAX_WEB_BYTES {
            return Ok(Outcome::Failed { receipt });
        }
        let Ok(raw) = std::str::from_utf8(&body) else {
            return Ok(Outcome::Failed { receipt });
        };
        let cleaned = extract_text(raw);
        let mut text = String::new();
        let mut truncated = false;
        for (i, ch) in cleaned.chars().enumerate() {
            if i == MAX_FETCH_CHARS {
                truncated = true;
                break;
            }
            text.push(ch);
        }
        Ok(Outcome::Data {
            receipt,
            value: json!({
                "url": url,
                "status": status,
                "text": text,
                "truncated": truncated,
            }),
        })
    }
}

pub fn extract_text(raw: &str) -> String {
    let trimmed = raw.trim();
    if !trimmed.contains('<') {
        return collapse_ws(trimmed);
    }
    let lower = trimmed.to_ascii_lowercase();
    let mut out = String::with_capacity(trimmed.len().min(MAX_FETCH_CHARS * 2));
    let mut i = 0;
    let bytes = trimmed.as_bytes();
    while i < bytes.len() {
        if bytes[i] == b'<' {
            let rest_lower = &lower[i..];
            if rest_lower.starts_with("<script") {
                if let Some(end) = rest_lower.find("</script>") {
                    i += end + "</script>".len();
                    continue;
                }
                break;
            }
            if rest_lower.starts_with("<style") {
                if let Some(end) = rest_lower.find("</style>") {
                    i += end + "</style>".len();
                    continue;
                }
                break;
            }
            if let Some(close) = trimmed[i..].find('>') {
                out.push(' ');
                i += close + 1;
                continue;
            }
            break;
        }
        let ch = trimmed[i..].chars().next().unwrap();
        out.push(ch);
        i += ch.len_utf8();
    }
    collapse_ws(&out)
}

fn collapse_ws(input: &str) -> String {
    let mut out = String::with_capacity(input.len().min(MAX_FETCH_CHARS * 2));
    let mut prev_space = true;
    for ch in input.chars() {
        if ch.is_whitespace() {
            if !prev_space {
                out.push(' ');
                prev_space = true;
            }
        } else if !ch.is_control() {
            out.push(ch);
            prev_space = false;
        }
    }
    out.trim_end().to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn web_fetch_rejects_private_addresses_and_extracts_bounded_text() {
        assert!(!fetchable_url("http://127.0.0.1/secret"));
        assert!(!fetchable_url("http://localhost:8080/"));
        assert!(!fetchable_url("http://169.254.169.254/latest/meta-data/"));
        assert!(!fetchable_url("https://user:pass@example.com/"));
        assert!(fetchable_url("https://example.com/docs?q=1"));
        let html = "<html><head><style>body{color:red}</style><script>alert(1)</script></head><body><h1>Hello</h1><p>World</p></body></html>";
        assert_eq!(extract_text(html), "Hello World");
    }
}
