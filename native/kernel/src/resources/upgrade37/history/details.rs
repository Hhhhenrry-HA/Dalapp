//! One-way projection of 37's visible history. No provider payload, tool
//! dispatch, approval, continuation token or request-log secret belongs here.
use super::{Connection, Error, Message, Result};
use rusqlite::{OptionalExtension, params};
use serde::Serialize;
use serde_json::Value;

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum Entry {
    Tool {
        at: i64,
        call_id: Option<String>,
        finished: Option<i64>,
        name: Option<String>,
        arguments: Option<String>,
        workspace: Option<String>,
        result: Option<String>,
        outcome: &'static str,
    },
    Notice {
        at: i64,
        text: String,
        review: bool,
        translation: Option<String>,
    },
    Translated {
        at: i64,
        original: String,
        translation: String,
    },
}

struct Exchange {
    request: String,
    at: i64,
    question: String,
    translation: Option<String>,
    entries: Vec<Entry>,
    // Tool IDs are scoped to one assistant response; providers may reuse a
    // call ID in the next response, even within the same user question.
    batch: Vec<(String, usize)>,
}

fn translated(message: &Message) -> Option<String> {
    message
        .translation
        .as_ref()
        .filter(|text| !text.trim().is_empty())
        .cloned()
}

impl Exchange {
    fn calls(&mut self, message: &Message) {
        self.batch.clear();
        let Some(calls) = message.tool_calls.as_array() else {
            self.entries.push(Entry::Tool {
                at: message.created_at,
                call_id: None,
                finished: None,
                name: None,
                arguments: None,
                workspace: None,
                result: None,
                outcome: "unknown",
            });
            return;
        };
        for call in calls {
            if let Some(id) = call["id"].as_str().filter(|id| !id.is_empty()) {
                self.batch.push((id.to_owned(), self.entries.len()));
            }
            self.entries.push(Entry::Tool {
                at: message.created_at,
                call_id: call["id"].as_str().map(str::to_owned),
                finished: None,
                name: call["name"].as_str().map(str::to_owned),
                arguments: call["argumentsJson"].as_str().map(str::to_owned),
                workspace: call["workspace"]["name"].as_str().map(str::to_owned),
                result: None,
                outcome: "unknown",
            });
        }
    }

    fn receipt(&mut self, message: &Message) {
        let outcome = match message.tool_status.as_deref() {
            _ if message.requires_review => "unknown",
            Some("FAILED") => "failed",
            Some("SKIPPED") => "skipped",
            Some("STOPPED") => "stopped",
            Some("SUCCEEDED") if !message.is_error => "confirmed",
            None if message.is_error => "failed",
            _ => "unknown",
        };
        let mut matches = self
            .batch
            .iter()
            .filter(|(id, _)| Some(id) == message.tool_call_id.as_ref());
        if let Some((_, index)) = matches.next()
            && matches.next().is_none()
            && let Entry::Tool {
                name,
                result,
                finished,
                outcome: status,
                ..
            } = &mut self.entries[*index]
            && result.is_none()
            && (name.is_none() || message.tool_name.is_none() || *name == message.tool_name)
        {
            if name.is_none() {
                *name = message.tool_name.clone();
            }
            *result = Some(message.content.clone());
            *finished = Some(message.created_at);
            *status = outcome;
            return;
        }
        // An orphaned receipt remains readable without being attributed to a
        // different invocation, even when the two tool names are identical.
        self.entries.push(Entry::Tool {
            at: message.created_at,
            call_id: message.tool_call_id.clone(),
            finished: Some(message.created_at),
            name: message.tool_name.clone(),
            arguments: None,
            workspace: None,
            result: Some(message.content.clone()),
            outcome,
        });
    }
}

pub(super) struct Ledger<'a> {
    db: &'a Connection,
    who: &'a str,
    current: Option<Exchange>,
}

