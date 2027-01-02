use super::{Desk, Site};
use dalapp_kernel::{Error, Result, resources::Review};
use serde::Serialize;
use serde_json::{Value, json};
use url::Url;

const DOM: &str = include_str!("dom.js");
const LOCAL: &str = "https://appassets.androidplatform.net/";

/// How a page reaches the network, which decides its WebView partition.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum BrowserMode {
    /// A local document rendered without network access.
    Offline,
    Static,
    /// Fetched anonymously by Rust; page scripts may run.
    Public,
    /// A native WebView session; cookies follow the shared login.
    Interactive,
    Incognito,
}
impl BrowserMode {
    fn parse(value: &str) -> Result<Self> {
        Ok(match value {
            "offline" => Self::Offline,
            "static" => Self::Static,
            "public" => Self::Public,
            "interactive" => Self::Interactive,
            "incognito" => Self::Incognito,
            _ => return Err(Error::Invalid),
        })
    }
    pub(super) fn native(self) -> bool {
        matches!(self, Self::Interactive | Self::Incognito)
    }
}

/// A step the Android view performs itself instead of running a page script.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub(super) enum NativeAction {
    Diagnostics,
    Back,
    Forward,
    Reload,
    /// The owner takes control of the page and gives it back.
    Handoff,
    Upload,
}

/// Byte and pixel limits a capture must stay within.
#[derive(Clone, Serialize)]
pub(super) struct CaptureBudget {
    file: usize,
    total: usize,
    pixels: u64,
}

/// One admitted browser operation, exactly as the Android view must run it.
#[derive(Clone, Serialize)]
pub(super) struct BrowserWork {
    pub tool: String,
    pub operation: String,
    pub run: i64,
    pub assistant: String,
    /// The operation opens a new page rather than acting on an existing one.
    pub create: bool,
    pub download: bool,
    /// The page revision the owner reviewed.
    pub revision: u64,
    pub page: String,
    pub mode: BrowserMode,
    pub native_session: bool,
    pub site: Option<Site>,
    /// The page runs in the shared login partition.
    pub shared: bool,
    /// The owner may allow this site for later visits.
    pub rememberable: bool,
    /// The owner must allow the visit before the page loads.
    pub consent: bool,
    pub profile: Option<String>,
    pub url: Option<String>,
    pub private_network: bool,
    pub images: bool,
    pub desktop: bool,
    pub dark: bool,
    pub pdf: bool,
    pub native: Option<NativeAction>,
    pub wait_ms: Option<i64>,
    pub budget: Option<CaptureBudget>,
    pub script: Option<String>,
    pub ready_script: Option<String>,
    pub asset: Option<String>,
    pub document: Option<String>,
    pub base: Option<String>,
    pub width: Option<i64>,
    pub height: Option<i64>,
    /// Revision the page reported when the operation finished.
    #[serde(skip)]
    pub finished: Option<u64>,
}

/// What the Android view should do next for the attached window.
#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub(super) enum BrowserNext {
    Idle,
    /// Pages Rust no longer knows; the view closes them.
    Closed {
        pages: Vec<String>,
    },
    /// Temporary WebView profiles the view must delete.
    Retired {
        profiles: Vec<String>,
    },
    Work {
        work: BrowserWork,
    },
}

/// How an approved address may be visited.
pub(super) struct SiteGrant {
    pub site: Site,
    pub mode: BrowserMode,
    shared: bool,
    rememberable: bool,
    consent: bool,
    profile: Option<String>,
}

fn number(args: &Value, key: &str, default: i64, min: i64, max: i64) -> Result<i64> {
    match args.get(key) {
        None => Ok(default),
        Some(v) => v
            .as_i64()
            .filter(|n| (min..=max).contains(n))
            .ok_or(Error::Invalid),
    }
}

fn text<'a>(args: &'a Value, key: &str, max: usize, empty: bool) -> Result<&'a str> {
    args[key]
        .as_str()
        .filter(|s| (empty || !s.trim().is_empty()) && s.chars().count() <= max)
        .ok_or(Error::Invalid)
}

fn script(op: &str, fields: &Value) -> String {
    // Arguments are JSON data. The expression vocabulary never contributes JS.
    let literal = fields
        .to_string()
        .replace('\u{2028}', "\\u2028")
        .replace('\u{2029}', "\\u2029");
    format!("approvedUrl => ({DOM})('{op}',{literal},approvedUrl)")
}

