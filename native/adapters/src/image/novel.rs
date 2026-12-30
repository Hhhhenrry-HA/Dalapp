//! NovelAI: only sample 0 in an explicit final frame is a deliverable.
//! Archive entries are decoded in memory, never as filesystem paths.
use dalapp_kernel::resources::MAX_FILE_BYTES;
use std::io::Read;

fn take<'a>(data: &mut &'a [u8], size: usize) -> Option<&'a [u8]> {
    let (head, rest) = data.split_at_checked(size)?;
    *data = rest;
    Some(head)
}
fn int(data: &mut &[u8], size: usize) -> Option<usize> {
    Some(
        take(data, size)?
            .iter()
            .fold(0usize, |n, b| (n << 8) | (*b as usize)),
    )
}
fn count(data: &mut &[u8], tag: usize) -> Option<usize> {
    match tag {
        0x80..=0x9f => Some(tag & 15),
        0xa0..=0xbf => Some(tag & 31),
        0xc4 | 0xc7 | 0xd9 => int(data, 1),
        0xc5 | 0xc8 | 0xda | 0xdc | 0xde => int(data, 2),
        0xc6 | 0xc9 | 0xdb | 0xdd | 0xdf => int(data, 4),
        _ => None,
    }
}
fn value<'a>(data: &mut &'a [u8], depth: u8) -> Option<&'a [u8]> {
    if depth > 16 {
        return None;
    }
    let tag = int(data, 1)?;
    let size = match tag {
        0x00..=0x7f | 0xe0..=0xff => return Some(&[]),
        0xc0 | 0xc2 | 0xc3 => 0,
        0xcc | 0xd0 => 1,
        0xcd | 0xd1 => 2,
        0xce | 0xd2 | 0xca => 4,
        0xcf | 0xd3 | 0xcb => 8,
        0xc7..=0xc9 => count(data, tag)?.checked_add(1)?,
        0xd4..=0xd8 => 1 + (1 << (tag - 0xd4)),
        0x80..=0x9f | 0xdc..=0xdf => {
            let n = count(data, tag)?;
            let entries = if matches!(tag, 0x80..=0x8f | 0xde | 0xdf) {
                n.checked_mul(2)?
            } else {
                n
            };
            if entries > data.len() {
                return None;
            }
            for _ in 0..entries {
                value(data, depth + 1)?;
            }
            0
        }
        _ => count(data, tag)?,
    };
    take(data, size)
}
pub(super) fn stream(mut data: &[u8]) -> Option<Vec<u8>> {
    while !data.is_empty() {
        let n = int(&mut data, 4)?;
        if n > 64 << 20 {
            return None;
        }
        let mut frame = take(&mut data, n)?;
        let tag = int(&mut frame, 1)?;
        if !matches!(tag, 0x80..=0x8f | 0xde | 0xdf) {
            return None;
        }
        let mut event = None;
        let mut image = None;
        let mut sample = false;
        for _ in 0..count(&mut frame, tag)? {
            let key = value(&mut frame, 0)?;
            let tag = *frame.first()?;
            let val = value(&mut frame, 0)?;
            match key {
                b"event_type" if event.is_none() => event = Some(val),
                b"image" if image.is_none() && (0xc4..=0xc6).contains(&tag) => image = Some(val),
                b"samp_ix" if !sample => {
                    sample = tag == 0
                        || (matches!(tag, 0xcc..=0xd3) && val.iter().all(|b| *b == 0))
                        || val == b"0";
                    if !sample {
                        return None;
                    }
                }
                b"samp_ix" | b"image" | b"event_type" => return None,
                _ => (),
            }
        }
        if !sample || !frame.is_empty() {
            return None;
        }
        match event? {
            b"intermediate" => continue,
            b"final" => {
                return image
                    .filter(|v| v.len() <= MAX_FILE_BYTES)
                    .map(<[u8]>::to_vec);
            }
            _ => return None,
        }
    }
    None
}

fn short(blob: &[u8], i: usize) -> Option<usize> {
    Some(u16::from_le_bytes(blob.get(i..i + 2)?.try_into().ok()?) as usize)
}
fn long(blob: &[u8], i: usize) -> Option<usize> {
    Some(u32::from_le_bytes(blob.get(i..i + 4)?.try_into().ok()?) as usize)
}

pub(super) fn archive(data: &[u8]) -> Option<Vec<u8>> {
    let end = data.windows(4).rposition(|s| s == b"PK\x05\x06")?;
    let count = short(data, end + 10)?;
    if count > 256 {
        return None;
    }
    let mut directory = data.get(long(data, end + 16)?..end)?;
    for _ in 0..count {
        let record = take(&mut directory, 46)?;
        if !record.starts_with(b"PK\x01\x02") {
            return None;
        }
        let name = take(&mut directory, short(record, 28)?)?;
        take(&mut directory, short(record, 30)? + short(record, 32)?)?;
        let ext = name.rsplit(|&b| b == b'.').next()?.to_ascii_lowercase();
        if !matches!(ext.as_slice(), b"png" | b"jpg" | b"jpeg" | b"gif" | b"webp") {
            continue;
        }
        if short(record, 8)? & 1 != 0 || long(record, 24)? > MAX_FILE_BYTES {
            return None;
        }
        let local = data.get(long(record, 42)?..)?;
        if !local.starts_with(b"PK\x03\x04") {
            return None;
        }
        let body = local
            .get(30 + short(local, 26)? + short(local, 28)?..)?
            .get(..long(record, 20)?)?;
        let mut out = Vec::new();
        match short(record, 10)? {
            0 if body.len() <= MAX_FILE_BYTES => out.extend_from_slice(body),
            8 => {
                flate2::read::DeflateDecoder::new(body)
                    .take((MAX_FILE_BYTES + 1) as u64)
                    .read_to_end(&mut out)
                    .ok()?;
            }
            _ => return None,
        }
        return (out.len() == long(record, 24)?
            && crc32fast::hash(&out) as usize == long(record, 16)?)
        .then_some(out);
    }
    None
}
