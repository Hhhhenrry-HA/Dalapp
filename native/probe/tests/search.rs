//! Real resource grants, approvals and journal; all documents and wire exchanges are fixtures.
use dalapp_kernel::{
    Credential, Error, Phase, Result,
    chat::{ToolCall, ToolResult, Tools},
    resources::{
        Access, Control, Decision, Effect, Item, Kind, Outcome, Request, ResourceHost, Resources,
        Review,
    },
};
use dalapp_probe::{
    Lab, Sample,
    search::{Corpus, Document, Tavily, WireReply},
};
use serde_json::{Value, json};
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

const CORPUS_KEY: &str = "lab_index";
const WEB_KEY: &str = "lab_tavily";
const WEB_RESULT: &str = r#"{"results":[{"title":"Lab notes","url":"https://lab.example.invalid/notes","content":"公开样本"}]}"#;

struct Host<'a, F> {
    reviewer: &'a Credential,
    reviews: AtomicUsize,
    corpus: Corpus,
    web: Tavily<F>,
}

impl<F: Fn(&[u8]) -> Result<WireReply> + Sync> ResourceHost for Host<'_, F> {
    fn available(&self, service: &Item) -> bool {
        matches!(
            (service.kind, service.body.as_str()),
            (Kind::Retrieval, CORPUS_KEY) | (Kind::Web, WEB_KEY)
        )
    }

    fn review(&self, preview: &Review, cancelled: &dyn Fn() -> bool) -> Result<Decision<'_>> {
        assert!(!cancelled());
        assert_eq!(preview.resources.len(), 1);
        assert_eq!(preview.call.arguments["service"], preview.resources[0].id);
        self.reviews.fetch_add(1, Relaxed);
        Ok(Decision::Approve(self.reviewer))
    }

    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        match (service.kind, service.body.as_str(), request) {
            (Kind::Retrieval, CORPUS_KEY, Request::Retrieve { query }) => {
                Ok(self
                    .corpus
                    .invoke(query, format!("corpus:{operation}"), control))
            }
            (Kind::Web, WEB_KEY, Request::WebSearch { query, .. }) => {
                self.web.invoke(query, control)
            }
            _ => Ok(Outcome::NotSent),
        }
    }
}

fn fixture() -> Result<(tempfile::TempDir, Lab)> {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let lab = Lab::create(dir.path(), &Sample::load(), 1)?;
    Ok((dir, lab))
}

fn host<F: Fn(&[u8]) -> Result<WireReply>>(
    reviewer: &Credential,
    documents: Vec<Document>,
    limit: usize,
    transport: F,
) -> Result<Host<'_, F>> {
    Ok(Host {
        reviewer,
        reviews: AtomicUsize::new(0),
        corpus: Corpus::new(documents)?,
        web: Tavily::new(limit, transport)?,
    })
}

fn document(source: &str, text: &str) -> Document {
    Document {
        source: source.into(),
        text: text.into(),
    }
}

fn tool(id: &str, name: &str, service: &Item, query: &str) -> ToolCall {
    ToolCall {
        id: id.into(),
        name: name.into(),
        arguments: json!({"service":service.id,"query":query}),
    }
}

fn invoke(resources: &Resources<'_>, lab: &Lab, run: i64, tool: &ToolCall) -> Result<ToolResult> {
    resources.execute(&tool.id, &lab.target, run, tool, &|| false)
}

fn reply(status: u16, receipt: &str, body: impl Into<Vec<u8>>) -> WireReply {
    WireReply {
        status,
        receipt: receipt.into(),
        body: body.into(),
    }
}

