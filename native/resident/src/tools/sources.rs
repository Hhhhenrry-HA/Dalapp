//! Offline paste chooser. No network or process launch while editing.
use super::{check_http_url, check_mcp};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};

fn safe_text(text: &str) -> bool {
    !text
        .chars()
        .any(|c| c.is_control() || matches!(c,'\u{202a}'..='\u{202e}'|'\u{2066}'..='\u{2069}'))
}

fn package_part(part: &str) -> bool {
    let alnum = |b: u8| b.is_ascii_lowercase() || b.is_ascii_digit();
    part.bytes().next().is_some_and(alnum) && part.bytes().all(|b| alnum(b) || b"._-".contains(&b))
}

fn coordinate(input: &str) -> Option<(&str, &str)> {
    let (package, revision) = input
        .rsplit_once('@')
        .filter(|(n, _)| !n.is_empty())
        .unwrap_or((input, "latest"));
    if package.len() > 214 || matches!(package, "node_modules" | "favicon.ico") {
        return None;
    }
    let valid = if let Some(pair) = package.strip_prefix('@') {
        pair.split_once('/')
            .is_some_and(|(scope, name)| package_part(scope) && package_part(name))
    } else {
        package_part(package)
    };
    if !valid {
        return None;
    }
    if revision != "latest" {
        if revision.len() > 80 {
            return None;
        }
        let mut parts = revision.splitn(2, '-');
        let digits = parts.next()?.split('.').collect::<Vec<_>>();
        if digits.len() != 3
            || digits
                .iter()
                .any(|s| s.is_empty() || !s.bytes().all(|b| b.is_ascii_digit()))
            || parts.next().is_some_and(|suffix| {
                suffix.is_empty()
                    || !suffix
                        .bytes()
                        .all(|b| b.is_ascii_alphanumeric() || b".-".contains(&b))
            })
        {
            return None;
        }
    }
    Some((package, revision))
}

fn issue(name: &str, reason: &str) -> Value {
    json!({"name":name,"issue":reason})
}

fn npm(name: &str, words: &[&str]) -> Value {
    let words = match words {
        ["-y" | "--yes", rest @ ..] => rest,
        _ => words,
    };
    let Some((package, version)) = words.first().and_then(|s| coordinate(s)) else {
        return issue(name, "stdio");
    };
    let args = &words[1..];
    if args.len() > 64
        || args.iter().map(|s| s.encode_utf16().count()).sum::<usize>() > 8192
        || args
            .iter()
            .any(|s| !safe_text(s) || s.contains("${") || s.contains("{{"))
    {
        return issue(name, "environment");
    }
    json!({"name":name,"package":package,"version":version,"arguments":args})
}

