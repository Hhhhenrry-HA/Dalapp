//! A web reference belongs to this execution, not the chat or the database.
//! Only the excerpts actually returned to the model become tool results.
use super::{Control, Outcome, Resources, Review};
use crate::{Error, Result};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{collections::VecDeque, sync::Arc};

pub(super) const BATCH: usize = 5;
pub(super) const PAGE_CHARS: usize = 12_000;
const KEEP: usize = 12;
const SOURCE_CHARS: usize = 120_000;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Fetch {
    url: Option<String>,
    urls: Option<Vec<String>>,
    max_chars: Option<usize>,
    #[serde(default)]
    refresh: bool,
}

impl Fetch {
    pub(super) fn review_urls(self) -> Vec<String> {
        self.url
            .into_iter()
            .chain(self.urls.into_iter().flatten())
            .collect()
    }

    pub fn checked(mut self) -> Result<Self> {
        let raw = match (self.url.take(), self.urls.take()) {
            (Some(url), None) => vec![url],
            (None, Some(urls)) if (1..=BATCH).contains(&urls.len()) => urls,
            _ => return Err(Error::Invalid),
        };
        let mut unique = Vec::new();
        for input in raw {
            let url = input.trim();
            if url.len() > 8192
                || url.chars().any(char::is_control)
                || !url.split_once("://").is_some_and(|(s, h)| {
                    !h.is_empty()
                        && (s.eq_ignore_ascii_case("https") || s.eq_ignore_ascii_case("http"))
                })
            {
                return Err(Error::Invalid);
            }
            if !unique.iter().any(|prior| prior == url) {
                unique.push(url.to_owned());
            }
        }
        if !(unique.len()..=PAGE_CHARS).contains(&self.max_chars.unwrap_or(PAGE_CHARS)) {
            return Err(Error::Invalid);
        }
        self.urls = Some(unique);
        Ok(self)
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct More {
    reference: String,
    offset: usize,
    max_chars: Option<usize>,
}

struct Page {
    run: i64,
    url: String,
    reference: String,
    text: String,
    total: usize,
    truncated: bool,
}

impl Page {
    fn excerpt(&self, offset: usize, limit: usize) -> Result<Value> {
        if offset > self.total || !(1..=PAGE_CHARS).contains(&limit) {
            return Err(Error::Invalid);
        }
        let content: String = self.text.chars().skip(offset).take(limit).collect();
        let next = offset + content.chars().count();
        Ok(
            json!({"url":self.url,"reference":self.reference,"content":content,
            "offset":offset,"nextOffset":(next<self.total).then_some(next),
            "totalChars":self.total,"sourceTruncated":self.truncated}),
        )
    }
}

#[derive(Default)]
pub(super) struct Pages(VecDeque<Arc<Page>>);

impl Resources<'_> {
    pub(super) fn more(&self, run: i64, query: More) -> Result<Value> {
        let page = self
            .pages
            .lock()
            .map_err(|_| Error::Poisoned)?
            .0
            .iter()
            .find(|p| p.run == run && p.reference == query.reference)
            .cloned()
            .ok_or(Error::Missing)?;
        let result = page.excerpt(query.offset, query.max_chars.unwrap_or(PAGE_CHARS))?;
        Ok(json!({"ok":true,"results":[result]}))
    }

    pub(super) fn fetch(
        &self,
        view: &Review,
        query: &Fetch,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Some(reader) = self.host.public_reader() else {
            return Ok(Outcome::NotSent);
        };
        let urls = query.urls.as_ref().ok_or(Error::Invalid)?;
        let run = view.run;
        let receipt = view.operation.clone();
        let mut results = Vec::new();
        let mut failures = Vec::new();
        let mut remaining = query.max_chars.unwrap_or(PAGE_CHARS);
        for (index, url) in urls.iter().enumerate() {
            if control.cancelled() {
                return Ok(Outcome::Stopped { receipt });
            }
            let cached = if query.refresh {
                None
            } else {
                self.pages
                    .lock()
                    .map_err(|_| Error::Poisoned)?
                    .0
                    .iter()
                    .find(|p| p.run == run && &p.url == url)
                    .cloned()
            };
            let page = if let Some(page) = cached {
                page
            } else {
                let mut text = match reader.read_page(url, control) {
                    Ok(text) if !text.is_empty() => text,
                    _ if control.cancelled() => return Ok(Outcome::Stopped { receipt }),
                    _ => {
                        failures.push(json!({"url":url,"error":"unavailable"}));
                        continue;
                    }
                };
                let end = text.char_indices().nth(SOURCE_CHARS);
                if let Some((byte, _)) = end {
                    text.truncate(byte);
                }
                let page = Arc::new(Page {
                    run,
                    url: url.clone(),
                    reference: format!("{receipt}:{index}"),
                    total: text.chars().count(),
                    truncated: end.is_some(),
                    text,
                });
                let mut pages = self.pages.lock().map_err(|_| Error::Poisoned)?;
                pages.0.retain(|p| p.run != run || &p.url != url);
                pages.0.push_back(page.clone());
                if pages.0.len() > KEEP {
                    pages.0.pop_front();
                }
                page
            };
            let limit = remaining / (urls.len() - index);
            remaining -= page.total.min(limit);
            results.push(page.excerpt(0, limit)?);
        }
        Ok(Outcome::Data {
            receipt,
            value: json!({"ok":!results.is_empty(),"results":results,"failures":failures}),
        })
    }
}
