//! K1 model selection, K2 standing context and K4 tool loop through the real kernel.
use dalapp_kernel::{
    Credential, Error, Home, Phase, Receipt, Result, Submission, Target,
    chat::*,
    resources::{Access, Kind, ResourceHost, Resources},
};
use serde_json::{Value, json};
use std::cell::{Cell, RefCell};

fn setup(dir: &std::path::Path) -> Result<(Home, Credential, Target)> {
    let key = Credential::issue()?;
    let h = Home::create(&dir.join("home"), &key)?;
    let t = h.add_assistant(&key, "小林", &[], "original")?;
    h.register_service(
        &key,
        &Service {
            id: "local".into(),
            revision: 1,
            models: ["a", "b"]
                .map(|name| Preset {
                    name: name.into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: true,
                    reasoning: false,
                    ..Preset::default()
                })
                .into(),
        },
    )?;
    h.select_model(&key, &t, 0, "local", "a")?;
    Ok((h, key, t))
}
fn input(t: &Target, id: &str) -> Submission {
    Submission {
        target: t.clone(),
        request: id.into(),
        text: id.into(),
        base: None,
    }
}
fn admitted(receipt: Receipt) -> i64 {
    match receipt {
        Receipt::Admitted { run } => run,
        Receipt::Accepted => panic!("not admitted"),
    }
}
struct Model<F>(F);
impl<F: Fn(&Request) -> Result<Turn>> ChatModel for Model<F> {
    fn generate(&self, _: &str, r: &Request, _: &mut dyn FnMut(Delta) -> bool) -> Result<Turn> {
        (self.0)(r)
    }
}
fn turn(text: &str, calls: Vec<ToolCall>) -> Turn {
    Turn {
        text: text.into(),
        receipt: "ok".into(),
        reasoning: None,
        calls,
    }
}
fn call(id: &str, arguments: Value) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: "lookup".into(),
        arguments,
    }
}

#[test]
fn a_selection_change_waits_for_the_turn_and_a_stale_send_keeps_the_draft() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let installed = [("local", 1)];
    let (policy, _, history) = h.chat_preconditions(&k, &t)?;
    let run =
        admitted(h.submit_chat_checked(&k, &input(&t, "one"), &installed, 1, policy, history)?);
    // Before: an owner could switch the model while the run used the old one.
    assert!(matches!(
        h.select_model(&k, &t, 1, "local", "b"),
        Err(Error::Busy)
    ));
    let model = Model(|r: &Request| {
        assert_eq!(r.model, "a");
        Ok(turn("done", vec![]))
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model))?,
        Phase::Answered
    );
    assert_eq!(h.select_model(&k, &t, 1, "local", "b")?, 2);
    // The window still shows revision 1: refused, nothing admitted.
    assert!(matches!(
        h.submit_chat_checked(&k, &input(&t, "two"), &installed, 1, policy, history),
        Err(Error::Stale)
    ));
    assert!(h.history(&k, &t, "two", None, 1)?.records.is_empty());
    // A retry of an already admitted request is answered by its receipt.
    assert_eq!(
        admitted(h.submit_chat_checked(&k, &input(&t, "one"), &installed, 1, policy, history)?),
        run
    );
    let (policy2, _, history2) = h.chat_preconditions(&k, &t)?;
    admitted(h.submit_chat_checked(&k, &input(&t, "two"), &installed, 2, policy2, history2)?);
    Ok(())
}

struct Local;
impl ResourceHost for Local {}

