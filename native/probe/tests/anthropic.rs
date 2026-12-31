use dalapp_kernel::{
    Error,
    chat::{ChatModel, Delta, Message, Request, ToolSpec},
};
use dalapp_probe::{anthropic::Messages, openai::Usage};
use serde_json::{Value, json};
use std::{cell::RefCell, io::BufReader};

const OP: &str = "host-operation-never-model-input";
const RECEIPT: &str = "msg_receipted";

fn event(kind: &str, mut payload: Value) -> String {
    payload["type"] = kind.into();
    format!("event: {kind}\r\ndata: {payload}\r\n\r\n")
}

fn start(id: Option<&str>) -> String {
    event(
        "message_start",
        json!({"message":{
            "id":id,"role":"assistant","type":"message","model":"claude-test","content":[],
            "stop_reason":null,"stop_sequence":null,
            "usage":{"input_tokens":10,"cache_read_input_tokens":90,"cache_creation_input_tokens":5,"output_tokens":1}
        }}),
    )
}

fn begin(index: usize, block: Value) -> String {
    event(
        "content_block_start",
        json!({"index":index,"content_block":block}),
    )
}

fn delta(index: usize, delta: Value) -> String {
    event("content_block_delta", json!({"index":index,"delta":delta}))
}

fn stop(index: usize) -> String {
    event("content_block_stop", json!({"index":index}))
}

fn finish(reason: &str) -> String {
    event(
        "message_delta",
        json!({"delta":{"stop_reason":reason,"stop_sequence":null},"usage":{"output_tokens":7}}),
    ) + &end()
}

fn end() -> String {
    event("message_stop", json!({}))
}

fn text_reply() -> String {
    start(Some(RECEIPT))
        + &begin(0, json!({"type":"text","text":""}))
        + &delta(0, json!({"type":"text_delta","text":"雪"}))
        + &stop(0)
        + &finish("end_turn")
}

fn tool(index: usize, id: &str, parts: &[&str]) -> String {
    let mut wire = begin(
        index,
        json!({"type":"tool_use","id":id,"name":"lookup","input":{}}),
    );
    for part in parts {
        wire += &delta(
            index,
            json!({"type":"input_json_delta","partial_json":part}),
        );
    }
    wire + &stop(index)
}

fn request() -> Request {
    Request {
        model: "claude-test".into(),
        system: "standing".into(),
        messages: vec![Message::User("query".into())],
        tools: vec![ToolSpec {
            name: "lookup".into(),
            description: "".into(),
            parameters: json!({"type":"object","properties":{"q":{"type":"string"}}}),
        }],
        ..Request::default()
    }
}

#[test]
fn bytewise_sse_observes_text_and_measured_cumulative_usage_only_after_stop() {
    let wire = format!(
        ": heartbeat\r\n\r\n{}{}",
        event("ping", json!({})),
        text_reply()
    );
    let sent = RefCell::new(Vec::new());
    let measured = RefCell::new(Vec::new());
    let adapter = Messages::new(|operation: &str, body: &[u8]| {
        sent.borrow_mut().push((
            operation.to_owned(),
            serde_json::from_slice::<Value>(body).unwrap(),
        ));
        Ok(BufReader::with_capacity(1, wire.as_bytes()))
    })
    .with_usage(|operation: &str, usage: Usage| {
        measured.borrow_mut().push((operation.to_owned(), usage))
    });
    let mut progress = Vec::new();
    let turn = adapter
        .generate(OP, &request(), &mut |part| {
            assert!(measured.borrow().is_empty());
            progress.push(part);
            true
        })
        .unwrap();
    assert_eq!(turn.receipt, RECEIPT);
    assert_eq!(turn.text, "雪");
    assert_eq!(progress, vec![Delta::Text("雪".into())]);
    assert!(turn.calls.is_empty());
    assert_eq!(
        *measured.borrow(),
        vec![(
            OP.into(),
            Usage {
                input: Some(105),
                output: Some(7),
                cached: Some(90),
                reasoning: None,
            }
        )]
    );
    let sent = sent.borrow();
    assert_eq!(sent.len(), 1);
    assert_eq!(sent[0].0, OP);
    let body = &sent[0].1;
    assert!(!body.to_string().contains(OP));
    assert_eq!(body["model"], "claude-test");
    assert_eq!(body["system"], "standing");
    assert_eq!(body["stream"], true);
    assert!(body["max_tokens"].as_u64().is_some_and(|n| n > 0));
    assert_eq!(
        body["messages"],
        json!([{"role":"user","content":[{"type":"text","text":"query"}]}])
    );
    assert_eq!(
        body["tools"][0]["input_schema"],
        request().tools[0].parameters
    );
    assert!(body.get("thinking").is_none());
}

