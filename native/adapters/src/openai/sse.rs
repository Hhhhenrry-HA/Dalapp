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
            if line.starts_with(':') || line.starts_with("id:") {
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