#[test]
fn the_request_carries_identity_place_and_only_the_admitted_directory() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let other = h.add_assistant(&k, "小白", &[], "original")?;
    let r = Resources::new(&h, &k, &Local);
    let mine = r.create(Kind::Memory, Some(&t), "喜欢的茶", "PRIVATE_BODY")?;
    r.create(Kind::Memory, Some(&other), "OTHER_PRIVATE", "x")?;
    let shared = r.create(Kind::Skill, None, "周报格式", "SKILL_BODY")?;
    r.grant(&t, &shared.id, Access::Read)?;
    let mut profile = h.profile(&k, &t)?;
    profile.persona = "PERSONA_TEXT".into();
    let owner = h.set_owner_profile(&k, 0, "OWNER_FACT")?;
    assert!(matches!(
        h.set_owner_profile(&k, 0, "stale"),
        Err(Error::Stale)
    ));
    let revision = h.set_profile(&k, &t, &profile)?;
    // A concurrent edit based on the old revision is refused.
    assert!(matches!(h.set_profile(&k, &t, &profile), Err(Error::Stale)));
    let run = admitted(h.submit(&k, &input(&t, "hi"))?);
    let late = r.create(Kind::Memory, Some(&t), "LATE_GRANT", "y")?;
    let seen = RefCell::new(String::new());
    let model = Model(|req: &Request| {
        seen.replace(req.system.clone());
        Ok(turn("ok", vec![]))
    });
    let runtime = Runtime::new("local", &model)
        .at("PLACE_NAME")
        .with_tools(&r);
    h.converse(run, &runtime)?;
    let system = seen.take();
    for present in [
        "小林",
        "PLACE_NAME",
        "PERSONA_TEXT",
        "OWNER_FACT",
        "喜欢的茶",
        "周报格式",
    ] {
        assert!(system.contains(present), "{present} missing");
    }
    for absent in [
        "PRIVATE_BODY",
        "SKILL_BODY",
        "OTHER_PRIVATE",
        "LATE_GRANT",
        &mine.id,
    ] {
        assert!(!system.contains(absent), "{absent} leaked");
    }
    drop(late);
    h.select_model(&k, &other, 0, "local", "b")?;
    let second = admitted(h.submit(&k, &input(&other, "next"))?);
    h.converse(second, &runtime)?;
    let system = seen.take();
    assert!(system.contains("OWNER_FACT"));
    assert!(!system.contains("PERSONA_TEXT"));
    assert!(!system.contains("喜欢的茶"));
    assert_eq!(h.profile(&k, &t)?.revision, revision);
    drop(h);
    let h = Home::open(&dir.path().join("home"), &k)?;
    assert_eq!(h.owner_profile(&k)?, owner);
    h.set_owner_profile(&k, owner.revision, "")?;
    assert!(matches!(
        h.set_owner_profile(&k, 0, "stale"),
        Err(Error::Stale)
    ));
    Ok(())
}

/// Refuses odd-numbered arguments before any effect, so the model can correct them.
#[derive(Default)]
struct Lookup {
    effects: RefCell<Vec<Value>>,
}
impl Tools for Lookup {
    fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
        Ok(vec![ToolSpec {
            name: "lookup".into(),
            description: String::new(),
            parameters: json!({"type":"object"}),
        }])
    }
    fn execute(
        &self,
        op: &str,
        _: &Target,
        _: i64,
        c: &ToolCall,
        _: &dyn Fn() -> bool,
    ) -> Result<ToolResult> {
        if c.arguments["n"].as_i64().is_some_and(|n| n % 2 == 1) {
            return Err(Error::Invalid);
        }
        self.effects.borrow_mut().push(c.arguments.clone());
        Ok(ToolResult {
            receipt: format!("r-{op}"),
            value: json!({"n": c.arguments["n"]}),
        })
    }
}