#[test]
fn authorized_discovery_and_local_matches_trace_back_to_original_utf8() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let text = format!(
        "{}：发布定稿 CAFÉ İ，周三。{}",
        "甲🦊".repeat(400),
        "乙".repeat(400)
    );
    let mut docs = vec![document("draft/1", &text), document("other/1", "预算会议")];
    for index in 2..15 {
        docs.push(document(&format!("draft/{index}"), "发布定稿"));
    }
    let host = host(&lab.owner, docs, 2, |_| {
        panic!("retrieval must not invoke the transport")
    })?;
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let local = r.create(Kind::Retrieval, Some(&lab.target), "Index", CORPUS_KEY)?;
    let unregistered = r.create(
        Kind::Retrieval,
        Some(&lab.target),
        "Index unavailable",
        "absent",
    )?;
    r.create(Kind::Web, None, "No grant", WEB_KEY)?;
    let run = lab.direct(&lab.submit)?;
    let catalog = r.catalog(&lab.target, run)?;
    let retrieve = catalog.iter().find(|s| s.name == "retrieve").unwrap();
    let offered = retrieve.parameters["properties"]["service"]["oneOf"]
        .as_array()
        .unwrap();
    assert_eq!(offered.len(), 1);
    assert_eq!(offered[0]["const"], local.id);
    assert!(!catalog.iter().any(|s| s.name == "web_search"));
    assert!(
        invoke(
            &r,
            &lab,
            run,
            &tool("disabled", "retrieve", &unregistered, "定稿")
        )
        .is_err()
    );
    assert_eq!(host.reviews.load(Relaxed), 0);

    for (id, query, original, count) in [
        ("han", "  定稿  ", "定稿", 10),
        ("latin", "café", "CAFÉ", 1),
        ("fold", "i\u{307}", "İ", 1),
    ] {
        let result = invoke(&r, &lab, run, &tool(id, "retrieve", &local, query))?;
        let hits = result.value["results"].as_array().unwrap();
        assert_eq!(hits.len(), count);
        let hit = &hits[0];
        assert_eq!(hit["source"], "draft/1");
        let offset = |field: &str| hit[field].as_u64().unwrap() as usize;
        let snippet = &text[offset("snippet_start")..offset("snippet_end")];
        assert_eq!(hit["snippet"], snippet);
        assert!(snippet.chars().count() <= 256);
        assert!(offset("snippet_start") <= offset("match_start"));
        assert!(offset("snippet_end") >= offset("match_end"));
        assert_eq!(&text[offset("match_start")..offset("match_end")], original);
        let action = r.action(id)?;
        assert_eq!(action.state, Effect::Done);
        assert_eq!(action.receipt.as_deref(), Some(result.receipt.as_str()));
    }
    let absent = invoke(&r, &lab, run, &tool("no-hit", "retrieve", &local, "不匹配"))?;
    assert_eq!(absent.value["results"], json!([]));
    assert_eq!(host.reviews.load(Relaxed), 4);
    Ok(())
}

#[test]
fn tavily_request_and_response_use_the_injected_bytes_once() -> Result<()> {
    let (_dir, lab) = fixture()?;
    let exchanges = AtomicUsize::new(0);
    let snippet = "🦊".repeat(801);
    let query = "定稿 \"release\"";
    let host = host(&lab.owner, vec![], 2, |bytes| {
        exchanges.fetch_add(1, Relaxed);
        let request: Value = serde_json::from_slice(bytes).unwrap();
        assert_eq!(
            request,
            json!({"query":query,"max_results":2,"search_depth":"basic","chunks_per_source":1})
        );
        Ok(reply(200, "fixture:one", serde_json::to_vec(&json!({"results":[
            {"title":"Missing locator","content":"ignore"},
            {"url":"file:///not-a-source","title":"not a web source"},
            {"url":"https://first.example.invalid/","title":" 概览 ","content":snippet,"raw_content":"not projected"},
            {"url":"https://second.example.invalid/","title":" ","content":"Second excerpt"},
            {"url":"https://third.example.invalid/","content":"outside limit"}
        ]})).unwrap()))
    })?;
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let web = r.create(Kind::Web, Some(&lab.target), "Search", WEB_KEY)?;
    let run = lab.direct(&lab.submit)?;
    let catalog = r.catalog(&lab.target, run)?;
    let search = catalog.iter().find(|s| s.name == "web_search").unwrap();
    assert_eq!(
        search.parameters["properties"]["service"]["oneOf"][0]["const"],
        web.id
    );
    let mut call = tool("search", "web_search", &web, &format!(" {query} "));
    let result = invoke(&r, &lab, run, &call)?;
    assert_eq!(result.receipt, "fixture:one");
    assert_eq!(
        result.value,
        json!({"query":query,"results":[
            {"title":"概览","url":"https://first.example.invalid/","snippet":"🦊".repeat(800)},
            {"title":"https://second.example.invalid/","url":"https://second.example.invalid/","snippet":"Second excerpt"}
        ]})
    );
    call.arguments["query"] = "competing request".into();
    assert!(matches!(invoke(&r, &lab, run, &call), Err(Error::Conflict)));
    assert_eq!(exchanges.load(Relaxed), 1);
    assert_eq!(host.reviews.load(Relaxed), 1);
    Ok(())
}

