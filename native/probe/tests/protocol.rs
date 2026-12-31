//! Handwritten provider frames through the public ChatModel port. No HTTP or home.
use dalapp_kernel::{
    Error, Result,
    chat::{ChatModel, Delta, Message, Request, ToolCall, ToolSpec, Turn},
};
use dalapp_probe::openai::{ChatCompletions, Responses, Usage, model_ids};
use serde_json::{Value, json};
use std::{
    cell::{Cell, RefCell},
    io::{self, BufReader, Cursor, Read},
};

const DONE: &str = "data: [DONE]\n\n";
const STOP: &str =
    "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n";

fn request() -> Request {
    Request {
        model: "m".into(),
        system: String::new(),
        messages: vec![Message::User("雪".into())],
        tools: vec![],
        ..Request::default()
    }
}
fn tools() -> Request {
    let mut req = request();
    req.tools = ["first", "second"]
        .map(|name| ToolSpec {
            name: name.into(),
            description: String::new(),
            parameters: json!({"type":"object"}),
        })
        .into();
    req
}
fn frame(delta: Value, finish: Option<&str>) -> String {
    let data = json!({"id":"chat-r", "choices":[{"index":0,"delta":delta,"finish_reason":finish}]});
    format!("data: {data}\n\n")
}
fn text() -> String {
    frame(json!({"content":"a"}), Some("stop")) + DONE
}

// A rebuilt tool pair must remain usable after switching to DeepSeek. Never
// overwrite the genuine thought of the continuing call with its description.
#[test]
fn deepseek_tool_history_uses_only_this_calls_intent() {
    use dalapp_kernel::chat::ReasoningEffort;
    for (model, mode, expected) in [
        ("relay/deepseek-v4-pro", None, Some("read file")),
        (
            "deepseek-chat",
            Some(ReasoningEffort::High),
            Some("read file"),
        ),
        ("deepseek-chat", Some(ReasoningEffort::Off), Some("")),
        ("other", None, None),
    ] {
        let mut req = tools();
        req.model = model.into();
        req.settings.reasoning = true;
        req.settings.reasoning_effort = mode;
        for (id, reasoning) in [("a", None), ("b", Some("original"))] {
            req.messages.push(Message::Assistant {
                text: "read file".into(),
                reasoning: reasoning.map(str::to_owned),
                calls: vec![ToolCall {
                    id: id.into(),
                    name: "first".into(),
                    arguments: json!({}),
                }],
            });
            req.messages.push(Message::Tool {
                id: id.into(),
                value: json!("result"),
            });
        }
        let wire = text();
        ChatCompletions::new(|_, body| {
            let data: Value = serde_json::from_slice(body).unwrap();
            let messages = &data["messages"];
            assert_eq!(messages[1]["reasoning_content"].as_str(), expected);
            assert_eq!(messages[3]["reasoning_content"], "original");
            assert_eq!(messages[4]["tool_call_id"], "b");
            Ok(wire.as_bytes())
        })
        .generate("op", &req, &mut |_| true)
        .unwrap();
    }
}
fn chat(req: &Request, wire: &str) -> Result<Turn> {
    ChatCompletions::new(|_, _| Ok(wire.as_bytes())).generate("op", req, &mut |_| true)
}
fn single(args: &str) -> Value {
    json!({"index":0,"id":"id-a","type":"function","function":{"name":"first","arguments":args}})
}
fn batch(calls: Value) -> String {
    frame(json!({"tool_calls":calls}), Some("tool_calls")) + DONE
}

// Over-reading either a completed or a cancelled stream is an observable failure.
struct NoMore;
impl Read for NoMore {
    fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
        panic!("unexpected read")
    }
}

#[test]
fn complete_replies_finish_without_waiting_for_http_teardown() {
    let answer = "雪 } \\\" {";
    let check = |model: &dyn ChatModel| {
        let (turn, _, usage) = model
            .generate_reported("op", &request(), &[None], &mut |_| true)
            .unwrap();
        assert_eq!(turn.receipt, "r");
        assert_eq!(turn.text, answer);
        assert_eq!(usage.unwrap().output, Some(7));
    };
    let wire = format!(
        "\u{feff}\n {}",
        json!({"id":"r","choices":[{"index":0,"message":{
        "role":"assistant","content":answer,"tool_calls":[],"annotations":[]
    },"finish_reason":"stop"}],"usage":{"prompt_tokens":9,"completion_tokens":7}})
    );
    check(&ChatCompletions::new(|_, _| {
        Ok(BufReader::with_capacity(1, wire.as_bytes().chain(NoMore)))
    }));
    let wire = json!({"id":"r","status":"completed","output":[message(answer)],
        "usage":{"input_tokens":9,"output_tokens":7}})
    .to_string();
    check(&Responses::new(|_, _| {
        Ok(BufReader::with_capacity(1, wire.as_bytes().chain(NoMore)))
    }));
    let wire = json!({"type":"message","role":"assistant","id":"r",
        "content":[{"type":"text","text":answer}],"stop_reason":"end_turn",
        "usage":{"input_tokens":9,"output_tokens":7}})
    .to_string();
    check(&dalapp_probe::anthropic::Messages::new(|_, _| {
        Ok(BufReader::with_capacity(1, wire.as_bytes().chain(NoMore)))
    }));
    #[cfg(feature = "gemini")]
    {
        let body = json!({"responseId":"r","candidates":[{"content":{"role":"model","parts":[{"text":answer}]},"finishReason":"STOP"}],
            "usageMetadata":{"promptTokenCount":9,"candidatesTokenCount":7,"totalTokenCount":16}});
        for wire in [body.to_string(), format!("data: {body}\n\n")] {
            check(&dalapp_probe::gemini::Gemini::new(|_, _| {
                Ok(BufReader::with_capacity(1, wire.as_bytes().chain(NoMore)))
            }));
        }
    }
}

