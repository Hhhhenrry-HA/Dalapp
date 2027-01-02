//! Real SQLite, real admission and shared model runner. Only the provider and
//! host clock/batch inputs are fixtures; assertions observe receipts and routing.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Result, Scope, Submission, Target,
    channels::*,
    chat::{ChatModel, ContextMeter, Delta, Message, Preset, Request, Runtime, Service, Turn},
    resources::{Audience, ResourceHost, Resources},
};
use std::thread;
use tempfile::TempDir;

#[path = "channels/delegation.rs"]
mod delegation;
#[path = "channels/tasks.rs"]
mod tasks;
#[path = "channels/tools.rs"]
mod tools;

#[test]
fn group_draft_survives_reopen_and_late_clear_after_share() -> Result<()> {
    use dalapp_kernel::inbox::GroupDraftEdit;
    let l = Lab::new()?;
    let group = l
        .home
        .create_group(&l.owner, "team", &[l.a.clone(), l.b.clone()], false)?;
    let address = format!("group:{}", group.id);
    let edit = |text: &str, mentions| GroupDraftEdit {
        text: text.into(),
        files: vec![],
        mentions,
        everyone: false,
    };
    let initial = l
        .home
        .save_group_draft(&l.owner, &address, None, edit("body", vec![]))?
        .unwrap();
    let l = l.reopen()?;
    let restored = l.home.draft(&l.owner, &address, None)?;
    assert!(restored.as_ref() == Some(&initial));
    let same = l
        .home
        .save_group_draft(&l.owner, &address, restored, edit("body", vec![]))?;
    assert!(same.as_ref() == Some(&initial));
    let mentions = vec![l.b.assistant.clone()];
    let sent = l
        .home
        .save_group_draft(&l.owner, &address, same, edit("body", mentions.clone()))?
        .unwrap();
    assert_ne!(
        initial.group.unwrap().request,
        sent.group.as_ref().unwrap().request
    );
    let shared = l
        .home
        .accept_share(&l.owner, &address, "more".into(), vec![])?;
    let current = shared.group.as_ref().unwrap();
    assert_ne!(current.request, sent.group.as_ref().unwrap().request);
    assert_eq!(current.mentions, mentions);
    assert_eq!(shared.text, "body\nmore");
    assert!(matches!(
        l.home
            .save_group_draft(&l.owner, &address, Some(sent), edit("", vec![])),
        Err(Error::Stale)
    ));
    let l = l.reopen()?;
    assert!(l.home.draft(&l.owner, &address, None)? == Some(shared));
    Ok(())
}

