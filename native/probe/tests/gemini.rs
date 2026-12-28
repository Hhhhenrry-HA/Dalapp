use dalapp_kernel::{
    Error, Result,
    chat::{ChatModel, Delta, Message, Request, ToolCall, ToolSpec},
};
use dalapp_probe::{
    gemini::Gemini,
    openai::{Usage, model_ids},
};
use serde_json::{Value, json};
use std::{
    cell::{Cell, RefCell},
    io::{self, BufReader, Cursor, Read},
};

fn request() -> Request {
    Request {
        model: "gemini-2.5-flash".into(),
        system: "standing".into(),
        messages: vec![Message::User("你好".into())],
        tools: Vec::new(),
        ..Request::default()
    }
}

fn tool() -> ToolSpec {
    ToolSpec {
        name: "lookup".into(),
        description: String::new(),
        parameters: json!({"type":"object","properties":{"slot":{"type":"integer"}},"additionalProperties":false}),
    }
}

fn sse(frames: impl IntoIterator<Item = Value>) -> String {
    frames
        .into_iter()
        .map(|frame| format!("data: {frame}\r\n\r\n"))
        .collect()
}

fn done(parts: Value) -> Value {
    json!({"responseId":"wire-receipt","candidates":[{"index":0,"content":{"role":"model","parts":parts},"finishReason":"STOP"}]})
}

#[test]
fn bytewise_vertex_stream_separates_public_thought_and_normalizes_final_usage() {
    let mut request = request();
    request.model =
        "projects/demo/locations/us-central1/publishers/google/models/gemini-2.5-flash".into();
    let response = concat!(
        ": comment\r\n\r\n",
        "event: message\r\n",
        "data: {\"responseId\":\"wire-receipt\",\r\n",
        "data: \"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"thought\":true,\"text\":\"分析\"},{\"text\":\"雪\"}]}}],\r\n",
        "data: \"usageMetadata\":{\"promptTokenCount\":23,\"cachedContentTokenCount\":4}}\r\n\r\n",
        "data: {\"candidates\":[{\"index\":0,\"content\":{\"parts\":[{\"text\":\"山\"}]},\"finishReason\":\"STOP\"}]}\r\n\r\n",
        "data: {\"candidates\":[],\"usageMetadata\":{\"candidatesTokenCount\":6,\"thoughtsTokenCount\":3,\"totalTokenCount\":32}}\r\n\r\n",
    );
    let usage = RefCell::new(Vec::new());
    let model = Gemini::new(|operation, wire| {
        assert_eq!(operation, "internal-step");
        assert_eq!(wire.model, request.model);
        let body: Value = serde_json::from_slice(wire.body).unwrap();
        assert_eq!(
            body,
            json!({"contents":[{"role":"user","parts":[{"text":"你好"}]}],
                "systemInstruction":{"parts":[{"text":"standing"}]}})
        );
        Ok(BufReader::with_capacity(
            1,
            Cursor::new(response.as_bytes()),
        ))
    })
    .with_usage(|op, sample| usage.borrow_mut().push((op.to_owned(), sample)));
    let mut progress = Vec::new();
    let turn = model
        .generate("internal-step", &request, &mut |delta| {
            progress.push(delta);
            true
        })
        .unwrap();
    assert_eq!(turn.text, "雪山");
    assert_eq!(turn.reasoning.as_deref(), Some("分析"));
    assert_eq!(turn.receipt, "wire-receipt");
    assert_eq!(
        progress,
        [
            Delta::Reasoning("分析".into()),
            Delta::Text("雪".into()),
            Delta::Text("山".into())
        ]
    );
    assert_eq!(
        *usage.borrow(),
        [(
            "internal-step".into(),
            Usage {
                input: Some(23),
                output: Some(9),
                cached: Some(4),
                reasoning: Some(3)
            }
        )]
    );
}