#[test]
fn full_json_tool_identity_is_verified_before_any_call_is_returned() {
    let mut body = json!({"id":"r","choices":[{"index":0,"message":{
        "role":"assistant","content":null,"tool_calls":[{"id":"a","type":"function","function":{"name":"first","arguments":"{\"n\":2}"}}]
    },"finish_reason":"tool_calls"}]});
    let wire = body.to_string();
    let turn = chat(&tools(), &wire).unwrap();
    assert_eq!(
        turn.calls,
        [ToolCall {
            id: "a".into(),
            name: "first".into(),
            arguments: json!({"n":2})
        }]
    );
    assert!(matches!(
        chat(&tools(), &wire[..wire.len() - 1]),
        Err(Error::Unconfirmed)
    ));
    body["id"] = Value::Null;
    assert!(matches!(
        chat(&tools(), &body.to_string()),
        Err(Error::Unconfirmed)
    ));
    body["id"] = "r".into();
    body["choices"][0]["message"]["tool_calls"][0]["index"] = 1.into();
    assert!(matches!(
        chat(&tools(), &body.to_string()),
        Err(Error::Invalid)
    ));
}

#[test]
fn split_records_separate_explicit_reasoning_and_keep_the_remote_receipt() {
    let wire = concat!(
        ": heartbeat\r\n\r\nid: not-a-receipt\r\nevent: message\r\n",
        "data: {\"id\":\"actual\",\"choices\":[\r\n",
        "data: {\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null,\"reasoning_content\":\"理\"}}]}\r\n\r\n",
        "data: {\"id\":\"actual\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"雪\\n\",\"reasoning_content\":\"由\"}}]}\n\n",
        "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"雪\"},\"finish_reason\":\"stop\"}]}\n\n",
        "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":8,\"completion_tokens_details\":{\"reasoning_tokens\":3},\"prompt_tokens_details\":{\"cached_tokens\":0}}}\n\n",
        "data: [DONE]\n\n"
    );
    let counts = Cell::new(None);
    let model = ChatCompletions::new(|op,body| {
        assert_eq!(op,"local");
        assert_eq!(serde_json::from_slice::<Value>(body).unwrap(), json!({
            "model":"m", "stream":true, "stream_options":{"include_usage":true}, "messages":[{"role":"user","content":"雪"}]
        }));
        Ok(BufReader::with_capacity(1,wire.as_bytes().chain(NoMore)))
    }).with_usage(|operation, usage| { assert_eq!(operation,"local"); assert!(counts.replace(Some(usage)).is_none()); });
    let mut seen = vec![];
    let turn = model
        .generate("local", &request(), &mut |d| {
            seen.push(d);
            true
        })
        .unwrap();
    assert_eq!(
        seen,
        [
            Delta::Reasoning("理".into()),
            Delta::Reasoning("由".into()),
            Delta::Text("雪\n".into()),
            Delta::Text("雪".into())
        ]
    );
    assert_eq!(
        turn,
        Turn {
            text: "雪\n雪".into(),
            reasoning: Some("理由".into()),
            calls: vec![],
            receipt: "actual".into()
        }
    );
    assert_eq!(
        counts.get(),
        Some(Usage {
            input: Some(12),
            output: Some(8),
            cached: Some(0),
            reasoning: Some(3)
        })
    );
    let plain = chat(&request(), &text()).unwrap();
    assert_eq!(plain.reasoning, None);
    assert_eq!(plain.receipt, "chat-r");
}