const SERVICE: &str = "offline";
struct Local;
impl ResourceHost for Local {}
struct Lab {
    home: Home,
    owner: Credential,
    a: Target,
    b: Target,
    c: Target,
    dir: TempDir,
}
impl Lab {
    fn meter(&self) -> ContextMeter<'_> {
        ContextMeter {
            resources: Resources::new(&self.home, &self.owner, &Local),
            channels: ChannelTools::new(&self.home, &self.owner),
            place: Some("phone"),
        }
    }
    fn new() -> Result<Self> {
        let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
        let owner = Credential::issue()?;
        let home = Home::create(&dir.path().join("isolated"), &owner)?;
        let models = ["alpha", "beta"]
            .into_iter()
            .map(|name| Preset {
                name: name.into(),
                window: 128000,
                reserve: 2048,
                tools: true,
                reasoning: false,
                ..Preset::default()
            })
            .collect();
        home.register_service(
            &owner,
            &Service {
                id: SERVICE.into(),
                revision: 1,
                models,
            },
        )?;
        let mut targets = vec![];
        for (secret, model) in [
            ("PRIVATE_A", "alpha"),
            ("PRIVATE_B", "beta"),
            ("PRIVATE_C", "alpha"),
        ] {
            let target =
                home.add_assistant(&owner, "小林", &[secret.into()], "NOT_GROUP_SOURCE")?;
            home.select_model(&owner, &target, 0, SERVICE, model)?;
            targets.push(target);
        }
        let [a, b, c] = targets.try_into().unwrap();
        Ok(Self {
            home,
            owner,
            a,
            b,
            c,
            dir,
        })
    }
    fn reopen(self) -> Result<Self> {
        let Self {
            home,
            owner,
            a,
            b,
            c,
            dir,
        } = self;
        drop(home);
        let home = Home::open(&dir.path().join("isolated"), &owner)?;
        Ok(Self {
            home,
            owner,
            a,
            b,
            c,
            dir,
        })
    }
    fn direct(&self, target: &Target, request: &str) -> Result<i64> {
        match self.home.submit(
            &self.owner,
            &Submission {
                target: target.clone(),
                request: request.into(),
                text: format!("question:{request}"),
                base: None,
            },
        )? {
            Receipt::Admitted { run } => Ok(run),
            _ => panic!(),
        }
    }
    fn answer(&self, run: i64, text: &str) -> Result<Request> {
        let captured = std::cell::OnceCell::new();
        let model = Model(|request: &Request| {
            captured.set(request.clone()).unwrap();
            Ok(text.to_owned())
        });
        assert_eq!(
            self.home.converse(run, &Runtime::new(SERVICE, &model))?,
            Phase::Answered
        );
        Ok(captured.into_inner().unwrap())
    }
    fn approve(&self, run: i64, accept: bool) -> Result<Option<i64>> {
        let choices = self.home.channel_approvals(&self.owner)?;
        let item = choices.iter().find(|item| item.ticket.run == run).unwrap();
        self.home.decide_channel(&self.owner, &item.ticket, accept)
    }
    fn automatic(&self, who: &Target) -> Result<()> {
        let seen = self.home.composer(&self.owner, who)?;
        self.home
            .set_channel_mode(&self.owner, who, seen.policy, ApprovalMode::Automatic)
    }
    /// Plans are created at host time 0 so a start in 1970 is still ahead.
    fn schedule(&self, who: &Target, spec: &Schedule) -> Result<Plan> {
        self.home.schedule(&self.owner, who, spec, &Fixed, 0)
    }
    fn claim(&self, plan: &Plan, now: i64) -> Result<Claim> {
        self.home.claim_due(&self.owner, plan, now, &Fixed)
    }
}

/// Zones whose offset never changes; DST lives with the TZif reader's tests.
struct Fixed;
impl Zones for Fixed {
    fn offset_ms(&self, zone: &str, _: i64) -> Result<i64> {
        match zone {
            "UTC" => Ok(0),
            "Asia/Shanghai" => Ok(8 * 3_600_000),
            _ => Err(Error::Invalid),
        }
    }
}

struct Model<F>(F);
impl<F: Fn(&Request) -> Result<String>> ChatModel for Model<F> {
    fn generate(
        &self,
        operation: &str,
        request: &Request,
        _: &mut dyn FnMut(Delta) -> bool,
    ) -> Result<Turn> {
        Ok(Turn {
            text: self.0(request)?,
            reasoning: None,
            calls: vec![],
            receipt: format!("ack:{operation}"),
        })
    }
}
fn sees(request: &Request, needle: &str) -> bool {
    request.messages.iter().any(|message| match message {
        Message::User(text) | Message::Assistant { text, .. } | Message::Summary(text) => {
            text.contains(needle)
        }
        _ => false,
    })
}