#[test]
fn replay_keeps_signed_parts_native_ids_and_same_name_idless_receipts_in_original_slots() {
    let first_parts = json!([
        {"text":"公开概要","thought":true,"thoughtSignature":"YQ=="},
        {"text":"在查"},
        {"functionCall":{"name":"lookup","args":{"slot":1},"id":"native-call"},"thoughtSignature":"Yg=="},
        {"functionCall":{"name":"lookup","args":{"slot":2}}},
        {"functionCall":{"name":"lookup","args":{"slot":3}}}
    ]);
    let first = sse([done(first_parts.clone())]);
    let second = sse([done(json!([{"text":"完成"}]))]);
    let sent = RefCell::new(Vec::new());
    let model = Gemini::new(|operation, wire| {
        let mut sent = sent.borrow_mut();
        let body: Value = serde_json::from_slice(wire.body).unwrap();
        assert!(!String::from_utf8_lossy(wire.body).contains("local-step"));
        sent.push(body);
        let response = match operation {
            "local-step-one" => &first,
            "local-step-two" => &second,
            _ => panic!(),
        };
        Ok(Cursor::new(response.as_bytes()))
    });
    let mut request = request();
    request.tools.push(tool());
    request.messages.push(Message::Image { mime:"image/png".into(), data:"iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+iVJ0AAAAASUVORK5CYII=".into() });
    let (turn, native) = model
        .generate_step("local-step-one", &request, &[None, None], &mut |_| true)
        .unwrap();
    assert_eq!(turn.calls.len(), 3);
    assert_ne!(turn.calls[1].id, turn.calls[2].id);
    assert!(turn.calls.iter().all(|call| call.id != "native-call"));
    let ids = turn
        .calls
        .iter()
        .map(|call| call.id.clone())
        .collect::<Vec<_>>();
    request.messages.push(Message::Assistant {
        text: turn.text,
        reasoning: turn.reasoning,
        calls: turn.calls,
    });
    request.messages.push(Message::Tool {
        id: ids[2].clone(),
        value: json!(["third"]),
    });
    request.messages.push(Message::Tool {
        id: ids[0].clone(),
        value: json!({"status":"unconfirmed"}),
    });
    request.messages.push(Message::Tool {
        id: ids[1].clone(),
        value: json!({"nested":[{"$ref":"literal","keep":2}]}),
    });
    let replay = [None, None, native, None, None, None];
    let (answer, metadata) = model
        .generate_step("local-step-two", &request, &replay, &mut |_| true)
        .unwrap();
    assert_eq!(answer.text, "完成");
    assert!(metadata.is_none());
    let sent = sent.borrow();
    let first_wire = &sent[0];
    assert_eq!(
        first_wire["systemInstruction"],
        json!({"parts":[{"text":"standing"}]})
    );
    assert_eq!(
        first_wire["tools"][0]["functionDeclarations"][0]["parametersJsonSchema"],
        tool().parameters
    );
    assert_eq!(
        first_wire["contents"][0]["parts"][1]["inlineData"]["mimeType"],
        "image/png"
    );
    let wire = &sent[1];
    assert_eq!(
        wire["contents"][1],
        json!({"role":"model","parts":first_parts})
    );
    let responses = &wire["contents"][2];
    assert_eq!(responses["role"], "user");
    assert_eq!(
        responses["parts"][0]["functionResponse"],
        json!({"id":"native-call","name":"lookup","response":{"status":"unconfirmed"}})
    );
    assert_eq!(
        responses["parts"][2]["functionResponse"],
        json!({"name":"lookup","response":{"output":["third"]}})
    );
    let second = &responses["parts"][1]["functionResponse"];
    assert!(second.get("id").is_none());
    assert_eq!(
        serde_json::from_str::<Value>(second["response"]["output"].as_str().unwrap()).unwrap(),
        json!({"nested":[{"$ref":"literal","keep":2}]})
    );
}

