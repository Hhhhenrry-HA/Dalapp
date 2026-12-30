//! A DSH WebView observation has no executor or approval capability. Only
//! completion counters and live attention kinds survive between packets.
use super::{Error, Result, Value, field, fingerprint, json};
use std::collections::{BTreeMap, BTreeSet};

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
    fn tag(&self, session: &str, attention: bool) -> String {
        fingerprint(&format!("{}:{attention}:{session}", self.device))
    }
    fn sync(&mut self, foreground: bool, mut actions: Vec<Value>) -> Value {
        for tag in self.shown.difference(&self.pending) {
            actions.push(json!({"tag":tag,"kind":"dismiss"}));
        }
        self.shown.retain(|tag| self.pending.contains(tag));
        if !foreground {
            for tag in self.pending.difference(&self.shown) {
                actions.push(json!({"tag":tag,"kind":"attention"}));
            }
            self.shown.clone_from(&self.pending);
        }
        json!({"actions":actions})
    }
    pub(super) fn close(&mut self) -> Value {
        self.turns.clear();
        self.pending.clear();
        self.baseline = false;
        self.sync(true, vec![])
    }
    pub(super) fn receive(&mut self, request: &Value) -> Result<Value> {
        let foreground = request["foreground"].as_bool().ok_or(Error::Invalid)?;
        let mut actions = vec![];
        let Some(raw) = request["packet"].as_str() else {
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
                        let name = if failed { "error" } else { "ended" };
                        actions.push(json!({"tag":self.tag(session,false),"kind":name}));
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

    #[test]
    fn reconnect_and_foreground_do_not_replay_notices() {
        let mut watch = Watch::new("https://a.example/");
        let mut send = |packet: Value, foreground: bool| {
            let req = json!({"foreground":foreground,"packet":packet.to_string()});
            watch.receive(&req).unwrap()["actions"].clone()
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
