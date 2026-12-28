//! Offline byte adapters. No paths, model calls, persistence or delivery decisions.
//! Office inspection/append accepts only packages emitted by this adapter. Media
//! is checked in its original encoding, never generated or transcoded here.
#![forbid(unsafe_code)]

mod media;
mod mp4;
mod office;
mod package;
mod slides;

use dalapp_kernel::{Error, Result};
use office::Office;
use serde_json::{Value, json};

/// `docx`: paragraphs of text; `xlsx`: rows of scalar cells; `pptx`: slides
/// with title and body. Supplying a source appends to that same format. Media
/// (`image`, `audio`, `video`) requires an empty object and exact source bytes.
pub fn render(kind: &str, spec: &Value, source: Option<&[u8]>) -> Result<Vec<u8>> {
    if let Some(format) = Office::parse(kind) {
        return format.render(spec, source);
    }
    if !spec.as_object().is_some_and(|o| o.is_empty()) {
        return Err(Error::Invalid);
    }
    let bytes = source.ok_or(Error::Invalid)?;
    media::inspect(kind, bytes)?;
    Ok(bytes.to_vec())
}

/// Read actual office contents or media properties. Returns no paths and never
/// infers validity from the supplied kind, file name or claimed MIME type.
pub fn inspect(kind: &str, bytes: &[u8]) -> Result<Value> {
    let mut report = if let Some(format) = Office::parse(kind) {
        let items = format.inspect(bytes)?;
        json!({"mime":format.mime(), "extension":kind, (format.field()):items})
    } else {
        media::inspect(kind, bytes)?
    };
    report["kind"] = kind.into();
    report["bytes"] = bytes.len().into();
    Ok(report)
}
