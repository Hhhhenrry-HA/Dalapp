//! The remote dialog shows visible text only. The owner may also request
//! translations, the current plan and the last applicable context reading.
use crate::Core;
use dalapp_kernel::{Error, Phase, Result, Target, chat, resources::Audience};
use serde::{Deserialize, Serialize};

#[derive(Clone, Serialize, Deserialize)]
pub struct DialogAddition {
    pub text: String,
    fragment: Option<String>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct DialogTurn {
    pub seq: i64,
    pub run: Option<i64>,
    pub question: String,
    pub additions: Vec<DialogAddition>,
    #[serde(default)]
    pub files: bool,
    pub phase: Option<Phase>,
    pub answer: Option<String>,
    pub answered: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub notes: Option<chat::DialogNotes>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub actions: Option<DialogActions>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub partial: bool,
}

/// Offers are computed only for the owner's current display, not saved in
/// the encrypted mailbox or included in an invited member's projection.
#[derive(Clone, Serialize, Deserialize)]
pub struct DialogActions {
    question: Option<chat::Translate>,
    answer: Option<chat::Translate>,
    stop: Option<i64>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct DialogContext {
    units: u32,
    limit: usize,
    trigger: Option<usize>,
}

#[derive(Clone, Serialize, Deserialize)]
pub struct DialogPage {
    pub records: Vec<DialogTurn>,
    pub next: Option<chat::Cursor>,
    pub selection: i64,
    pub policy: i64,
    pub history: i64,
    pub ready: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub context: Option<DialogContext>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub partial: bool,
}

impl DialogPage {
    pub fn owner_view(mut self) -> Self {
        for (index, record) in self.records.iter_mut().enumerate() {
            let Some(notes) = &record.notes else { continue };
            let translate = |text: &str, key: Option<String>| {
                if !self.ready || text.trim().is_empty() {
                    return None;
                }
                Some(chat::Translate {
                    seq: record.seq,
                    version: record.run,
                    selection: self.selection,
                    line: key?,
                })
            };
            record.actions = Some(DialogActions {
                question: translate(&record.question, notes.question_action()),
                answer: translate(record.answer.as_deref().unwrap_or_default(), notes.answer_action()),
                stop: record.run.filter(|_| index == 0 && matches!(record.phase,
                    Some(Phase::Accepted | Phase::Requesting | Phase::Writing | Phase::AwaitingApproval))),
            });
        }
        self
    }

    pub fn running(&self) -> bool {
        self.records
            .first()
            .and_then(|r| r.phase)
            .is_some_and(Phase::running)
    }
}

impl crate::Resident {
    /// Project just the visitor dialog accepted by both LAN clients. Do not
    /// expose owner notes, actions, attachments or the phone's run identifiers.
    pub fn visitor_dialog(
        &self,
        target: Target,
        after: Option<chat::Cursor>,
        send: bool,
    ) -> Result<crate::generated::web::VisitDialog> {
        use crate::generated::web::{Line, Turn, VisitDialog};
        use serde_json::{from_value, json};
        let _gate = self.core.gate.read().map_err(|_| Error::Poisoned)?;
        if self.stopping().load(std::sync::atomic::Ordering::Acquire) {
            return Err(Error::Stale);
        }
        let (page, writable) = self.core.peer_dialog(target, after, None, false)?;
        let mut records = Vec::with_capacity(page.records.len());
        for row in page.records {
            let mut lines: Vec<_> = std::iter::once(row.question)
                .chain(row.additions.into_iter().map(|part| part.text))
                .map(|text| Line { user: Some(true), text, attachments: None })
                .collect();
            if let Some(text) = row.answer {
                lines.push(Line { user: None, text, attachments: None });
            }
            records.push(Turn {
                seq: row.seq,
                run: None,
                phase: from_value(json!(row.phase)).map_err(|_| Error::Content)?,
                lines,
                exports: None,
                products: None,
            });
        }
        Ok(VisitDialog {
            records,
            next: from_value(json!(page.next)).map_err(|_| Error::Content)?,
            history: page.history,
            selection: page.selection,
            policy: page.policy,
            ready: page.ready,
            writable,
            send,
        })
    }
}

impl Core {
    pub(super) fn peer_dialog(
        &self,
        target: Target,
        after: Option<chat::Cursor>,
        focus: Option<(i64, i64)>,
        owner_notes: bool,
    ) -> Result<(DialogPage, bool)> {
        let (h, k) = (&self.home, &self.owner);
        let page = match (focus, after) {
            (Some((seq, revision)), None) => h.history_at(k, &target, seq, revision)?,
            (None, cursor) => h.history(k, &target, "", cursor.as_ref(), 8)?,
            _ => return Err(Error::Invalid),
        };
        let view = h.composer(k, &target)?;
        if page.revision != view.history_epoch {
            return Err(Error::Stale);
        }
        let mut context = None;
        if owner_notes
            && let Some(selected) = &view.selected
            && selected.model.token_budget
            && let Some(last) = page.records.first()
            && last.service.as_ref() == Some(&selected.service)
            && last.model.as_ref() == Some(&selected.model.name)
            && let Some(usage) = &last.usage
            && matches!(usage.source, chat::UsageSource::Reported)
            && let Some(units) = usage.counts.input
        {
            context = Some(DialogContext {
                units,
                limit: view.input_limit,
                trigger: view.trigger,
            });
        }
        let mut records = Vec::with_capacity(page.records.len());
        for record in page.records {
            let files = match record.version {
                Some(run) if record.has_reply => {
                    self.resources()
                        .released_files(&target, run, Audience::Private)?
                }
                _ => false,
            };
            let phase = match record.version {
                Some(run) if record.answer.is_none() && !record.has_reply => {
                    Some(h.status(k, run)?.phase)
                }
                _ => None,
            };
            let notes = owner_notes
                .then(|| h.dialog_notes(k, &target, &record))
                .transpose()?;
            records.push(DialogTurn {
                seq: record.seq,
                run: record.version,
                question: record.question,
                additions: record
                    .additions
                    .into_iter()
                    .map(|a| DialogAddition {
                        text: a.text,
                        fragment: a.fragment,
                    })
                    .collect(),
                files,
                phase,
                answered: record.has_reply || record.answer.is_some(),
                answer: record.answer,
                notes,
                actions: None,
                partial: false,
            });
        }
        Ok((DialogPage {
            records,
            next: page.next,
            selection: view.revision,
            policy: view.policy,
            history: page.revision,
            ready: view.selected.is_some(),
            context,
            partial: false,
        }, view.writable))
    }
}
