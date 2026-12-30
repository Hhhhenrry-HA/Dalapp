use super::*;
use dalapp_kernel::{
    chat::ToolCall,
    resources::{self, Audience, Decision, Item, Kind, Outcome, Part, ResourceHost, Resources},
};
use serde_json::{Value, json};
use std::sync::atomic::{AtomicUsize, Ordering};

struct Script<F>(F);
impl<F: Fn(&Request) -> (Vec<ToolCall>, &'static str)> ChatModel for Script<F> {
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        let (calls, text) = self.0(request);
        Ok(Turn {
            text: text.into(),
            reasoning: None,
            calls,
            receipt: format!("ack:{operation}"),
        })
    }
}
fn call(id: &str, name: &str, arguments: Value) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: name.into(),
        arguments,
    }
}
fn paired(request: &Request) -> Option<(&str, &Value)> {
    if let Some(Message::Tool { id, value }) = request.messages.last() {
        Some((id.as_str(), value))
    } else {
        None
    }
}
/// Host tools offered, beside the kernel's own run plan.
fn offered(request: &Request) -> Vec<&str> {
    request
        .tools
        .iter()
        .map(|t| t.name.as_str())
        .filter(|name| *name != "update_task_plan")
        .collect()
}

#[test]
fn shared_runner_installs_only_the_scoped_catalog_and_uses_confirmed_report_receipts() -> Result<()>
{
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let p = l.schedule(
        &l.a,
        &Schedule {
            instruction: "find".into(),
            kind: TaskKind::Check,
            timing: Timing {
                start: "1970-01-01T00:00:01".into(),
                zone: "UTC".into(),
                repeat: Repeat::Once,
            },
            mode: ApprovalMode::Automatic,
            notice: TaskNotice::All,
        },
    )?;
    let run = l.claim(&p, 1000)?.run;
    let tools = ChannelTools::new(h, k);
    let model = Script(|q: &Request| {
        assert_eq!(offered(q), ["report_task_result"]);
        if paired(q).is_some() {
            (vec![], "confirmed")
        } else {
            (
                vec![call(
                    "result",
                    "report_task_result",
                    json!({"outcome":"matched","event":"observed"}),
                )],
                "",
            )
        }
    });
    h.converse(run, &Runtime::new(SERVICE, &model).with_tools(&tools))?;
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Matched);
    assert_eq!(h.plan(k, p.id)?.baseline.as_deref(), Some("observed"));
    assert_eq!(h.operations(k, run)?.len(), 3);
    let group = h.create_group(k, "room", &[l.a.clone(), l.b.clone()], false)?;
    let post = h.post_to_group(k, &group, "new", "question", std::slice::from_ref(&l.a))?;
    let run = h.claim_mention(k, &group, post, &l.a)?;
    let ask = Script(|q: &Request| {
        assert_eq!(offered(q), ["address_group_reply"]);
        if paired(q).is_some() {
            (vec![], "PUBLIC_REQUEST")
        } else {
            (
                vec![call(
                    "ask",
                    "address_group_reply",
                    json!({"mentions":[l.b.assistant],"replyTo":post}),
                )],
                "",
            )
        }
    });
    h.converse(run, &Runtime::new(SERVICE, &ask).with_tools(&tools))?;
    let next = h.group_posts(k, &group)?.pop().unwrap();
    let run = h.claim_mention(k, &group, next.id, &l.b)?;
    assert!(sees(&l.answer(run, "PEER_RESULT")?, "PUBLIC_REQUEST"));
    Ok(())
}

fn plan(id: &str, status: &str, met: bool) -> ToolCall {
    call(
        id,
        "update_task_plan",
        json!({"goal":"report the check","steps":[{"title":"check","status":"in_progress"}],
            "criteria":[{"title":"source checked","met":met}],"status":status}),
    )
}
fn refusal(q: &Request, id: &str) -> Option<Value> {
    q.messages.iter().rev().find_map(|m| match m {
        Message::Tool { id: i, value } if i == id => value.get("error").cloned(),
        _ => None,
    })
}