#[test]
fn incomplete_transports_never_certify_a_batch() {
    let full = sse([done(json!([{"text":"complete"}]))]);
    let invalid = [
        full.trim_end_matches(['\n', '\r']).to_owned(),
        format!("{full}data: {{\"usageMetadata\":"),
        sse([
            json!({"responseId":"wire-receipt","candidates":[{"content":{"parts":[{"text":"part"}]}}]}),
        ]),
        full.replace("\"responseId\":\"wire-receipt\",", "")
            .replace(",\"responseId\":\"wire-receipt\"", ""),
        format!("{full}{}", sse([done(json!([{"text":"too late"}]))])),
        format!("{full}{}", sse([json!({"responseId":"other"})])),
        format!(
            "{}data: {{",
            sse([json!({"promptFeedback":{"blockReason":"SAFETY"}})])
        ),
        sse([json!({"responseId":"wire-receipt","candidates":[{"index":0},{"index":1}]})]),
        "data: {\"candidates\":[],\"candidates\":[],\"responseId\":\"wire-receipt\"}\n\n".into(),
        "data: [DONE]\n\n".into(),
        format!("data: {}\n\n", "x".repeat(257 << 10)),
    ];
    for input in invalid {
        let model = Gemini::new(|_, _| Ok(Cursor::new(input.as_bytes())));
        assert!(matches!(
            model.generate("op", &request(), &mut |_| true),
            Err(Error::Unconfirmed)
        ));
    }
    struct Cut<'a>(&'a [u8]);
    impl Read for Cut<'_> {
        fn read(&mut self, bytes: &mut [u8]) -> io::Result<usize> {
            if self.0.is_empty() {
                return Err(io::ErrorKind::ConnectionReset.into());
            }
            self.0.read(bytes)
        }
    }
    let model = Gemini::new(|_, _| Ok(BufReader::new(Cut(full.as_bytes()))));
    assert!(matches!(
        model.generate("op", &request(), &mut |_| true),
        Err(Error::Unconfirmed)
    ));
    let model = Gemini::new(|_, _| Ok(Cursor::new(full.as_bytes())));
    assert!(matches!(
        model.generate("op", &request(), &mut |_| false),
        Err(Error::Unconfirmed)
    ));
}

