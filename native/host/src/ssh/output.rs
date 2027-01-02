//! Each command holds a bounded prefix and tail in memory; offsets refer to
//! the raw byte stream, including skipped bytes and incomplete UTF-8.
use serde_json::{Value, json};
use std::collections::VecDeque;

const HALF: usize = 512 << 10;

#[derive(Default)]
pub(super) struct Output {
    head: Vec<u8>,
    tail: VecDeque<u8>,
    count: u64,
}

impl Output {
    pub fn push(&mut self, bytes: &[u8]) {
        self.count += bytes.len() as u64;
        let split = bytes.len().min(HALF - self.head.len());
        self.head.extend_from_slice(&bytes[..split]);
        self.tail.extend(&bytes[split..]);
        self.tail.drain(..self.tail.len().saturating_sub(HALF));
    }

    pub fn page(&self, offset: u64, limit: usize, ended: bool) -> Value {
        let end = self.head.len() as u64;
        let tail = self.count - self.tail.len() as u64;
        let mut start = offset;
        let mut data = Vec::with_capacity(limit);
        if start < end {
            data.extend(self.head[start as usize..].iter().take(limit).copied());
        } else if start < tail {
            start = tail;
        }
        let next = start + data.len() as u64;
        if next >= tail && next < self.count {
            let mut index = (next - tail) as usize;
            if start == tail && end < tail {
                while index < 3 && self.tail[index] & 0xc0 == 0x80 {
                    index += 1;
                    start += 1;
                }
            }
            data.extend(
                self.tail
                    .iter()
                    .skip(index)
                    .take(limit - data.len())
                    .copied(),
            );
        }
        let last = ended && start + data.len() as u64 == self.count;
        if !last {
            let mut pos = 0;
            while let Err(error) = std::str::from_utf8(&data[pos..]) {
                pos += error.valid_up_to();
                if let Some(bad) = error.error_len() {
                    pos += bad;
                } else {
                    data.truncate(pos);
                    break;
                }
            }
        }
        if start < end && data.is_empty() && end < tail {
            let mut after = self.page(tail, limit, ended);
            after["skippedBytes"] = json!(after["offset"].as_u64().unwrap_or(tail) - offset);
            return after;
        }
        json!({"text":String::from_utf8_lossy(&data), "offset":start, "nextOffset":start.saturating_add(data.len() as u64),
            "totalBytes":self.count,"skippedBytes":start - offset})
    }

    pub fn preview(&self, ended: bool) -> (Value, Value) {
        let page = self.page(0, 4096, ended);
        (
            page["text"].clone(),
            json!({"totalBytes":self.count, "storedBytes":self.head.len()+self.tail.len(),
            "omittedBytes":self.count - page["nextOffset"].as_u64().unwrap_or(0)}),
        )
    }
}
