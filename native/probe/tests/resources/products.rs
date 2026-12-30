use super::*;
use dalapp_kernel::chat::{Message, Runtime};
use std::cell::Cell;

#[test]
fn payment_needs_a_live_route_real_review_and_original_versions() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = &lab.target;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let project = r.create(Kind::Project, Some(t), "项目", "")?;
    let good = r.create(Kind::Image, Some(t), "绘图", "local")?;
    let broken = r.create(Kind::Image, Some(t), "坏数据", "broken")?;
    let input = r.upload(&project.id, "source.png", None, &media(Kind::Image))?;
    let run = lab.direct(&lab.submit)?;
    let generate = |id: &str| product(id, "image", &good.id, &project.id, "out.png");
    assert!(
        r.catalog(t, run)?
            .iter()
            .all(|s| s.name != "generate_image")
    );
    assert!(matches!(
        invoke(&r, t, run, &generate("absent")),
        Err(Error::Denied)
    ));
    assert!(r.route(t, run, Audience::Group(1)).is_err());
    r.route(t, run, Audience::Private)?;
    let refusal = Restricted {
        deny: true,
        ..Restricted::new(&lab.owner)
    };
    let reject = Resources::new(&lab.home, &lab.owner, &refusal);
    assert!(matches!(
        invoke(&reject, t, run, &generate("refuse")),
        Err(Error::Denied)
    ));
    assert_eq!(refusal.count(), 0);
    assert_eq!(r.action("refuse")?.state, Effect::Rejected);
    assert!(
        invoke(
            &r,
            t,
            run,
            &product("broken", "image", &broken.id, &project.id, "out.png")
        )
        .is_err()
    );
    assert_eq!(r.action("broken")?.state, Effect::Failed);
    assert!(r.head(&project.id, "out.png")?.is_none());
    let mut preview = generate("preview");
    preview.arguments["preview"] = true.into();
    let private = version(invoke(&r, t, run, &preview)?);
    assert!(r.head(&project.id, "out.png")?.is_none());
    assert!(r.file(t, &private).is_err());
    for v in [private, input] {
        let attempt = call("steal", "release_reply", json!({"parts":[{"file":v}]}));
        assert!(matches!(invoke(&r, t, run, &attempt), Err(Error::Denied)));
    }
    let real = generate("one");
    let stored = version(invoke(&r, t, run, &real)?);
    assert_eq!(r.file(t, &stored)?, media(Kind::Image));
    assert!(invoke(&r, t, run, &real).is_err());
    assert!(
        r.execute("fresh-operation", t, run, &real, &|| false)
            .is_err()
    );
    assert_eq!(host.count(), 3);
    let mut forged = stored.clone();
    forged.digest.push('a');
    assert!(
        invoke(
            &r,
            t,
            run,
            &call(
                "forged",
                "release_reply",
                json!({"parts":[{"file":forged}]})
            )
        )
        .is_err()
    );
    let withdraw = |_: &Review| r.withdraw(run);
    let removed = Restricted {
        review_hook: Some(&withdraw),
        ..Restricted::new(&lab.owner)
    };
    let worker = Resources::new(&lab.home, &lab.owner, &removed);
    assert!(
        invoke(
            &worker,
            t,
            run,
            &product("withdraw", "image", &good.id, &project.id, "late.png")
        )
        .is_err()
    );
    assert_eq!(removed.count(), 0);
    assert!(r.route(t, run, Audience::Private).is_err());
    assert!(r.reply(t, run, Audience::Private).is_err());
    Ok(())
}

