//! The host runs one provider/tool step at a time. This controller owns the
//! input cut and the decision to continue. A screen is never an execution address.
use crate::{Credential, Error, Grant, Home, Result, Target, outbox};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::VecDeque;

#[derive(Default)]
pub(crate) struct Loop {
    run: String,
    assistant: String,
    steer: VecDeque<String>,
    later: VecDeque<String>,
    sealed: bool,
}

#[derive(Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum Action {
    Open,
    Offer {
        id: String,
        revision: i64,
        later: bool,
    },
    Next {
        finished: bool,
    },
    Changed,
    Close,
}

impl Loop {
    fn advance(&mut self, finished: bool) -> Result<Value> {
        if self.sealed {
            return Err(Error::Stale);
        }
        if let Some(id) = self.steer.pop_front() {
            return Ok(json!({"step":"steer","id":id}));
        }
        if !finished {
            return Ok(json!({"step":"model"}));
        }
        if let Some(id) = self.later.pop_front() {
            return Ok(json!({"step":"queued","id":id}));
        }
        self.sealed = true;
        Ok(json!({"step":"finish"}))
    }
}

impl Home {
    pub fn agent(
        &self,
        key: &Credential,
        target: &Target,
        address: &str,
        run: &str,
        event: Action,
    ) -> Result<Value> {
        let mut inner = self.state()?;
        Grant::owner(&inner.db, key)?;
        self.check_target(&inner.db, target)?;
        let owner = &target.assistant;
        if run.is_empty() || run.len() > 128 || address.len() > 128 {
            return Err(Error::Invalid);
        }
        if matches!(event, Action::Open) {
            if inner.loops.contains_key(address) {
                return Err(Error::Busy);
            }
            if address != owner {
                crate::jobs::require_run(inner.device(self)?, owner, address, run)?;
            }
            inner.loops.insert(
                address.into(),
                Loop {
                    run: run.into(),
                    assistant: owner.clone(),
                    ..Loop::default()
                },
            );
            return Ok(json!(true));
        }
        let lane = inner.loops.get(address).ok_or(Error::Stale)?;
        if lane.run != run || lane.assistant != *owner {
            return Err(Error::Stale);
        }
        if let Action::Offer {
            ref id, revision, ..
        } = event
        {
            if lane.sealed || lane.steer.contains(id) || lane.later.contains(id) {
                return Err(Error::Stale);
            }
            let row = outbox::find(inner.device(self)?, address, id)?.ok_or(Error::Missing)?;
            if row.revision != revision || row.state != outbox::Delivery::Ready {
                return Err(Error::Stale);
            }
        }
        let lane = inner.loops.get_mut(address).ok_or(Error::Stale)?;
        match event {
            Action::Open => Err(Error::Conflict),
            Action::Offer { id, later, .. } => {
                if later {
                    lane.later.push_back(id)
                } else {
                    lane.steer.push_back(id)
                }
                Ok(json!(true))
            }
            Action::Next { finished } => lane.advance(finished),
            Action::Changed => Ok(json!(!lane.steer.is_empty())),
            Action::Close => {
                inner.loops.remove(address);
                Ok(json!(true))
            }
        }
    }
}
