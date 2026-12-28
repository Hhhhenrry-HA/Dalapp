//! A bounded writer for OPC parts stored verbatim in a single-disk ZIP. Part names,
//! relationships and content types are supplied only by the format implementations.
use dalapp_kernel::{Error, Result};
use std::{collections::BTreeMap, fmt::Write};

pub(super) const MAX_PACKAGE: usize = 1024 * 1024;
const MAX_PARTS: usize = 160;
const DECLARATION: &str = r#"<?xml version="1.0" encoding="UTF-8" standalone="yes"?>"#;
pub(super) const REL_NS: &str =
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

pub(super) struct Package {
    data: Vec<u8>,
    directory: Vec<u8>,
    count: u16,
    types: String,
}

impl Package {
    pub fn new(main: &str) -> Result<Self> {
        let mut package = Self {
            data: Vec::new(),
            directory: Vec::new(),
            count: 0,
            types: String::from(
                r#"<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>"#,
            ),
        };
        package.rels("_rels/.rels", &[("officeDocument", main)])?;
        Ok(package)
    }

    pub fn rels(&mut self, name: &str, links: &[(&str, &str)]) -> Result<()> {
        let mut xml = String::from(
            r#"<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">"#,
        );
        for (index, (kind, target)) in links.iter().enumerate() {
            write!(
                xml,
                r#"<Relationship Id="rId{}" Type="{REL_NS}/{kind}" Target="{target}"/>"#,
                index + 1
            )
            .unwrap();
        }
        xml.push_str("</Relationships>");
        self.store(name, &xml)
    }

    pub fn part(&mut self, name: &str, subtype: &str, xml: &str) -> Result<()> {
        write!(self.types, r#"<Override PartName="/{name}" ContentType="application/vnd.openxmlformats-officedocument.{subtype}+xml"/>"#).unwrap();
        self.store(name, xml)
    }

    fn store(&mut self, name: &str, xml: &str) -> Result<()> {
        let size = DECLARATION.len() + xml.len();
        let end = self.data.len() + self.directory.len() + 30 + 46 + 2 * name.len() + size + 22;
        if end > MAX_PACKAGE || usize::from(self.count) >= MAX_PARTS {
            return Err(Error::Invalid);
        }
        let offset = self.data.len() as u32;
        let mut crc = crc32fast::Hasher::new();
        crc.update(DECLARATION.as_bytes());
        crc.update(xml.as_bytes());
        let crc = crc.finalize();
        self.data.extend_from_slice(b"PK\x03\x04");
        self.directory.extend_from_slice(b"PK\x01\x02\x14\0");
        for header in [&mut self.data, &mut self.directory] {
            // ZIP 2.0, no flags, STORE, 1980-01-01 00:00. Stable bytes across runs.
            header.extend_from_slice(&[20, 0, 0, 0, 0, 0, 0, 0, 33, 0]);
            header.extend_from_slice(&crc.to_le_bytes());
            header.extend_from_slice(&(size as u32).to_le_bytes());
            header.extend_from_slice(&(size as u32).to_le_bytes());
            header.extend_from_slice(&(name.len() as u16).to_le_bytes());
            header.extend_from_slice(&[0; 2]);
        }
        self.data.extend_from_slice(name.as_bytes());
        self.data.extend_from_slice(DECLARATION.as_bytes());
        self.data.extend_from_slice(xml.as_bytes());
        self.directory.extend_from_slice(&[0; 10]);
        self.directory.extend_from_slice(&offset.to_le_bytes());
        self.directory.extend_from_slice(name.as_bytes());
        self.count += 1;
        Ok(())
    }

    pub fn finish(mut self) -> Result<Vec<u8>> {
        let mut types = std::mem::take(&mut self.types);
        types.push_str("</Types>");
        self.store("[Content_Types].xml", &types)?;
        let offset = self.data.len() as u32;
        self.data.extend_from_slice(&self.directory);
        self.data.extend_from_slice(b"PK\x05\x06\0\0\0\0");
        self.data.extend_from_slice(&self.count.to_le_bytes());
        self.data.extend_from_slice(&self.count.to_le_bytes());
        self.data
            .extend_from_slice(&(self.directory.len() as u32).to_le_bytes());
        self.data.extend_from_slice(&offset.to_le_bytes());
        self.data.extend_from_slice(&[0; 2]);
        Ok(self.data)
    }
}

/// Project candidate parts without extracting files, inflating data, interpreting
/// relationships or running an XML parser. The caller must verify the entire input
/// against the regenerated canonical ZIP, including CRCs and the central directory.
pub(super) fn candidates(mut data: &[u8]) -> Option<BTreeMap<&str, &str>> {
    if data.len() > MAX_PACKAGE {
        return None;
    }
    let mut parts = BTreeMap::new();
    while data.starts_with(b"PK\x03\x04") {
        if parts.len() >= MAX_PARTS {
            return None;
        }
        let (header, rest) = data.split_at_checked(30)?;
        let size = u32::from_le_bytes(header[18..22].try_into().ok()?) as usize;
        let n = u16::from_le_bytes(header[26..28].try_into().ok()?) as usize;
        let (name, rest) = rest.split_at_checked(n)?;
        let (xml, rest) = rest.split_at_checked(size)?;
        let name = str::from_utf8(name).ok()?;
        let xml = str::from_utf8(xml).ok()?.strip_prefix(DECLARATION)?;
        if parts.insert(name, xml).is_some() {
            return None;
        }
        data = rest;
    }
    Some(parts)
}