#[test]
fn withdrawal_keeps_the_edit_without_publication_or_replay() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let (h, k, t) = (&lab.home, &lab.owner, &lab.target);
    config(h, k, t, true)?;
    let host = Restricted::new(k);
    let r = Resources::new(h, k, &host);
    let original = lab.direct(&lab.submit)?;
    let first = Script(|_: &chat::Request| vec![]);
    h.converse(original, &Runtime::new("lab", &first))?;
    let run = h.replace_question(k, t, original, "edited", Some("new"))?;
    r.route(t, run, Audience::Private)?;
    let release = call(
        "order",
        "release_reply",
        json!({"parts":[{"text":"candidate"}]}),
    );
    assert!(matches!(invoke(&r, t, run, &release), Err(Error::Denied)));
    let stage = Cell::new(0);
    let model = Script(|_: &chat::Request| match stage.replace(stage.get() + 1) {
        0 => vec![release.clone()],
        1 => {
            r.withdraw(run).unwrap();
            vec![]
        }
        _ => panic!("unexpected retry"),
    });
    assert!(matches!(
        h.converse(run, &Runtime::new("lab", &model).with_tools(&r)),
        Err(Error::Stale)
    ));
    assert_eq!(stage.get(), 2);
    let active = &h.history(k, t, "", None, 1)?.records[0];
    assert_eq!(active.version, Some(run));
    assert_eq!(active.question, "new");
    assert_eq!(active.answer, None);
    assert!(r.reply(t, run, Audience::Private).is_err());
    assert!(
        h.resume_model(k, t, run, h.status(k, run)?.operation.as_deref().unwrap())
            .is_err()
    );
    assert_eq!(host.approvals.load(Ordering::SeqCst), 1);
    Ok(())
}

#[test]
fn real_chat_orders_text_files_and_media_reopens_and_withdraws_mid_download() -> Result<()> {
    let (dir, lab) = fixture()?;
    let t = &lab.target;
    config(&lab.home, &lab.owner, t, true)?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let project = r.create(Kind::Project, Some(t), "项目", "")?;
    let image = r.create(Kind::Image, Some(t), "图", "local")?;
    let audio = r.create(Kind::Audio, Some(t), "音", "local")?;
    let video = r.create(Kind::Video, Some(t), "视频", "local")?;
    let run = lab.direct(&lab.submit)?;
    r.route(t, run, Audience::Private)?;
    let text = "文字".repeat(12_000);
    let stage = Cell::new(0);
    let model = Script(|req: &chat::Request| {
        let n = stage.get();
        stage.set(n + 1);
        match n {
            0 => vec![
                product("i", "image", &image.id, &project.id, "a.png"),
                product("a", "audio", &audio.id, &project.id, "a.wav"),
                product("v", "video", &video.id, &project.id, "a.mp4"),
                call(
                    "f",
                    "file_write",
                    json!({"destination":{"project":project.id,"path":"long.txt"},"text":text}),
                ),
            ],
            1 => {
                let versions = req
                    .messages
                    .iter()
                    .filter_map(|m| {
                        if let Message::Tool { value, .. } = m {
                            Some(version(value.clone()))
                        } else {
                            None
                        }
                    })
                    .collect::<Vec<_>>();
                assert_eq!(versions.len(), 4);
                vec![call(
                    "release",
                    "release_reply",
                    json!({"parts":[{"text":"看图"},{"file":versions[0]},{"text":"听音"},{"file":versions[1]},{"file":versions[2]},{"file":versions[3]}]}),
                )]
            }
            2 => {
                assert!(r.reply(t, run, Audience::Private).is_err());
                vec![]
            }
            _ => panic!("unexpected retry"),
        }
    });
    assert_eq!(
        lab.home
            .converse(run, &Runtime::new("lab", &model).with_tools(&r))?,
        Phase::Answered
    );
    let reply = r.reply(t, run, Audience::Private)?;
    assert_eq!(reply.parts[0], Part::Text("看图".into()));
    assert_eq!(reply.parts[2], Part::Text("听音".into()));
    assert_eq!(host.count(), 3);
    let other = lab.home.add_assistant(&lab.owner, "同名", &[], "other")?;
    assert!(r.chunk(&other, &reply, 1, 0).is_err());
    assert!(r.reply(t, run, Audience::Delegated(1)).is_err());
    assert!(r.delete(&project.id, project.revision).is_err());
    let Part::File(art) = &reply.parts[1] else {
        panic!()
    };
    r.upload(&project.id, "a.png", Some(&art.id), b"same name")?;
    assert_eq!(r.chunk(t, &reply, 1, 0)?, media(Kind::Image));
    let mut altered = reply.clone();
    altered.parts.swap(1, 3);
    assert!(r.chunk(t, &altered, 1, 0).is_err());
    altered = reply.clone();
    altered.receipt.push('1');
    assert!(r.chunk(t, &altered, 1, 0).is_err());
    if let Part::File(v) = &mut altered.parts[1] {
        v.size += 1;
    }
    altered.receipt = reply.receipt.clone();
    assert!(r.chunk(t, &altered, 1, 0).is_err());
    drop(r);
    drop(lab.home);
    let home = Home::open(&dir.path().join("a"), &lab.owner)?;
    let r = Resources::new(&home, &lab.owner, &host);
    assert_eq!(r.reply(t, run, Audience::Private)?, reply);
    for (i, kind) in [(1, Kind::Image), (3, Kind::Audio), (4, Kind::Video)] {
        assert_eq!(r.chunk(t, &reply, i, 0)?, media(kind));
    }
    let first = r.chunk(t, &reply, 5, 0)?;
    assert_eq!(first.len(), dalapp_kernel::CHUNK_BYTES);
    assert_eq!(first, &text.as_bytes()[..first.len()]);
    r.withdraw(run)?;
    assert!(r.chunk(t, &reply, 5, first.len()).is_err());
    assert_eq!(host.count(), 3);
    Ok(())
}

