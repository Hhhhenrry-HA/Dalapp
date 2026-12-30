//! The attachment reader sees only the text layer of the submitted bytes.
use super::MAX_DOCUMENT_TEXT;
use dalapp_kernel::{Error, Result, resources::MAX_INPUT_BYTES};
use lopdf::{DecompressError, Document, LoadOptions, Object, ObjectId};

const MAX_PAGES: usize = 512;
const MAX_OBJECTS: usize = 100_000;
const MAX_STREAM: usize = 2 << 20;
const MAX_DECODED: usize = 32 << 20;

fn invalid(err: lopdf::Error) -> Error {
    match err {
        lopdf::Error::Decompress(DecompressError::MemoryLimitExceeded { .. }) => Error::Budget,
        _ => Error::Content,
    }
}

pub(super) fn extract(bytes: &[u8]) -> Result<String> {
    if bytes.len() > MAX_INPUT_BYTES {
        return Err(Error::Budget);
    }
    // Keep decoder failures inside the byte adapter, outside the resident's locks.
    std::panic::catch_unwind(|| read(bytes)).map_err(|_| Error::Content)?
}

fn read(bytes: &[u8]) -> Result<String> {
    let mut doc = Document::load_mem_with_options(
        bytes,
        LoadOptions {
            strict: true,
            max_decompressed_size: Some(MAX_STREAM),
            ..Default::default()
        },
    )
    .map_err(invalid)?;
    if doc.trailer.has(b"Encrypt") || doc.was_encrypted() {
        return Err(Error::Format);
    }
    if doc.objects.len() > MAX_OBJECTS {
        return Err(Error::Budget);
    }
    let tree = doc
        .catalog()
        .and_then(|root| root.get_deref(b"Pages", &doc))
        .and_then(Object::as_dict)
        .map_err(invalid)?;
    let count = tree
        .get_deref(b"Count", &doc)
        .and_then(Object::as_i64)
        .map_err(invalid)?;
    if count > MAX_PAGES as i64 {
        return Err(Error::Budget);
    }
    let mut pages = Vec::new();
    for id in doc.page_iter() {
        if pages.len() == MAX_PAGES {
            return Err(Error::Budget);
        }
        if !doc.get_dictionary(id).map_err(invalid)?.has_type(b"Page") {
            return Err(Error::Content);
        }
        pages.push(id);
    }
    if pages.len() as i64 != count {
        return Err(Error::Content);
    }
    let mut output = String::new();
    let mut remaining = MAX_DECODED;
    for (index, id) in pages.into_iter().enumerate() {
        prepare_page(&mut doc, id, &mut remaining)?;
        let text = doc
            .extract_text_with_limit(&[index as u32 + 1], MAX_STREAM)
            .map_err(invalid)?;
        let text = text.trim();
        if text.is_empty() {
            continue;
        }
        if text.contains('\0') {
            return Err(Error::Content);
        }
        let separator = if output.is_empty() { "" } else { "\n\n" };
        if output.len() + separator.len() + text.len() > MAX_DOCUMENT_TEXT {
            return Err(Error::Budget);
        }
        output.push_str(separator);
        output.push_str(text);
    }
    if output.is_empty() {
        return Err(Error::Content);
    }
    Ok(output)
}

// lopdf's page reader can silently substitute raw compressed bytes when a
// filter fails. Decode explicitly once, and charge reused streams per page.
fn prepare_page(doc: &mut Document, page: ObjectId, remaining: &mut usize) -> Result<()> {
    let mut space = MAX_STREAM.min(*remaining);
    for id in doc.get_page_contents(page) {
        let Some(Object::Stream(stream)) = doc.objects.get_mut(&id) else {
            return Err(Error::Content);
        };
        if stream.dict.has(b"F") {
            return Err(Error::Format);
        }
        if stream.dict.has(b"Filter") {
            let plain = stream
                .decompressed_content_with_limit(space)
                .map_err(invalid)?;
            stream.set_plain_content(plain);
        }
        let used = stream.content.len() + 1; // newline inserted between streams
        space = space.checked_sub(used).ok_or(Error::Budget)?;
        *remaining -= used;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use lopdf::{Stream, dictionary};

    fn sample(contents: &[&[u8]]) -> Vec<u8> {
        let mut doc = Document::with_version("1.5");
        let pages = doc.new_object_id();
        let font = doc.add_object(dictionary! {
            "Type" => "Font", "Subtype" => "Type1", "BaseFont" => "Helvetica", "Encoding" => "WinAnsiEncoding"
        });
        let mut kids: Vec<Object> = Vec::new();
        for content in contents {
            let stream = doc.add_object(Stream::new(dictionary! {}, content.to_vec()));
            kids.push(
                doc.add_object(dictionary! {
                    "Type" => "Page", "Parent" => pages, "Contents" => stream,
                    "MediaBox" => vec![0.into(),0.into(),240.into(),320.into()],
                    "Resources" => dictionary! {"Font" => dictionary! {"F" => font}}
                })
                .into(),
            );
        }
        doc.objects.insert(
            pages,
            Object::Dictionary(dictionary! {
                "Type" => "Pages", "Count" => kids.len() as i64, "Kids" => kids
            }),
        );
        let root = doc.add_object(dictionary! {"Type" => "Catalog", "Pages" => pages});
        doc.trailer.set("Root", root);
        doc.compress();
        let mut bytes = Vec::new();
        doc.save_to(&mut bytes).unwrap();
        bytes
    }

    #[test]
    fn preserve_page_order_and_refuse_incomplete_text() {
        // Misordered or silently truncated evidence can change the answer.
        let first = b"BT /F 12 Tf (earlier) Tj ET";
        let second = b"BT /F 12 Tf (later) Tj ET";
        let bytes = sample(&[first, second]);
        let text = extract(&bytes).unwrap();
        assert_eq!(
            text.split_whitespace().collect::<Vec<_>>(),
            ["earlier", "later"]
        );
        assert!(extract(&bytes[..bytes.len() / 2]).is_err());
        assert!(matches!(extract(&sample(&[b"q Q"])), Err(Error::Content)));
        let large = vec![b' '; MAX_STREAM + 1];
        assert!(matches!(
            extract(&sample(&[first, &large])),
            Err(Error::Budget)
        ));
    }
}
