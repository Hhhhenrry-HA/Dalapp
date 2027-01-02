//! Offline paste chooser. No network or process launch while editing.
use super::{check_http_url, check_mcp};
use dalapp_kernel::{Error, Result};
use serde::Serialize;
use serde_json::Value;
use std::collections::BTreeMap;

/// Why a pasted server cannot be added from the phone.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum SourceIssue {
    Website,
    Stdio,
    Environment,
    Mixed,
    Sse,
    Headers,
    Command,
    Invalid,
}

/// One server recognised in a paste. Header values go back only to the owner
/// who pasted them, to fill the unsaved draft.
#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
#[serde(tag = "source", rename_all = "snake_case")]
pub enum McpSource {
    Issue {
        name: String,
        issue: SourceIssue,
    },
    Package {
        name: String,
        package: String,
        version: String,
        arguments: Vec<String>,
    },
    Remote {
        name: String,
        url: String,
        headers: BTreeMap<String, String>,
    },
}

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

fn issue(name: &str, issue: SourceIssue) -> McpSource {
    McpSource::Issue {
        name: name.to_owned(),
        issue,
    }
}

fn npm(name: &str, words: &[&str]) -> McpSource {
    let words = match words {
        ["-y" | "--yes", rest @ ..] => rest,
        _ => words,
    };
    let Some((package, version)) = words.first().and_then(|s| coordinate(s)) else {
        return issue(name, SourceIssue::Stdio);
    };
    let args = &words[1..];
    if args.len() > 64
        || args.iter().map(|s| s.encode_utf16().count()).sum::<usize>() > 8192
        || args
            .iter()
            .any(|s| !safe_text(s) || s.contains("${") || s.contains("{{"))
    {
        return issue(name, SourceIssue::Environment);
    }
    McpSource::Package {
        name: name.to_owned(),
        package: package.to_owned(),
        version: version.to_owned(),
        arguments: args.iter().map(|s| (*s).to_owned()).collect(),
    }
}

fn entry(name: &str, entry: &Value) -> Result<McpSource> {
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
            return Ok(issue(name, SourceIssue::Mixed));
        }
        if obj
            .keys()
            .any(|k| !matches!(k.as_str(), "name" | "type" | "command" | "args" | "env"))
            || obj
                .get("env")
                .is_some_and(|v| !v.as_object().is_some_and(|o| o.is_empty()))
        {
            return Ok(issue(name, SourceIssue::Environment));
        }
        if entry["command"].as_str().ok_or(Error::Invalid)? != "npx" || !entry["args"].is_array() {
            return Ok(issue(name, SourceIssue::Stdio));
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
        return Ok(issue(name, SourceIssue::Sse));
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
        return Ok(issue(name, SourceIssue::Website));
    }
    check_mcp(url, &Default::default(), None)?;
    let Ok(headers) = obj
        .get("headers")
        .cloned()
        .map(serde_json::from_value)
        .transpose()
    else {
        return Ok(issue(name, SourceIssue::Headers));
    };
    let headers = headers.unwrap_or_default();
    if check_mcp(url, &headers, None).is_err() {
        return Ok(issue(name, SourceIssue::Headers));
    }
    Ok(McpSource::Remote {
        name: name.to_owned(),
        url: url.to_owned(),
        headers,
    })
}

pub fn mcp_sources(input: &str) -> Result<Vec<McpSource>> {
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
            return Ok(vec![issue("", SourceIssue::Website)]);
        }
        if raw.contains("://") && !raw.contains(' ') {
            return Ok(vec![entry("", &serde_json::json!({"url":raw}))?]);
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
            return Ok(vec![issue("", SourceIssue::Command)]);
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
                return issue("", SourceIssue::Invalid);
            }
            entry(name, item).unwrap_or_else(|_| issue(name, SourceIssue::Invalid))
        })
        .collect())
}