fn scope(args: &Value) -> Result<Value> {
    let mut fields = json!({});
    if args.get("selector").is_some() {
        fields["selector"] = json!(text(args, "selector", 512, false)?);
    }
    if let Some(frames) = args.get("frame") {
        let selectors = frames.as_array().ok_or(Error::Invalid)?;
        if selectors.len() > 4
            || selectors.iter().any(|v| {
                v.as_str()
                    .is_none_or(|s| s.trim().is_empty() || s.chars().count() > 512)
            })
        {
            return Err(Error::Invalid);
        }
        fields["frame"] = frames.clone();
    }
    Ok(fields)
}

fn plan(tool: &str, args: &Value, work: &mut BrowserWork) -> Result<()> {
    let mut fields = scope(args)?;
    let op = match tool {
        "browser_read" => {
            let kind = args["kind"].as_str().unwrap_or("text");
            if kind == "diagnostics" {
                work.native = Some(NativeAction::Diagnostics);
                return Ok(());
            }
            if !matches!(
                kind,
                "text"
                    | "markdown"
                    | "elements"
                    | "links"
                    | "images"
                    | "tables"
                    | "metadata"
                    | "dom"
            ) {
                return Err(Error::Invalid);
            }
            fields["kind"] = json!(kind);
            fields["offset"] = json!(number(args, "offset", 0, 0, 100_000)?);
            fields["limit"] = json!(number(
                args,
                "limit",
                if kind == "metadata" { 1 } else { 25 },
                1,
                100
            )?);
            "read"
        }
        "browser_act" => {
            let action = text(args, "action", 16, false)?;
            fields["action"] = json!(action);
            match action {
                "back" | "forward" | "reload" | "handoff" => {
                    work.native = Some(match action {
                        "back" => NativeAction::Back,
                        "forward" => NativeAction::Forward,
                        "reload" => NativeAction::Reload,
                        _ => NativeAction::Handoff,
                    });
                    return Ok(());
                }
                "scroll" => {
                    fields["x"] = json!(number(args, "x", 0, -10_000, 10_000)?);
                    fields["y"] = json!(number(args, "y", 0, -10_000, 10_000)?);
                }
                "key" => fields["key"] = json!(text(args, "key", 24, false)?),
                "input" => fields["text"] = json!(text(args, "text", 4096, true)?),
                "select" => fields["value"] = json!(text(args, "value", 512, true)?),
                "drag" => fields["target"] = json!(text(args, "target", 512, false)?),
                "wait" => work.wait_ms = Some(number(args, "timeoutMs", 4000, 0, 15_000)?),
                "click" | "hover" => (),
                _ => return Err(Error::Invalid),
            }
            if !matches!(action, "key" | "scroll") && fields["selector"].is_null() {
                return Err(Error::Invalid);
            }
            "act"
        }
        "browser_evaluate" => {
            let expr = text(args, "expression", 80, false)?.trim();
            let query = match expr {
                "text()" | "count()" | "bounds()" | "tagName()" => &expr[..expr.len() - 2],
                _ => {
                    let attr = expr
                        .strip_prefix("attribute(\"")
                        .and_then(|s| s.strip_suffix("\")"))
                        .filter(|v| {
                            matches!(
                                *v,
                                "role"
                                    | "id"
                                    | "class"
                                    | "name"
                                    | "aria-label"
                                    | "alt"
                                    | "title"
                                    | "type"
                                    | "href"
                                    | "src"
                            )
                        })
                        .ok_or(Error::Invalid)?;
                    fields["name"] = json!(attr);
                    "attribute"
                }
            };
            fields["query"] = json!(query);
            "query"
        }
        "browser_capture" => {
            work.budget = Some(CaptureBudget {
                file: dalapp_kernel::resources::MAX_FILE_BYTES,
                total: dalapp_kernel::resources::MAX_INPUT_BYTES,
                pixels: 12_000_000,
            });
            if !matches!(
                args.get("format").map(Value::as_str),
                None | Some(Some("png" | "pdf"))
            ) {
                return Err(Error::Invalid);
            }
            if fields["selector"].is_null() && args["fullPage"] != true {
                return Ok(());
            }
            "capture"
        }
        "browser_files" => {
            work.native = Some(NativeAction::Upload);
            return Ok(());
        }
        "browser_open" | "browser_close" => return Ok(()),
        _ => return Err(Error::Invalid),
    };
    work.script = Some(script(op, &fields));
    Ok(())
}