#[test]
fn a_refused_or_held_report_before_the_real_one_still_completes_the_task_once() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let p = l.schedule(
        &l.a,
        &Schedule {
            instruction: "find".into(),
            kind: TaskKind::Check,
            timing: Timing {
                start: "1970-01-01T00:00:01".into(),
                zone: "UTC".into(),
                repeat: Repeat::Once,
            },
            mode: ApprovalMode::Automatic,
            notice: TaskNotice::All,
        },
    )?;
    let run = l.claim(&p, 1000)?.run;
    let tools = ChannelTools::new(h, k);
    let report = |id: &str, args: Value| call(id, "report_task_result", args);
    let model = Script(|q: &Request| {
        let steps = q
            .messages
            .iter()
            .filter(|m| matches!(m, Message::Assistant { .. }))
            .count();
        match steps {
            0 => (vec![report("bad", json!({"outcome":"bogus"}))], ""),
            1 => {
                assert_eq!(refusal(q, "bad"), Some(json!("invalid_arguments")));
                (
                    vec![
                        plan("plan-1", "active", false),
                        report("early", json!({"outcome":"clear"})),
                    ],
                    "",
                )
            }
            2 => {
                assert_eq!(refusal(q, "early"), Some(json!("delivery_held")));
                (vec![plan("plan-2", "completed", true)], "")
            }
            3 => (
                vec![report(
                    "result",
                    json!({"outcome":"matched","event":"observed"}),
                )],
                "",
            ),
            _ => (vec![], "confirmed"),
        }
    });
    assert_eq!(
        h.converse(run, &Runtime::new(SERVICE, &model).with_tools(&tools))?,
        Phase::Answered
    );
    // Before: the refused pair made completion fail with damaged content.
    assert_eq!(h.task_log(k, run)?.outcome, TaskOutcome::Matched);
    assert_eq!(h.plan(k, p.id)?.baseline.as_deref(), Some("observed"));
    Ok(())
}

#[test]
fn owner_tool_dispatch_is_once_and_untrusted_or_delegated_models_cannot_redispatch() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let tools = ChannelTools::new(h, k);
    let source = l.direct(&l.a, "origin")?;
    let receipt = std::cell::OnceCell::new();
    let send = Script(|q: &Request| {
        if let Some((_, value)) = paired(q) {
            receipt.set(value["receipt"].as_i64().unwrap()).unwrap();
            (vec![], "waiting")
        } else {
            (
                vec![call(
                    "assign",
                    "delegate_task",
                    json!({"target":l.b.assistant,"instruction":"assigned","follow":true}),
                )],
                "",
            )
        }
    });
    h.converse(source, &Runtime::new(SERVICE, &send).with_tools(&tools))?;
    let receipt = receipt.into_inner().unwrap();
    let worker = h.handoff(k, &l.a, receipt)?.worker.unwrap();
    let restricted = Script(|q: &Request| {
        assert!(q.tools.is_empty());
        (vec![], "worker result")
    });
    h.converse(
        worker,
        &Runtime::new(SERVICE, &restricted).with_tools(&tools),
    )?;
    let follow = h.claim_followup(k, source)?;
    assert!(sees(&l.answer(follow, "after")?, "worker result"));
    let forward = h.bind(k, &l.c, Scope::Forward)?;
    h.submit(
        &forward.credential,
        &Submission {
            target: l.c.clone(),
            request: "limited".into(),
            text: "forward".into(),
            base: None,
        },
    )?;
    let run = h.lookup(k, forward.id, "limited")?;
    h.converse(run, &Runtime::new(SERVICE, &restricted).with_tools(&tools))?;
    assert!(h.delegate(k, run, &l.b, "no", "private", false).is_err());
    Ok(())
}

struct Paint<'a> {
    owner: &'a Credential,
    count: AtomicUsize,
}
fn png() -> Vec<u8> {
    let mut bytes = Vec::new();
    let mut encoder = png::Encoder::new(&mut bytes, 1, 1);
    encoder.set_color(png::ColorType::Rgb);
    let mut out = encoder.write_header().unwrap();
    out.write_image_data(&[40, 90, 150]).unwrap();
    out.finish().unwrap();
    bytes
}
impl ResourceHost for Paint<'_> {
    fn available(&self, item: &Item) -> bool {
        item.kind == Kind::Image
    }
    fn review(&self, preview: &resources::Review, _: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        assert!(matches!(
            preview.audience,
            Some(Audience::Group(_) | Audience::Delegated(_))
        ));
        Ok(Decision::Approve(self.owner))
    }
    fn inspect(&self, kind: &str, bytes: &[u8]) -> Result<Value> {
        dalapp_probe::formats::inspect(kind, bytes)
    }
    fn invoke(
        &self,
        op: &str,
        _: &Item,
        request: resources::Request<'_>,
        control: &resources::Control<'_>,
    ) -> Result<Outcome> {
        assert!(!control.cancelled());
        assert!(matches!(
            request,
            resources::Request::Generate {
                kind: Kind::Image,
                ..
            }
        ));
        self.count.fetch_add(1, Ordering::SeqCst);
        Ok(Outcome::Bytes {
            receipt: format!("paint:{op}"),
            bytes: png(),
        })
    }
}

