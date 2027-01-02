//! Read-only OOXML projection. We follow internal package relationships, not
//! filename order, and never extract paths, fetch links, or execute macros.
use super::MAX_DOCUMENT_TEXT;
use dalapp_kernel::{Error, Result};
use roxmltree::{Document, Node, ParsingOptions};
use serde::Serialize;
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
                "officeDocument" | "worksheet" | "sharedStrings" | "slide" | "chart"
            ) {
                continue;
            }
            let target = attr(link, "Target")?;
            let path = if let Some(t) = target.strip_prefix('/') {
                t.to_owned()
            } else if kind == "chart" && target.starts_with("../") {
                // Slide chart relationships point to a sibling directory in
                // the package. Never resolve these as filesystem paths.
                let (base, _) = parent
                    .trim_end_matches('/')
                    .rsplit_once('/')
                    .ok_or(Error::Content)?;
                format!("{base}/{}", &target[3..])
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

    fn chart_values(&mut self, part: &str, page: Node<'_, '_>) -> Result<String> {
        let links = self.links(part)?;
        let mut excerpt = String::new();
        for chart in page
            .descendants()
            .filter(|n| n.has_tag_name("chart"))
            .take(8)
        {
            let id = relation_id(chart)?;
            let Some((kind, path)) = links.get(id) else {
                continue;
            };
            if kind != "chart" {
                continue;
            }
            let body = self.xml(path)?;
            let doc = xml(&body)?;
            if !doc.root_element().has_tag_name("chartSpace") {
                return Err(Error::Content);
            }
            for series in doc.descendants().filter(|n| n.has_tag_name("ser")) {
                for field in series.children().filter(|n| {
                    matches!(n.tag_name().name(), "tx" | "cat" | "val" | "xVal" | "yVal")
                }) {
                    let mut values = field
                        .descendants()
                        .filter(|n| n.has_tag_name("v"))
                        .filter_map(|n| n.text())
                        .peekable();
                    if values.peek().is_none() {
                        continue;
                    }
                    if !excerpt.is_empty() {
                        excerpt.push('\n');
                    }
                    for (i, value) in values.enumerate() {
                        if i != 0 {
                            excerpt.push_str(" · ");
                        }
                        if excerpt.len() + value.len() > 4096 {
                            excerpt.push('…');
                            return Ok(excerpt);
                        }
                        excerpt.push_str(value);
                    }
                }
            }
        }
        Ok(excerpt)
    }
}