#[test]
fn a_long_tool_loop_corrects_refused_calls_and_notices_repetition_without_storing_it() -> Result<()>
{
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let tools = Lookup::default();
    let run = admitted(h.submit(&k, &input(&t, "go"))?);
    let steps = Cell::new(0usize);
    let notices = RefCell::new(Vec::new());
    // 40 steps exceed the former fixed 32-step cap. Step 0 is refused; steps
    // 1..=3 repeat identical arguments; the rest vary.
    let model = Model(|req: &Request| {
        if let Some(Message::Tool { value, .. }) = req.messages.last() {
            notices
                .borrow_mut()
                .push((steps.get(), value.get("notice").is_some(), value.clone()));
        }
        let n = steps.get();
        steps.set(n + 1);
        Ok(match n {
            40 => turn("done", vec![]),
            0 => turn("", vec![call(&format!("c{n}"), json!({"n":1}))]),
            1..=3 => turn("", vec![call(&format!("c{n}"), json!({"n":2}))]),
            _ => turn("", vec![call(&format!("c{n}"), json!({"n": 2 * n}))]),
        })
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&tools))?,
        Phase::Answered
    );
    let notices = notices.into_inner();
    assert_eq!(notices[0].2, json!({"error":"invalid_arguments"}));
    let flagged: Vec<_> = notices.iter().filter(|n| n.1).map(|n| n.0).collect();
    assert_eq!(flagged, [4]);
    assert_eq!(tools.effects.borrow().len(), 39);
    // The persisted batches replay exactly and contain no notice.
    let history = h.history(&k, &t, "", None, 1)?;
    assert_eq!(history.records[0].answer.as_deref(), Some("done"));
    let next = admitted(h.submit(&k, &input(&t, "again"))?);
    let replayed = RefCell::new(None);
    let model = Model(|req: &Request| {
        replayed.replace(Some(req.messages.clone()));
        Ok(turn("ok", vec![]))
    });
    h.converse(next, &Runtime::new("local", &model).with_tools(&tools))?;
    let text = serde_json::to_string(&replayed.into_inner()).unwrap();
    assert!(!text.contains("notice"));
    Ok(())
}

#[test]
fn stale_policy_and_history_refuse_new_sends_and_service_retire_cancels_live_turn() -> Result<()> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let installed = [("local", 1)];
    let (sel, _) = h.model_selection(&k, &t)?;
    let (policy, _, history) = h.chat_preconditions(&k, &t)?;

    // Admit once, then change policy: retry of admitted request still succeeds,
    // while a new send with the old policy is refused as Stale.
    let first = admitted(h.submit_chat_checked(
        &k,
        &input(&t, "same"),
        &installed,
        sel,
        policy,
        history,
    )?);
    h.converse(
        first,
        &Runtime::new("local", &Model(|_: &Request| Ok(turn("v1", vec![])))),
    )?;
    h.allow_writes(&k, &t, false)?;
    assert_eq!(
        admitted(h.submit_chat_checked(
            &k,
            &input(&t, "same"),
            &installed,
            sel,
            policy,
            history,
        )?),
        first
    );
    assert!(matches!(
        h.submit_chat_checked(
            &k,
            &input(&t, "new-after-policy"),
            &installed,
            sel,
            policy,
            history,
        ),
        Err(Error::Stale)
    ));

    // Changing channel approval mode also bumps policy and refuses stale sends.
    let (policy_mode, _, history_mode) = h.chat_preconditions(&k, &t)?;
    h.set_channel_mode(
        &k,
        &t,
        policy_mode,
        dalapp_kernel::channels::ApprovalMode::Automatic,
    )?;
    assert!(matches!(
        h.set_channel_mode(
            &k,
            &t,
            policy_mode,
            dalapp_kernel::channels::ApprovalMode::Ask
        ),
        Err(Error::Stale)
    ));
    assert_eq!(
        h.composer(&k, &t)?.mode,
        dalapp_kernel::channels::ApprovalMode::Automatic
    );
    assert!(matches!(
        h.submit_chat_checked(
            &k,
            &input(&t, "new-after-approval-mode"),
            &installed,
            sel,
            policy_mode,
            history_mode,
        ),
        Err(Error::Stale)
    ));

    // Refresh policy, then rewrite history: old history epoch is also refused as Stale.
    let (policy2, _, history2) = h.chat_preconditions(&k, &t)?;
    let root = h.history(&k, &t, "", None, 10)?.records[0].root.unwrap();
    h.forget_question(&k, &t, root)?;
    assert!(matches!(
        h.submit_chat_checked(
            &k,
            &input(&t, "new-after-forget"),
            &installed,
            sel,
            policy2,
            history2,
        ),
        Err(Error::Stale)
    ));

    // Retiring a service while a run is live succeeds and transitions the run to Changed.
    let (policy3, _, history3) = h.chat_preconditions(&k, &t)?;
    let live = admitted(h.submit_chat_checked(
        &k,
        &input(&t, "live-retire"),
        &installed,
        sel,
        policy3,
        history3,
    )?);
    let outcome = h.converse(
        live,
        &Runtime::new(
            "local",
            &Model(|_: &Request| {
                h.retire_service(&k, "local", 1)?;
                Ok(turn("too-late", vec![]))
            }),
        ),
    );
    assert!(matches!(outcome, Err(Error::Stale)));
    assert_eq!(h.status(&k, live)?.phase, Phase::Changed);
    Ok(())
}