#[test]
fn vision_requires_the_selected_model_and_grants_and_never_sends_fake_images() -> Result<()> {
    for case in ["visual", "not_selected", "text_only", "corrupt", "revoked"] {
        let (_dir, lab) = fixture()?;
        let t = &lab.target;
        config(&lab.home, &lab.owner, t, case != "text_only")?;
        let host = Restricted::new(&lab.owner);
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let p = r.create(Kind::Project, Some(t), "图像", "")?;
        let vision = r.create(Kind::Vision, Some(t), "本地验图", "local")?;
        r.create(Kind::Mcp, Some(t), "服务", "local")?;
        let bytes = if case == "corrupt" {
            b"not a png".to_vec()
        } else {
            media(Kind::Image)
        };
        let input = r.upload(&p.id, "a.png", None, &bytes)?;
        let run = lab.direct(&lab.submit)?;
        let stage = Cell::new(0);
        let model = Script(|req: &chat::Request| {
            if case == "text_only" {
                assert!(req.tools.is_empty());
                return vec![];
            }
            if stage.replace(stage.get() + 1) == 0 {
                return vec![
                    call(
                        "inspect",
                        "file_inspect",
                        json!({"service":vision.id,"project":p.id,"version":input.id,"format":"image"}),
                    ),
                    call("list", "file_list", json!({"project":p.id,"query":""})),
                ];
            }
            assert!(!matches!(case, "revoked" | "corrupt"));
            let images = req
                .messages
                .iter()
                .filter(|m| matches!(m, Message::Image { .. }))
                .count();
            if case == "visual" {
                assert_eq!(images, 1);
                let Some(Message::Image { mime, data }) = req.messages.last() else {
                    panic!()
                };
                assert_eq!(mime, "image/png");
                assert!(data.starts_with("iVBORw0KGgo"));
                assert_eq!(data.len(), bytes.len().div_ceil(3) * 4);
            } else {
                assert_eq!(images, 0);
            }
            vec![]
        });
        let revoke = |event| {
            if case == "revoked" && matches!(event, chat::Progress::ToolConfirmed { .. }) {
                r.grant(t, &vision.id, Access::None).unwrap();
            }
        };
        let runtime = Runtime::new("lab", &model)
            .with_tools(&r)
            .with_vision(if case == "not_selected" {
                "other"
            } else {
                "script"
            })
            .observe(&revoke);
        let result = lab.home.converse(run, &runtime);
        if matches!(case, "corrupt" | "revoked") {
            assert!(result.is_err());
            assert_eq!(stage.get(), 1);
        } else {
            assert_eq!(result?, Phase::Answered);
        }
        if case == "text_only" {
            assert_eq!(host.discoveries.load(Ordering::SeqCst), 0);
        }
    }
    Ok(())
}