#[test]
fn parallel_fragments_keep_their_indices_and_replay_losslessly() {
    let wire = frame(
        json!({"reasoning_content":"r", "tool_calls":[
            {"index":1, "id":"b", "type":"function","function":{"name":"sec", "arguments":"{\"s\":\""}},
            {"index":0, "id":"a", "type":"function","function":{"name":"first", "arguments":"{\"n\":["}}
        ]}),
        None,
    ) + &frame(
        json!({"content":"t", "tool_calls":[
            {"index":0,"function":{"arguments":"1,true,null]}"}},
            {"index":1,"id":"", "function":{"name":"ond", "arguments":"山\\n\\\"雪\"}"}}
        ]}),
        Some("tool_calls"),
    ) + DONE;
    let mut req = tools();
    let turn = chat(&req, &wire).unwrap();
    assert_eq!(
        turn.calls,
        vec![
            ToolCall {
                id: "a".into(),
                name: "first".into(),
                arguments: json!({"n":[1,true,null]})
            },
            ToolCall {
                id: "b".into(),
                name: "second".into(),
                arguments: json!({"s":"山\n\"雪"})
            },
        ]
    );
    req.messages.insert(0, Message::Summary("s".into()));
    req.system = "standing".into();
    req.messages.push(Message::Image {
        mime: "image/png".into(),
        data: "AQI=".into(),
    });
    req.messages.push(Message::Assistant {
        text: turn.text,
        reasoning: turn.reasoning,
        calls: turn.calls.clone(),
    });
    req.messages.push(Message::Tool {
        id: "b".into(),
        value: json!("[1]"),
    });
    req.messages.push(Message::Tool {
        id: "a".into(),
        value: json!({"v":[null,2]}),
    });
    let model = ChatCompletions::new(|_, body| {
        let root: Value = serde_json::from_slice(body).unwrap();
        assert_eq!(
            root["tools"][0],
            json!({"type":"function","function":{"name":"first","description":"","parameters":{"type":"object"}}})
        );
        let messages = root["messages"].as_array().unwrap();
        assert_eq!(messages.len(), 7);
        assert_eq!(messages[0], json!({"role":"system","content":"standing"}));
        assert_eq!(
            messages[1],
            json!({"role":"user","name":"summary","content":"s"})
        );
        assert_eq!(
            messages[3],
            json!({"role":"user","content":[{"type":"image_url","image_url":{"url":"data:image/png;base64,AQI="}}]})
        );
        assert_eq!(messages[4]["content"], "t");
        assert_eq!(messages[4]["reasoning_content"], "r");
        let replayed = messages[4]["tool_calls"].as_array().unwrap();
        assert_eq!(replayed.len(), turn.calls.len());
        for (wire, call) in replayed.iter().zip(&turn.calls) {
            assert_eq!(wire["id"], call.id);
            assert_eq!(wire["function"]["name"], call.name);
            assert_eq!(
                serde_json::from_str::<Value>(wire["function"]["arguments"].as_str().unwrap())
                    .unwrap(),
                call.arguments
            );
            assert!(wire.get("index").is_none());
        }
        assert_eq!(
            messages[5],
            json!({"role":"tool","tool_call_id":"b","content":"\"[1]\""})
        );
        assert_eq!(
            messages[6],
            json!({"role":"tool","tool_call_id":"a","content":"{\"v\":[null,2]}"})
        );
        Ok(Cursor::new(text()))
    });
    assert_eq!(model.generate("op", &req, &mut |_| true).unwrap().text, "a");
}

#[test]
fn only_confirmed_bad_arguments_allow_a_format_retry() {
    for args in ["{", "[]", "null", "1", ""] {
        let wire = batch(json!([single(args)]));
        assert!(matches!(chat(&tools(), &wire), Err(Error::Format)));
        assert!(matches!(
            chat(&tools(), wire.strip_suffix(DONE).unwrap()),
            Err(Error::Unconfirmed)
        ));
        assert!(matches!(
            chat(&tools(), &wire.replace("\"id\":\"chat-r\"", "\"id\":null")),
            Err(Error::Unconfirmed)
        ));
    }
    for args in [
        r#"{"a":{"b":0,"\u0062":1}}"#,
        "{}{}",
        r#"{"id":18446744073709551616}"#,
    ] {
        assert!(matches!(
            chat(&tools(), &batch(json!([single(args)]))),
            Err(Error::Invalid)
        ));
    }
    let mut invalid = single("{}");
    invalid["index"] = 1.into();
    assert!(matches!(
        chat(&tools(), &batch(json!([single("{"), invalid]))),
        Err(Error::Invalid)
    ));
}

#[test]
fn contradictory_calls_and_unattributable_or_duplicate_fragments_fail_the_whole_turn() {
    let valid = single("{}");
    for (key, value) in [
        ("index", json!(-1)),
        ("index", json!(1)),
        ("index", json!(u64::MAX)),
        ("index", Value::Null),
        ("id", json!("")),
        ("id", Value::Null),
        ("type", json!("custom")),
        ("function", json!({"name":"other","arguments":"{}"})),
        ("function", json!({"name":"first","arguments":{}})),
        ("extra_content", json!({"unknown":true})),
    ] {
        let mut bad = valid.clone();
        bad[key] = value;
        assert!(matches!(
            chat(&tools(), &batch(json!([bad]))),
            Err(Error::Invalid)
        ));
    }
    let first = frame(json!({"tool_calls":[valid]}), None);
    let second = json!({"index":0,"id":"other","function":{"name":"second","arguments":"{}"}});
    for fault in [
        batch(json!([])),
        batch(json!([valid, second])),
        first.clone() + &batch(json!([second])),
        first.clone() + &batch(json!([{"function":{"arguments":"{}"}}])),
        first.clone() + STOP + DONE,
        frame(json!({"content":"x"}), Some("tool_calls")) + DONE,
        batch(json!([valid,{"index":1,"id":"id-a","function":{"name":"second","arguments":"{}"}}])),
    ] {
        assert!(matches!(chat(&tools(), &fault), Err(Error::Invalid)));
    }
    assert!(matches!(
        chat(&request(), &batch(json!([valid]))),
        Err(Error::Invalid)
    ));
}