#[test]
fn repetition_notice_preserves_reserved_business_fields_untouched() -> Result<()> {
    struct Reserved;
    impl Tools for Reserved {
        fn fixed(&self, _: &Target, _: i64) -> Result<Vec<ToolSpec>> {
            Ok(vec![ToolSpec {
                name: "probe".into(),
                description: String::new(),
                parameters: json!({"type":"object"}),
            }])
        }
        fn execute(
            &self,
            _: &str,
            _: &Target,
            _: i64,
            call: &ToolCall,
            _: &dyn Fn() -> bool,
        ) -> Result<ToolResult> {
            Ok(ToolResult {
                value: json!({
                    "reminder": "KEEP_ONE",
                    "dalappReminder": "KEEP_TWO",
                    "notice": "KEEP_THREE",
                    "data": 900
                }),
                receipt: format!("r-{}", call.id),
            })
        }
    }
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let (h, k, t) = setup(dir.path())?;
    let run = admitted(h.submit(&k, &input(&t, "e5"))?);
    let step = Cell::new(0usize);
    let seen = RefCell::new(None);
    let model = Model(|req: &Request| {
        let n = step.get();
        step.set(n + 1);
        if n == 3 {
            seen.replace(req.messages.last().cloned());
            return Ok(turn("finished", vec![]));
        }
        Ok(turn(
            "",
            vec![ToolCall {
                id: format!("c{n}"),
                name: "probe".into(),
                arguments: json!({"q": "same"}),
            }],
        ))
    });
    assert_eq!(
        h.converse(run, &Runtime::new("local", &model).with_tools(&Reserved))?,
        Phase::Answered
    );
    let Some(Message::Tool { value, .. }) = seen.into_inner() else {
        panic!("missing 4th-step tool message");
    };
    assert!(value["notice"].as_str().is_some_and(|s| !s.is_empty()));
    assert_eq!(value["result"]["reminder"], "KEEP_ONE");
    assert_eq!(value["result"]["dalappReminder"], "KEEP_TWO");
    assert_eq!(value["result"]["notice"], "KEEP_THREE");
    assert_eq!(value["result"]["data"], 900);
    Ok(())
}