#[test]
fn typed_mentions_freeze_a_shared_public_prefix_but_never_private_work() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let group = h.create_group(k, "project", &[l.a.clone(), l.b.clone()], false)?;
    let plain = h.post_to_group(k, &group, "one", "@小林", &[])?;
    assert!(matches!(
        h.claim_mention(k, &group, plain, &l.a),
        Err(Error::Denied)
    ));
    assert!(matches!(
        h.post_to_group(k, &group, "one", "changed", &[]),
        Err(Error::Conflict)
    ));
    assert!(matches!(
        h.post_to_group(k, &group, "two", "attack", std::slice::from_ref(&l.c)),
        Err(Error::Denied)
    ));
    let event = h.post_to_group(
        k,
        &group,
        "two",
        "PUBLIC_INPUT",
        &[l.a.clone(), l.b.clone()],
    )?;
    assert_eq!(
        h.post_to_group(
            k,
            &group,
            "two",
            "PUBLIC_INPUT",
            &[l.b.clone(), l.a.clone()]
        )?,
        event
    );
    let a = h.claim_mention(k, &group, event, &l.a)?;
    assert_eq!(h.claim_mention(k, &group, event, &l.a)?, a);
    assert!(matches!(l.direct(&l.a, "busy"), Err(Error::Busy)));
    h.member_note(k, a, "MEMBER_A_ONLY")?;
    h.post_to_group(k, &group, "later", "AFTER_CUT", &[])?;
    let first = l.answer(a, "PUBLIC_A")?;
    assert_eq!(first.model, "alpha");
    assert!(sees(&first, "PUBLIC_INPUT") && sees(&first, "MEMBER_A_ONLY"));
    assert!(!sees(&first, "AFTER_CUT") && !sees(&first, "PRIVATE_"));
    let b = h.claim_mention(k, &group, event, &l.b)?;
    let second = l.answer(b, "PUBLIC_B")?;
    assert_eq!(second.model, "beta");
    assert!(
        !sees(&second, "PUBLIC_A")
            && !sees(&second, "AFTER_CUT")
            && !sees(&second, "MEMBER_A_ONLY")
    );
    let next = h.post_to_group(k, &group, "next", "NEXT", std::slice::from_ref(&l.a))?;
    let third = l.answer(h.claim_mention(k, &group, next, &l.a)?, "PUBLIC_C")?;
    assert!(sees(&third, "MEMBER_A_ONLY") && sees(&third, "PUBLIC_B") && sees(&third, "AFTER_CUT"));
    assert!(
        h.group_posts(k, &group)?
            .iter()
            .all(|p| !p.body.contains("MEMBER_A_ONLY"))
    );
    assert_eq!(h.group_work(k, &group, &l.a)?[0].notes, ["MEMBER_A_ONLY"]);
    assert!(
        h.group_page(k, &group, None, "MEMBER_A_ONLY", 8)?
            .is_empty()
    );
    assert!(h.group_page(k, &group, None, "project", 8)?.is_empty());
    assert_eq!(
        h.group_page(k, &group, None, "public_input", 8)?[0].id,
        event
    );
    assert_eq!(h.group_page(k, &group, Some(event), "林", 1)?[0].id, plain);
    assert!(h.group_page(k, &group, Some(plain), "林", 1)?.is_empty());
    let private = l.answer(
        l.direct(&l.a, "private-next")?,
        &"private answer".repeat(160),
    )?;
    assert!(
        sees(&private, "PRIVATE_A")
            && !sees(&private, "MEMBER_A_ONLY")
            && !sees(&private, "PUBLIC_")
    );
    assert!(h.history(k, &l.a, "PUBLIC", None, 100)?.records.is_empty());
    let keep = l.direct(&l.a, "自己的新提问")?;
    l.answer(keep, &"保存最新一条".repeat(1200))?;
    let observed = h.timeline(k, &l.a, "", None, 1)?;
    let stamp = dalapp_kernel::chat::Seen {
        selection: observed.selection,
        policy: observed.policy,
        history: observed.revision,
        compaction: Some(h.compression_preference(k)?),
    };
    let compact = h.compact_private(k, &l.a, "manual", &stamp, &[(SERVICE, 1)], false)?;
    let writer = Model(|req: &Request| {
        assert!(sees(req, "private-next"));
        assert!(!sees(req, "PUBLIC_") && !sees(req, "MEMBER_A_ONLY"));
        assert!(!sees(req, "自己的新提问"));
        Ok("旧约定".into())
    });
    assert_eq!(
        h.converse(compact, &Runtime::new(SERVICE, &writer))?,
        Phase::Compacted
    );
    h.delete_group(k, &group)?;
    let timeline = h.timeline(k, &l.a, "", None, 3)?;
    assert_eq!(timeline.checkpoint.unwrap().text, "旧约定");
    assert!(matches!(h.group(k, group.id), Err(Error::Missing)));
    assert_eq!(
        h.history(k, &l.a, "private-next", None, 10)?.records.len(),
        1
    );
    Ok(())
}