fn paint_step(q: &Request, project: &str, service: &str) -> Vec<ToolCall> {
    assert!(
        !q.tools
            .iter()
            .any(|t| t.name == "delegate_task" || t.name == "memory_search")
    );
    match paired(q) {
        None => vec![call(
            "draw",
            "generate_image",
            json!({"destination":{"project":project,"path":"output.png"},"service":service,"spec":{}}),
        )],
        Some(("draw", value)) => vec![call(
            "release",
            "release_reply",
            json!({"parts":[{"file":value["version"]}]}),
        )],
        Some(("release", _)) => vec![],
        _ => panic!(),
    }
}

#[test]
fn stopped_products_may_be_recovered_once_without_the_draft_or_replaying_mentions() -> Result<()> {
    #[derive(Clone, Copy)]
    enum Case {
        Accept,
        Reject,
        Regrant,
        Lost,
    }
    for case in [Case::Accept, Case::Reject, Case::Regrant, Case::Lost] {
        let l = Lab::new()?;
        let (h, k) = (&l.home, &l.owner);
        let host = Paint {
            owner: k,
            count: AtomicUsize::new(0),
        };
        let resources = Resources::new(h, k, &host);
        let project = resources.create(Kind::Project, Some(&l.a), "outputs", "")?;
        let service = resources.create(Kind::Image, Some(&l.a), "paint", "offline")?;
        let group = h.create_group(k, "project", &[l.a.clone(), l.b.clone()], false)?;
        let event = h.post_to_group(k, &group, "one", "task", std::slice::from_ref(&l.a))?;
        let run = h.claim_mention(k, &group, event, &l.a)?;
        h.address_group_reply(k, run, std::slice::from_ref(&l.b), event)?;
        let audience = Audience::Group(group.id);
        resources.route(&l.a, run, audience)?;
        let model = Interrupted {
            home: h,
            owner: k,
            run,
            project: &project.id,
            service: &service.id,
            lost: matches!(case, Case::Lost),
        };
        let result = h.converse(run, &Runtime::new(SERVICE, &model).with_tools(&resources));
        assert_eq!(host.count.load(Ordering::SeqCst), 1);
        assert!(resources.reply(&l.a, run, audience).is_err());
        if matches!(case, Case::Lost) {
            assert!(matches!(result, Err(Error::Unconfirmed)));
            assert!(h.prepare_group_recovery(k, run).is_err());
            let op = h.operations(k, run)?.pop().unwrap();
            h.reconcile_operation(k, run, &op.id, "checked")?;
            assert!(h.prepare_group_recovery(k, run).is_err());
            continue;
        }
        assert_eq!(result?, Phase::Stopped);
        let l = l.reopen()?;
        let (h, k) = (&l.home, &l.owner);
        let host = Paint {
            owner: k,
            count: AtomicUsize::new(0),
        };
        let resources = Resources::new(h, k, &host);
        assert!(h.channel_approvals(k)?.is_empty());
        let mut activity = h.group_activity(k, group.id)?;
        assert!(activity.active.is_empty());
        assert_eq!(activity.recoverable.pop().unwrap().question, "task");
        h.prepare_group_recovery(k, run)?;
        h.prepare_group_recovery(k, run)?;
        let mut pending = h.channel_approvals(k)?;
        assert_eq!(pending.len(), 1);
        let item = pending.pop().unwrap();
        assert!(
            matches!(item.action,Action::Publish{ref text,ref mentions,recovered:true,..} if text.is_empty() && mentions.is_empty())
        );
        if matches!(case, Case::Regrant) {
            resources.grant(&l.a, &project.id, resources::Access::None)?;
            resources.grant(&l.a, &project.id, resources::Access::Write)?;
            assert!(h.decide_channel(k, &item.ticket, true).is_err());
            continue;
        }
        let accepted = matches!(case, Case::Accept);
        h.decide_channel(k, &item.ticket, accepted)?;
        assert!(h.group_activity(k, group.id)?.recoverable.is_empty());
        assert!(h.decide_channel(k, &item.ticket, true).is_err());
        assert!(h.prepare_group_recovery(k, run).is_err());
        assert_eq!(h.status(k, run)?.phase, Phase::Stopped);
        if accepted {
            let post = h.group_posts(k, &group)?.pop().unwrap();
            assert_eq!(post.delivery_run, Some(run));
            assert!(post.body.is_empty() && post.mentions.is_empty());
            assert!(h.claim_mention(k, &group, post.id, &l.b).is_err());
            let reply = resources.reply(&l.a, run, audience)?;
            assert!(matches!(reply.parts.as_slice(), [resources::Part::File(_)]));
            assert_eq!(resources.chunk(&l.a, &reply, 0, 0)?, png());
        } else {
            assert!(resources.reply(&l.a, run, audience).is_err());
        }
        assert_eq!(host.count.load(Ordering::SeqCst), 0);
    }
    Ok(())
}