#[test]
fn delegated_route_only_exposes_new_images_and_never_private_tools() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let t = lab.home.add_assistant(&lab.owner, "worker", &[], "data")?;
    config(&lab.home, &lab.owner, &t, true)?;
    config(&lab.home, &lab.owner, &lab.target, true)?;
    lab.home.set_channel_mode(
        &lab.owner,
        &lab.target,
        lab.home.composer(&lab.owner, &lab.target)?.policy,
        dalapp_kernel::channels::ApprovalMode::Automatic,
    )?;
    let host = Restricted::new(&lab.owner);
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let p = r.create(Kind::Project, Some(&t), "工件", "")?;
    let image = r.create(Kind::Image, Some(&t), "图片", "local")?;
    let audio = r.create(Kind::Audio, Some(&t), "音乐", "local")?;
    r.create(Kind::Memory, Some(&t), "私有", "约定")?;
    r.create(Kind::Mcp, Some(&t), "服务", "local")?;
    let source = lab.direct(&lab.submit)?;
    let handoff = lab
        .home
        .delegate(&lab.owner, source, &t, "handoff", "new image", false)?;
    let run = handoff.worker.unwrap();
    assert!(r.catalog(&t, run)?.is_empty());
    assert!(r.route(&t, run, Audience::Private).is_err());
    assert!(
        r.route(&t, run, Audience::Delegated(handoff.id + 1))
            .is_err()
    );
    let destination = Audience::Delegated(handoff.id);
    r.route(&t, run, destination)?;
    let names: Vec<_> = r.catalog(&t, run)?.into_iter().map(|s| s.name).collect();
    assert_eq!(names, vec!["generate_image", "release_reply"]);
    assert!(
        invoke(
            &r,
            &t,
            run,
            &call("steal", "memory_search", json!({"query":""}))
        )
        .is_err()
    );
    assert!(
        invoke(
            &r,
            &t,
            run,
            &product("audio", "audio", &audio.id, &p.id, "x.wav")
        )
        .is_err()
    );
    assert_eq!(host.count(), 0);
    let stage = Cell::new(0);
    let model = Script(|req: &chat::Request| match stage.replace(stage.get() + 1) {
        0 => vec![product("new", "image", &image.id, &p.id, "x.png")],
        1 => {
            let Some(Message::Tool { value, .. }) = req.messages.last() else {
                panic!()
            };
            vec![call(
                "reply",
                "release_reply",
                json!({"parts":[{"file":value["version"]}]}),
            )]
        }
        _ => vec![],
    });
    assert_eq!(
        lab.home
            .converse(run, &Runtime::new("lab", &model).with_tools(&r))?,
        Phase::Answered
    );
    let reply = r.reply(&t, run, destination)?;
    assert_eq!(r.chunk(&t, &reply, 0, 0)?, media(Kind::Image));
    assert!(
        r.reply(&t, run, Audience::Delegated(handoff.id + 1))
            .is_err()
    );
    assert_eq!(host.count(), 1);
    r.grant(&t, &p.id, Access::None)?;
    assert!(matches!(r.chunk(&t, &reply, 0, 0), Err(Error::Denied)));
    r.grant(&t, &p.id, Access::Write)?;
    assert!(matches!(r.chunk(&t, &reply, 0, 0), Err(Error::Denied)));
    assert_eq!(host.discoveries.load(Ordering::SeqCst), 0);
    Ok(())
}