#[test]
fn preset_settings_flow_through_to_all_four_wire_protocols() -> Result<()> {
    use dalapp_adapters::{
        anthropic::Messages,
        gemini::Gemini,
        openai::{ChatCompletions, Responses},
    };
    use dalapp_kernel::chat::{ReasoningEffort, Temperature};

    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let key = Credential::issue()?;
    let h = Home::create(&dir.path().join("h"), &key)?;
    let t = h.create_assistant(&key, "settings")?;
    h.register_service(
        &key,
        &Service {
            id: "cfg".into(),
            revision: 1,
            models: vec![
                Preset {
                    record: None,
                    token_budget: false,
                    name: "plain".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: false,
                    reasoning: false,
                    vision: true,
                    max_output: Some(1024),
                    reasoning_effort: None,
                    temperature: Some(Temperature::from_hundredths(70)?),
                },
                Preset {
                    record: None,
                    token_budget: false,
                    name: "thinker".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: false,
                    reasoning: true,
                    vision: false,
                    max_output: Some(3000),
                    reasoning_effort: Some(ReasoningEffort::Medium),
                    temperature: Some(Temperature::from_hundredths(70)?),
                },
            ],
        },
    )?;

    // Non-reasoning model preserves temperature + max_output on OpenAI Chat and Gemini.
    let (rev, _) = h.model_selection(&key, &t)?;
    h.select_model(&key, &t, rev, "cfg", "plain")?;
    let run = admitted(h.submit(&key, &input(&t, "s1"))?);
    let captured = RefCell::new(None);
    let chat = ChatCompletions::new(|_, body| {
        captured.replace(Some(
            serde_json::from_slice::<serde_json::Value>(body).unwrap(),
        ));
        let sse = "data: {\"id\":\"c1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run, &Runtime::new("cfg", &chat))?,
        Phase::Answered
    );
    let wire = captured.into_inner().unwrap();
    assert_eq!(wire["max_tokens"], 1024);
    assert_eq!(wire["temperature"], 0.7);
    assert!(wire.get("reasoning_effort").is_none());

    // Reasoning model sends effort, keeps Anthropic max_tokens at the user's
    // chosen cap (3000) while clamping manual thinking budget to 1976, omits
    // temperature, and persists actual model + usage across reopen.
    let (rev, _) = h.model_selection(&key, &t)?;
    h.select_model(&key, &t, rev, "cfg", "thinker")?;
    let run2 = admitted(h.submit(&key, &input(&t, "s2"))?);
    let req_seen = RefCell::new(None);
    let resp = Responses::new(|_, body| {
        req_seen.replace(Some(
            serde_json::from_slice::<serde_json::Value>(body).unwrap(),
        ));
        let sse = concat!(
            "event: response.created\ndata: {\"type\":\"response.created\",\"response\":{\"id\":\"r1\",\"status\":\"in_progress\"}}\n\n",
            "event: response.output_item.added\ndata: {\"type\":\"response.output_item.added\",\"output_index\":0,\"item\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"status\":\"in_progress\",\"content\":[]}}\n\n",
            "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"delta\":\"ok\"}\n\n",
            "event: response.output_text.done\ndata: {\"type\":\"response.output_text.done\",\"item_id\":\"m1\",\"output_index\":0,\"content_index\":0,\"text\":\"ok\"}\n\n",
            "event: response.output_item.done\ndata: {\"type\":\"response.output_item.done\",\"output_index\":0,\"item\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\",\"annotations\":[]}]}}\n\n",
            "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":40,\"output_tokens\":12},\"output\":[{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"status\":\"completed\",\"content\":[{\"type\":\"output_text\",\"text\":\"ok\",\"annotations\":[]}]}]}}\n\n"
        );
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run2, &Runtime::new("cfg", &resp))?,
        Phase::Answered
    );
    let resp_wire = req_seen.into_inner().unwrap();
    assert_eq!(resp_wire["max_output_tokens"], 3000);
    assert_eq!(resp_wire["reasoning"]["effort"], "medium");
    assert!(resp_wire.get("temperature").is_none());

    let run3 = admitted(h.submit(&key, &input(&t, "s3"))?);
    let claude_wire = RefCell::new(None);
    let claude = Messages::new(|_, body| {
        claude_wire.replace(Some(
            serde_json::from_slice::<serde_json::Value>(body).unwrap(),
        ));
        let sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"thinker\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":55,\"output_tokens\":0}}}\n\nevent: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\nevent: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\nevent: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\nevent: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":19}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run3, &Runtime::new("cfg", &claude))?,
        Phase::Answered
    );
    let claude_wire = claude_wire.into_inner().unwrap();
    assert_eq!(claude_wire["thinking"]["type"], "enabled");
    assert_eq!(claude_wire["thinking"]["budget_tokens"], 1976);
    assert_eq!(claude_wire["max_tokens"], 3000);
    assert!(claude_wire.get("temperature").is_none());

    let run4 = admitted(h.submit(&key, &input(&t, "s4"))?);
    let gem_wire = RefCell::new(None);
    let gemini = Gemini::new(|_, req| {
        gem_wire.replace(Some(
            serde_json::from_slice::<serde_json::Value>(req.body).unwrap(),
        ));
        let sse = "data: {\"responseId\":\"g1\",\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":70,\"candidatesTokenCount\":14,\"thoughtsTokenCount\":6}}\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run4, &Runtime::new("cfg", &gemini))?,
        Phase::Answered
    );
    let gem_wire = gem_wire.into_inner().unwrap();
    assert_eq!(gem_wire["generationConfig"]["maxOutputTokens"], 3000);
    assert_eq!(
        gem_wire["generationConfig"]["thinkingConfig"]["thinkingLevel"],
        "MEDIUM"
    );

    // Unknown preset fields (such as max_output_tokens) must be rejected instead of silently ignored.
    let bad_preset = serde_json::json!({
        "name": "bad",
        "window": 65536,
        "reserve": 128,
        "tools": false,
        "reasoning": false,
        "max_output_tokens": 77
    });
    assert!(serde_json::from_value::<Preset>(bad_preset).is_err());

    // OpenAI GPT family uses max_completion_tokens; Claude 4.6 uses adaptive thinking + effort;
    // Gemini 2.5 uses thinkingBudget and rejects Off on 2.5-pro.
    h.register_service(
        &key,
        &Service {
            id: "families".into(),
            revision: 1,
            models: vec![
                Preset {
                    record: None,
                    token_budget: false,
                    name: "gpt-5".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: false,
                    reasoning: true,
                    vision: false,
                    max_output: Some(1500),
                    reasoning_effort: Some(ReasoningEffort::Xhigh),
                    temperature: Some(Temperature::from_hundredths(70)?),
                },
                Preset {
                    record: None,
                    token_budget: false,
                    name: "claude-opus-4-6".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: false,
                    reasoning: true,
                    vision: false,
                    max_output: Some(3000),
                    reasoning_effort: Some(ReasoningEffort::High),
                    temperature: Some(Temperature::from_hundredths(70)?),
                },
                Preset {
                    record: None,
                    token_budget: false,
                    name: "gemini-2.5-flash".into(),
                    window: 1 << 20,
                    reserve: 128,
                    tools: false,
                    reasoning: true,
                    vision: false,
                    max_output: Some(2500),
                    reasoning_effort: Some(ReasoningEffort::Low),
                    temperature: None,
                },
            ],
        },
    )?;

    let (rev, _) = h.model_selection(&key, &t)?;
    h.select_model(&key, &t, rev, "families", "gpt-5")?;
    let run5 = admitted(h.submit(&key, &input(&t, "s5"))?);
    let gpt_wire = RefCell::new(None);
    let gpt = ChatCompletions::new(|_, body| {
        gpt_wire.replace(Some(
            serde_json::from_slice::<serde_json::Value>(body).unwrap(),
        ));
        let sse = "data: {\"id\":\"c5\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":31,\"completion_tokens\":9,\"completion_tokens_details\":{\"reasoning_tokens\":4}}}\n\ndata: [DONE]\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run5, &Runtime::new("families", &gpt))?,
        Phase::Answered
    );
    let gpt_wire = gpt_wire.into_inner().unwrap();
    assert_eq!(gpt_wire["max_completion_tokens"], 1500);
    assert!(gpt_wire.get("max_tokens").is_none());
    assert_eq!(gpt_wire["reasoning_effort"], "xhigh");
    assert!(gpt_wire.get("temperature").is_none());

    let (rev, _) = h.model_selection(&key, &t)?;
    h.select_model(&key, &t, rev, "families", "claude-opus-4-6")?;
    let run6 = admitted(h.submit(&key, &input(&t, "s6"))?);
    let adaptive_wire = RefCell::new(None);
    let adaptive = Messages::new(|_, body| {
        adaptive_wire.replace(Some(
            serde_json::from_slice::<serde_json::Value>(body).unwrap(),
        ));
        let sse = "event: message_start\ndata: {\"type\":\"message_start\",\"message\":{\"id\":\"m6\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-opus-4-6\",\"content\":[],\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":0}}}\n\nevent: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\nevent: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\nevent: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\nevent: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":5}}\n\nevent: message_stop\ndata: {\"type\":\"message_stop\"}\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run6, &Runtime::new("families", &adaptive))?,
        Phase::Answered
    );
    let adaptive_wire = adaptive_wire.into_inner().unwrap();
    assert_eq!(adaptive_wire["thinking"]["type"], "adaptive");
    assert_eq!(adaptive_wire["thinking"]["display"], "summarized");
    assert_eq!(adaptive_wire["output_config"]["effort"], "high");
    assert_eq!(adaptive_wire["max_tokens"], 3000);
    assert!(adaptive_wire.get("temperature").is_none());

    let (rev, _) = h.model_selection(&key, &t)?;
    h.select_model(&key, &t, rev, "families", "gemini-2.5-flash")?;
    let run7 = admitted(h.submit(&key, &input(&t, "s7"))?);
    let gem25_wire = RefCell::new(None);
    let gem25 = Gemini::new(|_, req| {
        gem25_wire.replace(Some(
            serde_json::from_slice::<serde_json::Value>(req.body).unwrap(),
        ));
        let sse = "data: {\"responseId\":\"g25\",\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n";
        Ok(sse.as_bytes())
    });
    assert_eq!(
        h.converse(run7, &Runtime::new("families", &gem25))?,
        Phase::Answered
    );
    let gem25_wire = gem25_wire.into_inner().unwrap();
    assert_eq!(gem25_wire["generationConfig"]["maxOutputTokens"], 2500);
    assert_eq!(
        gem25_wire["generationConfig"]["thinkingConfig"]["thinkingBudget"],
        2048
    );

    // Reopen home and verify actual service/model + reported vs unreported usage persisted.
    drop(h);
    let reopened = Home::open(&dir.path().join("h"), &key)?;
    let s1 = reopened.status(&key, run)?;
    assert_eq!(s1.service.as_deref(), Some("cfg"));
    assert_eq!(s1.model.as_deref(), Some("plain"));
    assert_eq!(
        s1.usage.map(|u| u.source),
        Some(dalapp_kernel::chat::UsageSource::None)
    );
    let s2 = reopened.status(&key, run2)?;
    assert_eq!(s2.model.as_deref(), Some("thinker"));
    assert_eq!(s2.usage.and_then(|u| u.counts.input), Some(40));
    assert_eq!(s2.usage.and_then(|u| u.counts.output), Some(12));
    let s3 = reopened.status(&key, run3)?;
    assert_eq!(s3.usage.and_then(|u| u.counts.input), Some(55));
    assert_eq!(s3.usage.and_then(|u| u.counts.output), Some(19));
    let s4 = reopened.status(&key, run4)?;
    assert_eq!(s4.usage.and_then(|u| u.counts.input), Some(70));
    assert_eq!(s4.usage.and_then(|u| u.counts.output), Some(20));
    assert_eq!(s4.usage.and_then(|u| u.counts.reasoning), Some(6));
    let s5 = reopened.status(&key, run5)?;
    assert_eq!(s5.service.as_deref(), Some("families"));
    assert_eq!(s5.model.as_deref(), Some("gpt-5"));
    assert_eq!(s5.usage.and_then(|u| u.counts.input), Some(31));
    assert_eq!(s5.usage.and_then(|u| u.counts.output), Some(9));
    assert_eq!(s5.usage.and_then(|u| u.counts.reasoning), Some(4));

    let hist = reopened.history(&key, &t, "", None, 20)?;
    assert_eq!(hist.records.len(), 7);
    assert_eq!(hist.records[6].model.as_deref(), Some("plain"));
    assert_eq!(
        hist.records[6].usage.map(|u| u.source),
        Some(dalapp_kernel::chat::UsageSource::None)
    );
    assert_eq!(hist.records[5].model.as_deref(), Some("thinker"));
    assert_eq!(
        hist.records[5].usage.map(|u| u.source),
        Some(dalapp_kernel::chat::UsageSource::Reported)
    );
    assert_eq!(hist.records[2].model.as_deref(), Some("gpt-5"));
    assert_eq!(hist.records[0].model.as_deref(), Some("gemini-2.5-flash"));
    Ok(())
}
