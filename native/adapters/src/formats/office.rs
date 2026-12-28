//! Only the canonical packages emitted here can be inspected or extended. We
//! deliberately do not import arbitrary templates, macros or external relations.
use super::{
    package::{self, Package, REL_NS},
    slides,
};
use dalapp_kernel::{Error, Result};
use serde_json::{Number, Value};
use std::fmt::Write;

// Even with JSON escaping and numeric cells, inspection must fit the resource
// port's reply budget. Appending counts the existing items against the same caps.
const MAX_ITEMS: usize = 1024;
const MAX_CELLS: usize = 4096;
const MAX_COLUMNS: usize = 64;
const MAX_TEXT_BYTES: usize = 64 * 1024;
const DOCUMENT: &str = "word/document.xml";
const SHEET: &str = "xl/worksheets/sheet1.xml";
const WORD_BREAK: &str = r#"</w:t><w:br/><w:t xml:space="preserve">"#;
const WORD_TAB: &str = r#"</w:t><w:tab/><w:t xml:space="preserve">"#;
const WORD_TEXT: &str = r#"<w:t xml:space="preserve">"#;
const INLINE_TEXT: &str = r#"<is><t xml:space="preserve">"#;

#[derive(Clone, Copy)]
pub(super) enum Office {
    Docx,
    Xlsx,
    Pptx,
}

impl Office {
    pub fn parse(kind: &str) -> Option<Self> {
        match kind {
            "docx" => Some(Self::Docx),
            "xlsx" => Some(Self::Xlsx),
            "pptx" => Some(Self::Pptx),
            _ => None,
        }
    }

    pub fn mime(self) -> &'static str {
        match self {
            Self::Docx => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            Self::Xlsx => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            Self::Pptx => {
                "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            }
        }
    }

    pub fn field(self) -> &'static str {
        match self {
            Self::Docx => "paragraphs",
            Self::Xlsx => "rows",
            Self::Pptx => "slides",
        }
    }

    pub fn render(self, spec: &Value, source: Option<&[u8]>) -> Result<Vec<u8>> {
        let input = spec
            .as_object()
            .filter(|o| o.len() == 1)
            .and_then(|o| o.get(self.field()))
            .and_then(Value::as_array)
            .filter(|v| !v.is_empty() && v.len() <= MAX_ITEMS)
            .ok_or(Error::Invalid)?;
        let prior = source
            .map(|bytes| self.inspect(bytes))
            .transpose()?
            .unwrap_or_default();
        self.build(&prior.iter().chain(input).collect::<Vec<_>>())
    }

    fn build(self, items: &[&Value]) -> Result<Vec<u8>> {
        if items.is_empty() || items.len() > MAX_ITEMS {
            return Err(Error::Invalid);
        }
        match self {
            Self::Docx => document(items),
            Self::Xlsx => workbook(items),
            Self::Pptx => slides::deck(items),
        }
    }

    pub fn inspect(self, bytes: &[u8]) -> Result<Vec<Value>> {
        let parts = package::candidates(bytes).ok_or(Error::Content)?;
        let items = match self {
            Self::Docx => read_paragraphs(parts.get(DOCUMENT).ok_or(Error::Content)?),
            Self::Xlsx => read_rows(parts.get(SHEET).ok_or(Error::Content)?),
            Self::Pptx => slides::read(&parts),
        }
        .ok_or(Error::Content)?;
        // No field is trusted until the real XML parts, every ZIP byte and all
        // relationships agree. A re-saved or third-party file is not our format.
        let rebuilt = self
            .build(&items.iter().collect::<Vec<_>>())
            .map_err(|_| Error::Content)?;
        if bytes != rebuilt {
            return Err(Error::Content);
        }
        Ok(items)
    }
}

