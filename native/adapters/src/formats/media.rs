mod gif;
use super::mp4;
use dalapp_kernel::{Error, Result, resources::MAX_FILE_BYTES};
use serde_json::{Value, json};
use std::io::Cursor;

const MAX_DECODED_BYTES: usize = 32 * 1024 * 1024;

pub(super) fn inspect(kind: &str, bytes: &[u8]) -> Result<Value> {
    if bytes.is_empty() || bytes.len() > MAX_FILE_BYTES {
        return Err(Error::Content);
    }
    match kind {
        "image" if bytes.starts_with(b"GIF") => gif::inspect(bytes),
        "image" => image(bytes),
        "audio" => wave(bytes).or_else(|| mp3(bytes)),
        "video" => mp4::inspect(bytes),
        _ => return Err(Error::Invalid),
    }
    .ok_or(Error::Content)
}

pub(super) fn image(bytes: &[u8]) -> Option<Value> {
    let mut options = png::DecodeOptions::default();
    options.set_ignore_checksums(false);
    options.set_skip_ancillary_crc_failures(false);
    options.set_ignore_text_chunk(true);
    options.set_ignore_iccp_chunk(true);
    let mut input = Cursor::new(bytes);
    let mut decoder = png::Decoder::new_with_options(&mut input, options);
    decoder.set_limits(png::Limits {
        bytes: MAX_DECODED_BYTES,
    });
    let header = decoder.read_header_info().ok()?;
    let (width, height) = (header.width, header.height);
    if width > 16_384 || height > 16_384 || width * height > 16_777_216 {
        return None;
    }
    let mut reader = decoder.read_info().ok()?;
    // Only still images. Never validate one frame and then return unchecked animation data.
    if reader.info().animation_control.is_some() || reader.output_buffer_size()? > MAX_DECODED_BYTES
    {
        return None;
    }
    let alpha = matches!(
        reader.info().color_type,
        png::ColorType::Rgba | png::ColorType::GrayscaleAlpha
    ) || reader.info().trns.is_some();
    while reader.next_row().ok()?.is_some() {}
    reader.finish().ok()?;
    if input.position() != bytes.len() as u64 {
        return None;
    }
    Some(
        json!({"mime":"image/png", "extension":"png","hasAlpha":alpha, "width":width, "height":height, "duration_ms":null}),
    )
}

fn le32(data: &[u8]) -> Option<u32> {
    Some(u32::from_le_bytes(data.get(..4)?.try_into().ok()?))
}

// Layer III frames, optionally enclosed by ID3 tags. A signature alone is
// insufficient: the whole file must consist of complete, playable frames.
fn mp3(mut data: &[u8]) -> Option<Value> {
    if data.starts_with(b"ID3") {
        let head = data.get(..10)?;
        if !(2..=4).contains(&head[3]) || head[6..].iter().any(|b| b & 128 != 0) {
            return None;
        }
        let size = head[6..]
            .iter()
            .fold(0usize, |n, &b| (n << 7) | usize::from(b));
        let footer = head[3] == 4 && head[5] & 16 != 0;
        data = data.get(10 + size + if footer { 10 } else { 0 }..)?;
    }
    let mut format = None;
    let mut samples = 0u64;
    while !data.is_empty() {
        if data.len() == 128 && data.starts_with(b"TAG") {
            break;
        }
        let [a, b, c, d] = *data.first_chunk::<4>()?;
        if a != 255 || b & 0xe6 != 0xe2 {
            return None;
        }
        let shift = match (b >> 3) & 3 {
            3 => 0,
            2 => 1,
            0 => 2,
            _ => return None,
        };
        let rate = *[44100usize, 48000, 32000].get(usize::from(c >> 2 & 3))? >> shift;
        let channels = if d >> 6 == 3 { 1 } else { 2 };
        if format
            .replace((rate, channels))
            .is_some_and(|prev| prev != (rate, channels))
        {
            return None;
        }
        let kbps = if shift == 0 {
            [
                32usize, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320,
            ]
        } else {
            [8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
        };
        let bitrate = *kbps.get(usize::from((c >> 4).checked_sub(1)?))?;
        let count = if shift == 0 { 1152usize } else { 576 };
        let size = count * 125 * bitrate / rate + usize::from(c >> 1 & 1);
        data = data.get(size..)?;
        samples += count as u64;
    }
    let (rate, channels) = format?;
    Some(
        json!({"mime":"audio/mpeg","extension":"mp3","channels":channels,"sample_rate":rate,
        "width":null,"height":null,"duration_ms": samples * 1000 / rate as u64}),
    )
}

fn wave(bytes: &[u8]) -> Option<Value> {
    let (header, mut rest) = bytes.split_at_checked(12)?;
    if !header.starts_with(b"RIFF")
        || !header.ends_with(b"WAVE")
        || le32(&header[4..])? as usize != bytes.len() - 8
    {
        return None;
    }
    let mut format = None;
    let mut data_size = None;
    while !rest.is_empty() {
        let (chunk, payload) = rest.split_at_checked(8)?;
        let size = le32(&chunk[4..])? as usize;
        let (data, next) = payload.split_at_checked(size)?;
        rest = next.get(size % 2..)?; // RIFF chunks are word aligned.
        match &chunk[..4] {
            b"fmt " if format.is_none() => format = Some(data),
            b"data" if format.is_some() && data_size.is_none() && size > 0 => {
                data_size = Some(size)
            }
            b"fmt " | b"data" => return None,
            _ => {}
        }
    }
    let fmt = format?;
    let data_size = data_size?;
    if !(fmt.len() == 16 || (fmt.len() == 18 && fmt[16..] == [0, 0])) || fmt[..2] != [1, 0] {
        return None;
    }
    let channels = u16::from_le_bytes(fmt[2..4].try_into().ok()?);
    let rate = le32(&fmt[4..])?;
    let byte_rate = le32(&fmt[8..])?;
    let block = u16::from_le_bytes(fmt[12..14].try_into().ok()?);
    let bits = u16::from_le_bytes(fmt[14..16].try_into().ok()?);
    if !(1..=8).contains(&channels)
        || !(1..=384_000).contains(&rate)
        || !matches!(bits, 8 | 16 | 24 | 32)
        || block != channels * (bits / 8)
        || byte_rate != rate * u32::from(block)
        || data_size % usize::from(block) != 0
    {
        return None;
    }
    let duration_ms = data_size as u64 * 1000 / u64::from(byte_rate);
    Some(
        json!({"mime":"audio/wav", "extension":"wav", "channels":channels,
        "sample_rate":rate, "bits_per_sample":bits, "width":null, "height":null, "duration_ms":duration_ms}),
    )
}
