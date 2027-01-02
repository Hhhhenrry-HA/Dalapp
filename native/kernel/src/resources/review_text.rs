//! Presentation safety for owner decisions. Do not sanitize and approve a
//! different string: an unrepresentable action remains available for refusal.
use unicode_properties::{GeneralCategory, UnicodeGeneralCategory};

pub(crate) fn body(value: &str) -> bool {
    let mut chars = value.chars();
    while let Some(ch) = chars.next() {
        match ch {
            '\r' => {
                if chars.next() != Some('\n') {
                    return false;
                }
            }
            '\n' | '\t' => (),
            '\u{202a}'..='\u{202e}'
            | '\u{2066}'..='\u{2069}'
            | '\u{200e}'
            | '\u{200f}'
            | '\u{061c}' => return false,
            _ if ch.is_control() => return false,
            _ => (),
        }
    }
    true
}

pub(crate) fn command(value: &str) -> bool {
    body(value)
        && !value.chars().any(|c| {
            matches!(c, '\u{2028}' | '\u{2029}') || c.general_category() == GeneralCategory::Format
        })
}

pub(crate) fn label(value: &str) -> bool {
    !value.contains(['\n', '\t']) && command(value)
}

pub(super) fn json(value: &serde_json::Value) -> bool {
    use serde_json::Value;
    match value {
        Value::String(s) => body(s),
        Value::Array(items) => items.iter().all(json),
        Value::Object(fields) => fields.iter().all(|(key, item)| label(key) && json(item)),
        _ => true,
    }
}

/// The desktop resolves the actual script only after the kernel has checked
/// the command resource revision. Apply the same rules as for a shell review.
pub fn reviewable_command(name: &str, folder: &str, script: &str) -> bool {
    label(name) && label(folder) && command(script)
}