struct Interrupted<'a> {
    home: &'a Home,
    owner: &'a Credential,
    run: i64,
    project: &'a str,
    service: &'a str,
    lost: bool,
}

/// A group product whose first release proposal was refused can still be
/// recovered after a stop, from the one confirmed proposal.
#[test]
fn a_refused_release_before_the_real_one_still_allows_group_recovery() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let host = Paint {
        owner: k,
        count: AtomicUsize::new(0),
    };
    let resources = Resources::new(h, k, &host);
    let project = resources.create(Kind::Project, Some(&l.a), "outputs", "")?;
    let service = resources.create(Kind::Image, Some(&l.a), "paint", "offline")?;
    let group = h.create_group(k, "project", &[l.a.clone(), l.b.clone()], false)?;
    let event = h.post_to_group(k, &group, "one", "task", std::slice::from_ref(&l.a))?;
    let run = h.claim_mention(k, &group, event, &l.a)?;
    resources.route(&l.a, run, Audience::Group(group.id))?;
    let model = Script(|q: &Request| {
        if q.messages
            .iter()
            .all(|m| !matches!(m, Message::Tool { .. }))
        {
            return (
                vec![call("bad", "release_reply", json!({"parts":"none"}))],
                "",
            );
        }
        if matches!(paired(q), Some(("bad", _))) {
            assert_eq!(refusal(q, "bad"), Some(json!("invalid_arguments")));
            return (
                paint_step(&Request::default(), &project.id, &service.id),
                "",
            );
        }
        let calls = paint_step(q, &project.id, &service.id);
        if calls.is_empty() {
            h.stop(k, run).unwrap();
        }
        (calls, "DO_NOT_PUBLISH_DRAFT")
    });
    assert_eq!(
        h.converse(run, &Runtime::new(SERVICE, &model).with_tools(&resources))?,
        Phase::Stopped
    );
    // Before: the refused pair made recovery report damaged content.
    h.prepare_group_recovery(k, run)?;
    let item = h.channel_approvals(k)?.pop().unwrap();
    assert!(
        matches!(item.action, Action::Publish { recovered: true, ref parts, .. } if parts.len() == 1)
    );
    assert_eq!(host.count.load(Ordering::SeqCst), 1);
    Ok(())
}
impl ChatModel for Interrupted<'_> {
    fn generate(
        &self,
        operation: &str,
        q: &Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        let mut calls = paint_step(q, self.project, self.service);
        if let Some(release) = calls.iter_mut().find(|c| c.name == "release_reply") {
            release.arguments["parts"]
                .as_array_mut()
                .unwrap()
                .insert(0, json!({"text":"WITHHELD"}));
        }
        if calls.is_empty() {
            if self.lost {
                return Err(Error::Unconfirmed);
            }
            self.home.stop(self.owner, self.run)?;
        }
        Ok(Turn {
            text: "DO_NOT_PUBLISH_DRAFT".into(),
            calls,
            reasoning: None,
            receipt: format!("ack:{operation}"),
        })
    }
}