#[test]
fn revocation_during_exchange_records_receipt_without_releasing_hits() -> Result<()> {
    struct Admin;
    impl ResourceHost for Admin {}

    let (_dir, lab) = fixture()?;
    let admin = Resources::new(&lab.home, &lab.owner, &Admin);
    let service = admin.create(Kind::Web, Some(&lab.target), "Search", WEB_KEY)?;
    let exchanges = AtomicUsize::new(0);
    let host = host(&lab.owner, vec![], 1, |_| {
        exchanges.fetch_add(1, Relaxed);
        admin.grant(&lab.target, &service.id, Access::None)?;
        Ok(reply(200, "fixture:revoked", WEB_RESULT))
    })?;
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let run = lab.direct(&lab.submit)?;
    assert!(
        r.catalog(&lab.target, run)?
            .iter()
            .any(|s| s.name == "web_search")
    );
    assert!(matches!(
        invoke(
            &r,
            &lab,
            run,
            &tool("revoked", "web_search", &service, "fixture")
        ),
        Err(Error::Denied | Error::Stale)
    ));
    let action = r.action("revoked")?;
    assert_eq!(action.state, Effect::Failed);
    assert_eq!(action.receipt.as_deref(), Some("fixture:revoked"));
    assert!(
        !r.catalog(&lab.target, run)?
            .iter()
            .any(|s| s.name == "web_search")
    );
    assert!(matches!(
        invoke(
            &r,
            &lab,
            run,
            &tool("after-revoke", "web_search", &service, "fixture")
        ),
        Err(Error::Denied)
    ));
    assert_eq!(exchanges.load(Relaxed), 1);
    assert_eq!(host.reviews.load(Relaxed), 1);
    Ok(())
}

#[test]
fn unknown_receipts_fence_a_retry() -> Result<()> {
    for lost in [false, true] {
        let (_dir, lab) = fixture()?;
        let exchanges = AtomicUsize::new(0);
        let host = host(&lab.owner, vec![], 1, |_| {
            exchanges.fetch_add(1, Relaxed);
            if lost {
                Err(Error::Unconfirmed)
            } else {
                Ok(reply(200, "", WEB_RESULT))
            }
        })?;
        let r = Resources::new(&lab.home, &lab.owner, &host);
        let web = r.create(Kind::Web, Some(&lab.target), "Search", WEB_KEY)?;
        let run = lab.direct(&lab.submit)?;
        let call = tool("unknown", "web_search", &web, "fixture");
        assert!(matches!(
            invoke(&r, &lab, run, &call),
            Err(Error::Unconfirmed)
        ));
        assert!(matches!(invoke(&r, &lab, run, &call), Err(Error::Stale)));
        let action = r.action("unknown")?;
        assert_eq!(action.state, Effect::Unknown);
        assert!(action.receipt.is_none());
        assert_eq!(lab.home.status(&lab.owner, run)?.phase, Phase::Unconfirmed);
        assert_eq!(exchanges.load(Relaxed), 1);
    }
    Ok(())
}

#[test]
fn budgets_and_invalid_wire_data_are_not_reported_as_empty_success() -> Result<()> {
    assert!(matches!(
        Corpus::new(vec![document("over", &"x".repeat(128 * 1024 + 1))]),
        Err(Error::Budget)
    ));
    assert!(matches!(
        Corpus::new(vec![document("same", "a"), document("same", "b")]),
        Err(Error::Conflict)
    ));
    let (_dir, lab) = fixture()?;
    let exchanges = AtomicUsize::new(0);
    let host = host(&lab.owner, vec![], 1, |bytes| {
        exchanges.fetch_add(1, Relaxed);
        let request: Value = serde_json::from_slice(bytes).unwrap();
        Ok(match request["query"].as_str().unwrap() {
            "oversized" => reply(
                200,
                "fixture:oversized",
                format!(r#"{{"results":[],"padding":"{}"}}"#, "x".repeat(256 * 1024)),
            ),
            "duplicate" => reply(200, "fixture:duplicate", r#"{"results":[],"results":[]}"#),
            "http" => reply(503, "fixture:http", r#"{"results":[]}"#),
            "empty" => reply(200, "fixture:empty", r#"{"results":[]}"#),
            _ => panic!("over-budget query reached the transport"),
        })
    })?;
    let r = Resources::new(&lab.home, &lab.owner, &host);
    let web = r.create(Kind::Web, Some(&lab.target), "Search", WEB_KEY)?;
    let run = lab.direct(&lab.submit)?;
    let long = tool("query-budget", "web_search", &web, &"界".repeat(200));
    assert!(matches!(invoke(&r, &lab, run, &long), Err(Error::Denied)));
    assert_eq!(exchanges.load(Relaxed), 0);
    for query in ["oversized", "duplicate", "http"] {
        assert!(matches!(
            invoke(&r, &lab, run, &tool(query, "web_search", &web, query)),
            Err(Error::Content)
        ));
        let action = r.action(query)?;
        assert_eq!(action.state, Effect::Failed);
        assert_eq!(action.receipt, Some(format!("fixture:{query}")));
    }
    let empty = invoke(&r, &lab, run, &tool("empty", "web_search", &web, "empty"))?;
    assert_eq!(empty.value["results"], json!([]));
    assert_eq!(exchanges.load(Relaxed), 4);
    Ok(())
}
