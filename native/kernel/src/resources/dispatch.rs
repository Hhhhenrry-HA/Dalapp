//! The host never runs under the database mutex. Waiting and dispatch are distinct
//! durable boundaries. A receipt after revocation records the effect, not a release.
use super::{
    Control, Decision, Effect, Kind, MAX_FILE_BYTES, Outcome, Request, Resources, access, delivery,
    effects,
    tools::{BrowserOutput, Plan, Work},
};
use crate::{Error, Grant, Result, chat::ToolResult};
use rusqlite::{Connection, params};
use serde_json::{Value, json};

struct Attempt {
    state: &'static str,
    receipt: Option<String>,
    feedback: Option<Value>,
}

enum Product {
    Local,
    Data(Value),
    Bytes(Vec<u8>),
    Export {
        name: String,
        mime: String,
        bytes: Vec<u8>,
    },
    Images(Vec<(Vec<u8>, Value)>, usize),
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
        if expected == Effect::Waiting
            && view.browser_stamp.is_some()
            && view.browser_stamp
                != self
                    .host
                    .browser_stamp(view.call.arguments["page"].as_str())?
        {
            return Err(Error::Stale);
        }
        if expected == Effect::Waiting
            && let Some(scene) = &view.scene
        {
            scene.recheck(db, view)?;
        }
        // A voice edit invalidates an unapproved recording, never an already
        // paid recording in flight. The approved binding stays on this review.
        if expected == Effect::Waiting
            && matches!(plan.work, Work::Speech(_))
            && crate::chat::contact_voice(db, &view.target.assistant)? != view.voice
        {
            return Err(Error::Stale);
        }
        if expected == Effect::Waiting
            && plan.automatic_media != plan.work.media_consent(db, view)?
        {
            return Err(Error::Stale);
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
        let stopping = || {
            cancelled()
                || plan
                    .service()
                    .is_some_and(|item| !self.host.available(item))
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
        let outcome = if let Work::Fetch(query) = &plan.work {
            self.fetch(view, query, &control)
        } else if let Work::Shell(action) = &plan.work {
            self.invoke_shell(action, &plan.grants[0], &control)
        } else if matches!(plan.work, Work::Browser(_)) {
            self.host.browser(view, &control)
        } else if matches!(plan.work, Work::Speech(_)) {
            self.host
                .voice_generator()
                .ok_or(Error::Denied)?
                .generate(view, &control)
        } else {
            let service = plan.service().ok_or(Error::Denied)?;
            let mut references = Vec::new();
            for source in &view.references {
                attempt.state = "failed";
                let bytes =
                    source.read(&self.home.state()?.db, view.audience.ok_or(Error::Denied)?)?;
                let metadata = self.host.inspect("image", &bytes)?;
                if metadata["kind"] != "image"
                    || metadata["bytes"].as_u64() != Some(bytes.len() as u64)
                {
                    return Err(Error::Content);
                }
                let mime = metadata["mime"]
                    .as_str()
                    .filter(|s| matches!(*s, "image/png" | "image/jpeg" | "image/webp"))
                    .ok_or(Error::Content)?;
                references.push(super::ImageReference {
                    mime: mime.to_owned(),
                    bytes,
                });
            }
            let scene_spec =
                if let (Some(scene), Work::Generate(Kind::Image, g)) = (&view.scene, &plan.work) {
                    attempt.state = "failed";
                    let state = self.home.state()?;
                    scene.recheck(&state.db, view)?;
                    Some(scene.bind(&state.db, &g.spec, &mut references)?)
                } else {
                    None
                };
            if !references.is_empty() && stopping() {
                return Err(Error::Stale);
            }
            attempt.state = "unknown";
            let request = match &plan.work {
                Work::Generate(kind, g) => Request::Generate {
                    kind: *kind,
                    spec: scene_spec.as_ref().unwrap_or(&g.spec),
                    references: &references,
                    preview: g.preview,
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
                Work::Query(Kind::Web, q) => Request::WebSearch {
                    query: &q.query,
                    max_results: q.max_results,
                },
                Work::Query(Kind::Retrieval, q) => Request::Retrieve { query: &q.query },
                _ => return Err(Error::Invalid),
            };
            self.host.invoke(op, service, request, &control)
        }
        .map_err(|_| Error::Unconfirmed)?;
        let receipt = match &outcome {
            Outcome::NotSent => {
                attempt.state = "failed";
                attempt.feedback = Some(json!({"ok":false,"error":"tool_not_sent","sent":false}));
                return Err(Error::Denied);
            }
            Outcome::Stopped { receipt }
            | Outcome::Failed { receipt }
            | Outcome::ToolError { receipt, .. }
            | Outcome::Data { receipt, .. }
            | Outcome::Bytes { receipt, .. }
            | Outcome::Download { receipt, .. }
            | Outcome::Images { receipt, .. }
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
                attempt.feedback =
                    Some(json!({"ok":false,"error":"tool_failed","sent":true,"retryable":false}));
                return Err(Error::Content);
            }
            Outcome::ToolError { receipt, detail } => {
                attempt.state = "failed";
                attempt.receipt = Some(receipt);
                attempt.feedback = Some(
                    json!({"ok":false,"error":"tool_failed","sent":true,"retryable":false,"detail":detail}),
                );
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
            Outcome::Images {
                receipt,
                images,
                unavailable,
            } if matches!(plan.work, Work::Generate(Kind::Image, _)) => {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                if images.is_empty() || images.len() > super::MAX_REPLY_FILES {
                    return Err(Error::Content);
                }
                let images = images
                    .into_iter()
                    .map(|bytes| {
                        let metadata = self.inspect("image", &bytes)?;
                        Ok((bytes, metadata))
                    })
                    .collect::<Result<Vec<_>>>()?;
                Product::Images(images, unavailable)
            }
            Outcome::Bytes { receipt, bytes }
                if matches!(plan.work, Work::Generate(..) | Work::Speech(_)) =>
            {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                let kind = if matches!(plan.work, Work::Speech(_)) {
                    Kind::Audio
                } else {
                    plan.service().ok_or(Error::Denied)?.kind
                };
                let info = self.inspect(kind.as_str(), &bytes)?;
                if matches!(plan.work, Work::Speech(_))
                    && info["extension"] != view.call.arguments["format"].as_str().unwrap_or("mp3")
                {
                    return Err(Error::Content);
                }
                if kind == Kind::Image {
                    Product::Images(vec![(bytes, info)], 0)
                } else {
                    Product::Bytes(bytes)
                }
            }
            Outcome::Download {
                receipt,
                name,
                mime,
                bytes,
            } if matches!(
                plan.work,
                Work::Browser(BrowserOutput::Project(_) | BrowserOutput::Chat)
            ) && view.call.name == "browser_files" =>
            {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                if bytes.is_empty() || bytes.len() > super::MAX_INPUT_BYTES {
                    return Err(Error::Content);
                }
                Product::Export { name, mime, bytes }
            }
            Outcome::Bytes { receipt, bytes }
                if matches!(
                    plan.work,
                    Work::Browser(BrowserOutput::Project(_) | BrowserOutput::Chat)
                ) && view.call.name == "browser_capture" =>
            {
                attempt.receipt = Some(receipt);
                attempt.state = "failed";
                let (ext, mime) = if view.call.arguments["format"] == "pdf" {
                    if bytes.len() > MAX_FILE_BYTES
                        || !bytes.starts_with(b"%PDF-")
                        || !bytes.trim_ascii_end().ends_with(b"%%EOF")
                    {
                        return Err(Error::Content);
                    }
                    ("pdf", "application/pdf")
                } else {
                    if self.inspect("image", &bytes)?["extension"] != "png" {
                        return Err(Error::Content);
                    }
                    ("png", "image/png")
                };
                Product::Export {
                    name: format!("page.{ext}"),
                    mime: mime.into(),
                    bytes,
                }
            }
            Outcome::Data { receipt, value }
                if matches!(
                    plan.work,
                    Work::Fetch(_)
                        | Work::Shell(_)
                        | Work::Query(..)
                        | Work::Mcp(_)
                        | Work::Browser(BrowserOutput::Page)
                ) =>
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
        hold: bool,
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
        let answer = if plan.automatic_media {
            Decision::Approve(self.owner)
        } else {
            self.host.review(view, &halted)?
        };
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
        if view.owner_change() {
            Grant::owner(db, credential)?;
        }
        let actor = Grant::reviewer(db, credential, view.run)?;
        if actor > plan.issued {
            return Err(Error::Stale);
        }
        self.verify(db, plan, Some(actor), Effect::Waiting)?;
        if !approve {
            attempt.state = "rejected";
            return Err(Error::Denied);
        }
        if !hold
            && plan.work.external()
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
            (Work::Proposal, Product::Local) => view
                .proposal
                .as_ref()
                .ok_or(Error::Storage)?
                .apply(&tx, &view.target)?,
            (Work::CreateMemory(c), Product::Local) => {
                let item = access::insert(
                    &tx,
                    Kind::Memory,
                    Some(&view.target.assistant),
                    &c.name,
                    &c.body,
                )?;
                json!({"id":item.id,"revision":item.revision})
            }
            (Work::RemoveMemory(r), Product::Local) => {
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
            (Work::SaveMemory(s), Product::Local) => {
                let item = access::update(&tx, &plan.grants[0].item, s.revision, &s.name, &s.body)?;
                json!({"id":item.id,"revision":item.revision})
            }
            (Work::Write(w), Product::Local) => {
                json!({"version":w.destination.save(&tx,"text",w.text.as_bytes(),w.destination.base.as_deref(),Some(op),false)?})
            }
            (Work::Import(copy), Product::Local) => {
                let bytes = crate::chat::attachments::reader::original(&tx, view.run, &copy.id)?;
                json!({"version":copy.destination.save(&tx,"input",&bytes,None,None,false)?})
            }
            (Work::Office(o), Product::Bytes(bytes)) => {
                json!({"version":o.destination.save(&tx,&o.format,&bytes,o.source.as_deref(),Some(op),o.preview)?})
            }
            (Work::Generate(Kind::Image, g), Product::Images(images, mut unavailable)) => {
                let mut versions = Vec::new();
                let options = self
                    .host
                    .image_output(plan.service().ok_or(Error::Denied)?, &g.spec)?;
                let batch = images.len() != 1 || unavailable > 0;
                let mut metadata = Vec::new();
                let mut number = 1;
                for (bytes, info) in images {
                    let sibling;
                    let dest = if versions.is_empty() || g.preview {
                        &g.destination
                    } else {
                        let ext = info["extension"].as_str().ok_or(Error::Content)?;
                        sibling = match g.destination.next_image(&tx, &mut number, ext) {
                            Ok(dest) => dest,
                            Err(Error::Budget) => {
                                unavailable += 1;
                                continue;
                            }
                            Err(e) => return Err(e),
                        };
                        &sibling
                    };
                    versions.push(dest.save(&tx, "image", &bytes, None, Some(op), g.preview)?);
                    metadata.push(info);
                }
                for (index, (version, info)) in versions.iter_mut().zip(&metadata).enumerate() {
                    let image = super::image_delivery(
                        &options,
                        info,
                        if index == 0 { unavailable } else { 0 },
                    )?;
                    let encoded = serde_json::to_string(&image).map_err(|_| Error::Storage)?;
                    tx.execute(
                        "UPDATE res_files SET image_info=? WHERE id=?",
                        params![encoded, version.id],
                    )?;
                    version.image = Some(image);
                }
                if batch {
                    let mime_types: Vec<_> = metadata.iter().map(|info| &info["mime"]).collect();
                    json!({"versions":versions,"count":versions.len(),"mimeTypes":mime_types,"unavailable":unavailable})
                } else {
                    json!({"version":versions[0]})
                }
            }
            (Work::Generate(kind, g), Product::Bytes(bytes)) => {
                json!({"version":g.destination.save(&tx,kind.as_str(),&bytes,None,Some(op),g.preview)?})
            }
            (Work::Speech(destination), Product::Bytes(bytes)) => {
                let version = destination.save(&tx, "audio", &bytes, None, Some(op), false)?;
                let spoken = view.call.arguments["text"]
                    .as_str()
                    .ok_or(Error::Content)?
                    .trim();
                tx.execute(
                    "UPDATE res_files SET spoken_text=? WHERE id=?",
                    [spoken, &version.id],
                )?;
                json!({"version":version})
            }
            (Work::Browser(BrowserOutput::Chat), Product::Export { name, mime, bytes }) => {
                let attachment = crate::chat::attachments::export(
                    &tx,
                    view.run,
                    op,
                    name.clone(),
                    mime.clone(),
                    &bytes,
                )?;
                json!({"name":name,"mime":mime,"bytes":bytes.len(),"attachment":attachment})
            }
            (Work::Browser(BrowserOutput::Project(destination)), Product::Export { bytes, .. }) => {
                let kind = if view.call.name == "browser_files" {
                    "input"
                } else if view.call.arguments["format"] == "pdf" {
                    "pdf"
                } else {
                    "image"
                };
                json!({"version": destination.save(&tx,kind,&bytes,None,Some(op),false)?})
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

    /// Hold approved reads in 'waiting' until the entire batch has been
    /// reviewed. Restart here means no browser request was sent.
    pub(super) fn review_page(
        &self,
        plan: Plan,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<(Plan, i64)> {
        let mut attempt = Attempt {
            state: "failed",
            receipt: None,
            feedback: None,
        };
        let decision = if plan.standalone || !matches!(plan.work, Work::Browser(_)) {
            Err(Error::Denied)
        } else {
            self.approved(&plan, cancelled, &mut attempt, true)
        };
        match decision {
            Ok(reviewer) => Ok((plan, reviewer)),
            Err(error) => {
                self.home.state()?.db.execute(
                    "UPDATE res_actions SET state=? WHERE operation=? AND state='waiting'",
                    params![attempt.state, plan.preview.operation],
                )?;
                Err(error)
            }
        }
    }

    pub(super) fn run_pages(
        &self,
        batch: Vec<(usize, (Plan, i64))>,
        cancelled: &(dyn Fn() -> bool + Sync),
        results: &mut [Result<ToolResult>],
    ) {
        let Some((first, _)) = batch.first() else {
            return;
        };
        let send = (|| -> Result<()> {
            if cancelled() {
                return Err(Error::Stale);
            }
            let mut state = self.home.state()?;
            let tx = state.db.transaction()?;
            for (_, (plan, reviewer)) in &batch {
                self.verify(&tx, plan, Some(*reviewer), Effect::Waiting)?;
            }
            for (_, (plan, _)) in &batch {
                if tx.execute(
                    "UPDATE res_actions SET state='sent' WHERE operation=? AND state='waiting'",
                    [&plan.preview.operation],
                )? != 1
                {
                    return Err(Error::Stale);
                }
            }
            tx.commit()?;
            Ok(())
        })();
        if let Err(error) = send {
            results[*first] = Err(error);
            for (i, (plan, _)) in &batch {
                if let Err(e)=self.home.state().and_then(|s|Ok(s.db.execute("UPDATE res_actions SET state='stopped' WHERE operation=? AND state='waiting'",[&plan.preview.operation])?)) {
                    results[*i]=Err(e);
                }
            }
            return;
        }
        std::thread::scope(|scope| {
            let jobs = batch
                .into_iter()
                .map(|(i, (plan, actor))| {
                    (
                        i,
                        scope.spawn(move || self.execute_checked(&plan, cancelled, Some(actor))),
                    )
                })
                .collect::<Vec<_>>();
            for (i, job) in jobs {
                results[i] = job
                    .join()
                    .unwrap_or_else(|panic| std::panic::resume_unwind(panic));
            }
        });
    }

    pub(super) fn execute_plan(
        &self,
        plan: &Plan,
        cancelled: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        self.execute_checked(plan, cancelled, None)
    }

    fn execute_checked(
        &self,
        plan: &Plan,
        cancelled: &dyn Fn() -> bool,
        approved: Option<i64>,
    ) -> Result<ToolResult> {
        let mut attempt = Attempt {
            state: "failed",
            receipt: None,
            feedback: None,
        };
        let mut reviewed_by = approved;
        let result = (|| {
            if let Work::Shell(action) = &plan.work {
                let state = self.home.state()?;
                self.verify(&state.db, plan, None, Effect::Waiting)?;
                if let Some(value) =
                    action.duplicate(&state.db, plan.preview.run, &plan.grants[0])?
                {
                    let receipt = plan.preview.operation.clone();
                    state.db.execute("UPDATE res_actions SET state='failed' WHERE operation=? AND state='waiting'",[&receipt])?;
                    return Ok(ToolResult { receipt, value });
                }
            }
            let reviewer = match approved {
                Some(actor) => actor,
                None => self.approved(plan, cancelled, &mut attempt, false)?,
            };
            reviewed_by = Some(reviewer);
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
            let report = !plan.standalone
                && attempt.feedback.is_some()
                && !cancelled()
                && plan.service().is_none_or(|s| self.host.available(s));
            let mut state = self.home.state()?;
            let tx = state.db.transaction()?;
            let current = effects::status(&tx, op)?.state;
            let can_report = report && self.verify(&tx, plan, reviewed_by, Effect::Sent).is_ok();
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
            // Keep the action failed. The chat receipt confirms delivery of
            // the failure report, not success of the external operation.
            if can_report && let Some(value) = attempt.feedback {
                return Ok(ToolResult {
                    receipt: attempt.receipt.unwrap_or_else(|| op.clone()),
                    value,
                });
            }
        }
        result
    }
}