#[test]
fn receipt_bound_products_without_text_require_the_correct_publication_and_never_rebuy()
-> Result<()> {
    for publish in [Some(true), Some(false), None] {
        let l = Lab::new()?;
        let (h, k) = (&l.home, &l.owner);
        let host = Paint {
            owner: k,
            count: AtomicUsize::new(0),
        };
        let resources = Resources::new(h, k, &host);
        let p = resources.create(Kind::Project, Some(&l.b), "outputs", "")?;
        let service = resources.create(Kind::Image, Some(&l.b), "paint", "offline")?;
        let (run, audience) = if publish.is_some() {
            let g = h.create_group(k, "room", std::slice::from_ref(&l.b), true)?;
            let post = h.post_to_group(k, &g, "draw", "draw", std::slice::from_ref(&l.b))?;
            (h.claim_mention(k, &g, post, &l.b)?, Audience::Group(g.id))
        } else {
            l.automatic(&l.a)?;
            let source = l.direct(&l.a, "paint")?;
            l.answer(source, "working")?;
            let item = h.delegate(k, source, &l.b, "request", "paint", false)?;
            (item.worker.unwrap(), Audience::Delegated(item.id))
        };
        assert!(resources.route(&l.b, run, Audience::Private).is_err());
        resources.route(&l.b, run, audience)?;
        let model = Script(|q: &Request| (paint_step(q, &p.id, &service.id), ""));
        let tools = ChannelTools::new(h, k);
        let runtime = Runtime::new(SERVICE, &model)
            .with_tools(&tools)
            .with_tools(&resources);
        assert_eq!(h.converse(run, &runtime)?, Phase::Answered);
        if let Some(accept) = publish {
            assert!(resources.reply(&l.b, run, audience).is_err());
            let proposal = h.channel_approvals(k)?.pop().unwrap();
            assert!(
                matches!(proposal.action,Action::Publish{parts,..} if matches!(&parts[..],[Part::File(_)]))
            );
            h.decide_channel(k, &proposal.ticket, accept)?;
            if !accept {
                assert!(resources.reply(&l.b, run, audience).is_err());
                continue;
            }
        }
        let reply = resources.reply(&l.b, run, audience)?;
        let sample = l.dir.path().join("sample");
        let seal = h.recovery_sample(k, &sample)?;
        let copy = dalapp_kernel::portable::restore(&sample, &seal, &l.dir.path().join("copy"))?;
        let [Part::File(version)] = &reply.parts[..] else {
            panic!("missing image")
        };
        assert_eq!(copy.resource_file(version)?, png());
        let routes = copy.records("res_routes")?;
        assert_eq!(routes.len(), 1);
        assert_eq!(routes[0]["run"], run);
        assert_eq!(routes[0]["active"], 0);
        assert_eq!(
            routes[0]["audience"],
            serde_json::to_string(&audience).unwrap()
        );
        assert_eq!(copy.records("res_parts")?[0]["file"], version.id);
        if let Audience::Delegated(id) = audience {
            assert_eq!(h.handoff(k, &l.a, id)?.parts, reply.parts);
            assert!(h.handoff(k, &l.c, id).is_err());
            assert!(
                resources
                    .reply(&l.b, run, Audience::Delegated(id + 1))
                    .is_err()
            );
        }
        assert_eq!(resources.chunk(&l.b, &reply, 0, 0)?, png());
        assert_eq!(resources.chunk(&l.b, &reply, 0, 0)?, png());
        assert_eq!(host.count.load(Ordering::SeqCst), 1);
        resources.withdraw(run)?;
        assert!(resources.chunk(&l.b, &reply, 0, 0).is_err());
    }
    Ok(())
}

#[test]
fn the_model_can_cancel_waiting_followups_without_stopping_the_worker() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    l.automatic(&l.a)?;
    let tools = ChannelTools::new(h, k);
    let source = l.direct(&l.a, "origin")?;
    let offered = |q: &Request| {
        q.tools
            .iter()
            .any(|t| t.name == "cancel_delegation_followups")
    };
    let send = Script(|q: &Request| {
        assert!(!offered(q) || paired(q).is_some());
        match paired(q) {
            None => (
                vec![call(
                    "assign",
                    "delegate_task",
                    json!({"target":l.b.assistant,"instruction":"assigned","follow":true}),
                )],
                "",
            ),
            Some(_) => (vec![], "waiting"),
        }
    });
    h.converse(source, &Runtime::new(SERVICE, &send).with_tools(&tools))?;
    let card = h.handoffs(k, &l.a, source)?.pop().unwrap();
    let cancelled = std::cell::OnceCell::new();
    let cancel = Script(|q: &Request| match paired(q) {
        None => {
            assert!(offered(q));
            (
                vec![call("stop", "cancel_delegation_followups", json!({}))],
                "",
            )
        }
        Some((_, value)) => {
            cancelled.set(value["cancelled"].clone()).unwrap();
            (vec![], "cancelled")
        }
    });
    let next = l.direct(&l.a, "stop following up")?;
    h.converse(next, &Runtime::new(SERVICE, &cancel).with_tools(&tools))?;
    assert_eq!(cancelled.into_inner(), Some(json!(1)));
    let worker = card.worker.unwrap();
    assert_eq!(h.status(k, worker)?.phase, Phase::Accepted);
    l.answer(worker, "STILL_RETURNED")?;
    assert!(h.claim_followup(k, source).is_err());
    assert_eq!(
        h.handoff(k, &l.a, card.id)?.answer.as_deref(),
        Some("STILL_RETURNED")
    );
    Ok(())
}
