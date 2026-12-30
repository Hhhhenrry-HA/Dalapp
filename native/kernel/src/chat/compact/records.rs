//! Citations address the owner's question sequence. Every call and all of
//! its results share one batch number within that question.
use super::super::{Message, attachments, history, input};
use crate::{Error, Phase, Result, archive};
use rusqlite::{Connection, OptionalExtension, params};
use std::path::Path;

pub(crate) fn numbered(seq: i64, raw: &str) -> String {
    format!("#{seq} {raw}")
}

pub(super) fn previous(text: &str) -> String {
    format!("Previous notes (records):\n{text}")
}

pub(super) struct Entry {
    pub seq: i64,
    pub text: String,
}

pub(super) fn lines<'a>(
    seq: i64,
    messages: impl IntoIterator<Item = &'a Message>,
    mut batch: usize,
) -> Result<Vec<Entry>> {
    let mut out: Vec<Entry> = Vec::new();
    for message in messages {
        let line = match message {
            Message::User(text) => format!("User: {text}"),
            Message::Assistant { calls, text, .. } if !calls.is_empty() => {
                batch += 1;
                let calls = serde_json::to_string(calls).map_err(|_| Error::Storage)?;
                format!("Batch {batch} Assistant: {text}\nCalls: {calls}")
            }
            Message::Assistant { text, .. } => format!("Assistant: {text}"),
            Message::Tool { id, value } => {
                let entry = out.last_mut().ok_or(Error::Storage)?;
                entry.text.push('\n');
                entry.text.push_str(&numbered(
                    seq,
                    &format!("Batch {batch} Result {id}: {value}"),
                ));
                continue;
            }
            Message::Summary(text) => previous(text),
            // The user's line already identifies each attachment. Never
            // transfer image data or model-private reasoning to another model.
            Message::Image { .. } => continue,
        };
        out.push(Entry {
            seq,
            text: numbered(seq, &line),
        });
    }
    Ok(out)
}

/// Read the original private or personal work record, never a projected
/// summary, a replay token, a delegation or another assistant's journal.
pub(crate) fn original(db: &Connection, root: &Path, who: &str, seq: i64) -> Result<String> {
    let (run, question, mut answer, phase): (Option<i64>, String, Option<String>, Option<Phase>) = db
        .query_row(
            "SELECT run,question,answer,phase FROM chat_journal h WHERE assistant=? AND seq=?
             AND (scope=0 OR EXISTS(SELECT 1 FROM ch_work_turns w WHERE w.run=h.run AND w.handoff IS NULL))",
            params![who, seq],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    let mut messages = Vec::new();
    attachments::append(db, seq, None, question, None, &mut messages)?;
    if let Some(id) = run {
        for part in history::parts(db, id, input::read(db, id)?)? {
            match part {
                history::Part::Input(line) => line.present(db, seq, None, &mut messages)?,
                history::Part::Tools(batch) => messages.extend(batch.messages),
            }
        }
        if phase == Some(Phase::Delivered) {
            let version = archive::version(db, id, who)?;
            answer = Some(
                String::from_utf8(archive::sealed(root, &version)?).map_err(|_| Error::Content)?,
            );
        }
    }
    if let Some(text) = answer.filter(|s| !s.is_empty()) {
        messages.push(Message::Assistant {
            text,
            calls: vec![],
            reasoning: None,
        });
    }
    Ok(lines(seq, &messages, 0)?
        .into_iter()
        .map(|entry| entry.text)
        .collect::<Vec<_>>()
        .join("\n"))
}
