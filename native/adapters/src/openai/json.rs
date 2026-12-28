//! Bounded JSON projection. Never let a later object member replace an earlier one,
//! especially inside a fragmented tool argument or the envelope's completion id.
use super::{Format, Invalid, Limit, Result};
use serde::{
    Deserializer, Serialize,
    de::{self, DeserializeSeed, MapAccess, SeqAccess, Visitor},
};
use serde_json::{Map, Value};
use std::{fmt, io};

const DEPTH: u8 = 64;
const NODES: usize = 65536;

struct Output {
    bytes: Vec<u8>,
    limit: usize,
}

impl io::Write for Output {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        if bytes.len() > self.limit - self.bytes.len() {
            return Err(io::ErrorKind::FileTooLarge.into());
        }
        self.bytes.extend_from_slice(bytes);
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

pub(crate) fn bytes(value: &impl Serialize, limit: usize) -> Result<Vec<u8>> {
    let mut output = Output {
        bytes: Vec::new(),
        limit,
    };
    serde_json::to_writer(&mut output, value).map_err(|_| Limit)?;
    Ok(output.bytes)
}

// Requests may contain programmatically built trees, not just deserialized JSON.
pub(crate) fn check(value: &Value) -> Result<()> {
    fn walk(value: &Value, depth: u8, left: &mut usize) -> Result<()> {
        if depth == 0 || *left == 0 {
            return Err(Limit);
        }
        *left -= 1;
        match value {
            Value::Array(items) => items.iter().try_for_each(|v| walk(v, depth - 1, left)),
            Value::Object(items) => items.values().try_for_each(|v| walk(v, depth - 1, left)),
            _ => Ok(()),
        }
    }
    let mut left = NODES;
    walk(value, DEPTH, &mut left)
}

pub(crate) fn string(value: &Value, limit: usize) -> Result<String> {
    check(value)?;
    let wire = bytes(value, limit)?;
    if serde_json::from_slice::<Value>(&wire).map_err(|_| Invalid)? != *value {
        return Err(Invalid);
    }
    String::from_utf8(wire).map_err(|_| Invalid)
}

struct Reader<'a> {
    depth: u8,
    left: &'a mut usize,
}

impl Reader<'_> {
    fn child(&mut self) -> Reader<'_> {
        Reader {
            depth: self.depth - 1,
            left: self.left,
        }
    }
}

impl<'de> DeserializeSeed<'de> for Reader<'_> {
    type Value = Value;
    fn deserialize<D: Deserializer<'de>>(self, input: D) -> std::result::Result<Value, D::Error> {
        if self.depth == 0 || *self.left == 0 {
            return Err(de::Error::custom("JSON limit"));
        }
        *self.left -= 1;
        input.deserialize_any(self)
    }
}

impl<'de> Visitor<'de> for Reader<'_> {
    type Value = Value;

    fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
        f.write_str("JSON")
    }

    fn visit_map<A: MapAccess<'de>>(mut self, mut map: A) -> std::result::Result<Value, A::Error> {
        let mut out = Map::new();
        while let Some(key) = map.next_key::<String>()? {
            if out.contains_key(&key) {
                return Err(de::Error::custom("duplicate key"));
            }
            out.insert(key, map.next_value_seed(self.child())?);
        }
        Ok(Value::Object(out))
    }

    fn visit_seq<A: SeqAccess<'de>>(
        mut self,
        mut items: A,
    ) -> std::result::Result<Value, A::Error> {
        let mut out = Vec::new();
        while let Some(item) = items.next_element_seed(self.child())? {
            out.push(item);
        }
        Ok(Value::Array(out))
    }

    fn visit_str<E>(self, v: &str) -> std::result::Result<Value, E> {
        Ok(v.into())
    }
    fn visit_bool<E>(self, v: bool) -> std::result::Result<Value, E> {
        Ok(v.into())
    }
    fn visit_u64<E>(self, v: u64) -> std::result::Result<Value, E> {
        Ok(v.into())
    }
    fn visit_i64<E>(self, v: i64) -> std::result::Result<Value, E> {
        Ok(v.into())
    }
    fn visit_f64<E: de::Error>(self, v: f64) -> std::result::Result<Value, E> {
        // serde_json falls back to f64 for out-of-range integers. Do not round a tool id.
        if v.abs() >= (1_u64 << 53) as f64 {
            return Err(E::custom("lossy number"));
        }
        Ok(v.into())
    }
    fn visit_unit<E>(self) -> std::result::Result<Value, E> {
        Ok(Value::Null)
    }
}

fn parse(input: &str) -> Result<Value> {
    let mut stream = serde_json::Deserializer::from_str(input);
    let mut left = NODES;
    let value = Reader {
        depth: DEPTH,
        left: &mut left,
    }
    .deserialize(&mut stream)
    .map_err(|e| if e.is_data() { Invalid } else { Format })?;
    stream.end().map_err(|_| Invalid)?;
    Ok(value)
}

pub(crate) fn event(input: &str) -> Result<Value> {
    parse(input).map_err(|_| Invalid)
}

/// Only called after an acknowledged, structurally complete tool turn.
pub(crate) fn arguments(input: &str) -> Result<Value> {
    let value = parse(input)?;
    if !value.is_object() {
        return Err(Format);
    }
    Ok(value)
}

pub(crate) fn optional(value: &Value) -> Result<Option<&str>> {
    match value {
        Value::Null => Ok(None),
        Value::String(s) => Ok(Some(s)),
        _ => Err(Invalid),
    }
}

pub(crate) fn fields(value: &Value, allowed: &[&str]) -> Result<()> {
    if value
        .as_object()
        .ok_or(Invalid)?
        .keys()
        .any(|k| !allowed.contains(&k.as_str()))
    {
        return Err(Invalid);
    }
    Ok(())
}
