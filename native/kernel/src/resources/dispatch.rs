//! The host never runs under the database mutex. Waiting and dispatch are distinct
//! durable boundaries. A receipt after revocation records the effect, not a release.
use super::{
    Control, Decision, Effect, Kind, MAX_FILE_BYTES, Outcome, Request, Resources, access, delivery,
    effects,
    tools::{Plan, Work},
};
use crate::{Error, Grant, Result, chat::ToolResult};
use rusqlite::{Connection, params};
use serde_json::{Value, json};

struct Attempt {
    state: &'static str,
    receipt: Option<String>,
}

enum Product {
    Local,
    Data(Value),
    Bytes(Vec<u8>),
}

impl Resources<'_> {
    pub(super) fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<Value> {
        if bytes.is_empty() || bytes.len() > MAX_FILE_BYTES {
            return Err(Error::Content);
        }
        let info = self.host.inspect(kind, bytes)?;
        if info["kind"] != kind
            || info["bytes"].as_u64() != Some(bytes.len() as u64)
            || serde_json::to_vec(&info).map_err(|_| Error::Content)?.len() > 256 * 1024
        {
            return Err(Error::Content);
        }
        Ok(info)
    }

    fn verify(
        &self,
        db: &Connection,
        plan: &Plan,
        reviewer: Option<i64>,
        expected: Effect,
    ) -> Result<()> {
        let view = &plan.preview;
        self.live(db, &view.target, view.run, true)?;
        if !plan.standalone {
            crate::chat::check_resources(db, &view.target.assistant, view.run)?;
        }
        if effects::status(db, &view.operation)?.state != expected {
            return Err(Error::Stale);
        }
        if let Some(id) = reviewer
            && !Grant::active(db, id)?
        {
            return Err(Error::Denied);
        }
        plan.recheck(db)
    }

    fn invoke(
        &self,
        plan: &Plan,
        reviewer: i64,
        cancelled: &dyn Fn() -> bool,
        attempt: &mut Attempt,
    ) -> Result<Product> {
        let view = &plan.preview;
        let op = &view.operation;
        let service = plan.service().ok_or(Error::Denied)?;
        let request = match &plan.work {
            Work::Generate(kind, g) => Request::Generate {
                kind: *kind,
                spec: &g.spec,
            },
            Work::Command(cmd) => Request::Command {
                project: &cmd.project,
                input: plan.source.as_ref(),
                arguments: &cmd.arguments,
            },
            Work::Mcp(remote) => Request::Mcp {
                remote: &remote.name,
                arguments: &view.call.arguments,
            },
            Work::Query(Kind::Web, q) => Request::WebSearch { query: &q.query },
            Work::Query(Kind::Retrieval, q) => Request::Retrieve { query: &q.query },
            _ => return Err(Error::Invalid),
        };
        let stopping = || {
            cancelled()
                || !self.host.available(service)
                || self
                    .home
                    .state()
                    .and_then(|s| self.verify(&s.db, plan, Some(reviewer), Effect::Sent))
                    .is_err()
        };
        let output = |bytes: &[u8]| self.append(op, bytes);
        let control = Control {
            cancelled: &stopping,
            output: &output,
        };
        if matches!(plan.work, Work::Command(_)) {
            self.home
                .state()?
                .command_tails
                .insert(op.clone(), Default::default());
        }
        if stopping() {
            attempt.state = "stopped";
            return Err(Error::Stale);
        }
        // A missing/malformed reply after this point cannot authorize another dispatch.
        attempt.state = "unknown";
        let outcome = self
            .host
            .invoke(op, service, request, &control)
            .map_err(|_| Error::Unconfirmed)?;
        let receipt = match &outcome {
            Outcome::NotSent => {
                attempt.state = "failed";
                return Err(Error::Denied);
            }
            Outcome::Stopped { receipt }
            | Outcome::Failed { receipt }
            | Outcome::Data { receipt, .. }
            | Outcome::Bytes { receipt, .. }
            | Outcome::Exited { receipt, .. } => receipt,
        };
        if !crate::chat::valid_receipt(receipt) {
            return Err(Error::Unconfirmed);
        }
        let product = match outcome {
            Outcome::Stopped { receipt } => {
                attempt.state = "stopped";
                attempt.receipt = Some(receipt);
                return Err(Error::Stale);
            }
            Outcome::Failed { receipt } => {
                attempt.state = "failed";
                attempt.receipt = Some(receipt);
                return Err(Error::Content);
            }
            Outcome::Exited {
                receipt,
                code,
                stdout,
                stderr,
            } if matches!(plan.work, Work::Command(_)) => {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                if stdout.len().saturating_add(stderr.len()) > super::MAX_COMMAND_OUTPUT {
                    return Err(Error::Budget);
                }
                Product::Data(
                    json!({"code":code,"stdout":String::from_utf8_lossy(&stdout),"stderr":String::from_utf8_lossy(&stderr)}),
                )
            }
            Outcome::Bytes { receipt, bytes } if matches!(plan.work, Work::Generate(..)) => {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                self.inspect(service.kind.as_str(), &bytes)?;
                Product::Bytes(bytes)
            }
            Outcome::Data { receipt, value }
                if matches!(plan.work, Work::Query(..) | Work::Mcp(_)) =>
            {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                if serde_json::to_vec(&value)
                    .map_err(|_| Error::Content)?
                    .len()
                    > 256 * 1024
                {
                    return Err(Error::Budget);
                }
                Product::Data(value)
            }
            _ => return Err(Error::Unconfirmed),
        };
        Ok(product)
    }

    fn approved(
        &self,
        plan: &Plan,
        cancelled: &dyn Fn() -> bool,
        attempt: &mut Attempt,
    ) -> Result<i64> {
        let view = &plan.preview;
        let ready = || plan.service().is_none_or(|s| self.host.available(s));
        let halted = || {
            cancelled()
                || !ready()
                || self
                    .home
                    .state()
                    .and_then(|s| self.verify(&s.db, plan, None, Effect::Waiting))
                    .is_err()
        };
        if halted() {
            return Err(Error::Denied);
        }
        let answer = self.host.review(view, &halted)?;
        let (credential, approve) = match answer {
            Decision::Approve(c) => (c, true),
            Decision::Reject(c) => (c, false),
        };
        if cancelled() || !ready() {
            attempt.state = "stopped";
            return Err(Error::Stale);
        }
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        let db = &tx;
        let actor = Grant::reviewer(db, credential, view.run)?;
        if actor > plan.issued {
            return Err(Error::Stale);
        }
        self.verify(db, plan, Some(actor), Effect::Waiting)?;
        if !approve {
            attempt.state = "rejected";
            return Err(Error::Denied);
        }
        if plan.work.external()
            && db.execute(
                "UPDATE res_actions SET state='sent' WHERE operation=? AND state='waiting'",
                [&view.operation],
            )? != 1
        {
            return Err(Error::Stale);
        }
        if plan.standalone && plan.work.external() {
            crate::work::transition(
                db,
                view.run,
                crate::Phase::Accepted,
                crate::Phase::Requesting,
            )?;
        }
        tx.commit()?;
        Ok(actor)
    }

    fn commit(
        &self,
        plan: &Plan,
        reviewer: i64,
        product: Product,
        attempt: &Attempt,
    ) -> Result<ToolResult> {
        let view = &plan.preview;
        let op = &view.operation;
        let receipt = attempt.receipt.as_ref().unwrap_or(op);
        let mut state = self.home.state()?;
        let tx = state.db.transaction()?;
        self.verify(
            &tx,
            plan,
            Some(reviewer),
            if plan.work.external() {
                Effect::Sent
            } else {
                Effect::Waiting
            },
        )?;
        let value = match (&plan.work, product) {
            (Work::Create(kind, c), Product::Local) => {
                let item =
                    access::insert(&tx, *kind, Some(&view.target.assistant), &c.name, &c.body)?;
                json!({"id":item.id,"revision":item.revision})
            }
            (Work::Remove(_, r), Product::Local) => {
                access::remove(&tx, &r.id, r.revision)?;
                json!({"id":r.id,"deleted":true})
            }
            (
                Work::Edit {
                    destination, text, ..
                },
                Product::Local,
            ) => {
                json!({"version":destination.save(&tx,"text",text.as_bytes(),destination.base.as_deref(),Some(op),false)?})
            }
            (Work::Delete(destination), Product::Local) => {
                json!({"version":destination.erase(&tx,Some(op))?})
            }
            (Work::Save(_, s), Product::Local) => {
                let item = access::update(&tx, &plan.grants[0].item, s.revision, &s.name, &s.body)?;
                json!({"id":item.id,"revision":item.revision})
            }
            (Work::Write(w), Product::Local) => {
                json!({"version":w.destination.save(&tx,"text",w.text.as_bytes(),w.destination.base.as_deref(),Some(op),false)?})
            }
            (Work::Office(o), Product::Bytes(bytes)) => {
                json!({"version":o.destination.save(&tx,&o.format,&bytes,o.source.as_deref(),Some(op),o.preview)?})
            }
            (Work::Generate(kind, g), Product::Bytes(bytes)) => {
                json!({"version":g.destination.save(&tx,kind.as_str(),&bytes,None,Some(op),g.preview)?})
            }
            (Work::Release(parts), Product::Local) => {
                delivery::store(&tx, view.run, op, parts)?;
                json!({"parts":parts.len()})
            }
            (_, Product::Data(data)) => data,
            _ => return Err(Error::Invalid),
        };
        tx.execute(
            "UPDATE res_actions SET state='done',receipt=? WHERE operation=?",
            params![receipt, op],
        )?;
        if plan.standalone && plan.work.external() {
            crate::work::transition(
                &tx,
                view.run,
                crate::Phase::Requesting,
                crate::Phase::Accepted,
            )?;
        }
        tx.commit()?;
        Ok(ToolResult {
            receipt: receipt.clone(),
            value,
        })
    }

    pub(super) fn execute_plan(
        &self,
        plan: &Plan,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        let mut attempt = Attempt {
            state: "failed",
            receipt: None,
        };
        let result = (|| {
            let reviewer = self.approved(plan, cancelled, &mut attempt)?;
            let product = if plan.work.external() {
                self.invoke(plan, reviewer, cancelled, &mut attempt)?
            } else if let Work::Office(o) = &plan.work {
                let source = plan.source.as_ref().map(|s| s.bytes.as_slice());
                if let Some(bytes) = source {
                    self.inspect(&o.format, bytes)?;
                }
                let bytes = self.host.render(&o.format, &o.spec, source)?;
                self.inspect(&o.format, &bytes)?;
                Product::Bytes(bytes)
            } else {
                Product::Local
            };
            if cancelled() || plan.service().is_some_and(|s| !self.host.available(s)) {
                return Err(Error::Stale);
            }
            self.commit(plan, reviewer, product, &attempt)
        })();
        let op = &plan.preview.operation;
        if matches!(plan.work, Work::Command(_)) {
            self.home.state()?.command_tails.remove(op);
        }
        if result.is_err() {
            let mut state = self.home.state()?;
            let tx = state.db.transaction()?;
            let current = effects::status(&tx, op)?.state;
            tx.execute("UPDATE res_actions SET state=?,receipt=? WHERE operation=? AND state IN ('waiting','sent','stopping')",
                params![attempt.state,attempt.receipt,op])?;
            if plan.standalone && matches!(current, Effect::Sent | Effect::Stopping) {
                use crate::Phase;
                let phase = crate::work::phase(&tx, plan.preview.run)?;
                let next = if attempt.state == "unknown" {
                    Phase::Unconfirmed
                } else if phase == Phase::Stopping {
                    Phase::Stopped
                } else {
                    Phase::Accepted
                };
                crate::work::transition(&tx, plan.preview.run, phase, next)?;
            }
            tx.commit()?;
        }
        result
    }
}
