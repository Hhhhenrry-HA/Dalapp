//! Real SQLite, real admission and shared model runner. Only the provider and
//! host clock/batch inputs are fixtures; assertions observe receipts and routing.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Result, Scope, Submission, Target,
    channels::*,
    chat::{ChatModel, Delta, Message, Preset, Request, Runtime, Service, Turn},
};
use std::thread;
use tempfile::TempDir;

#[path = "channels/delegation.rs"]
mod delegation;
#[path = "channels/tasks.rs"]
mod tasks;
#[path = "channels/tools.rs"]
mod tools;

const SERVICE: &str = "offline";
struct Lab {
    home: Home,
    owner: Credential,
    a: Target,
    b: Target,
    c: Target,
    dir: TempDir,
}
impl Lab {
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
        self.home
            .set_channel_mode(&self.owner, who, ApprovalMode::Automatic)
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
    let private = l.answer(l.direct(&l.a, "private-next")?, "private answer")?;
    assert!(
        sees(&private, "PRIVATE_A")
            && !sees(&private, "MEMBER_A_ONLY")
            && !sees(&private, "PUBLIC_")
    );
    assert!(h.history(k, &l.a, "PUBLIC", None, 100)?.records.is_empty());
    h.delete_group(k, &group)?;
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