#[test]
fn changing_membership_revokes_inflight_publication_and_rejoining_does_not_restore_history()
-> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let g = h.create_group(k, "room", &[l.a.clone(), l.b.clone()], true)?;
    let id = h.post_to_group(k, &g, "m", "PREVIOUS_EPOCH", std::slice::from_ref(&l.a))?;
    let a = h.claim_mention(k, &g, id, &l.a)?;
    h.member_note(k, a, "OLD_WORK")?;
    l.answer(a, "WITHHELD")?;
    let ticket = h.channel_approvals(k)?.pop().unwrap().ticket;
    let g = h.update_group(k, &g, "room", std::slice::from_ref(&l.b), true)?;
    assert!(matches!(h.group_work(k, &g, &l.a), Err(Error::Denied)));
    let g = h.update_group(k, &g, "room", &[l.a.clone(), l.b.clone()], true)?;
    assert!(h.decide_channel(k, &ticket, true).is_err());
    assert!(h.claim_mention(k, &g, id, &l.a).is_err());
    let id = h.post_to_group(k, &g, "m2", "NEW_EPOCH", std::slice::from_ref(&l.a))?;
    let request = l.answer(h.claim_mention(k, &g, id, &l.a)?, "NEW_ANSWER")?;
    assert!(
        sees(&request, "NEW_EPOCH")
            && !sees(&request, "PREVIOUS_EPOCH")
            && !sees(&request, "OLD_WORK")
    );
    let l = l.reopen()?;
    assert!(l.home.channel_approvals(&l.owner)?.is_empty());
    assert!(
        l.home
            .group_posts(&l.owner, &g)?
            .iter()
            .all(|p| p.author.is_none())
    );
    Ok(())
}

#[test]
fn opposed_decisions_rebinding_and_peer_mentions_are_bound_to_the_exact_publication() -> Result<()>
{
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let g = h.create_group(k, "room", &[l.a.clone(), l.b.clone()], false)?;
    let reviewer = h.bind(k, &l.a, Scope::Review)?;
    let other = h.bind(k, &l.b, Scope::Review)?;
    let forward = h.bind(k, &l.a, Scope::Forward)?;
    let id = h.post_to_group(k, &g, "owner", "ask", std::slice::from_ref(&l.a))?;
    let a = h.claim_mention(k, &g, id, &l.a)?;
    assert!(
        h.address_group_reply(k, a, std::slice::from_ref(&l.a), id)
            .is_err()
    );
    h.address_group_reply(k, a, std::slice::from_ref(&l.b), id)?;
    l.answer(a, "QUESTION_TO_B")?;
    assert!(h.channel_approvals(&other.credential)?.is_empty());
    assert!(matches!(
        h.channel_notices(&forward.credential, false),
        Err(Error::Denied)
    ));
    let item = h.channel_approvals(&reviewer.credential)?.pop().unwrap();
    assert!(
        matches!(item.action,Action::Publish{ref mentions,..} if mentions==std::slice::from_ref(&l.b.assistant))
    );
    assert!(!h.channel_notices(k, true)?[0].system);
    assert!(h.channel_notices(k, false)?[0].system);
    assert!(h.channel_notices(k, false)?.is_empty());
    h.revoke(k, reviewer.id)?;
    let replacement = h.bind(k, &l.a, Scope::Review)?;
    for key in [
        &reviewer.credential,
        &replacement.credential,
        &other.credential,
    ] {
        assert!(h.decide_channel(key, &item.ticket, true).is_err());
    }
    h.decide_channel(k, &item.ticket, false)?;
    assert!(h.group_work(k, &g, &l.a)?[0].rejected);
    assert!(!h.group_posts(k, &g)?.iter().any(|p| p.author.is_some()));
    assert!(h.channel_notices(k, false)?.is_empty());
    let id = h.post_to_group(k, &g, "owner2", "ask", std::slice::from_ref(&l.a))?;
    let a = h.claim_mention(k, &g, id, &l.a)?;
    h.address_group_reply(k, a, std::slice::from_ref(&l.b), id)?;
    l.answer(a, "NEW_QUESTION")?;
    let ticket = h.channel_approvals(k)?.pop().unwrap().ticket;
    let (yes, no) = thread::scope(|s| {
        let yes = s.spawn(|| h.decide_channel(k, &ticket, true));
        let no = h.decide_channel(&replacement.credential, &ticket, false);
        (yes.join().unwrap(), no)
    });
    assert!(matches!(
        (&yes, &no),
        (Ok(_), Err(Error::Stale)) | (Err(Error::Stale), Ok(_))
    ));
    let published = h
        .group_posts(k, &g)?
        .into_iter()
        .filter(|e| e.author.is_some())
        .collect::<Vec<_>>();
    assert_eq!(published.len(), usize::from(yes.is_ok()));
    if let Some(post) = published.first() {
        let b = h.claim_mention(k, &g, post.id, &l.b)?;
        h.stop_group(k, &g)?;
        assert_eq!(h.status(k, b)?.phase, Phase::Stopped);
    }
    Ok(())
}

