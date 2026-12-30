//! Validate every GIF frame without allocating a decoded canvas. A frame is
//! valid only if its LZW stream yields exactly the declared number of pixels.
use serde_json::{Value, json};

fn take<'a>(input: &mut &'a [u8], n: usize) -> Option<&'a [u8]> {
    let (head, tail) = input.split_at_checked(n)?;
    *input = tail;
    Some(head)
}
fn byte(input: &mut &[u8]) -> Option<u8> {
    Some(take(input, 1)?[0])
}
fn short(input: &mut &[u8]) -> Option<usize> {
    Some(u16::from_le_bytes(take(input, 2)?.try_into().ok()?) as usize)
}
fn palette(input: &mut &[u8], packed: u8) -> Option<usize> {
    if packed & 128 == 0 {
        return Some(0);
    }
    let colors = 2 << (packed & 7);
    take(input, colors * 3)?;
    Some(colors)
}
fn blocks(input: &mut &[u8], out: &mut Vec<u8>) -> Option<()> {
    out.clear();
    loop {
        let n = byte(input)? as usize;
        if n == 0 {
            return Some(());
        }
        out.extend_from_slice(take(input, n)?);
    }
}

fn pixels(data: &[u8], bits: u8, colors: usize, mut remaining: usize) -> Option<()> {
    if !(2..=8).contains(&bits) || colors == 0 {
        return None;
    }
    let clear = 1usize << bits;
    let end = clear + 1;
    let mut next = end + 1;
    let mut width = bits + 1;
    let mut lengths = [0usize; 4096];
    let mut previous = 0;
    let mut buffer = 0usize;
    let mut available = 0;
    for (offset, &b) in data.iter().enumerate() {
        buffer |= (b as usize) << available;
        available += 8;
        while available >= width {
            let code = buffer & ((1 << width) - 1);
            buffer >>= width;
            available -= width;
            if code == clear {
                next = end + 1;
                previous = 0;
                width = bits + 1;
                continue;
            }
            if code == end {
                return (remaining == 0 && offset + 1 == data.len()).then_some(());
            }
            let count = if code < clear {
                if code >= colors {
                    return None;
                }
                1
            } else if code < next {
                lengths[code]
            } else if code == next && previous != 0 {
                previous + 1
            } else {
                return None;
            };
            remaining = remaining.checked_sub(count)?;
            if previous != 0 && next < lengths.len() {
                lengths[next] = previous + 1;
                next += 1;
                if next == 1 << width && width < 12 {
                    width += 1;
                }
            }
            previous = count;
        }
    }
    None
}

pub(super) fn inspect(mut input: &[u8]) -> Option<Value> {
    let signature = take(&mut input, 6)?;
    if signature != b"GIF89a" && signature != b"GIF87a" {
        return None;
    }
    let width = short(&mut input)?;
    let height = short(&mut input)?;
    if width == 0 || height == 0 || width > 16384 || height > 16384 || width * height > 16_777_216 {
        return None;
    }
    let packed = byte(&mut input)?;
    take(&mut input, 2)?;
    let global = palette(&mut input, packed)?;
    let mut data = Vec::new();
    let mut delay = 0;
    let mut duration = 0;
    let mut frames = 0;
    let mut alpha = false;
    let mut remaining = 64usize * 1024 * 1024;
    loop {
        match byte(&mut input)? {
            0x21 => {
                let label = byte(&mut input)?;
                if label == 0xf9 {
                    if byte(&mut input)? != 4 {
                        return None;
                    }
                    alpha |= byte(&mut input)? & 1 != 0;
                    delay = short(&mut input)? * 10;
                    byte(&mut input)?;
                    if byte(&mut input)? != 0 {
                        return None;
                    }
                } else {
                    blocks(&mut input, &mut data)?;
                }
            }
            0x2c => {
                let left = short(&mut input)?;
                let top = short(&mut input)?;
                let w = short(&mut input)?;
                let h = short(&mut input)?;
                if w == 0 || h == 0 || left + w > width || top + h > height || frames >= 512 {
                    return None;
                }
                remaining = remaining.checked_sub(w * h)?;
                let flags = byte(&mut input)?;
                let local = palette(&mut input, flags)?;
                let bits = byte(&mut input)?;
                blocks(&mut input, &mut data)?;
                pixels(&data, bits, if local == 0 { global } else { local }, w * h)?;
                frames += 1;
                duration += delay;
                delay = 0;
            }
            0x3b if frames > 0 && input.is_empty() => {
                return Some(json!({
                    "mime":"image/gif","extension":"gif","width":width,"height":height,
                    "hasAlpha":alpha,"frames":frames,"duration_ms":duration
                }));
            }
            _ => return None,
        }
    }
}
