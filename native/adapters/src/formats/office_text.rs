//! Read-only OOXML projection. We follow internal package relationships, not
//! filename order, and never extract paths, fetch links, or execute macros.
use super::MAX_DOCUMENT_TEXT;
use dalapp_kernel::{Error, Result};
use roxmltree::{Document, Node, ParsingOptions};
use std::{
    collections::HashMap,
    io::{Cursor, Read},
};
use zip::ZipArchive;

const PART_LIMIT: usize = 8 << 20;
const TOTAL_LIMIT: usize = 24 << 20;
struct Package<'a> {
    zip: ZipArchive<Cursor<&'a [u8]>>,
    remaining: usize,
}
impl Package<'_> {
    fn xml(&mut self, name: &str) -> Result<String> {
        let mut file = self.zip.by_name(name).map_err(|_| Error::Content)?;
        if file.encrypted() || !file.is_file() || file.is_symlink() {
            return Err(Error::Format);
        }
        let limit = self.remaining.min(PART_LIMIT);
        if file.size() > limit as u64 {
            return Err(Error::Budget);
        }
        let mut body = String::new();
        (&mut file)
            .take(limit as u64 + 1)
            .read_to_string(&mut body)
            .map_err(|_| Error::Content)?;
        if body.len() > limit || body.len() as u64 != file.size() {
            return Err(Error::Content);
        }
        self.remaining -= body.len();
        Ok(body)
    }
    fn links(&mut self, part: &str) -> Result<HashMap<String, (String, String)>> {
        let (parent, file) = part
            .rsplit_once('/')
            .map_or(("", part), |(dir, name)| (&part[..=dir.len()], name));
        let data = self.xml(&format!("{parent}_rels/{file}.rels"))?;
        let doc = xml(&data)?;
        let mut links = HashMap::new();
        for link in doc
            .root_element()
            .children()
            .filter(|e| e.has_tag_name("Relationship"))
        {
            if link.attribute("TargetMode") == Some("External") {
                continue;
            }
            let kind = attr(link, "Type")?
                .rsplit('/')
                .next()
                .ok_or(Error::Content)?;
            if !matches!(
                kind,
                "officeDocument" | "worksheet" | "sharedStrings" | "slide"
            ) {
                continue;
            }
            let target = attr(link, "Target")?;
            let path = if let Some(t) = target.strip_prefix('/') {
                t.to_owned()
            } else {
                format!("{parent}{target}")
            };
            if path.split('/').any(|p| matches!(p, "" | "." | "..")) || path.contains(['\\', ':']) {
                return Err(Error::Content);
            }
            if links
                .insert(attr(link, "Id")?.to_owned(), (kind.to_owned(), path))
                .is_some()
            {
                return Err(Error::Content);
            }
        }
        Ok(links)
    }
}

fn xml(data: &str) -> Result<Document<'_>> {
    Document::parse_with_options(
        data,
        ParsingOptions {
            allow_dtd: false,
            nodes_limit: 240_000,
            ..Default::default()
        },
    )
    .map_err(|_| Error::Content)
}

fn attr<'a>(node: Node<'a, '_>, key: &str) -> Result<&'a str> {
    node.attribute(key).ok_or(Error::Content)
}

fn push(out: &mut String, text: &str) -> Result<()> {
    if out.len() + text.len() > MAX_DOCUMENT_TEXT {
        return Err(Error::Budget);
    }
    out.push_str(text);
    Ok(())
}

fn paragraphs(out: &mut String, body: Node<'_, '_>) -> Result<()> {
    // Traverse once so that nested text boxes do not duplicate paragraphs.
    for n in body.descendants().filter(|n| n.is_element()) {
        match n.tag_name().name() {
            "p" if !out.is_empty() => push(out, "\n")?,
            "t" => push(out, n.text().unwrap_or_default())?,
            "br" | "cr" => push(out, "\n")?,
            "tab" => push(out, "\t")?,
            _ => {}
        }
    }
    Ok(())
}
fn rich_text(node: Node<'_, '_>) -> String {
    node.descendants()
        .filter(|e| e.has_tag_name("t") && !e.ancestors().any(|p| p.has_tag_name("rPh")))
        .filter_map(|e| e.text())
        .collect()
}

fn sheet(out: &mut String, root: Node<'_, '_>, strings: &[String]) -> Result<()> {
    let data = root
        .children()
        .find(|n| n.has_tag_name("sheetData"))
        .ok_or(Error::Content)?;
    for row in data.children().filter(|e| e.has_tag_name("row")) {
        for cell in row.children().filter(|e| e.has_tag_name("c")) {
            let field = |tag: &str| {
                cell.children()
                    .find(|e| e.has_tag_name(tag))
                    .and_then(|n| n.text())
            };
            let value = field("v");
            if let Some(coord) = cell.attribute("r") {
                push(out, coord)?;
                push(out, ": ")?;
            }
            match cell.attribute("t") {
                Some("inlineStr") => push(out, &rich_text(cell))?,
                Some("s") => {
                    let id = value
                        .and_then(|v| v.parse::<usize>().ok())
                        .ok_or(Error::Content)?;
                    push(out, strings.get(id).ok_or(Error::Content)?)?;
                }
                Some("b") => push(
                    out,
                    match value {
                        Some("1") => "TRUE",
                        Some("0") => "FALSE",
                        _ => return Err(Error::Content),
                    },
                )?,
                _ => {
                    if let Some(v) = value {
                        push(out, v)?;
                    } else if let Some(f) = field("f") {
                        push(out, "=")?;
                        push(out, f)?;
                    }
                }
            }
            push(out, "\t")?;
        }
        push(out, "\n")?;
    }
    Ok(())
}