// Only a public address may buy a turn. Multiple wakeups or a restart must
// never buy it again, and simultaneous peers must see the same frozen round.
#[test]
fn group_relay_waits_for_the_round_and_consumes_each_public_address_once() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let peers = [l.a.clone(), l.b.clone(), l.c.clone()];
    let g = h.create_group(k, "relay", &peers, false)?;
    let event = h.post_to_group(k, &g, "relay", "begin", &peers[..2])?;
    let a = h.claim_mention(k, &g, event, &l.a)?;
    let b = h.claim_mention(k, &g, event, &l.b)?;
    h.address_group_reply(k, a, &peers[1..], event)?;
    l.answer(a, "B_AND_C")?;
    let installed = [(SERVICE, 1)];
    h.claim_group_rounds(k, &installed)?;
    assert!(h.group_activity(k, g.id)?.waiting.is_empty());
    l.approve(a, true)?;
    h.claim_group_rounds(k, &installed)?;
    assert!(h.group_work(k, &g, &l.c)?.is_empty());
    assert_eq!(h.group_activity(k, g.id)?.waiting.len(), 2);
    h.address_group_reply(k, b, &peers[..1], event)?;
    l.answer(b, "THEN_A")?;
    l.approve(b, true)?;
    h.claim_group_rounds(k, &installed)?;
    h.claim_group_rounds(k, &installed)?;
    let later_b = h.group_work(k, &g, &l.b)?.pop().unwrap().run;
    let c = h.group_work(k, &g, &l.c)?.pop().unwrap().run;
    assert!(sees(&l.answer(later_b, "SIMULTANEOUS")?, "THEN_A"));
    h.claim_group_rounds(k, &installed)?;
    assert_eq!(h.group_work(k, &g, &l.a)?.len(), 1);
    assert!(!sees(&l.answer(c, "C_ANSWER")?, "SIMULTANEOUS"));
    h.claim_group_rounds(k, &installed)?;
    let later_a = h.group_work(k, &g, &l.a)?.pop().unwrap().run;
    h.address_group_reply(k, later_a, &peers[1..], event)?;
    let input = l.answer(later_a, "NO_REPLAY")?;
    assert!(sees(&input, "SIMULTANEOUS") && sees(&input, "C_ANSWER"));
    l.approve(later_a, true)?;
    let l = l.reopen()?;
    l.home.claim_group_rounds(&l.owner, &installed)?;
    assert!(l.home.group_activity(&l.owner, g.id)?.active.is_empty());
    assert_eq!(l.home.group_work(&l.owner, &g, &l.b)?.len(), 2);
    Ok(())
}

