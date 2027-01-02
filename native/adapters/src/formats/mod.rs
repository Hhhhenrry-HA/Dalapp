//! Offline byte adapters. No paths, model calls, persistence or delivery decisions.
//! Office inspection/append accepts only packages emitted by this adapter. Media
//! is checked in its original encoding, never generated or transcoded here.
#![forbid(unsafe_code)]

mod media;
mod mp4;
mod office;
mod office_text;
mod package;
mod pdf_text;
mod slides;

use dalapp_kernel::{Error, Result};
use office::Office;
pub use office_text::{
    DocumentPreviewBox, DocumentPreviewCell, DocumentPreviewPage, DocumentPreviewShape,
};
use serde::Serialize;
use serde_json::{Value, json};

const MAX_DOCUMENT_TEXT: usize = 4 << 20;

/// The kernel supplies only verified, flat entries, manifest first. Stream
/// them to the platform's private output instead of building another Vec.
pub fn write_readable<W: std::io::Write + std::io::Seek>(
    output: W,
    archive: dalapp_kernel::portable::ReadableArchive,
) -> Result<W> {
    use std::io::Write;
    let mut writer = zip::ZipWriter::new(output);
    let options = zip::write::SimpleFileOptions::default()
        .compression_method(zip::CompressionMethod::Deflated);
    let error = |e| match e {
        zip::result::ZipError::Io(error) => Error::Io(error),
        _ => Error::Storage,
    };
    for (name, bytes) in archive.into_entries()? {
        writer.start_file(name, options).map_err(error)?;
        writer.write_all(&bytes)?;
    }
    writer.finish().map_err(error)
}

/// Untrusted external documents are text sources only. They can never serve
/// as a template for the canonical Office writer below.
pub fn document_text(bytes: &[u8]) -> Result<String> {
    if bytes.starts_with(b"%PDF-") {
        pdf_text::extract(bytes)
    } else if bytes.starts_with(b"PK\x03\x04") {
        office_text::extract(bytes)
    } else {
        Err(Error::Format)
    }
}

/// Android's read-only, local view. Nothing from this projection is included
/// in the text passed to a model.
#[derive(Serialize)]
pub struct DocumentPreview {
    pub text: String,
    pub pages: Vec<DocumentPreviewPage>,
}

pub fn document_preview(bytes: &[u8]) -> Result<DocumentPreview> {
    let mut pages = Vec::new();
    let text = if bytes.starts_with(b"PK\x03\x04") {
        office_text::read(bytes, Some(&mut pages))?
    } else {
        document_text(bytes)?
    };
    Ok(DocumentPreview { text, pages })
}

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
    } else if kind == "image"
        && bytes.len() > dalapp_kernel::resources::MAX_FILE_BYTES
        && bytes.len() <= dalapp_kernel::resources::MAX_INPUT_BYTES
    {
        media::image(bytes).ok_or(Error::Content)?
    } else {
        media::inspect(kind, bytes)?
    };
    report["kind"] = kind.into();
    report["bytes"] = bytes.len().into();
    Ok(report)
}
