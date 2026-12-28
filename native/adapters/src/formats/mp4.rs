//! Structural probe for conventional, self-contained, non-fragmented AVC MP4.
//! Verify the video sample table against mdat and the length-prefixed NAL units;
//! this is not an H.264 entropy decoder or a playback guarantee.
use serde_json::{Value, json};

struct Atom<'a> {
    tag: &'a [u8],
    data: &'a [u8],
    start: usize,
}

struct Boxes<'a>(Vec<Atom<'a>>);

fn be32(data: &[u8]) -> Option<u32> {
    Some(u32::from_be_bytes(data.get(..4)?.try_into().ok()?))
}

fn be16(data: &[u8]) -> Option<u16> {
    Some(u16::from_be_bytes(data.get(..2)?.try_into().ok()?))
}

impl<'a> Boxes<'a> {
    fn parse(bytes: &'a [u8]) -> Option<Self> {
        let mut boxes = Vec::new();
        let mut rest = bytes;
        while !rest.is_empty() {
            if boxes.len() >= 128 {
                return None;
            }
            let (header, tail) = rest.split_at_checked(8)?;
            let size = be32(header)? as usize;
            let (data, next) = tail.split_at_checked(size.checked_sub(8)?)?;
            boxes.push(Atom {
                tag: &header[4..],
                data,
                start: bytes.len() - tail.len(),
            });
            rest = next;
        }
        Some(Self(boxes))
    }

    fn one(&self, tag: &[u8; 4]) -> Option<&Atom<'a>> {
        let mut found = self.0.iter().filter(|b| b.tag == tag);
        let first = found.next()?;
        found.next().is_none().then_some(first)
    }

    fn data(&self, tag: &[u8; 4]) -> Option<&'a [u8]> {
        Some(self.one(tag)?.data)
    }
}

pub(super) fn inspect(bytes: &[u8]) -> Option<Value> {
    let file = Boxes::parse(bytes)?;
    let brands = file.data(b"ftyp")?;
    if brands.len() < 8
        || brands.len() % 4 != 0
        || !brands
            .as_chunks::<4>()
            .0
            .iter()
            .enumerate()
            .any(|(i, b)| i != 1 && matches!(b, b"mp41" | b"mp42" | b"isom" | b"iso2" | b"avc1"))
        || file.0.iter().any(|b| b.tag == b"moof")
    {
        return None;
    }
    let mdat = file.one(b"mdat")?;
    let movie = Boxes::parse(file.data(b"moov")?)?;
    let header = movie.data(b"mvhd")?;
    clock(header)?;
    if header.len() < if header[0] == 1 { 112 } else { 100 } {
        return None;
    }
    let mut video = None;
    for track in movie.0.iter().filter(|b| b.tag == b"trak") {
        let track = Boxes::parse(track.data)?;
        if track.data(b"tkhd")?.len() < 84 {
            return None;
        }
        let media = Boxes::parse(track.data(b"mdia")?)?;
        let info = Boxes::parse(media.data(b"minf")?)?;
        // No external data references on any track.
        let refs = Boxes::parse(info.data(b"dinf")?)?;
        let (head, entries) = refs.data(b"dref")?.split_at_checked(8)?;
        let entries = Boxes::parse(entries)?;
        if be32(head)? != 0
            || be32(&head[4..])? != 1
            || entries.0.len() != 1
            || entries.data(b"url ")? != [0, 0, 0, 1]
        {
            return None;
        }
        match media.data(b"hdlr")?.get(8..12)? {
            b"soun" => continue,
            b"vide" if video.is_none() => {
                let (scale, ticks) = clock(media.data(b"mdhd")?)?;
                let table = Boxes::parse(info.data(b"stbl")?)?;
                let (width, height, length) = description(table.data(b"stsd")?)?;
                let frames = samples(&table, mdat, length, ticks)?;
                let duration_ms = ticks.checked_mul(1000)? / u64::from(scale);
                video = Some(
                    json!({"mime":"video/mp4", "extension":"mp4", "codec":"avc1",
                    "width":width, "height":height, "duration_ms":duration_ms, "frames":frames}),
                );
            }
            _ => return None,
        }
    }
    video
}

fn clock(header: &[u8]) -> Option<(u32, u64)> {
    let (scale, ticks) = match header.first()? {
        0 => (
            be32(header.get(12..)?)?,
            u64::from(be32(header.get(16..)?)?),
        ),
        1 => (
            be32(header.get(20..)?)?,
            u64::from_be_bytes(header.get(24..32)?.try_into().ok()?),
        ),
        _ => return None,
    };
    (scale > 0 && ticks > 0).then_some((scale, ticks))
}