// A draft must predict the request received by the model after a change
// of model, grants or recipients. Missing tools or files can lead to an
// unexpected paid compaction. Looking at the ring must not admit any work.
#[test]
fn draft_meter_matches_the_next_private_and_addressed_group_request() -> Result<()> {
    use dalapp_kernel::resources::{Item, Kind, McpCost, McpTool};
    use serde_json::{json, to_vec};
    use std::sync::atomic::{AtomicUsize, Ordering};
    struct Catalog(AtomicUsize);
    fn tools() -> Vec<McpTool> {
        vec![McpTool {
            name: "lookup".into(),
            description: r#"查阅 "资料""#.into(),
            input_schema: json!({"type":"object","properties":{"词条":{"type":"string"}}}),
        }]
    }
    impl ResourceHost for Catalog {
        fn available(&self, item: &Item) -> bool {
            item.kind == Kind::Mcp
        }
        fn known_mcp(&self, item: &Item) -> Result<Option<McpCost>> {
            McpCost::measure(item, &tools()).map(Some)
        }
        fn discover(&self, _: &Item, _: &dyn Fn() -> bool) -> Result<Vec<McpTool>> {
            self.0.fetch_add(1, Ordering::Relaxed);
            Ok(tools())
        }
    }
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let catalog = Catalog(AtomicUsize::new(0));
    let meter = ContextMeter {
        resources: Resources::new(h, k, &catalog),
        ..l.meter()
    };
    let private = |base| {
        h.context_reading(
            k,
            &l.a,
            None,
            dalapp_kernel::inbox::Draft {
                text: "question:ask".into(),
                files: vec![],
                group: None,
            },
            base,
            &meter,
        )
    };
    let before = private(None)?;
    h.select_model(k, &l.a, 1, SERVICE, "beta")?;
    let switched = private(before)?;
    meter
        .resources
        .create(Kind::Project, Some(&l.a), "Notes", "")?;
    meter
        .resources
        .create(Kind::Mcp, Some(&l.a), "查阅", "local")?;
    let after = private(switched)?.ok_or(Error::Missing)?;
    assert_eq!(catalog.0.load(Ordering::Relaxed), 0);
    let verify = |run, audience, expected: serde_json::Value| -> Result<()> {
        meter.resources.route(&l.a, run, audience)?;
        let model = Model(|request: &Request| {
            assert_eq!(expected, json!(to_vec(request).unwrap().len()));
            Ok("done".into())
        });
        h.converse(
            run,
            &Runtime::new(SERVICE, &model)
                .at(meter.place.unwrap())
                .with_tools(&meter.resources)
                .with_tools(&meter.channels),
        )?;
        Ok(())
    };
    verify(
        l.direct(&l.a, "ask")?,
        Audience::Private,
        json!(after)["units"].clone(),
    )?;
    let members = [l.a.clone(), l.b.clone()];
    let g = h.create_group(k, "team", &members, false)?;
    let input = h.prepare_attachment(k, Some("记录.txt".into()), Some("text/plain".into()))?;
    let id = &input.id;
    std::fs::write(
        l.dir.path().join("isolated").join(format!("incoming-{id}")),
        "\u{feff}核对\n文件",
    )?;
    let file = h.inspect_input(k, input, false)?;
    let earlier = json!(h.group_usage(k, &g, false, GroupMeterDraft::default(), &meter)?);
    let draft = serde_json::from_value(json!({
        "body":"问", "files":[file], "mentions":[l.a.assistant], "base":earlier["history"]
    }))
    .unwrap();
    let measured = json!(h.group_usage(k, &g, false, draft, &meter)?);
    assert!(h.group_work(k, &g, &l.a)?.is_empty());
    let expected = measured["members"]
        .as_array()
        .unwrap()
        .iter()
        .find(|v| v["assistant"] == l.a.assistant)
        .unwrap()["tokens"]
        .clone();
    h.send_group(
        k,
        &g,
        &GroupInput {
            request: "go".into(),
            body: "问".into(),
            mentions: vec![l.a.clone()],
            files: vec![file],
        },
    )?;
    let run = h.group_work(k, &g, &l.a)?.pop().ok_or(Error::Missing)?.run;
    verify(run, Audience::Group(g.id), expected)?;
    assert_eq!(catalog.0.load(Ordering::Relaxed), 1);
    Ok(())
}

