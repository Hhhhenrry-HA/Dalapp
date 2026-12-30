use super::{Desk, Site};
use dalapp_kernel::{Error, Result, resources::Review};
use serde_json::{Value, json};
use url::Url;

const DOM: &str = include_str!("dom.js");
const LOCAL: &str = "https://appassets.androidplatform.net/";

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

fn plan(tool: &str, args: &Value, payload: &mut Value) -> Result<()> {
    let mut fields = scope(args)?;
    let op = match tool {
        "browser_read" => {
            let kind = args["kind"].as_str().unwrap_or("text");
            if kind == "diagnostics" {
                payload["native"] = json!("diagnostics");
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
                    payload["native"] = json!(action);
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
                "wait" => payload["waitMs"] = json!(number(args, "timeoutMs", 4000, 0, 15_000)?),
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
            payload["budget"] = json!({"file":dalapp_kernel::resources::MAX_FILE_BYTES,
                "total":dalapp_kernel::resources::MAX_INPUT_BYTES, "pixels":12_000_000u64});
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
            payload["native"] = json!("upload");
            return Ok(());
        }
        "browser_open" | "browser_close" => return Ok(()),
        _ => return Err(Error::Invalid),
    };
    payload["script"] = json!(script(op, &fields));
    Ok(())
}

fn document(args: &Value, payload: &mut Value) -> Result<()> {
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
            payload["asset"] = json!(url);
            let literal = json!(source)
                .to_string()
                .replace('<', "\\u003c")
                .replace('>', "\\u003e")
                .replace('&', "\\u0026")
                .replace('\u{2028}', "\\u2028")
                .replace('\u{2029}', "\\u2029");
            include_str!("chart.html")
                .replace("{script}", &url)
                .replace("{kind}", kind)
                .replace("{render}", render)
                .replace("{source}", &literal)
        }
        _ => return Err(Error::Invalid),
    };
    payload["document"] = json!(html);
    payload["base"] = json!(LOCAL);
    payload["mode"] = json!("offline");
    Ok(())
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
    payload: &mut Value,
    download: bool,
) -> Result<()> {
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
        "public"
    } else {
        args["mode"].as_str().unwrap_or(if remembered || private {
            "interactive"
        } else {
            "public"
        })
    };
    let native = matches!(mode, "interactive" | "incognito");
    if !native && (!matches!(mode, "static" | "public") || private) {
        return Err(Error::Invalid);
    }
    let shared = login.enabled && mode == "interactive";
    if shared
        && login.clearing.as_ref().is_some_and(|wipe| {
            uri.domain()
                .is_some_and(|host| super::sites::covers(host.trim_end_matches('.'), &wipe.site))
        })
    {
        return Err(Error::Busy);
    }
    payload["site"] = json!(site);
    payload["mode"] = json!(mode);
    payload["shared"] = json!(shared);
    payload["rememberable"] = json!(rememberable && shared);
    payload["consent"] = json!(native && !(shared && remembered));
    if shared {
        payload["profile"] = json!(login.profile);
    }
    Ok(())
}

pub(super) fn prepare(desk: &mut Desk, review: &Review) -> Result<Value> {
    let name = review.call.name.as_str();
    let args = &review.call.arguments;
    let assistant = &review.target.assistant;
    let download = name == "browser_files" && args["action"] == "download";
    let stamp = desk.stamp(args["page"].as_str())?;
    if review.browser_stamp != Some(stamp) {
        return Err(Error::Stale);
    }
    let create = args.get("page").is_none();
    let mut payload = json!({"tool":name, "operation":review.operation,"run":review.run,
        "assistant":assistant, "args":args,"create":create,"download":download,"revision":stamp.1});
    if args.get("script").is_some() || !args.is_object() {
        return Err(Error::Invalid);
    }
    if create {
        if !download && !matches!(name, "browser_open" | "browser_read" | "browser_capture") {
            return Err(Error::Invalid);
        }
        if !download
            && desk.pages.len()
                + desk
                    .pending
                    .iter()
                    .filter(|p| p.payload["create"] == true && p.payload["download"] != true)
                    .count()
                >= dalapp_kernel::resources::MAX_BROWSER_PAGES
        {
            return Err(Error::Budget);
        }
        match (args.get("url"), args.get("source")) {
            (Some(_), None) => site(desk, assistant, args, &mut payload, download)?,
            (None, Some(_))
                if !download && args.get("mode").is_none() && args["privateNetwork"] != true =>
            {
                document(args, &mut payload)?;
                payload["args"]
                    .as_object_mut()
                    .ok_or(Error::Invalid)?
                    .remove("source");
            }
            _ => return Err(Error::Invalid),
        }
        desk.serial += 1;
        payload["page"] = json!(desk.serial.to_string());
        payload["width"] = json!(number(args, "width", 1080, 240, 4096)?);
        payload["height"] = json!(number(args, "height", 1600, 240, 4096)?);
        if args.get("waitFor").is_some() {
            let selector = text(args, "waitFor", 512, false)?;
            payload["readyScript"] =
                json!(script("act", &json!({"action":"wait","selector":selector})));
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
        payload["page"] = json!(id);
        payload["mode"] = json!(page.mode);
        if (name == "browser_files" || args["action"] == "handoff")
            && !matches!(page.mode.as_str(), "interactive" | "incognito")
        {
            return Err(Error::Denied);
        }
    }
    if !download {
        plan(name, args, &mut payload)?;
    }
    Ok(payload)
}
