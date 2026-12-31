//! Frozen AndroidX PreferenceMap wire format written by 37. Only read the
//! primitive values, never initialize a writer or start DataStore migrations.
use super::{Error, Result};
use serde_json::{Value, json};
use std::{fs, path::Path};

fn take<'a>(bytes: &mut &'a [u8], size: usize) -> Result<&'a [u8]> {
    let (raw, rest) = bytes.split_at_checked(size).ok_or(Error::Content)?;
    *bytes = rest;
    Ok(raw)
}

fn number(bytes: &mut &[u8]) -> Result<u64> {
    let mut n = 0u64;
    for shift in (0..64).step_by(7) {
        let byte = take(bytes, 1)?[0];
        if shift == 63 && byte > 1 {
            return Err(Error::Content);
        }
        n |= u64::from(byte & 127) << shift;
        if byte < 128 {
            return Ok(n);
        }
    }
    Err(Error::Content)
}

fn data<'a>(bytes: &mut &'a [u8]) -> Result<&'a [u8]> {
    let n = usize::try_from(number(bytes)?).map_err(|_| Error::Content)?;
    take(bytes, n)
}
fn text(bytes: &mut &[u8]) -> Result<String> {
    std::str::from_utf8(data(bytes)?)
        .map(str::to_owned)
        .map_err(|_| Error::Content)
}

fn primitive(mut bytes: &[u8]) -> Result<Value> {
    let v = match number(&mut bytes)? {
        8 => json!(number(&mut bytes)? != 0),
        21 => json!(f32::from_le_bytes(
            take(&mut bytes, 4)?
                .try_into()
                .map_err(|_| Error::Content)?
        )),
        24 => json!(number(&mut bytes)? as i32),
        32 => json!(number(&mut bytes)? as i64),
        42 => Value::String(text(&mut bytes)?),
        57 => json!(f64::from_le_bytes(
            take(&mut bytes, 8)?
                .try_into()
                .map_err(|_| Error::Content)?
        )),
        // Sets and byte arrays have no consumers among 37's phone options.
        50 | 66 => {
            data(&mut bytes)?;
            Value::Null
        }
        _ => return Err(Error::Content),
    };
    if !bytes.is_empty() {
        return Err(Error::Content);
    }
    Ok(v)
}

pub(super) fn restore(scratch: &Path, files: &Path) -> Result<Value> {
    let sealed = scratch.join("preferences.pb");
    if !super::snapshot::present(&sealed)? {
        return Ok(json!({}));
    }
    match read(&sealed) {
        Err(Error::Content) => {
            // A damaged original may have been repaired after the failed
            // attempt. Do not replace the first sealed copy or follow links.
            let dir = files.join("datastore");
            let source = dir.join("dalapp_preferences.preferences_pb");
            if !super::snapshot::present(&dir)? || !super::snapshot::present(&source)? {
                return Err(Error::Content);
            }
            read(&source)
        }
        value => value,
    }
}

fn read(path: &Path) -> Result<Value> {
    let mut prefs = json!({});
    let raw = fs::read(path)?;
    let mut buf = &raw[..];
    while !buf.is_empty() {
        if number(&mut buf)? != 10 {
            return Err(Error::Content);
        }
        let mut entry = data(&mut buf)?;
        let mut key = None;
        let mut value = None;
        while !entry.is_empty() {
            match number(&mut entry)? {
                10 => key = Some(text(&mut entry)?),
                18 => value = Some(primitive(data(&mut entry)?)?),
                _ => return Err(Error::Content),
            }
        }
        prefs[key.ok_or(Error::Content)?] = value.ok_or(Error::Content)?;
    }
    Ok(prefs)
}