// Group checkpoints survive restart, not departure. They must never enter
// a peer's context or the owner's private chat, even after clearing either.
#[test]
fn group_summary_uses_its_own_member_and_membership_epoch() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let members = [l.a.clone(), l.b.clone()];
    let group = h.create_group(k, "case", &members, false)?;
    let first = h.post_to_group(k, &group, "one", &"OLD_BODY".repeat(100), &members[..1])?;
    let run = h.claim_mention(k, &group, first, &l.a)?;
    h.member_note(k, run, "MY_NOTE")?;
    l.answer(run, "FIRST")?;
    let g = h.edit_group(k, Some(&group), "renamed", "NEW_RULE", &members, false)?;
    h.post_to_group(k, &g, "second", "AFTER_CHANGE", &[])?;
    h.post_to_group(k, &g, "latest", "KEEP_THIS", &[])?;
    let usage =
        serde_json::json!(h.group_usage(k, &g, true, GroupMeterDraft::default(), &l.meter())?);
    let stamp: GroupStamp = serde_json::from_value(
        usage["members"]
            .as_array()
            .unwrap()
            .iter()
            .find(|v| v["assistant"] == l.a.assistant)
            .unwrap()["seen"]
            .clone(),
    )
    .unwrap();
    let installed = [(SERVICE, 1)];
    assert!(
        h.compact_group(k, &g, &l.b, "cross", &stamp, &installed)
            .is_err()
    );
    let id = h.compact_group(k, &g, &l.a, "manual", &stamp, &installed)?;
    let writer = Model(|q: &Request| {
        assert!(sees(q, "MY_NOTE") && sees(q, "AFTER_CHANGE"));
        assert!(!sees(q, "KEEP_THIS"));
        Ok("PRIVATE_GROUP_NOTE".into())
    });
    assert_eq!(
        h.converse(id, &Runtime::new(SERVICE, &writer))?,
        Phase::Compacted
    );
    assert_eq!(
        h.compact_group(k, &g, &l.a, "manual", &stamp, &installed)?,
        id
    );
    assert!(
        h.compact_group(k, &g, &l.a, "stale", &stamp, &installed)
            .is_err()
    );
    let l = l.reopen()?;
    let (h, k) = (&l.home, &l.owner);
    let p = l.direct(&l.a, "private")?;
    assert!(!sees(&l.answer(p, "OK")?, "PRIVATE_GROUP_NOTE"));
    h.clear_private(k, &l.a, h.composer(k, &l.a)?.history_epoch)?;
    let event = h.post_to_group(k, &g, "ask", "AFTER_RESTART", &members)?;
    let mine = l.answer(h.claim_mention(k, &g, event, &l.a)?, "MINE")?;
    let peer = l.answer(h.claim_mention(k, &g, event, &l.b)?, "PEER")?;
    for text in ["NEW_RULE", "KEEP_THIS", "AFTER_RESTART"] {
        assert!(sees(&mine, text) && sees(&peer, text));
    }
    assert!(sees(&mine, "PRIVATE_GROUP_NOTE") && !sees(&mine, "OLD_BODY"));
    assert!(!sees(&peer, "PRIVATE_GROUP_NOTE") && sees(&peer, "OLD_BODY"));
    let away = h.update_group(k, &g, "renamed", &members[1..], false)?;
    h.post_to_group(k, &away, "absence", "ABSENCE", &[])?;
    let back = h.update_group(k, &away, "renamed", &members, false)?;
    let next = h.post_to_group(k, &back, "later", "LATER", &members[..1])?;
    let clean = l.answer(h.claim_mention(k, &back, next, &l.a)?, "NOW")?;
    assert!(
        sees(&clean, "LATER") && !sees(&clean, "ABSENCE") && !sees(&clean, "PRIVATE_GROUP_NOTE")
    );
    h.erase_group(k, &back, false)?;
    Ok(())
}

#[test]
fn lost_model_receipt_and_membership_change_during_generation_do_not_publish() -> Result<()> {
    let l = Lab::new()?;
    let (h, k) = (&l.home, &l.owner);
    let group = h.create_group(k, "room", &[l.a.clone(), l.b.clone()], false)?;
    let event = h.post_to_group(k, &group, "q", "check", &[l.a.clone(), l.b.clone()])?;
    let run = h.claim_mention(k, &group, event, &l.a)?;
    let peer = h.claim_mention(k, &group, event, &l.b)?;
    let missing = Model(|_: &Request| Err(Error::Unconfirmed));
    assert!(matches!(
        h.converse(run, &Runtime::new(SERVICE, &missing)),
        Err(Error::Unconfirmed)
    ));
    let change = Model(|_: &Request| {
        h.update_group(k, &group, "changed", std::slice::from_ref(&l.a), false)?;
        Ok("LATE_ANSWER".into())
    });
    let result = h.converse(peer, &Runtime::new(SERVICE, &change));
    assert!(matches!(result, Ok(Phase::Stopped) | Err(Error::Stale)));
    assert!(
        h.group_posts(k, &h.group(k, group.id)?)?
            .iter()
            .all(|p| p.author.is_none())
    );
    assert!(h.delete_group(k, &h.group(k, group.id)?).is_err());
    assert_eq!(h.status(k, run)?.phase, Phase::Unconfirmed);
    Ok(())
}