impl<'a> Ledger<'a> {
    pub(super) fn new(db: &'a Connection, who: &'a str) -> Self {
        Self {
            db,
            who,
            current: None,
        }
    }

    pub(super) fn push(&mut self, message: &Message) -> Result<()> {
        if message.role == "USER" {
            self.finish()?;
            self.current = Some(Exchange {
                request: super::request(self.who, &message.id),
                at: message.created_at,
                question: message.content.clone(),
                translation: translated(message),
                entries: Vec::new(),
                batch: Vec::new(),
            });
            return Ok(());
        }
        let Some(turn) = self.current.as_mut() else {
            return Ok(());
        };
        match message.role.as_str() {
            "TOOL" => turn.receipt(message),
            "ASSISTANT" | "NOTICE" => {
                if message.role == "ASSISTANT" {
                    turn.calls(message);
                }
                if message.is_error || message.requires_review {
                    turn.entries.push(Entry::Notice {
                        at: message.created_at,
                        text: message.content.clone(),
                        review: message.requires_review,
                        translation: translated(message),
                    });
                } else if message.role == "ASSISTANT"
                    && let Some(translation) = translated(message)
                    && !message.content.trim().is_empty()
                {
                    turn.entries.push(Entry::Translated {
                        at: message.created_at,
                        original: message.content.clone(),
                        translation,
                    });
                }
            }
            _ => {}
        }
        Ok(())
    }

    pub(super) fn finish(&mut self) -> Result<()> {
        let Some(mut turn) = self.current.take() else {
            return Ok(());
        };
        if turn.entries.is_empty() && turn.translation.is_none() {
            return Ok(());
        }
        let Some((seq, run, answer)) = self
            .db
            .prepare_cached(
                "SELECT m.seq,r.id,a.text FROM grants g JOIN runs r ON r.origin=g.id
             JOIN chat_turns t ON t.run=r.id JOIN messages m ON m.run=r.id
             LEFT JOIN chat_answers a ON a.run=r.id
             WHERE g.scope='owner' AND r.request=? AND r.assistant=? AND m.assistant=r.assistant
               AND r.scope=0 AND t.edited=0 AND t.root=t.run AND NOT m.reply
               AND m.created_ms=? AND m.content=?",
            )?
            .query_row(
                params![turn.request, self.who, turn.at, turn.question],
                |row| {
                    Ok((
                        row.get::<_, i64>(0)?,
                        row.get::<_, i64>(1)?,
                        row.get::<_, Option<String>>(2)?,
                    ))
                },
            )
            .optional()?
        else {
            return Ok(());
        };
        let save =
            |line: &str, text: &str, translation: &str| -> Result<()> {
                self.db.execute(
                "INSERT INTO chat_translations(question,line,source,operation,outcome,translated)
                 VALUES(?,?,?,?,'confirmed',?) ON CONFLICT(question,line) DO NOTHING",
                params![seq,line,crate::digest(text.as_bytes()),crate::unique()?,translation],
            )?;
                Ok(())
            };
        if let Some(translation) = turn.translation {
            save("question", &turn.question, &translation)?;
        }
        // 38 combined multiple assistant fragments into one answer. Never
        // label a single translated fragment as the whole answer.
        if let Some(index) = turn.entries.iter().position(|e| {
            matches!(e,
            Entry::Translated {original,..} if Some(original) == answer.as_ref())
        }) && let Entry::Translated {
            original,
            translation,
            ..
        } = turn.entries.remove(index)
        {
            save("answer", &original, &translation)?;
        }
        if !turn.entries.is_empty() {
            self.db.execute(
                "INSERT INTO chat_history_details(question,run,entries) VALUES(?,?,?)
                 ON CONFLICT(question) DO NOTHING",
                params![
                    seq,
                    run,
                    serde_json::to_string(&turn.entries).map_err(|_| Error::Storage)?
                ],
            )?;
        }
        Ok(())
    }
}