#[test]
fn refusals_malformed_frames_and_ambiguous_terminals_never_commit() {
    let start = frame(json!({"content":"a"}), None);
    let usage = "data: {\"choices\":[],\"usage\":{}}\n\n";
    for wire in [
        start.clone() + DONE,
        start.clone() + STOP + STOP + DONE,
        start.clone() + STOP + &start + DONE,
        start.clone() + STOP + usage + usage + DONE,
        start.clone() + usage + STOP + DONE,
        start.clone() + &frame(json!({}), Some("stop")).replace("chat-r", "other") + DONE,
        frame(json!({"reasoning_content":"x"}), Some("stop")) + DONE,
        frame(json!({"role":"user", "content":"x"}), Some("stop")) + DONE,
        start.clone() + "data: {\"error\":{}}\n\n" + STOP + DONE,
        start.clone() + "event: error\ndata: {}\n\n" + STOP + DONE,
        start.clone() + "data: {\"choices\":[],\"choices\":[]}\n\n" + STOP + DONE,
        start.clone() + "data: {\n\n" + STOP + DONE,
        start.clone()
            + "data: {\"choices\":[{\"index\":0,\"delta\":{}},{\"index\":1,\"delta\":{}}]}\n\n"
            + STOP
            + DONE,
        start.clone() + &STOP.replace("index\":0", "index\":1") + DONE,
        start.clone() + &STOP.replace("delta\":{}", "delta\":[]") + DONE,
    ] {
        assert!(matches!(chat(&request(), &wire), Err(Error::Invalid)));
    }
    for delta in [
        json!({"content":"a","refusal":"no"}),
        json!({"content":"a","function_call":{}}),
        json!({"content":["a"]}),
        json!({"reasoning_content":1}),
    ] {
        let wire = frame(delta, Some("stop")) + DONE;
        let model = ChatCompletions::new(|_, _| Ok(wire.as_bytes()));
        assert!(matches!(
            model.generate("op", &request(), &mut |_| panic!()),
            Err(Error::Invalid)
        ));
    }
    for reason in ["length", "content_filter", "function_call", "unknown"] {
        assert!(matches!(
            chat(
                &request(),
                &(frame(json!({"content":"a"}), Some(reason)) + DONE)
            ),
            Err(Error::Invalid)
        ));
    }
}