#[test]
fn only_complete_malformed_batches_or_explicit_rejections_are_confirmed_failures() {
    let mut request = request();
    request.tools.push(tool());
    let fn_call =
        |id: &str, args: Value| json!({"functionCall":{"name":"lookup","id":id,"args":args}});
    let cases = [
        (
            done(json!([
                fn_call("duplicate", json!({"slot":1})),
                fn_call("duplicate", json!({"slot":2}))
            ])),
            Error::Format,
        ),
        (
            done(json!([fn_call("bad-args", json!("not an object"))])),
            Error::Format,
        ),
        (
            done(json!([{"functionCall":{"name":"undeclared","args":{}}}])),
            Error::Format,
        ),
        (
            done(
                json!([{"functionCall":{"name":"lookup","partialArgs":[{"jsonPath":"$.x","stringValue":"a"}],"willContinue":true}}]),
            ),
            Error::Invalid,
        ),
        (
            done(json!([{"inlineData":{"mimeType":"image/png","data":"AA=="}}])),
            Error::Invalid,
        ),
        (
            json!({"responseId":"wire-receipt","candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}]}),
            Error::Format,
        ),
        (
            json!({"responseId":"wire-receipt","candidates":[{"finishReason":"MAX_TOKENS"}]}),
            Error::Invalid,
        ),
        (
            json!({"promptFeedback":{"blockReason":"SAFETY"}}),
            Error::Invalid,
        ),
        (
            json!({"candidates":[{"finishReason":"MALFORMED_FUNCTION_CALL"}]}),
            Error::Unconfirmed,
        ),
        (
            json!({"responseId":"wire-receipt","candidates":[{"finishReason":"unknown-finish"}]}),
            Error::Unconfirmed,
        ),
        (
            json!({"error":{"code":503,"status":"UNAVAILABLE"}}),
            Error::Unconfirmed,
        ),
    ];
    for (frame, expected) in cases {
        let response = sse([frame]);
        let sends = Cell::new(0);
        let model = Gemini::new(|_, _| {
            sends.set(sends.get() + 1);
            Ok(Cursor::new(response.as_bytes()))
        });
        let observed = model.generate("op", &request, &mut |_| true).unwrap_err();
        assert_eq!(
            std::mem::discriminant(&observed),
            std::mem::discriminant(&expected)
        );
        assert_eq!(sends.get(), 1);
    }
    for (transport, expected) in [
        (Error::Invalid, Error::Invalid),
        (Error::Retryable, Error::Retryable),
        (Error::Unconfirmed, Error::Unconfirmed),
        (Error::Format, Error::Unconfirmed),
    ] {
        let model = Gemini::new(|_, _| -> Result<Cursor<&[u8]>> {
            Err(match transport {
                Error::Invalid => Error::Invalid,
                Error::Retryable => Error::Retryable,
                Error::Format => Error::Format,
                _ => Error::Unconfirmed,
            })
        });
        let observed = model.generate("op", &request, &mut |_| true).unwrap_err();
        assert_eq!(
            std::mem::discriminant(&observed),
            std::mem::discriminant(&expected)
        );
    }
}

#[test]
fn mismatched_replay_missing_responses_and_invalid_images_cannot_dispatch() {
    let input = sse([done(
        json!([{"functionCall":{"name":"lookup","args":{"x":1}},"thoughtSignature":"YQ=="}]),
    )]);
    let mut request = request();
    request.tools.push(tool());
    let first = Gemini::new(|_, _| Ok(Cursor::new(input.as_bytes())));
    let (turn, native) = first
        .generate_step("op", &request, &[None], &mut |_| true)
        .unwrap();
    let model =
        Gemini::new(|_, _| -> Result<Cursor<&[u8]>> { panic!("invalid request dispatched") });
    request.messages.push(Message::Assistant {
        text: "different text".into(),
        reasoning: None,
        calls: turn.calls.clone(),
    });
    request.messages.push(Message::Tool {
        id: turn.calls[0].id.clone(),
        value: json!({"ok":true}),
    });
    assert!(matches!(
        model.generate_step("op-next", &request, &[None, native, None], &mut |_| true),
        Err(Error::Invalid)
    ));
    request.messages.pop();
    request.messages.push(Message::User("next".into()));
    assert!(matches!(
        model.generate("op-next", &request, &mut |_| true),
        Err(Error::Invalid)
    ));
    request.messages = vec![Message::Image {
        mime: "image/png".into(),
        data: "AB==".into(),
    }];
    assert!(matches!(
        model.generate("op-next", &request, &mut |_| true),
        Err(Error::Invalid)
    ));
}

#[test]
fn foreign_history_omits_unverified_thoughts_and_ids_but_preserves_the_result() {
    let mut request = request();
    let response = sse([done(json!([]))]);
    let model = Gemini::new(|op, wire| {
        assert_eq!(op, "local-op");
        let body: Value = serde_json::from_slice(wire.body).unwrap();
        if body["contents"].as_array().unwrap().len() > 1 {
            assert_eq!(
                body["contents"][1]["parts"],
                json!([
                    {"text":"looking"},{"functionCall":{"name":"lookup","args":{}}}
                ])
            );
            assert_eq!(
                body["contents"][2]["parts"],
                json!([
                    {"functionResponse":{"name":"lookup","response":{"result":"found"}}}
                ])
            );
        }
        Ok(Cursor::new(response.as_bytes()))
    });
    assert!(matches!(
        model.generate("local-op", &request, &mut |_| true),
        Err(Error::Invalid)
    ));
    let local_id = "foreign-local-id".to_owned();
    request.messages.push(Message::Assistant {
        text: "looking".into(),
        reasoning: Some("unproven provenance".into()),
        calls: vec![ToolCall {
            id: local_id.clone(),
            name: "lookup".into(),
            arguments: json!({}),
        }],
    });
    request.messages.push(Message::Tool {
        id: local_id,
        value: json!({"result":"found"}),
    });
    let empty = model.generate("local-op", &request, &mut |_| true).unwrap();
    assert_eq!(empty.receipt, "wire-receipt");
    assert!(empty.text.is_empty() && empty.calls.is_empty());
}

#[test]
fn native_google_model_catalog_paginates_and_does_not_use_display_names() {
    let calls = Cell::new(0);
    let ids = model_ids(|cursor| {
        let response = match (calls.get(), cursor) {
            (0, None) => r#"{"models":[{"name":"models/gemini-b","displayName":"not a model id"}],"nextPageToken":"page+/="}"#,
            (1, Some("page+/=")) => r#"{"models":[{"name":"models/gemini-a"},{"name":"models/gemini-b"}]}"#,
            _ => panic!("unexpected page"),
        };
        calls.set(calls.get()+1);
        Ok(Cursor::new(response.as_bytes()))
    }).unwrap();
    assert_eq!(ids, ["gemini-a", "gemini-b"]);
    assert_eq!(calls.get(), 2);
    assert!(matches!(
        model_ids(|_| Ok(Cursor::new(
            br#"{"models":[{"name":"models/gemini-a"}],"nextPageToken":"repeat"}"#
        ))),
        Err(Error::Invalid)
    ));
}