fn description(stsd: &[u8]) -> Option<(u16, u16, usize)> {
    if be32(stsd.get(4..)?)? != 1 {
        return None;
    }
    let descriptions = Boxes::parse(stsd.get(8..)?)?;
    if descriptions.0.len() != 1 {
        return None;
    }
    let sample = descriptions.data(b"avc1")?;
    let width = be16(sample.get(24..)?)?;
    let height = be16(sample.get(26..)?)?;
    if width == 0 || height == 0 || be16(sample.get(6..)?)? != 1 {
        return None;
    }
    let config = Boxes::parse(sample.get(78..)?)?.data(b"avcC")?;
    let (head, mut rest) = config.split_at_checked(6)?;
    let length = usize::from(head[4] & 3) + 1;
    if head[0] != 1 || length == 3 {
        return None;
    }
    // AVCDecoderConfigurationRecord: sequence and picture parameter sets.
    for kind in [7, 8] {
        let count = if kind == 7 {
            head[5] & 31
        } else {
            let (count, tail) = rest.split_first()?;
            rest = tail;
            *count
        };
        if count == 0 {
            return None;
        }
        for _ in 0..count {
            let size = usize::from(be16(rest)?);
            let (nal, tail) = rest[2..].split_at_checked(size)?;
            if size < 2 || nal[0] & 0x9f != kind {
                return None;
            }
            rest = tail;
        }
    }
    Some((width, height, length))
}

fn entries(table: &[u8], width: usize) -> Option<&[u8]> {
    let (head, rows) = table.split_at_checked(8)?;
    let count = be32(&head[4..])? as usize;
    (count > 0 && count.checked_mul(width)? == rows.len()).then_some(rows)
}

fn samples(table: &Boxes<'_>, mdat: &Atom<'_>, length: usize, ticks: u64) -> Option<usize> {
    let (header, sizes) = table.data(b"stsz")?.split_at_checked(12)?;
    let fixed = be32(&header[4..])? as usize;
    let count = be32(&header[8..])? as usize;
    if count == 0
        || count > mdat.data.len()
        || sizes.len() != if fixed == 0 { count * 4 } else { 0 }
    {
        return None;
    }
    let mut frames = 0_u64;
    let mut duration = 0_u64;
    for row in entries(table.data(b"stts")?, 8)?.as_chunks::<8>().0 {
        let n = u64::from(be32(row)?);
        let delta = u64::from(be32(&row[4..])?);
        if n == 0 || delta == 0 {
            return None;
        }
        frames += n;
        duration = duration.checked_add(n * delta)?;
    }
    if frames != count as u64 || duration != ticks {
        return None;
    }
    if table.0.iter().any(|b| b.tag == b"stss") {
        let mut previous = 0;
        for entry in entries(table.data(b"stss")?, 4)?.as_chunks::<4>().0 {
            let number = be32(entry)? as usize;
            if number <= previous || number > count {
                return None;
            }
            previous = number;
        }
    }

    let mut groups = entries(table.data(b"stsc")?, 12)?
        .as_chunks::<12>()
        .0
        .iter()
        .peekable();
    let offsets = entries(table.data(b"stco")?, 4)?;
    let mut per_chunk = 0;
    let mut next_sample = 0;
    let mut last_end = 0;
    let mut keyframe = false;
    for (index, offset) in offsets.as_chunks::<4>().0.iter().enumerate() {
        if let Some(&row) = groups.peek()
            && be32(row)? as usize == index + 1
        {
            per_chunk = be32(&row[4..])? as usize;
            if be32(&row[8..])? != 1 {
                return None;
            }
            groups.next();
        }
        let mut pos = (be32(offset)? as usize).checked_sub(mdat.start)?;
        if pos < last_end || per_chunk == 0 || per_chunk > count - next_sample {
            return None;
        }
        for _ in 0..per_chunk {
            let n = if fixed != 0 {
                fixed
            } else {
                be32(&sizes[next_sample * 4..])? as usize
            };
            let sample = mdat.data.get(pos..)?.get(..n)?;
            keyframe |= nal_units(sample, length)?;
            pos += n;
            next_sample += 1;
        }
        last_end = pos;
    }
    (next_sample == count && groups.next().is_none() && keyframe).then_some(count)
}

fn nal_units(mut sample: &[u8], length: usize) -> Option<bool> {
    let mut picture = false;
    let mut idr = false;
    while !sample.is_empty() {
        let (size, payload) = sample.split_at_checked(length)?;
        let size = size.iter().fold(0_usize, |n, &b| n << 8 | usize::from(b));
        let (nal, tail) = payload.split_at_checked(size)?;
        if nal.len() < 2 || nal[0] & 0x80 != 0 {
            return None;
        }
        match nal[0] & 31 {
            1 => picture = true,
            5 => idr = true,
            6..=12 => {}
            _ => return None,
        }
        sample = tail;
    }
    (picture || idr).then_some(idr)
}