pub(super) fn escape(text: &str) -> Result<String> {
    if text
        .chars()
        .any(|c| (c < ' ' && !matches!(c, '\t' | '\n')) || matches!(c, '\u{fffe}' | '\u{ffff}'))
    {
        return Err(Error::Invalid);
    }
    Ok(text
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;"))
}

pub(super) fn unescape(text: &str) -> String {
    text.replace("&gt;", ">")
        .replace("&lt;", "<")
        .replace("&amp;", "&")
}

fn checked_text(text: &str, budget: &mut usize) -> Result<String> {
    *budget = budget.checked_sub(text.len()).ok_or(Error::Invalid)?;
    if text.encode_utf16().count() > 32_767 {
        return Err(Error::Invalid);
    }
    escape(text)
}

fn document(paragraphs: &[&Value]) -> Result<Vec<u8>> {
    let mut budget = MAX_TEXT_BYTES;
    let mut xml = String::from(
        r#"<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>"#,
    );
    for paragraph in paragraphs {
        let text = paragraph.as_str().ok_or(Error::Invalid)?;
        let escaped = checked_text(text, &mut budget)?;
        let breaks = text.matches(['\n', '\t']).count();
        if breaks > 1024 {
            return Err(Error::Invalid);
        }
        let runs = escaped.replace('\n', WORD_BREAK).replace('\t', WORD_TAB);
        write!(xml, "<w:p><w:r>{WORD_TEXT}{runs}</w:t></w:r></w:p>").unwrap();
        if xml.len() > package::MAX_PACKAGE {
            return Err(Error::Invalid);
        }
    }
    xml.push_str(r#"<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr></w:body></w:document>"#);
    let mut package = Package::new(DOCUMENT)?;
    package.part(DOCUMENT, "wordprocessingml.document.main", &xml)?;
    package.finish()
}

fn read_paragraphs(xml: &str) -> Option<Vec<Value>> {
    xml.split("<w:p>")
        .skip(1)
        .take(MAX_ITEMS + 1)
        .map(|p| {
            let text = p.split_once(WORD_TEXT)?.1.split_once("</w:t></w:r>")?.0;
            Some(Value::String(unescape(
                &text.replace(WORD_BREAK, "\n").replace(WORD_TAB, "\t"),
            )))
        })
        .collect()
}

fn column(index: usize) -> String {
    let mut name = String::new();
    if index >= 26 {
        name.push((b'A' + (index / 26 - 1) as u8) as char);
    }
    name.push((b'A' + (index % 26) as u8) as char);
    name
}

fn workbook(rows: &[&Value]) -> Result<Vec<u8>> {
    let mut cells = MAX_CELLS;
    let mut budget = MAX_TEXT_BYTES;
    let mut xml = format!(
        r#"<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><cols><col min="1" max="{MAX_COLUMNS}" width="22" customWidth="1"/></cols><sheetData>"#
    );
    for (index, row) in rows.iter().enumerate() {
        let row = row
            .as_array()
            .filter(|r| !r.is_empty() && r.len() <= MAX_COLUMNS)
            .ok_or(Error::Invalid)?;
        cells = cells.checked_sub(row.len()).ok_or(Error::Invalid)?;
        let number = index + 1;
        write!(xml, r#"<row r="{number}">"#).unwrap();
        for (col, value) in row.iter().enumerate() {
            write!(xml, r#"<c r="{}{number}" "#, column(col)).unwrap();
            match value {
                Value::Null => xml.push_str("/>"),
                Value::Bool(b) => write!(xml, r#"t="b"><v>{}</v></c>"#, u8::from(*b)).unwrap(),
                // Refuse silent loss in Excel (15 significant digits) or on the next append.
                Value::Number(n) => {
                    let value = n.as_f64().ok_or(Error::Invalid)?;
                    let text = n.to_string();
                    if value.abs() >= 1e15
                        || value.is_subnormal()
                        || format!("{value:.14e}").parse::<f64>().ok() != Some(value)
                        || read_number(&text).as_ref() != Some(n)
                    {
                        return Err(Error::Invalid);
                    }
                    write!(xml, r#"t="n"><v>{text}</v></c>"#).unwrap();
                }
                Value::String(s) => {
                    // Even leading '=', '+', '-' and '@' remain inline string data.
                    let text = checked_text(s, &mut budget)?;
                    write!(xml, r#"t="inlineStr">{INLINE_TEXT}{text}</t></is></c>"#).unwrap();
                }
                _ => return Err(Error::Invalid),
            }
        }
        xml.push_str("</row>");
    }
    xml.push_str("</sheetData></worksheet>");
    let mut package = Package::new("xl/workbook.xml")?;
    package.part("xl/workbook.xml", "spreadsheetml.sheet.main", &format!(r#"<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="{REL_NS}"><sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>"#))?;
    package.rels(
        "xl/_rels/workbook.xml.rels",
        &[("worksheet", "worksheets/sheet1.xml")],
    )?;
    package.part(SHEET, "spreadsheetml.worksheet", &xml)?;
    package.finish()
}

fn read_number(text: &str) -> Option<Number> {
    // Parse the Excel scalar directly. serde_json builds without float_roundtrip
    // can otherwise shift a perfectly representable scientific value by one ULP.
    if text.contains(['.', 'e', 'E']) {
        Number::from_f64(text.parse::<f64>().ok()?)
    } else {
        Some(text.parse::<i64>().ok()?.into())
    }
}

fn read_rows(xml: &str) -> Option<Vec<Value>> {
    let mut cells = MAX_CELLS;
    xml.split("<row ")
        .skip(1)
        .take(MAX_ITEMS + 1)
        .map(|row| {
            let row = row.split_once("</row>")?.0;
            let mut values = Vec::new();
            for cell in row.split("<c ").skip(1) {
                cells = cells.checked_sub(1)?;
                if values.len() == MAX_COLUMNS {
                    return None;
                }
                let body = cell.split_once("\" ")?.1;
                let value = if body == "/>" {
                    Value::Null
                } else if let Some(text) = body.strip_prefix(r#"t="inlineStr">"#) {
                    Value::String(unescape(
                        text.strip_prefix(INLINE_TEXT)?
                            .strip_suffix("</t></is></c>")?,
                    ))
                } else {
                    let (kind, data) = body.split_once("<v>")?;
                    let data = data.strip_suffix("</v></c>")?;
                    match kind {
                        r#"t="n">"# => Value::Number(read_number(data)?),
                        r#"t="b">"# => Value::Bool(data == "1"),
                        _ => return None,
                    }
                };
                values.push(value);
            }
            Some(Value::Array(values))
        })
        .collect()
}