#[test]
fn usage_never_reports_a_malformed_or_overflowing_input_total() {
    for bad in ["\"10\"", "-1", "4294967295"] {
        let wire = text_reply().replace("\"input_tokens\":10", &format!("\"input_tokens\":{bad}"));
        let counts = RefCell::new(Vec::new());
        let adapter = Messages::new(|_: &str, _: &[u8]| Ok(wire.as_bytes()))
            .with_usage(|_, usage| counts.borrow_mut().push(usage));
        assert_eq!(
            adapter
                .generate(OP, &request(), &mut |_| true)
                .unwrap()
                .text,
            "雪"
        );
        assert_eq!(
            *counts.borrow(),
            vec![Usage {
                output: Some(7),
                ..Usage::default()
            }]
        );
    }
}

#[test]
fn preserves_signed_block_order_and_replays_every_result_in_the_next_user_message() {
    let wire = start(Some(RECEIPT))
        + &begin(0, json!({"type":"thinking","thinking":"","signature":""}))
        + &delta(
            0,
            json!({"type":"thinking_delta","thinking":"public summary"}),
        )
        + &delta(
            0,
            json!({"type":"signature_delta","signature":"opaque-signature"}),
        )
        + &stop(0)
        + &begin(
            1,
            json!({"type":"redacted_thinking","data":"opaque-redacted"}),
        )
        + &stop(1)
        + &tool(2, "toolu_a", &[r#"{"q":""#, r#"雪"}"#])
        + &begin(3, json!({"type":"text","text":"progress"}))
        + &stop(3)
        + &tool(4, "toolu_b", &[])
        + &finish("tool_use");
    let mut deltas = Vec::new();
    let adapter = Messages::new(|_: &str, _: &[u8]| Ok(wire.as_bytes()));
    let (turn, native) = adapter
        .generate_step(OP, &request(), &[None], &mut |delta| {
            deltas.push(delta);
            true
        })
        .unwrap();
    assert_eq!(
        deltas,
        vec![
            Delta::Reasoning("public summary".into()),
            Delta::Text("progress".into())
        ]
    );
    assert_eq!(turn.calls.len(), 2);
    assert_eq!(turn.calls[0].id, "toolu_a");
    assert_eq!(turn.calls[0].arguments, json!({"q":"雪"}));
    assert_eq!(turn.calls[1].id, "toolu_b");
    assert_eq!(turn.calls[1].arguments, json!({}));
    let mut continuation = request();
    continuation.messages.extend([
        Message::Assistant {
            text: turn.text,
            reasoning: turn.reasoning,
            calls: turn.calls,
        },
        Message::Tool {
            id: "toolu_b".into(),
            value: json!({"status":"unconfirmed"}),
        },
        Message::Tool {
            id: "toolu_a".into(),
            value: json!({"status":"succeeded", "value":null}),
        },
        Message::Image {
            mime: "image/png".into(),
            data: "iVBORw0KGgo=".into(),
        },
    ]);
    let replay = [None, native, None, None, None];
    let final_wire = text_reply();
    let second = Messages::new(|_: &str, body: &[u8]| {
        let body: Value = serde_json::from_slice(body).unwrap();
        assert_eq!(
            body["messages"][1],
            json!({"role":"assistant","content":[
                {"type":"thinking","thinking":"public summary","signature":"opaque-signature"},
                {"type":"redacted_thinking","data":"opaque-redacted"},
                {"type":"tool_use","id":"toolu_a","name":"lookup","input":{"q":"雪"}},
                {"type":"text","text":"progress"},
                {"type":"tool_use","id":"toolu_b","name":"lookup","input":{}}
            ]})
        );
        let continued = &body["messages"][2];
        assert_eq!(continued["role"], "user");
        let blocks = continued["content"].as_array().unwrap();
        assert_eq!(blocks.len(), 3);
        for (i, (id, expected)) in [
            ("toolu_a", json!({"status":"succeeded","value":null})),
            ("toolu_b", json!({"status":"unconfirmed"})),
        ]
        .into_iter()
        .enumerate()
        {
            assert_eq!(blocks[i]["type"], "tool_result");
            assert_eq!(blocks[i]["tool_use_id"], id);
            assert_eq!(
                serde_json::from_str::<Value>(blocks[i]["content"].as_str().unwrap()).unwrap(),
                expected
            );
        }
        assert_eq!(
            blocks[2],
            json!({"type":"image","source":{"type":"base64","media_type":"image/png","data":"iVBORw0KGgo="}})
        );
        Ok(final_wire.as_bytes())
    });
    let (final_turn, _) = second
        .generate_step(OP, &continuation, &replay, &mut |_| true)
        .unwrap();
    assert_eq!(final_turn.text, "雪");

    let mut mixed = continuation.clone();
    mixed.model = "relay/deepseek-v4-pro".into();
    mixed.messages.splice(
        1..1,
        [
            Message::Assistant {
                text: "Read the file".into(),
                reasoning: None,
                calls: vec![dalapp_kernel::chat::ToolCall {
                    id: "old".into(),
                    name: "lookup".into(),
                    arguments: json!({}),
                }],
            },
            Message::Tool {
                id: "old".into(),
                value: json!("done"),
            },
            Message::User("continue".into()),
        ],
    );
    let mut slots = replay.to_vec();
    slots.splice(1..1, [None, None, None]);
    Messages::new(|_, body| {
        let data: Value = serde_json::from_slice(body).unwrap();
        assert_eq!(
            data["messages"][1]["content"][0],
            json!({"type":"thinking","thinking":"Read the file"})
        );
        assert_eq!(&data["messages"][3]["content"], slots[4].as_ref().unwrap());
        Ok(final_wire.as_bytes())
    })
    .generate_step(OP, &mixed, &slots, &mut |_| true)
    .unwrap();

    let reject = Messages::new(|_: &str, _: &[u8]| -> dalapp_kernel::Result<&[u8]> {
        panic!("invalid replay was dispatched")
    });
    let mut tampered = replay.clone();
    tampered[1].as_mut().unwrap()[2]["input"]["q"] = "not the executed input".into();
    assert!(matches!(
        reject.generate_step(OP, &continuation, &tampered, &mut |_| true),
        Err(Error::Invalid)
    ));
    let mut unsigned = replay.clone();
    unsigned[1].as_mut().unwrap()[0]["signature"] = "".into();
    assert!(matches!(
        reject.generate_step(OP, &continuation, &unsigned, &mut |_| true),
        Err(Error::Invalid)
    ));
    for receipt_override in [None, Some("toolu_a"), Some("not-in-batch")] {
        let mut broken = continuation.clone();
        broken.messages.remove(2);
        if let Some(id) = receipt_override {
            broken.messages.insert(
                2,
                Message::Tool {
                    id: id.into(),
                    value: Value::Null,
                },
            );
        }
        assert!(matches!(
            reject.generate(OP, &broken, &mut |_| true),
            Err(Error::Invalid)
        ));
    }
}

fn generate(wire: &str) -> dalapp_kernel::Result<dalapp_kernel::chat::Turn> {
    Messages::new(|_: &str, _: &[u8]| Ok(wire.as_bytes())).generate(OP, &request(), &mut |_| true)
}

#[test]
fn missing_receipt_or_transport_end_is_not_a_confirmed_failure() {
    let wire = text_reply();
    let usage = RefCell::new(Vec::new());
    let cancelled = Messages::new(|_: &str, _: &[u8]| Ok(wire.as_bytes()))
        .with_usage(|_, value| usage.borrow_mut().push(value));
    assert!(matches!(
        cancelled.generate(OP, &request(), &mut |_| false),
        Err(Error::Unconfirmed)
    ));
    assert!(usage.borrow().is_empty());
    for partial in [
        String::new(),
        wire.strip_suffix(&end()).unwrap().into(),
        wire[..wire.len() - 1].into(),
        text_reply().replacen(&start(Some(RECEIPT)), &start(None), 1),
        start(Some(RECEIPT)) + &end(),
    ] {
        assert!(matches!(generate(&partial), Err(Error::Unconfirmed)));
    }
    let lost_transport = Messages::new(|_: &str, _: &[u8]| -> dalapp_kernel::Result<&[u8]> {
        Err(std::io::Error::from(std::io::ErrorKind::ConnectionReset).into())
    });
    assert!(matches!(
        lost_transport.generate(OP, &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
    let rejected =
        Messages::new(|_: &str, _: &[u8]| -> dalapp_kernel::Result<&[u8]> { Err(Error::Invalid) });
    assert!(matches!(
        rejected.generate(OP, &request(), &mut |_| true),
        Err(Error::Invalid)
    ));
}

#[test]
fn malformed_tool_input_is_retryable_format_only_in_a_confirmed_batch() {
    let prefix =
        start(Some(RECEIPT)) + &tool(0, "toolu_a", &["{\"q\":"]) + &tool(1, "toolu_b", &[]);
    let finished = prefix + &finish("tool_use");
    assert!(matches!(generate(&finished), Err(Error::Format)));
    assert!(matches!(
        generate(finished.strip_suffix(&end()).unwrap()),
        Err(Error::Unconfirmed)
    ));
    for invalid in [
        start(Some(RECEIPT)) + &tool(0, "toolu_a", &[r#"{"q":1,"q":2}"#]) + &finish("tool_use"),
        start(Some(RECEIPT))
            + &tool(0, "toolu_a", &[])
            + &tool(1, "toolu_a", &[])
            + &finish("tool_use"),
        start(Some(RECEIPT)) + &tool(0, "toolu_a", &[]) + &finish("end_turn"),
        text_reply().replace("event: message_stop", "event: ping"),
        text_reply().replace("\"index\":0", "\"index\":1"),
        text_reply().replace("\"index\":0", "\"index\":0,\"index\":0"),
        text_reply().replace("end_turn", "max_tokens"),
        text_reply().replace("end_turn", "pause_turn"),
        start(Some(RECEIPT))
            + &tool(0, "toolu_a", &["{"])
            + &tool(1, "toolu_b", &[r#"{"q":1,"q":2}"#])
            + &finish("tool_use"),
        event(
            "error",
            json!({"error":{"type":"invalid_request_error","message":"invalid"}}),
        ),
        start(Some(RECEIPT))
            + &begin(
                0,
                json!({"type":"server_tool_use","id":"srvtoolu_a","name":"web_search","input":{}}),
            ),
        start(Some(RECEIPT))
            + &begin(
                0,
                json!({"type":"thinking","thinking":"public but unsigned"}),
            )
            + &stop(0)
            + &finish("end_turn"),
    ] {
        assert!(matches!(generate(&invalid), Err(Error::Invalid)));
    }
    assert!(matches!(
        generate(&text_reply().replace("end_turn", "model_context_window_exceeded")),
        Err(Error::Budget)
    ));
}

#[test]
fn confirmed_provider_retryable_errors_do_not_become_unknown() {
    for kind in ["overloaded_error", "rate_limit_error"] {
        let wire = event("error", json!({"error":{"type":kind,"message":"busy"}}));
        assert!(matches!(generate(&wire), Err(Error::Retryable)));
        let partial =
            start(Some(RECEIPT)) + &begin(0, json!({"type":"text","text":"part"})) + &wire;
        assert!(matches!(generate(&partial), Err(Error::Unconfirmed)));
    }
    let transport = Messages::new(|_: &str, _: &[u8]| -> dalapp_kernel::Result<&[u8]> {
        Err(Error::Retryable)
    });
    assert!(matches!(
        transport.generate(OP, &request(), &mut |_| true),
        Err(Error::Retryable)
    ));
}

#[test]
fn only_a_confirmed_tool_continuation_permits_an_empty_terminal_answer() {
    let empty = start(Some(RECEIPT)) + &finish("end_turn");
    assert!(matches!(generate(&empty), Err(Error::Invalid)));
    let first = start(Some(RECEIPT)) + &tool(0, "toolu_a", &[]) + &finish("tool_use");
    let turn = generate(&first).unwrap();
    let mut continuation = request();
    continuation.messages.extend([
        Message::Assistant {
            text: turn.text,
            reasoning: turn.reasoning,
            calls: turn.calls,
        },
        Message::Tool {
            id: "toolu_a".into(),
            value: Value::Null,
        },
    ]);
    let adapter = Messages::new(|_: &str, _: &[u8]| Ok(empty.as_bytes()));
    let turn = adapter.generate(OP, &continuation, &mut |_| true).unwrap();
    assert_eq!(turn.receipt, RECEIPT);
    assert!(turn.text.is_empty());
    assert!(turn.calls.is_empty());
    continuation
        .messages
        .push(Message::User("new question".into()));
    assert!(matches!(
        adapter.generate(OP, &continuation, &mut |_| true),
        Err(Error::Invalid)
    ));
}

#[test]
fn bounds_cumulative_text_without_delivering_over_limit_delta() {
    let chunk = "雪".repeat(64 * 1024);
    let mut wire = start(Some(RECEIPT)) + &begin(0, json!({"type":"text","text":""}));
    for _ in 0..6 {
        wire += &delta(0, json!({"type":"text_delta","text":chunk}));
    }
    wire += &(stop(0) + &finish("end_turn"));
    let mut delivered = 0;
    let result = Messages::new(|_: &str, _: &[u8]| Ok(wire.as_bytes())).generate(
        OP,
        &request(),
        &mut |part| {
            let Delta::Text(text) = part else {
                unreachable!()
            };
            delivered += text.len();
            true
        },
    );
    assert!(matches!(result, Err(Error::Invalid)));
    assert_eq!(delivered, 5 * chunk.len());
}
