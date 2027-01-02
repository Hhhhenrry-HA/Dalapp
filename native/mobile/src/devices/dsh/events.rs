//! A DSH WebView observation has no executor or approval capability. Only
//! completion counters and live attention kinds survive between packets.
use super::{Error, Result, Value, field, fingerprint};
use serde::Serialize;
use std::collections::{BTreeMap, BTreeSet};

#[derive(Serialize)]
#[serde(rename_all = "snake_case")]
enum DshNoticeKind {
    Dismiss,
    Attention,
    Error,
    Ended,
}

#[derive(Serialize)]
struct DshNoticeAction {
    tag: String,
    kind: DshNoticeKind,
}

#[derive(Default, Serialize)]
pub(super) struct DshNoticeActions {
    actions: Vec<DshNoticeAction>,
}

pub(in crate::devices) struct Watch {
    device: String,
    baseline: bool,
    turns: BTreeMap<String, u64>,
    pending: BTreeSet<String>,
    shown: BTreeSet<String>,
}

impl Watch {
    pub(super) fn new(root: &str) -> Self {
        Self {
            device: fingerprint(root),
            baseline: false,
            turns: BTreeMap::new(),
            pending: BTreeSet::new(),
            shown: BTreeSet::new(),
        }
    }
    pub(super) fn device(&self) -> &str {
        &self.device
    }
    fn tag(&self, session: &str, attention: bool) -> String {
        fingerprint(&format!("{}:{attention}:{session}", self.device))
    }
    fn sync(&mut self, foreground: bool, mut actions: Vec<DshNoticeAction>) -> DshNoticeActions {
        for tag in self.shown.difference(&self.pending) {
            actions.push(DshNoticeAction {
                tag: tag.clone(),
                kind: DshNoticeKind::Dismiss,
            });
        }
        self.shown.retain(|tag| self.pending.contains(tag));
        if !foreground {
            for tag in self.pending.difference(&self.shown) {
                actions.push(DshNoticeAction {
                    tag: tag.clone(),
                    kind: DshNoticeKind::Attention,
                });
            }
            self.shown.clone_from(&self.pending);
        }
        DshNoticeActions { actions }
    }
    pub(super) fn close(&mut self) -> DshNoticeActions {
        self.turns.clear();
        self.pending.clear();
        self.baseline = false;
        self.sync(true, vec![])
    }
    pub(super) fn receive(
        &mut self,
        foreground: bool,
        packet: Option<&str>,
    ) -> Result<DshNoticeActions> {
        let mut actions = vec![];
        let Some(raw) = packet else {
            return Ok(self.sync(foreground, actions));
        };
        if raw.len() > 4096 {
            return Err(Error::Invalid);
        }
        let event: Value = serde_json::from_str(raw).map_err(|_| Error::Invalid)?;
        let kind = field(&event, "type")?;
        if kind == "disconnected" {
            return Ok(self.close());
        }
        if kind == "baseline" {
            self.turns.clear();
            self.baseline = true;
            return Ok(self.sync(foreground, actions));
        }
        let session = field(&event, "sessionId")?;
        if session.is_empty()
            || session.len() > 512
            || session.chars().any(|c| c.is_whitespace() || c.is_control())
        {
            return Err(Error::Invalid);
        }
        match kind {
            "changed" | "baseline-record" if self.baseline => {
                let turn = event["turn"].as_u64().ok_or(Error::Invalid)?;
                let failed = event["failed"].as_bool().ok_or(Error::Invalid)?;
                let last = self.turns.entry(session.to_owned()).or_default();
                if turn > *last {
                    *last = turn;
                    if kind == "changed" && !foreground {
                        actions.push(DshNoticeAction {
                            tag: self.tag(session, false),
                            kind: if failed {
                                DshNoticeKind::Error
                            } else {
                                DshNoticeKind::Ended
                            },
                        });
                    }
                }
            }
            "pending" => {
                let pending = event["pending"].as_array().ok_or(Error::Invalid)?;
                if pending.iter().any(|k| k != "approval" && k != "question") {
                    return Err(Error::Invalid);
                }
                let tag = self.tag(session, true);
                if pending.is_empty() {
                    self.pending.remove(&tag);
                } else {
                    self.pending.insert(tag);
                }
            }
            "unobserved" => {
                let tag = self.tag(session, true);
                self.pending.remove(&tag);
            }
            "changed" | "baseline-record" => (),
            _ => return Err(Error::Invalid),
        }
        Ok(self.sync(foreground, actions))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn reconnect_and_foreground_do_not_replay_notices() {
        let mut watch = Watch::new("https://a.example/");
        let mut send = |packet: Value, foreground: bool| {
            let actions = watch
                .receive(foreground, Some(&packet.to_string()))
                .unwrap();
            serde_json::to_value(actions).unwrap()["actions"].clone()
        };
        let turn = |ty: &str, n: u64| json!({"type":ty,"sessionId":"work","turn":n,"failed":false});
        let pending = json!({"type":"pending","sessionId":"work","pending":["approval"]});
        assert_eq!(send(json!({"type":"baseline"}), false), json!([]));
        assert_eq!(send(turn("baseline-record", 1), false), json!([]));
        assert_eq!(send(turn("changed", 2), true), json!([]));
        assert_eq!(send(turn("changed", 2), false), json!([]));
        assert_eq!(send(turn("changed", 3), false)[0]["kind"], "ended");
        assert_eq!(send(pending.clone(), true), json!([]));
        let card = send(pending.clone(), false);
        assert_eq!(card[0]["kind"], "attention");
        assert_eq!(send(pending, false), json!([]));
        let cleared = send(json!({"type":"disconnected"}), false);
        assert_eq!(cleared[0]["kind"], "dismiss");
        assert_eq!(cleared[0]["tag"], card[0]["tag"]);
        assert_eq!(send(turn("changed", 5), false), json!([]));
        assert_eq!(send(json!({"type":"baseline"}), false), json!([]));
        assert_eq!(send(turn("baseline-record", 5), false), json!([]));
        assert_eq!(send(turn("changed", 5), false), json!([]));
    }
}