/// A local document and the bundled script it loads, if any.
fn document(args: &Value) -> Result<(String, Option<String>)> {
    let source = text(args, "source", 500_000, false)?;
    let kind = args["type"].as_str().unwrap_or("html");
    let html = match kind {
        "html" | "svg" => format!(
            r#"<!doctype html><meta charset=utf-8><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; img-src data:; font-src data:; base-uri 'none'; form-action 'none'">{source}"#
        ),
        "mermaid" | "echarts" => {
            let (asset, render) = if kind == "mermaid" {
                (
                    "mermaid-13.0.0.min.js",
                    r#"mermaid.initialize({ startOnLoad: false, securityLevel: 'strict' });
const { svg } = await mermaid.render('dalapp-diagram', source);
chart.innerHTML = svg;"#,
                )
            } else {
                (
                    "echarts-6.1.0.min.js",
                    r#"const option = JSON.parse(source);
if (!option || typeof option !== 'object' || Array.isArray(option)) {
    throw new Error('ECharts source must be a JSON option object');
}
const instance = echarts.init(chart, null, { renderer: 'svg' });
instance.setOption({ ...option, animation: false });"#,
                )
            };
            let url = format!("{LOCAL}assets/dalapp-browser/{asset}");
            let literal = json!(source)
                .to_string()
                .replace('<', "\\u003c")
                .replace('>', "\\u003e")
                .replace('&', "\\u0026")
                .replace('\u{2028}', "\\u2028")
                .replace('\u{2029}', "\\u2029");
            let html = include_str!("chart.html")
                .replace("{script}", &url)
                .replace("{kind}", kind)
                .replace("{render}", render)
                .replace("{source}", &literal);
            return Ok((html, Some(url)));
        }
        _ => return Err(Error::Invalid),
    };
    Ok((html, None))
}

pub(super) fn address(value: &str, private: bool) -> Result<Url> {
    let parsed = Url::parse(value).map_err(|_| Error::Invalid)?;
    let raw = value.split_once("://").ok_or(Error::Invalid)?.1;
    let authority = raw.split(['/', '?', '#']).next().ok_or(Error::Invalid)?;
    let host = parsed
        .host_str()
        .ok_or(Error::Invalid)?
        .trim_end_matches('.');
    if !matches!(parsed.scheme(), "https" | "http")
        || authority.is_empty()
        || authority.contains(['@', '%'])
        || !parsed.username().is_empty()
        || parsed.password().is_some()
        || value.contains('\\')
        || value.len() > 8192
        || value.chars().any(char::is_control)
        || host == "appassets.androidplatform.net"
        || matches!(host.split('.').next(), Some("metadata" | "instance-data"))
        || (!private
            && (host == "localhost" || host.ends_with(".local") || host.ends_with(".localhost")))
    {
        return Err(Error::Invalid);
    }
    if let Ok(ip) = host.trim_matches(['[', ']']).parse::<std::net::IpAddr>() {
        if !crate::network::dns::browser_address(ip, private) {
            return Err(Error::Denied);
        }
    }
    Ok(parsed)
}

pub(super) fn site(
    desk: &Desk,
    assistant: &str,
    args: &Value,
    download: bool,
) -> Result<SiteGrant> {
    let private = args["privateNetwork"] == true;
    let uri = address(text(args, "url", 8192, false)?, private)?;
    let origin = uri.origin().ascii_serialization();
    let site = Site {
        assistant: assistant.to_owned(),
        origin,
    };
    let login = desk.login.as_ref().ok_or(Error::Storage)?;
    let rememberable =
        login.enabled && !private && !download && uri.scheme() == "https" && uri.domain().is_some();
    let remembered = rememberable && login.grants.contains(&site);
    let mode = if download {
        if private {
            return Err(Error::Denied);
        }
        BrowserMode::Public
    } else {
        match args["mode"].as_str() {
            Some(chosen) => BrowserMode::parse(chosen)?,
            None if remembered || private => BrowserMode::Interactive,
            None => BrowserMode::Public,
        }
    };
    let native = mode.native();
    if !native && (!matches!(mode, BrowserMode::Static | BrowserMode::Public) || private) {
        return Err(Error::Invalid);
    }
    let shared = login.enabled && mode == BrowserMode::Interactive;
    if shared
        && login.clearing.as_ref().is_some_and(|wipe| {
            uri.domain()
                .is_some_and(|host| super::sites::covers(host.trim_end_matches('.'), &wipe.site))
        })
    {
        return Err(Error::Busy);
    }
    Ok(SiteGrant {
        site,
        mode,
        shared,
        rememberable: rememberable && shared,
        consent: native && !(shared && remembered),
        profile: shared.then(|| login.profile.clone()),
    })
}

