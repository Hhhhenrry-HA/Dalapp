//! PresentationML with one master, one blank layout and editable text shapes.
use super::{
    office::{escape, unescape},
    package::{Package, REL_NS},
};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};
use std::{collections::BTreeMap, fmt::Write};

const MAX_SLIDES: usize = 64;
const NS: &str = r#"xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main""#;
const GROUP: &str =
    r#"<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"#;
const PRESENTATION: &str = "ppt/presentation.xml";

fn master(package: &mut Package) -> Result<()> {
    // Local Git line-ending settings must not change canonical package bytes.
    let theme = include_str!("theme.xml").replace("\r\n", "\n");
    package.part("ppt/theme/theme1.xml", "theme", &theme)?;
    package.part("ppt/slideMasters/slideMaster1.xml", "presentationml.slideMaster", &format!(r#"<p:sldMaster {NS} xmlns:r="{REL_NS}">
<p:cSld><p:bg><p:bgPr><a:solidFill><a:schemeClr val="lt1"/></a:solidFill></p:bgPr></p:bg><p:spTree>{GROUP}</p:spTree></p:cSld>
<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
<p:txStyles><p:titleStyle/><p:bodyStyle/><p:otherStyle/></p:txStyles></p:sldMaster>"#))?;
    package.rels(
        "ppt/slideMasters/_rels/slideMaster1.xml.rels",
        &[
            ("slideLayout", "../slideLayouts/slideLayout1.xml"),
            ("theme", "../theme/theme1.xml"),
        ],
    )?;
    package.part("ppt/slideLayouts/slideLayout1.xml", "presentationml.slideLayout", &format!(r#"<p:sldLayout {NS} type="blank" preserve="1"><p:cSld><p:spTree>{GROUP}</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"#))?;
    package.rels(
        "ppt/slideLayouts/_rels/slideLayout1.xml.rels",
        &[("slideMaster", "../slideMasters/slideMaster1.xml")],
    )
}

fn shape(text: &str, heading: bool) -> Result<String> {
    let (id, y, height, size, color, font, columns, lines) = if heading {
        (2, 36, 84, 2900, "accent1", "mj", 26, 2)
    } else {
        (3, 146, 353, 1900, "dk1", "mn", 40, 11)
    };
    // Conservative line budget in full-width characters. Never truncate a slide.
    if text.len() > 2048 || text.contains('\t') || (heading && text.trim().is_empty()) {
        return Err(Error::Invalid);
    }
    let mut remaining: usize = lines;
    let mut paragraphs = String::new();
    for line in text.split('\n') {
        let width: usize = line
            .chars()
            .map(|c| {
                if c.is_ascii_lowercase() || c.is_ascii_digit() {
                    2
                } else {
                    3
                }
            })
            .sum();
        remaining = remaining
            .checked_sub(width.div_ceil(columns * 3).max(1))
            .ok_or(Error::Invalid)?;
        let escaped = escape(line)?;
        write!(paragraphs, r#"<a:p><a:pPr><a:buNone/></a:pPr><a:r><a:rPr lang="zh-CN" sz="{size}" b="{}"><a:solidFill><a:schemeClr val="{color}"/></a:solidFill><a:latin typeface="+{font}-lt"/><a:ea typeface="+{font}-ea"/></a:rPr><a:t>{escaped}</a:t></a:r></a:p>"#, u8::from(heading)).unwrap();
    }
    Ok(format!(
        r#"<p:sp><p:nvSpPr><p:cNvPr id="{id}" name="Text {id}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>
<p:spPr><a:xfrm><a:off x="685800" y="{}"/><a:ext cx="10820400" cy="{}"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/><a:ln><a:noFill/></a:ln></p:spPr>
<p:txBody><a:bodyPr wrap="square" lIns="0" tIns="0" rIns="0" bIns="0"><a:normAutofit/></a:bodyPr><a:lstStyle/>{paragraphs}</p:txBody></p:sp>"#,
        y * 12700,
        height * 12700
    ))
}

pub(super) fn deck(slides: &[&Value]) -> Result<Vec<u8>> {
    if slides.len() > MAX_SLIDES {
        return Err(Error::Invalid);
    }
    let mut package = Package::new(PRESENTATION)?;
    master(&mut package)?;
    let mut ids = String::new();
    let mut targets = Vec::new();
    for (index, slide) in slides.iter().enumerate() {
        let slide = slide
            .as_object()
            .filter(|o| o.len() == 2)
            .ok_or(Error::Invalid)?;
        let title = shape(
            slide
                .get("title")
                .and_then(Value::as_str)
                .ok_or(Error::Invalid)?,
            true,
        )?;
        let body = shape(
            slide
                .get("body")
                .and_then(Value::as_str)
                .ok_or(Error::Invalid)?,
            false,
        )?;
        let n = index + 1;
        write!(
            ids,
            r#"<p:sldId id="{}" r:id="rId{}"/>"#,
            256 + index,
            n + 1
        )
        .unwrap();
        let target = format!("slides/slide{n}.xml");
        package.part(&format!("ppt/{target}"), "presentationml.slide", &format!(r#"<p:sld {NS}><p:cSld><p:spTree>{GROUP}{title}{body}</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"#))?;
        package.rels(
            &format!("ppt/slides/_rels/slide{n}.xml.rels"),
            &[("slideLayout", "../slideLayouts/slideLayout1.xml")],
        )?;
        targets.push(target);
    }
    let mut links = vec![("slideMaster", "slideMasters/slideMaster1.xml")];
    links.extend(targets.iter().map(|target| ("slide", target.as_str())));
    package.rels("ppt/_rels/presentation.xml.rels", &links)?;
    package.part(PRESENTATION, "presentationml.presentation.main", &format!(r#"<p:presentation {NS} xmlns:r="{REL_NS}"><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst><p:sldIdLst>{ids}</p:sldIdLst><p:sldSz cx="12192000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>"#))?;
    package.finish()
}

fn read_shape(xml: &str) -> Option<String> {
    let lines = xml
        .split("<a:t>")
        .skip(1)
        .take(12)
        .map(|r| Some(unescape(r.split_once("</a:t>")?.0)))
        .collect::<Option<Vec<_>>>()?;
    Some(lines.join("\n"))
}

pub(super) fn read(parts: &BTreeMap<&str, &str>) -> Option<Vec<Value>> {
    let count = parts.get(PRESENTATION)?.matches("<p:sldId ").count();
    if count > MAX_SLIDES {
        return None;
    }
    (1..=count)
        .map(|n| {
            let slide = parts.get(format!("ppt/slides/slide{n}.xml").as_str())?;
            let mut shapes = slide.split("<p:txBody>").skip(1);
            let title = read_shape(shapes.next()?)?;
            let body = read_shape(shapes.next()?)?;
            Some(json!({"title": title, "body": body}))
        })
        .collect()
}