pub(super) fn extract(bytes: &[u8]) -> Result<String> {
    let mut zip = ZipArchive::new(Cursor::new(bytes)).map_err(|_| Error::Content)?;
    if zip.len() > 4096 {
        return Err(Error::Budget);
    }
    if zip.has_overlapping_files().map_err(|_| Error::Content)? {
        return Err(Error::Content);
    }
    let mut pkg = Package {
        zip,
        remaining: TOTAL_LIMIT,
    };
    let mut roots = pkg
        .links("")?
        .into_values()
        .filter(|(ty, _)| ty == "officeDocument");
    let (_, main) = roots.next().ok_or(Error::Format)?;
    if roots.next().is_some() {
        return Err(Error::Content);
    }
    let types = pkg.xml("[Content_Types].xml")?;
    let manifest = xml(&types)?;
    let content = manifest
        .root_element()
        .children()
        .find(|n| {
            n.has_tag_name("Override")
                && n.attribute("PartName").and_then(|s| s.strip_prefix('/')) == Some(main.as_str())
        })
        .and_then(|n| n.attribute("ContentType"))
        .ok_or(Error::Format)?;
    let data = pkg.xml(&main)?;
    let doc = xml(&data)?;
    let root = doc.root_element();
    let mut out = String::new();
    let kind = content
        .strip_prefix("application/vnd.openxmlformats-officedocument.")
        .ok_or(Error::Format)?;
    if kind == "wordprocessingml.document.main+xml" && root.has_tag_name("document") {
        paragraphs(
            &mut out,
            root.children()
                .find(|n| n.has_tag_name("body"))
                .ok_or(Error::Content)?,
        )?;
    } else {
        let (section, tag, relation) = match kind {
            "spreadsheetml.sheet.main+xml" if root.has_tag_name("workbook") => {
                ("sheets", "sheet", "worksheet")
            }
            "presentationml.presentation.main+xml" if root.has_tag_name("presentation") => {
                ("sldIdLst", "sldId", "slide")
            }
            _ => return Err(Error::Format),
        };
        let links = pkg.links(&main)?;
        let mut strings = Vec::new();
        if relation == "worksheet"
            && let Some((_, part)) = links.values().find(|(v, _)| v == "sharedStrings")
        {
            let values = pkg.xml(part)?;
            let table = xml(&values)?;
            for si in table
                .root_element()
                .children()
                .filter(|n| n.has_tag_name("si"))
            {
                strings.push(rich_text(si));
            }
        }
        let list = root
            .children()
            .find(|n| n.has_tag_name(section))
            .ok_or(Error::Content)?;
        for item in list.children().filter(|n| n.has_tag_name(tag)) {
            let key = item
                .attributes()
                .find(|a| {
                    a.name() == "id" && a.namespace().is_some_and(|s| s.ends_with("/relationships"))
                })
                .ok_or(Error::Content)?
                .value();
            let (_, part) = links
                .get(key)
                .filter(|(ty, _)| ty == relation)
                .ok_or(Error::Content)?;
            let body = pkg.xml(part)?;
            let parsed = xml(&body)?;
            let current = parsed.root_element();
            if relation == "worksheet" && current.has_tag_name("worksheet") {
                push(&mut out, attr(item, "name")?)?;
                push(&mut out, "\n")?;
                sheet(&mut out, current, &strings)?;
            } else if relation == "slide" && current.has_tag_name("sld") {
                paragraphs(&mut out, current)?;
            } else {
                return Err(Error::Content);
            }
            push(&mut out, "\n")?;
        }
    }
    if out.trim().is_empty() {
        return Err(Error::Content);
    }
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    #[test]
    fn external_workbook_follows_sheet_and_shared_text_references() -> Result<()> {
        let mut file = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for (path, body) in [
            (
                "_rels/.rels",
                r#"<Relationships><Relationship Id="main" Type="pkg/officeDocument" Target="xl/workbook.xml"/></Relationships>"#,
            ),
            (
                "[Content_Types].xml",
                r#"<Types><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/></Types>"#,
            ),
            (
                "xl/workbook.xml",
                r#"<workbook xmlns:r="doc/relationships"><sheets><sheet name="明细" r:id="see"/></sheets></workbook>"#,
            ),
            (
                "xl/_rels/workbook.xml.rels",
                r#"<Relationships><Relationship Id="see" Type="doc/worksheet" Target="worksheets/sheet2.xml"/><Relationship Id="strings" Type="doc/sharedStrings" Target="sharedStrings.xml"/></Relationships>"#,
            ),
            (
                "xl/sharedStrings.xml",
                "<sst><si><t>其他</t></si><si><r><t>到</t></r><r><t>账</t></r></si></sst>",
            ),
            (
                "xl/worksheets/sheet2.xml",
                r#"<worksheet><sheetData><row><c r="C7" t="s"><v>1</v></c></row></sheetData></worksheet>"#,
            ),
        ] {
            file.start_file(path, zip::write::SimpleFileOptions::default())
                .unwrap();
            file.write_all(body.as_bytes())?;
        }
        let mut bytes = file.finish().unwrap().into_inner();
        let data = extract(&bytes)?;
        assert!(data.contains("C7") && data.contains("到账") && !data.contains("其他"));
        assert!(super::super::inspect("xlsx", &bytes).is_err());
        bytes.truncate(bytes.len() - 20);
        assert!(extract(&bytes).is_err());
        Ok(())
    }
}