fn entry(name: &str, entry: &Value) -> Result<Value> {
    let obj = entry.as_object().ok_or(Error::Invalid)?;
    let kind = match obj.get("type") {
        Some(v) => v.as_str().ok_or(Error::Invalid)?.to_ascii_lowercase(),
        None => String::new(),
    };
    let urls = ["url", "serverUrl", "httpUrl"]
        .into_iter()
        .filter_map(|k| obj.get(k))
        .collect::<Vec<_>>();
    if kind == "stdio"
        || obj
            .keys()
            .any(|k| matches!(k.as_str(), "command" | "args" | "env" | "cwd" | "envFile"))
    {
        if !urls.is_empty() || obj.contains_key("headers") || !matches!(kind.as_str(), "" | "stdio")
        {
            return Ok(issue(name, "mixed"));
        }
        if obj
            .keys()
            .any(|k| !matches!(k.as_str(), "name" | "type" | "command" | "args" | "env"))
            || obj
                .get("env")
                .is_some_and(|v| !v.as_object().is_some_and(|o| o.is_empty()))
        {
            return Ok(issue(name, "environment"));
        }
        if entry["command"].as_str().ok_or(Error::Invalid)? != "npx" || !entry["args"].is_array() {
            return Ok(issue(name, "stdio"));
        }
        let args = entry["args"]
            .as_array()
            .ok_or(Error::Invalid)?
            .iter()
            .map(|v| v.as_str().ok_or(Error::Invalid))
            .collect::<Result<Vec<_>>>()?;
        return Ok(npm(name, &args));
    }
    if kind == "sse" {
        return Ok(issue(name, "sse"));
    }
    if urls.len() != 1
        || !matches!(
            kind.as_str(),
            "" | "http" | "streamable-http" | "streamablehttp" | "streamable_http" | "remote"
        )
        || obj.keys().any(|k| {
            !matches!(
                k.as_str(),
                "url"
                    | "serverUrl"
                    | "httpUrl"
                    | "type"
                    | "name"
                    | "headers"
                    | "disabled"
                    | "enabled"
                    | "timeout"
                    | "description"
            )
        })
    {
        return Err(Error::Invalid);
    }
    let url = urls[0].as_str().ok_or(Error::Invalid)?.trim();
    check_http_url(url)?;
    if super::mcp_website(url)? {
        return Ok(issue(name, "website"));
    }
    check_mcp(url, &Default::default(), None)?;
    let Ok(headers) = obj
        .get("headers")
        .cloned()
        .map(serde_json::from_value)
        .transpose()
    else {
        return Ok(issue(name, "headers"));
    };
    let headers = headers.unwrap_or_default();
    if check_mcp(url, &headers, None).is_err() {
        return Ok(issue(name, "headers"));
    }
    Ok(json!({"name":name,"url":url,"headers":headers}))
}

pub fn mcp_sources(input: &str) -> Result<Vec<Value>> {
    let raw = input.trim();
    if raw.is_empty() || raw.len() > 65536 {
        return Err(Error::Invalid);
    }
    if !raw.starts_with('{') {
        let lower = raw.to_ascii_lowercase();
        if lower.starts_with("github.com/")
            || lower.starts_with("git@github.com:")
            || lower.ends_with(".git")
        {
            return Ok(vec![issue("", "website")]);
        }
        if raw.contains("://") && !raw.contains(' ') {
            return Ok(vec![entry("", &json!({"url":raw}))?]);
        }
        let words = raw.split_whitespace().collect::<Vec<_>>();
        if words.first() == Some(&"npx")
            && safe_text(raw)
            && words.iter().all(|s| {
                s.bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"_@/.:=-".contains(&b))
            })
        {
            return Ok(vec![npm("", &words[1..])]);
        }
        if words.len() > 1
            || matches!(
                raw,
                "sh" | "bash"
                    | "node"
                    | "npm"
                    | "python"
                    | "python3"
                    | "uv"
                    | "uvx"
                    | "npx"
                    | "docker"
                    | "pnpm"
                    | "bunx"
            )
        {
            return Ok(vec![issue("", "command")]);
        }
        coordinate(raw).ok_or(Error::Invalid)?;
        return Ok(vec![npm("", &words)]);
    }
    let config: Value = serde_json::from_str(raw).map_err(|_| Error::Invalid)?;
    let Some(entries) = config.get("mcpServers").or_else(|| config.get("servers")) else {
        let name = config["name"].as_str().unwrap_or("");
        if !safe_text(name) || name.encode_utf16().count() > 128 {
            return Err(Error::Invalid);
        }
        return Ok(vec![entry(name, &config)?]);
    };
    if config.get("servers").is_some() && config.get("mcpServers").is_some()
        || [
            "url",
            "serverUrl",
            "httpUrl",
            "headers",
            "command",
            "args",
            "env",
            "cwd",
            "envFile",
        ]
        .iter()
        .any(|k| config.get(*k).is_some())
    {
        return Err(Error::Invalid);
    }
    let entries = entries
        .as_object()
        .filter(|m| (1..=32).contains(&m.len()))
        .ok_or(Error::Invalid)?;
    Ok(entries
        .iter()
        .map(|(name, item)| {
            if name.trim().is_empty() || name.encode_utf16().count() > 128 || !safe_text(name) {
                return issue("", "invalid");
            }
            entry(name, item).unwrap_or_else(|_| issue(name, "invalid"))
        })
        .collect())
}
