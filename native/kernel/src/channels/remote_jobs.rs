//! A desktop commissions work through an existing, owner-authorized link.
//! Its reply is serialized only at the tool boundary; terminal results use the
//! same projection on first receipt and after reopening the desktop vault.
use super::*;
use serde::{Deserialize, Serialize};

/// A linked commission as the issuing member sees it.
#[derive(Deserialize, Serialize)]
pub struct CommissionView {
    pub phase: Phase,
    pub active: bool,
    pub answer: Option<String>,
}

/// A lookup miss is not a run. Only the external reply and persisted desktop
/// receipt carry the fixed inactive/null fields of the commission protocol.
pub enum AssignmentStatus {
    Commission(CommissionView),
    Missing,
}

impl AssignmentStatus {
    pub fn active(&self) -> bool {
        matches!(self, Self::Commission(view) if view.active)
    }
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "phase", rename_all = "snake_case")]
enum LookupMiss {
    Missing { active: bool, answer: () },
}

impl Serialize for AssignmentStatus {
    fn serialize<S: serde::Serializer>(
        &self,
        serializer: S,
    ) -> std::result::Result<S::Ok, S::Error> {
        match self {
            Self::Commission(view) => view.serialize(serializer),
            Self::Missing => LookupMiss::Missing {
                active: false,
                answer: (),
            }
            .serialize(serializer),
        }
    }
}

impl<'de> Deserialize<'de> for AssignmentStatus {
    fn deserialize<D: serde::Deserializer<'de>>(
        deserializer: D,
    ) -> std::result::Result<Self, D::Error> {
        #[derive(Deserialize)]
        #[serde(untagged)]
        enum Reply {
            Commission(CommissionView),
            Miss(LookupMiss),
        }
        match Reply::deserialize(deserializer)? {
            Reply::Commission(view) if view.active == view.phase.occupies_slot() => {
                Ok(Self::Commission(view))
            }
            Reply::Commission(_) => Err(serde::de::Error::custom("inconsistent commission phase")),
            Reply::Miss(LookupMiss::Missing { active: false, .. }) => Ok(Self::Missing),
            Reply::Miss(_) => Err(serde::de::Error::custom("active commission without a run")),
        }
    }
}

// Keep the commission-results v1 shape. In particular, confirmed status may
// have answer:null, revocation has no answer, and the sender owns the receipt.
#[derive(Serialize, Deserialize)]
#[serde(untagged)]
pub enum RecordedJobResult {
    Confirmed {
        #[serde(flatten)]
        status: AssignmentStatus,
        receipt: String,
        sender: String,
    },
    Revoked {
        phase: RevokedPhase,
        active: bool,
        receipt: String,
        sender: Option<String>,
    },
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RevokedPhase {
    Revoked,
}

impl RecordedJobResult {
    pub fn revoked(receipt: &str, sender: Option<String>) -> Self {
        Self::Revoked {
            phase: RevokedPhase::Revoked,
            active: false,
            receipt: receipt.to_owned(),
            sender,
        }
    }

    pub fn matches(&self, expected: &str, assistant: &str) -> bool {
        match self {
            Self::Confirmed {
                sender, receipt, ..
            } => sender == assistant && receipt == expected,
            Self::Revoked {
                sender,
                receipt,
                active,
                ..
            } => !*active && sender.as_deref() == Some(assistant) && receipt == expected,
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum WaitingPhase {
    Unconfirmed,
}

#[derive(Serialize)]
pub struct WaitingJobResult {
    receipt: String,
    active: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    phase: Option<WaitingPhase>,
}

#[derive(Serialize)]
#[serde(untagged)]
pub enum RemoteJobResult {
    Recorded(RecordedJobResult),
    Waiting(WaitingJobResult),
}

impl RemoteJobResult {
    pub fn waiting(receipt: String) -> Self {
        Self::Waiting(WaitingJobResult {
            receipt,
            active: true,
            phase: None,
        })
    }

    pub fn unconfirmed(receipt: String) -> Self {
        Self::Waiting(WaitingJobResult {
            receipt,
            active: true,
            phase: Some(WaitingPhase::Unconfirmed),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn lookup_miss_survives_storage_but_does_not_authorize_another_sender() {
        let value =
            json!({"phase":"missing","active":false,"answer":null,"receipt":"r","sender":"a"});
        let result: RecordedJobResult = serde_json::from_value(value.clone()).unwrap();
        assert!(result.matches("r", "a"));
        assert!(!result.matches("other", "a"));
        assert!(!result.matches("r", "b"));
        assert_eq!(serde_json::to_value(result).unwrap(), value);
        let contradictory = json!({"phase":"missing","active":true,"answer":null});
        assert!(serde_json::from_value::<AssignmentStatus>(contradictory).is_err());
    }
}