fn relation_id<'a>(node: Node<'a, '_>) -> Result<&'a str> {
    node.attributes()
        .find(|a| a.name() == "id" && a.namespace().is_some_and(|s| s.ends_with("/relationships")))
        .map(|a| a.value())
        .ok_or(Error::Content)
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

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum DocumentPreviewPage {
    Text {
        text: String,
    },
    Sheet {
        name: String,
        rows: Vec<Vec<DocumentPreviewCell>>,
    },
    Slide {
        text: String,
        ratio: f64,
        boxes: Vec<DocumentPreviewBox>,
        outside: usize,
        omitted: usize,
        charts: Option<String>,
    },
}

#[derive(Serialize)]
pub struct DocumentPreviewCell {
    coordinate: String,
    text: String,
    skipped: usize,
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
pub enum DocumentPreviewShape {
    Image,
    Chart,
    Table,
    Group,
    Object,
}

#[derive(Serialize)]
pub struct DocumentPreviewBox {
    x: f64,
    y: f64,
    w: f64,
    h: f64,
    kind: DocumentPreviewShape,
    name: String,
}

fn sheet(
    out: &mut String,
    root: Node<'_, '_>,
    strings: &[String],
    mut grid: Option<&mut Vec<Vec<DocumentPreviewCell>>>,
    remaining: &mut usize,
) -> Result<()> {
    let data = root
        .children()
        .find(|n| n.has_tag_name("sheetData"))
        .ok_or(Error::Content)?;
    for row in data.children().filter(|e| e.has_tag_name("row")) {
        let mut cells = Vec::new();
        let mut next = 0usize;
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
            let start = out.len();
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
            let col = cell
                .attribute("r")
                .map(|name| {
                    name.bytes()
                        .take_while(u8::is_ascii_alphabetic)
                        .take(4)
                        .fold(0usize, |n, b| {
                            n * 26 + usize::from(b.to_ascii_uppercase() - b'A' + 1)
                        })
                })
                .and_then(|v| v.checked_sub(1))
                .unwrap_or(next);
            if grid.is_some() && col >= next && col < 48 && *remaining > 0 {
                *remaining -= 1;
                cells.push(DocumentPreviewCell {
                    coordinate: cell.attribute("r").unwrap_or_default().to_owned(),
                    text: out[start..].to_owned(),
                    skipped: col - next,
                });
            }
            next = col + 1;
            push(out, "\t")?;
        }
        if let Some(rows) = grid.as_mut()
            && !cells.is_empty()
        {
            rows.push(cells);
            if rows.len() >= 2000 {
                grid = None;
            }
        }
        push(out, "\n")?;
    }
    Ok(())
}

// Layout hints in the original page coordinate system. Never resolve an
// external image, linked workbook or remote chart during a preview.
fn slide(
    root: Node<'_, '_>,
    page: Node<'_, '_>,
    text: &str,
    charts: Option<String>,
) -> DocumentPreviewPage {
    fn number(node: Node<'_, '_>, attr: &str) -> Option<f64> {
        node.attribute(attr)?.parse::<i64>().ok().map(|v| v as f64)
    }
    let size = root.children().find(|n| n.has_tag_name("sldSz"));
    let width = size
        .and_then(|s| number(s, "cx"))
        .filter(|n| *n > 0.)
        .unwrap_or(12192000.);
    let height = size
        .and_then(|s| number(s, "cy"))
        .filter(|n| *n > 0.)
        .unwrap_or(6858000.);
    let mut boxes = vec![];
    let mut omitted = 0;
    let mut outside = 0;
    for shape in page
        .descendants()
        .find(|n| n.has_tag_name("spTree"))
        .into_iter()
        .flat_map(|tree| tree.children())
        .filter(|n| {
            matches!(
                n.tag_name().name(),
                "pic" | "sp" | "graphicFrame" | "grpSp" | "cxnSp"
            )
        })
    {
        let bounds = || {
            let matrix = shape.descendants().find(|n| n.has_tag_name("xfrm"))?;
            let off = matrix.children().find(|n| n.has_tag_name("off"))?;
            let ext = matrix.children().find(|n| n.has_tag_name("ext"))?;
            Some((
                number(off, "x")? / width,
                number(off, "y")? / height,
                number(ext, "cx")? / width,
                number(ext, "cy")? / height,
            ))
        };
        if let Some((x, y, w, h)) =
            bounds().filter(|(_, _, w, h)| *w > 0. && *h > 0. && boxes.len() < 128)
        {
            if x < 0. || y < 0. || x + w > 1. || y + h > 1. {
                outside += 1;
            }
            let kind = if shape.descendants().any(|n| n.has_tag_name("chart")) {
                DocumentPreviewShape::Chart
            } else if shape.descendants().any(|n| n.has_tag_name("tbl")) {
                DocumentPreviewShape::Table
            } else {
                match shape.tag_name().name() {
                    "pic" => DocumentPreviewShape::Image,
                    "grpSp" => DocumentPreviewShape::Group,
                    _ => DocumentPreviewShape::Object,
                }
            };
            let name = shape
                .descendants()
                .filter(|n| n.has_tag_name("t"))
                .filter_map(|n| n.text())
                .flat_map(str::chars)
                .take(180)
                .collect::<String>();
            boxes.push(DocumentPreviewBox {
                x,
                y,
                w,
                h,
                kind,
                name,
            });
        } else {
            omitted += 1;
        }
    }
    DocumentPreviewPage::Slide {
        text: text.to_owned(),
        ratio: (width / height).clamp(0.3, 4.),
        boxes,
        outside,
        omitted,
        charts,
    }
}

pub(super) fn extract(bytes: &[u8]) -> Result<String> {
    read(bytes, None)
}

pub(super) fn read(
    bytes: &[u8],
    mut preview: Option<&mut Vec<DocumentPreviewPage>>,
) -> Result<String> {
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
    // Bound Android view metadata across the entire workbook, separately
    // from the original full-text budget.
    let mut cell_budget = 16000;
    let kind = content
        .strip_prefix("application/vnd.openxmlformats-officedocument.")
        .ok_or(Error::Format)?;
    if kind == "wordprocessingml.document.main+xml" && root.has_tag_name("document") {
        let body = root
            .children()
            .find(|n| n.has_tag_name("body"))
            .ok_or(Error::Content)?;
        paragraphs(&mut out, body)?;
        if let Some(pages) = preview.as_mut() {
            let mut start = 0;
            for (i, (offset, _)) in out.char_indices().enumerate() {
                if i > 0 && i % 4096 == 0 {
                    pages.push(DocumentPreviewPage::Text {
                        text: out[start..offset].to_owned(),
                    });
                    start = offset;
                }
            }
            if start > 0 {
                pages.push(DocumentPreviewPage::Text {
                    text: out[start..].to_owned(),
                });
            }
        }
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
            let key = relation_id(item)?;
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
                let mut rows = Vec::new();
                sheet(
                    &mut out,
                    current,
                    &strings,
                    preview.as_ref().map(|_| &mut rows),
                    &mut cell_budget,
                )?;
                if let Some(pages) = preview.as_mut() {
                    pages.push(DocumentPreviewPage::Sheet {
                        name: attr(item, "name")?.to_owned(),
                        rows,
                    });
                }
            } else if relation == "slide" && current.has_tag_name("sld") {
                let start = out.len();
                paragraphs(&mut out, current)?;
                if let Some(pages) = preview.as_mut() {
                    let charts = current
                        .descendants()
                        .any(|n| n.has_tag_name("chart"))
                        .then(|| pkg.chart_values(part, current).unwrap_or_default());
                    pages.push(slide(root, current, &out[start..], charts));
                }
            } else {
                return Err(Error::Content);
            }
            push(&mut out, "\n")?;
        }
    }
    if out.trim().is_empty() && preview.as_ref().is_none_or(|p| p.is_empty()) {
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
