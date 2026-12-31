//! One record at a time. Both limits include framing, comments and ignored SSE ids.
use super::{EVENT, Incomplete, Invalid, Limit, Result, WIRE};
use std::io::{BufRead, Read};

pub(crate) struct Events<R> {
    input: R,
    remaining: usize,
    event_limit: usize,
    line: Vec<u8>,
}

pub(crate) struct Event {
    pub name: Option<String>,
    pub data: String,
}

impl<R: BufRead> Events<R> {
    pub fn new(input: R) -> Self {
        Self::bounded(input, WIRE, EVENT)
    }

    pub(crate) fn bounded(input: R, remaining: usize, event_limit: usize) -> Self {
        Self {
            input,
            remaining,
            event_limit,
            line: Vec::new(),
        }
    }

    // Some relays answer a streaming request with the full JSON response.
    // Decide from the body once, before consuming any SSE data. Never retry the
    // POST and never wait for the connection to close after a complete object.
    pub(crate) fn document(&mut self) -> Result<Option<serde_json::Value>> {
        if self.input.fill_buf().map_err(|_| Incomplete)?.first() == Some(&0xef) {
            let mut mark = [0; 3];
            self.input.read_exact(&mut mark).map_err(|_| Incomplete)?;
            if mark != [0xef, 0xbb, 0xbf] {
                return Err(Invalid);
            }
            super::charge(&mut self.remaining, mark.len())?;
        }
        loop {
            let buf = self.input.fill_buf().map_err(|_| Incomplete)?;
            let Some(&first) = buf.first() else {
                return Err(Incomplete);
            };
            if first == b'{' {
                break;
            }
            if !first.is_ascii_whitespace() {
                return Ok(None);
            }
            let n = buf.iter().take_while(|c| c.is_ascii_whitespace()).count();
            super::charge(&mut self.remaining, n)?;
            self.input.consume(n);
        }
        // Only frame the top-level object here. The same bounded, duplicate-key
        // rejecting decoder as SSE validates all fields, nesting and escapes.
        let mut bytes = Vec::new();
        let (mut depth, mut quoted, mut escape) = (0usize, false, false);
        loop {
            let buf = self.input.fill_buf().map_err(|_| Incomplete)?;
            if buf.is_empty() {
                return Err(Incomplete);
            }
            super::charge(&mut self.remaining, buf.len())?;
            for (index, &byte) in buf.iter().enumerate() {
                if quoted {
                    if escape {
                        escape = false;
                    } else if byte == b'\\' {
                        escape = true;
                    } else if byte == b'"' {
                        quoted = false;
                    }
                } else if byte == b'"' {
                    quoted = true;
                } else if byte == b'{' {
                    depth += 1;
                } else if byte == b'}' {
                    depth -= 1;
                    if depth == 0 {
                        if !buf[index + 1..].iter().all(u8::is_ascii_whitespace) {
                            return Err(Invalid);
                        }
                        bytes.extend_from_slice(&buf[..=index]);
                        let raw = std::str::from_utf8(&bytes).map_err(|_| Invalid)?;
                        return super::json::event(raw).map(Some);
                    }
                }
            }
            bytes.extend_from_slice(buf);
            let size = buf.len();
            self.input.consume(size);
        }
    }

    pub fn next(&mut self) -> Result<Event> {
        let mut remaining = self.event_limit;
        let mut name = None;
        let mut data = String::new();
        let mut has_data = false;
        loop {
            self.line.clear();
            let cap = self.remaining.min(remaining);
            if cap == 0 {
                return Err(Limit);
            }
            let n = (&mut self.input)
                .take((cap + 1) as u64)
                .read_until(b'\n', &mut self.line)
                .map_err(|_| Incomplete)?;
            if n == 0 && remaining == self.event_limit {
                return Err(super::Eof);
            }
            if n > cap {
                return Err(Limit);
            }
            self.remaining -= n;
            remaining -= n;
            // A transport cut (including halfway through a code point) isn't a complete bad event.
            let line = self.line.strip_suffix(b"\n").ok_or(Incomplete)?;
            let line = std::str::from_utf8(line.strip_suffix(b"\r").unwrap_or(line))
                .map_err(|_| Invalid)?;
            if line.contains('\r') {
                return Err(Invalid);
            }
            if line.is_empty() {
                if has_data {
                    return Ok(Event { name, data });
                }
                if name.is_some() {
                    return Err(Invalid);
                }
                remaining = self.event_limit;
                continue;
            }
            if line.starts_with(':') || line.starts_with("id:") || line.starts_with("retry:") {
                continue;
            }
            let (key, value) = line.split_once(':').ok_or(Invalid)?;
            let value = value.strip_prefix(' ').unwrap_or(value);
            match key {
                "data" => {
                    if has_data {
                        data.push('\n');
                    }
                    data.push_str(value);
                    has_data = true;
                }
                "event" if name.is_none() => name = Some(value.to_owned()),
                _ => return Err(Invalid),
            }
        }
    }
}