pub(super) fn prepare(desk: &mut Desk, review: &Review) -> Result<BrowserWork> {
    let name = review.call.name.as_str();
    let args = &review.call.arguments;
    let assistant = &review.target.assistant;
    let download = name == "browser_files" && args["action"] == "download";
    let stamp = desk.stamp(args["page"].as_str())?;
    if review.browser_stamp != Some(stamp) {
        return Err(Error::Stale);
    }
    let create = args.get("page").is_none();
    if args.get("script").is_some() || !args.is_object() {
        return Err(Error::Invalid);
    }
    let mut work = BrowserWork {
        tool: name.to_owned(),
        operation: review.operation.clone(),
        run: review.run,
        assistant: assistant.clone(),
        create,
        download,
        revision: stamp.1,
        page: String::new(),
        mode: BrowserMode::Offline,
        native_session: false,
        site: None,
        shared: false,
        rememberable: false,
        consent: false,
        profile: None,
        url: args["url"].as_str().map(str::to_owned),
        private_network: args["privateNetwork"] == true,
        images: args["images"] != false,
        desktop: args["desktop"] == true,
        dark: args["dark"] == true,
        pdf: args["format"] == "pdf",
        native: None,
        wait_ms: None,
        budget: None,
        script: None,
        ready_script: None,
        asset: None,
        document: None,
        base: None,
        width: None,
        height: None,
        finished: None,
    };
    if create {
        if !download && !matches!(name, "browser_open" | "browser_read" | "browser_capture") {
            return Err(Error::Invalid);
        }
        if !download
            && desk.pages.len()
                + desk
                    .pending
                    .iter()
                    .filter(|p| p.work.create && !p.work.download)
                    .count()
                >= dalapp_kernel::resources::MAX_BROWSER_PAGES
        {
            return Err(Error::Budget);
        }
        match (args.get("url"), args.get("source")) {
            (Some(_), None) => {
                let grant = site(desk, assistant, args, download)?;
                work.mode = grant.mode;
                work.site = Some(grant.site);
                work.shared = grant.shared;
                work.rememberable = grant.rememberable;
                work.consent = grant.consent;
                work.profile = grant.profile;
            }
            (None, Some(_))
                if !download && args.get("mode").is_none() && args["privateNetwork"] != true =>
            {
                let (html, asset) = document(args)?;
                work.mode = BrowserMode::Offline;
                work.document = Some(html);
                work.asset = asset;
                work.base = Some(LOCAL.to_owned());
            }
            _ => return Err(Error::Invalid),
        }
        desk.serial += 1;
        work.page = desk.serial.to_string();
        work.width = Some(number(args, "width", 1080, 240, 4096)?);
        work.height = Some(number(args, "height", 1600, 240, 4096)?);
        if args.get("waitFor").is_some() {
            let selector = text(args, "waitFor", 512, false)?;
            work.ready_script = Some(script("act", &json!({"action":"wait","selector":selector})));
        }
    } else {
        if download
            || name == "browser_open"
            || args.get("url").is_some()
            || args.get("source").is_some()
        {
            return Err(Error::Invalid);
        }
        let id = text(args, "page", 32, false)?;
        let page = desk.pages.get(id).ok_or(Error::Stale)?;
        if page.assistant != *assistant || page.run != review.run {
            return Err(Error::Denied);
        }
        work.page = id.to_owned();
        work.mode = page.mode;
        if (name == "browser_files" || args["action"] == "handoff") && !page.mode.native() {
            return Err(Error::Denied);
        }
    }
    if !download {
        plan(name, args, &mut work)?;
    }
    work.native_session = work.mode.native();
    Ok(work)
}