#[test]
fn cuts_io_cancellation_and_unknown_sends_are_unconfirmed_and_never_resent() {
    let wire = frame(json!({"reasoning_content":"r","content":"x"}), Some("stop"));
    for part in [
        "",
        "data: {",
        "data: {\n",
        &wire,
        &(wire.clone() + "data: [DONE]\n"),
    ] {
        assert!(matches!(chat(&request(), part), Err(Error::Unconfirmed)));
    }
    assert!(matches!(
        chat(
            &request(),
            &text().replace("\"id\":\"chat-r\"", "\"id\":null")
        ),
        Err(Error::Unconfirmed)
    ));
    let model = ChatCompletions::new(|_, _| Ok(BufReader::new(wire.as_bytes().chain(NoMore))));
    let mut seen = vec![];
    assert!(matches!(
        model.generate("op", &request(), &mut |part| {
            seen.push(part);
            false
        }),
        Err(Error::Unconfirmed)
    ));
    assert_eq!(seen, [Delta::Reasoning("r".into())]);
    let sends = Cell::new(0);
    let transport = ChatCompletions::new(|_, _| -> Result<Cursor<Vec<u8>>> {
        sends.set(sends.get() + 1);
        Err(Error::Io(io::ErrorKind::TimedOut.into()))
    });
    assert!(matches!(
        transport.generate("op", &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
    assert_eq!(sends.get(), 1);
    struct Cut;
    impl Read for Cut {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            Err(io::ErrorKind::ConnectionReset.into())
        }
    }
    let transport = ChatCompletions::new(|_, _| Ok(BufReader::new(wire.as_bytes().chain(Cut))));
    assert!(matches!(
        transport.generate("op", &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
}

#[test]
fn replay_must_be_complete_unambiguous_and_bounded_before_dispatch() {
    let invalid = |req: &Request| {
        let model = ChatCompletions::new(|_, _| -> Result<Cursor<Vec<u8>>> {
            panic!("unexpected dispatch")
        });
        assert!(matches!(
            model.generate("op", req, &mut |_| true),
            Err(Error::Invalid)
        ));
    };
    let call = ToolCall {
        id: "x".into(),
        name: "first".into(),
        arguments: json!({}),
    };
    let assistant = |calls| Message::Assistant {
        text: String::new(),
        reasoning: None,
        calls,
    };
    let a = assistant(vec![call.clone()]);
    let result = Message::Tool {
        id: "x".into(),
        value: json!(null),
    };
    let user = Message::User("u".into());
    for invalid_history in [
        vec![],
        vec![Message::User(" ".into())],
        vec![result.clone()],
        vec![a.clone(), user.clone()],
        vec![a.clone(), result.clone(), result.clone()],
        vec![
            a.clone(),
            Message::Tool {
                id: "other".into(),
                value: json!(1),
            },
        ],
        vec![assistant(vec![call.clone(), call.clone()]), result.clone()],
        vec![
            assistant(vec![ToolCall {
                arguments: json!([]),
                ..call
            }]),
            result.clone(),
        ],
        vec![Message::Image {
            mime: "text/plain".into(),
            data: "AQ==".into(),
        }],
        vec![Message::Image {
            mime: "image/png".into(),
            data: "AA==AA==".into(),
        }],
        vec![Message::User("\0".repeat(2 << 20))],
    ] {
        invalid(&Request {
            messages: invalid_history,
            ..tools()
        });
    }
    let mut req = tools();
    req.tools.push(req.tools[0].clone());
    invalid(&req);
    req.tools.pop();
    req.tools[0].name = "x y".into();
    invalid(&req);
    req = tools();
    req.tools[0].parameters = json!({"type":"array"});
    invalid(&req);
    req = request();
    req.model.clear();
    invalid(&req);
}

#[test]
fn event_wire_and_combined_turn_budgets_are_independent() {
    let event = ":".to_owned() + &"z".repeat(256 << 10) + "\n\n";
    assert!(matches!(
        chat(&request(), &(event + &text())),
        Err(Error::Invalid)
    ));
    let comments = format!(":{}\n\n", "z".repeat(128 << 10)).repeat(64);
    assert!(matches!(
        chat(&request(), &(comments + &text())),
        Err(Error::Invalid)
    ));
    let body = "x".repeat(128 << 10);
    let prefix = frame(json!({"reasoning_content":body}), None).repeat(4)
        + &frame(json!({"content":body}), None).repeat(4);
    assert_eq!(
        chat(&request(), &(prefix.clone() + STOP + DONE))
            .unwrap()
            .text
            .len(),
        512 << 10
    );
    assert!(matches!(
        chat(&request(), &(prefix.clone() + &text())),
        Err(Error::Invalid)
    ));
    assert!(matches!(
        chat(&tools(), &(prefix + &batch(json!([single("{}")])))),
        Err(Error::Invalid)
    ));
}

#[test]
fn usage_does_not_conflate_protocols_or_turn_unknown_into_zero() {
    let observed = RefCell::new(vec![]);
    let wire = frame(json!({"content":"x"}), Some("stop"))
        + "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"input_tokens\":90,\"completion_tokens\":-1,\"prompt_cache_hit_tokens\":4,\"prompt_tokens_details\":{\"cached_tokens\":0}}}\n\n"
        + DONE;
    let model = ChatCompletions::new(|_, _| Ok(wire.as_bytes()))
        .with_usage(|_, u| observed.borrow_mut().push(u));
    for name in ["relay/deepseek-v4", "relay/other"] {
        model
            .generate(
                "op",
                &Request {
                    model: name.into(),
                    ..request()
                },
                &mut |_| true,
            )
            .unwrap();
    }
    assert_eq!(
        &*observed.borrow(),
        &[
            Usage {
                input: Some(10),
                cached: Some(4),
                ..Usage::default()
            },
            Usage {
                input: Some(10),
                cached: Some(0),
                ..Usage::default()
            }
        ]
    );
}

fn response_event(kind: &str, mut fields: Value) -> String {
    fields["type"] = kind.into();
    format!("event: {kind}\ndata: {fields}\n\n")
}
fn complete(output: Value) -> String {
    response_event(
        "response.completed",
        json!({"response":{"status":"completed", "id":"resp-r", "output":output,
        "usage":{"input_tokens":5,"output_tokens":3,"input_tokens_details":{"cached_tokens":1},"prompt_tokens":99}}}),
    )
}
fn message(text: &str) -> Value {
    json!({"id":"msg","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":text,"annotations":[]}]})
}
fn output_call(id: &str, name: &str, arguments: &str) -> Value {
    json!({"id":format!("fc-{id}"),"type":"function_call","call_id":id,"name":name,"arguments":arguments,"status":"completed"})
}

#[test]
fn responses_requires_verified_items_and_preserves_native_output_only_for_its_own_batch() {
    let mut req = tools();
    req.system = "standing".into();
    req.messages.push(Message::Image {
        mime: "image/jpeg".into(),
        data: "AA==".into(),
    });
    let output = json!([
        {"type":"reasoning","id":"rs","encrypted_content":"opaque", "summary":[{"type":"summary_text","text":"r"}]},
        output_call("a","first","{ \"id\": 1 }"),output_call("b","second","{}")
    ]);
    let mut wire = response_event(
        "response.created",
        json!({"response":{"id":"resp-r","status":"in_progress"}}),
    );
    wire += &response_event(
        "response.reasoning_summary_text.delta",
        json!({"item_id":"rs","output_index":0,"summary_index":0,"delta":"r"}),
    );
    for (index, id) in [(1, "a"), (2, "b")] {
        wire += &response_event(
            "response.output_item.added",
            json!({"output_index":index,"item":{
            "id":format!("fc-{id}"),"type":"function_call","call_id":id,"name":output[index]["name"],"arguments":"","status":"in_progress"}}),
        );
    }
    for (index, part) in [(2, "{"), (1, "{ \"id\":"), (2, "}"), (1, " 1 }")] {
        wire += &response_event(
            "response.function_call_arguments.delta",
            json!({"output_index":index,"delta":part}),
        );
    }
    for index in [1, 2] {
        wire += &response_event(
            "response.function_call_arguments.done",
            json!({"output_index":index,"arguments":output[index]["arguments"]}),
        );
        wire += &response_event(
            "response.output_item.done",
            json!({"output_index":index,"item":output[index]}),
        );
    }
    wire += &complete(output.clone());
    let counts = Cell::new(None);
    let first=Responses::new(|_,body| {
        let value:Value=serde_json::from_slice(body).unwrap();
        assert_eq!(value["stream"],true);
        assert_eq!(value["store"],false);
        assert_eq!(value["instructions"],"standing");
        assert!(value.get("messages").is_none());
        assert_eq!(value["tools"][0],json!({"type":"function","name":"first","description":"","parameters":{"type":"object"},"strict":false}));
        assert_eq!(value["input"][1]["content"][0],json!({"type":"input_image", "image_url":"data:image/jpeg;base64,AA=="}));
        Ok(BufReader::with_capacity(1,wire.as_bytes().chain(NoMore)))
    }).with_usage(|_,usage| counts.set(Some(usage)));
    let mut deltas = vec![];
    let (turn, native) = first
        .generate_step("op", &req, &[None, None], &mut |d| {
            deltas.push(d);
            true
        })
        .unwrap();
    assert_eq!(deltas, [Delta::Reasoning("r".into())]);
    assert_eq!(turn.receipt, "resp-r");
    assert_eq!(
        counts.get(),
        Some(Usage {
            input: Some(5),
            output: Some(3),
            cached: Some(1),
            reasoning: None
        })
    );
    assert_eq!(native.as_ref(), Some(&output));
    assert_eq!(turn.calls[0].arguments, json!({"id":1}));
    assert_eq!(turn.calls[1].id, "b");
    req.messages.push(Message::Assistant {
        text: turn.text,
        reasoning: turn.reasoning,
        calls: turn.calls,
    });
    req.messages.push(Message::Tool {
        id: "b".into(),
        value: json!([true]),
    });
    req.messages.push(Message::Tool {
        id: "a".into(),
        value: json!(null),
    });
    let mut replay = vec![None, None, native, None, None];
    let sends = Cell::new(0);
    let next = Responses::new(|_, body| {
        sends.set(sends.get() + 1);
        let value: Value = serde_json::from_slice(body).unwrap();
        let input = value["input"].as_array().unwrap();
        assert_eq!(input.len(), 7);
        assert_eq!(&input[2..5], output.as_array().unwrap());
        assert_eq!(
            input[5],
            json!({"type":"function_call_output","call_id":"b","output":"[true]"})
        );
        assert_eq!(
            input[6],
            json!({"type":"function_call_output","call_id":"a","output":"null"})
        );
        Ok(Cursor::new(complete(json!([message("x")]))))
    });
    assert_eq!(
        next.generate_step("op2", &req, &replay, &mut |_| true)
            .unwrap()
            .0
            .text,
        "x"
    );
    for (field, wrong) in [
        ("name", "second"),
        ("call_id", "b"),
        ("arguments", "{}"),
        ("role", "user"),
    ] {
        let mut bad = output.clone();
        bad[1][field] = wrong.into();
        replay[2] = Some(bad);
        assert!(matches!(
            next.generate_step("op3", &req, &replay, &mut |_| true),
            Err(Error::Stale)
        ));
    }
    replay[2] = Some(output.clone());
    replay.swap(0, 2);
    assert!(matches!(
        next.generate_step("op3", &req, &replay, &mut |_| true),
        Err(Error::Stale)
    ));
    assert_eq!(sends.get(), 1);
    let other = ChatCompletions::new(|_, _| -> Result<&'static [u8]> { panic!() });
    assert!(matches!(
        other.generate_step("op3", &req, &replay, &mut |_| true),
        Err(Error::Stale)
    ));
}

#[test]
fn responses_progress_matches_final_content_and_does_not_need_a_chat_done_frame() {
    let part = json!({"type":"output_text","text":"a雪","annotations":[]});
    let mut stream = response_event(
        "response.content_part.added",
        json!({"item_id":"msg","output_index":0,"content_index":0,"part":{"type":"output_text","text":""}}),
    );
    for d in ["a", "雪"] {
        stream += &response_event(
            "response.output_text.delta",
            json!({"item_id":"msg","output_index":0,"content_index":0,"delta":d}),
        );
    }
    stream += &response_event(
        "response.output_text.done",
        json!({"output_index":0,"content_index":0,"text":"a雪"}),
    );
    stream += &response_event(
        "response.content_part.done",
        json!({"output_index":0,"content_index":0,"part":part}),
    );
    let model = Responses::new(|_, _| {
        Ok(Cursor::new(
            stream.clone() + &complete(json!([message("a雪")])),
        ))
    });
    let mut seen = vec![];
    assert_eq!(
        model
            .generate("op", &request(), &mut |d| {
                seen.push(d);
                true
            })
            .unwrap()
            .text,
        "a雪"
    );
    assert_eq!(seen, [Delta::Text("a".into()), Delta::Text("雪".into())]);
    let cut = Responses::new(|_, _| Ok(stream.as_bytes()));
    assert!(matches!(
        cut.generate("op", &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
    assert!(matches!(
        model.generate("op", &request(), &mut |_| false),
        Err(Error::Unconfirmed)
    ));
    let bad = stream + &complete(json!([message("b雪")]));
    assert!(matches!(
        Responses::new(|_, _| Ok(bad.as_bytes())).generate("op", &request(), &mut |_| true),
        Err(Error::Invalid)
    ));
}

#[test]
fn responses_terminal_refusal_identity_and_format_failures_are_distinct() {
    let generate = |wire: String| {
        Responses::new(|_, _| Ok(wire.as_bytes())).generate("op", &tools(), &mut |_| true)
    };
    let valid = complete(json!([message("ok")]));
    let mixed = response_event("response.created", json!({"response":{"id":"different"}})) + &valid;
    let args = response_event(
        "response.function_call_arguments.delta",
        json!({"output_index":0,"delta":"{"}),
    );
    let refusal =
        json!({"type":"message","role":"assistant","content":[{"type":"refusal","refusal":"x"}]});
    for invalid in [
        mixed,
        response_event("response.failed", json!({})),
        response_event("response.incomplete", json!({})),
        response_event("error", json!({})),
        response_event("response.refusal.delta", json!({"delta":"x"})) + &valid,
        complete(json!([message("ok"), refusal])),
        valid.replace("\"status\":\"completed\"", "\"status\":\"incomplete\""),
        valid.replacen("event: response.completed", "event: response.failed", 1),
        args + &complete(json!([output_call("a", "first", "{}")])),
        response_event(
            "response.function_call_arguments.done",
            json!({"output_index":0,"name":"second","arguments":"{}"}),
        ) + &complete(json!([output_call("a", "first", "{}")])),
        response_event(
            "response.output_text.delta",
            json!({"output_index":0,"content_index":0,"delta":"ok"}),
        ) + &complete(json!([message("ok"), output_call("a", "first", "{}")])),
        complete(json!([
            output_call("a", "first", "{}"),
            output_call("a", "second", "{}")
        ])),
    ] {
        assert!(matches!(generate(invalid), Err(Error::Invalid)));
    }
    assert!(matches!(
        generate(complete(json!([output_call("a", "first", "{")]))),
        Err(Error::Format)
    ));
    assert!(matches!(
        generate(valid.replace("\"id\":\"resp-r\"", "\"id\":null")),
        Err(Error::Unconfirmed)
    ));
}

#[test]
fn transport_only_confirms_explicit_no_effect_or_rejection() {
    let send = |op: &str, _: &[u8]| -> Result<Cursor<Vec<u8>>> {
        Err(match op {
            "rejected" => Error::Invalid,
            "no-effect" => Error::Retryable,
            _ => Error::Format,
        })
    };
    let model = ChatCompletions::new(send);
    assert!(matches!(
        model.generate("no-effect", &request(), &mut |_| true),
        Err(Error::Retryable)
    ));
    assert!(matches!(
        model.generate("rejected", &request(), &mut |_| true),
        Err(Error::Invalid)
    ));
    assert!(matches!(
        model.generate("other", &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
    let mut req = tools();
    let empty = frame(json!({}), Some("stop")) + DONE;
    assert!(matches!(chat(&req, &empty), Err(Error::Invalid)));
    req.messages.push(Message::Assistant {
        text: String::new(),
        reasoning: None,
        calls: vec![ToolCall {
            id: "a".into(),
            name: "first".into(),
            arguments: json!({}),
        }],
    });
    req.messages.push(Message::Tool {
        id: "a".into(),
        value: json!(null),
    });
    assert!(chat(&req, &empty).unwrap().text.is_empty());
    req.messages.push(Message::Image {
        mime: "image/png".into(),
        data: "AA==".into(),
    });
    assert!(chat(&req, &empty).unwrap().text.is_empty());
    req.messages.push(Message::User("next".into()));
    assert!(matches!(chat(&req, &empty), Err(Error::Invalid)));
}

// Losing a billable tool batch after compaction must not strand the worker.
// Preserve the request and the note on every wire, never dispatch a note alone.
#[test]
fn compacted_tool_context_continues_the_original_request() {
    let seen = Cell::new(0);
    let send = |body: &[u8]| -> Result<Cursor<Vec<u8>>> {
        let text = std::str::from_utf8(body).unwrap();
        assert!(text.contains("original-goal") && text.contains("verified-result"));
        seen.set(seen.get() + 1);
        Err(Error::Retryable)
    };
    let chat = ChatCompletions::new(|_, body| send(body));
    let responses = Responses::new(|_, body| send(body));
    let messages = dalapp_probe::anthropic::Messages::new(|_: &str, body: &[u8]| send(body));
    #[cfg(feature = "gemini")]
    let gemini = dalapp_probe::gemini::Gemini::new(|_, req| send(req.body));
    let models: &[&dyn ChatModel] = &[
        &chat,
        &responses,
        &messages,
        #[cfg(feature = "gemini")]
        &gemini,
    ];
    for model in models {
        let mut r = request();
        r.messages = vec![
            Message::User("original-goal".into()),
            Message::Summary("verified-result".into()),
        ];
        let before = seen.get();
        let _ = model.generate("op", &r, &mut |_| true);
        assert_eq!(seen.get(), before + 1);
        r.messages.remove(0);
        assert!(matches!(
            model.generate("op", &r, &mut |_| true),
            Err(Error::Invalid)
        ));
        assert_eq!(seen.get(), before + 1);
    }
}

#[test]
fn swapping_the_adapter_does_not_replace_the_history_or_require_native_state() {
    let mut req = request();
    req.messages.insert(0, Message::Summary("s".into()));
    req.messages.push(Message::Assistant {
        text: "a".into(),
        reasoning: None,
        calls: vec![],
    });
    req.messages.push(Message::User("q".into()));
    let original = req.clone();
    let first = ChatCompletions::new(|_, _| Ok(Cursor::new(text())));
    let second = Responses::new(|_, body| {
        let input = serde_json::from_slice::<Value>(body).unwrap();
        assert_eq!(
            input["input"],
            json!([
                {"role":"user","content":[{"type":"input_text","text":"s"}]},
                {"role":"user","content":"雪"}, {"role":"assistant","content":"a"}, {"role":"user","content":"q"}
            ])
        );
        Ok(Cursor::new(complete(json!([message("a")]))))
    });
    for model in [&first as &dyn ChatModel, &second] {
        let (turn, replay) = model
            .generate_step("op", &req, &[None, None, None, None], &mut |_| true)
            .unwrap();
        assert!(replay.is_none());
        assert_eq!(turn.text, "a");
        assert_eq!(req, original);
    }
}

#[test]
fn nested_or_wide_argument_trees_are_not_retryable_syntax_errors() {
    for args in [
        format!("{{\"x\":{}0{}}}", "[".repeat(64), "]".repeat(64)),
        format!("{{\"x\":[{}0]}}", "0,".repeat(65536)),
    ] {
        assert!(matches!(
            chat(&tools(), &batch(json!([single(&args)]))),
            Err(Error::Invalid)
        ));
    }
}

#[test]
fn catalogs_follow_opaque_cursors_without_merging_incomplete_results() {
    let openai = model_ids(|cursor| {
        assert_eq!(cursor, None);
        Ok(br#"{"data":[{"id":"b"},{"id":"a"},{"id":"b"}]}"#.as_slice())
    })
    .unwrap();
    assert_eq!(openai, ["a", "b"]);
    for (first, next, token) in [
        (
            json!({"data":[{"id":"b"}],"has_more":true,"last_id":"opaque"}),
            json!({"data":[{"id":"a"}],"has_more":false}),
            "opaque",
        ),
        (
            json!({"data":[{"id":"b"}],"has_more":true}),
            json!({"data":[{"id":"a"}]}),
            "b",
        ),
        (
            json!({"models":[{"name":"models/b"}],"nextPageToken":"a+b/0="}),
            json!({"models":[{"id":"a"}]}),
            "a+b/0=",
        ),
    ] {
        let ids = model_ids(|cursor| {
            Ok(Cursor::new(if let Some(cursor) = cursor {
                assert_eq!(cursor, token);
                next.to_string()
            } else {
                first.to_string()
            }))
        })
        .unwrap();
        assert_eq!(ids, openai);
        let mut n = 0;
        assert!(matches!(
            model_ids(|_| {
                n += 1;
                Ok(Cursor::new(first.to_string()))
            }),
            Err(Error::Invalid)
        ));
        assert_eq!(n, 2);
    }
    for invalid in [
        json!({"data":[]}),
        json!({"models":[{"name":"models/"}]}),
        json!({"data":[{"id":"a"}],"has_more":1}),
        json!({"data":[],"models":[]}),
        json!({"data":[{"id":""}]}),
    ] {
        assert!(matches!(
            model_ids(|_| Ok(Cursor::new(invalid.to_string()))),
            Err(Error::Invalid)
        ));
    }
}
