use super::{Bridge, Code, Profile, Settings};
use dalapp_resident::{Dispatch, Http, HttpRequest};
use serde_json::{Value, json};
use std::{
    collections::HashSet,
    io::Read,
    sync::{Arc, atomic::AtomicBool},
};
use url::Url;

pub(super) const FISH_MODELS: &[&str] = &[
    "s3-pro-free",
    "s3-pro",
    "drama-3",
    "s2.1-pro",
    "s2.1-pro-free",
    "s2-pro",
    "s1",
];
const FISH: &str = "api.fish.audio";
fn official(url: &Url) -> bool {
    url.host_str()
        .is_some_and(|v| v.trim_end_matches('.') == FISH)
}

pub(super) fn endpoint(profile: &Profile, kind: &str, input: bool) -> Bridge<Url> {
    let (base, suffix) = match (input, kind) {
        (true, "DEEPSEEK") => ("https://api.deepseek.com", "/tools/asr"),
        (true, "OPENAI") => ("https://api.openai.com", "/audio/transcriptions"),
        (false, "OPENAI") => ("https://api.openai.com", "/audio/speech"),
        (false, "FISH_AUDIO") => ("https://api.fish.audio", "/tts"),
        _ => return Err(Code::Invalid),
    };
    let address = if profile.base_url.is_empty() {
        base
    } else {
        &profile.base_url
    };
    let mut url = Url::parse(address).map_err(|_| Code::Invalid)?;
    if url.host_str().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !(url.scheme() == "https"
            || url.scheme() == "http"
                && matches!(url.host_str(), Some("127.0.0.1" | "localhost" | "[::1]")))
    {
        return Err(Code::Invalid);
    }
    if kind == "FISH_AUDIO"
        && !profile.model.is_empty()
        && (!profile.model.bytes().all(|v| v.is_ascii_graphic())
            || official(&url) && !FISH_MODELS.contains(&profile.model.as_str()))
    {
        return Err(Code::Invalid);
    }
    let path = url.path().trim_end_matches('/');
    if !path.ends_with(suffix) {
        let prefix = if path.is_empty() {
            "/v1".to_owned()
        } else if kind == "FISH_AUDIO" && !path.ends_with("/v1") {
            format!("{path}/v1")
        } else {
            path.to_owned()
        };
        url.set_path(&format!("{prefix}{suffix}"));
    }
    Ok(url)
}

fn directory(url: &mut Url, req: &Value) -> Bridge<()> {
    let page = req["page"]
        .as_u64()
        .filter(|p| *p > 0)
        .ok_or(Code::Invalid)?;
    let base = url
        .path()
        .trim_end_matches('/')
        .trim_end_matches("/tts")
        .trim_end_matches("/v1")
        .trim_end_matches("/model");
    url.set_path(&format!("{base}/model"));
    let mut query = url.query_pairs_mut();
    query
        .append_pair("page_size", "50")
        .append_pair("page_number", &page.to_string());
    let filter = &req["query"];
    let sort = match filter["sort"].as_str() {
        Some("POPULAR") => "task_count",
        Some("SCORE") => "score",
        Some("NEWEST") => "created_at",
        _ => return Err(Code::Invalid),
    };
    query.append_pair("sort_by", sort);
    if let Some(keyword) = filter["keyword"]
        .as_str()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        query.append_pair("title", keyword);
    }
    let language = match filter["language"].as_str() {
        Some("CHINESE") => "zh",
        Some("ENGLISH") => "en",
        Some("JAPANESE") => "ja",
        Some("ANY") => "",
        _ => return Err(Code::Invalid),
    };
    if !language.is_empty() {
        query.append_pair("language", language);
    }
    match filter["type"].as_str() {
        Some("FEMALE") => {
            query.append_pair("tag", "female");
        }
        Some("MALE") => {
            query.append_pair("tag", "male");
        }
        Some("ALL") => {}
        _ => return Err(Code::Invalid),
    }
    Ok(())
}

fn multipart(audio: &[u8], profile: &Profile, openai: bool) -> Bridge<(String, Vec<u8>)> {
    if !audio.starts_with(b"RIFF") || audio.get(8..12) != Some(b"WAVE") {
        return Err(Code::Invalid);
    }
    let boundary = format!("dalapp-{}", boundary_suffix(audio));
    let mut bytes=format!("--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\nContent-Type: audio/wav\r\n\r\n").into_bytes();
    bytes.extend_from_slice(audio);
    if openai {
        let model = if profile.model.is_empty() {
            "whisper-1"
        } else {
            &profile.model
        };
        for (name, value) in [
            ("model", model),
            ("response_format", "json"),
            ("language", &profile.language),
        ] {
            if !value.is_empty() {
                bytes.extend_from_slice(format!("\r\n--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"\r\n\r\n{value}").as_bytes());
            }
        }
    }
    bytes.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    Ok((format!("multipart/form-data; boundary={boundary}"), bytes))
}
fn boundary_suffix(bytes: &[u8]) -> String {
    use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
    use sha2::{Digest, Sha256};
    URL_SAFE_NO_PAD.encode(&Sha256::digest(bytes)[..24])
}

pub(super) fn run(
    http: &dyn Http,
    cancel: &Arc<AtomicBool>,
    settings: &Settings,
    action: &str,
    req: &Value,
    audio: &[u8],
) -> Bridge<Vec<u8>> {
    let input = action == "transcribe";
    let search = action == "voices";
    let (kind, profiles) = if input {
        (&settings.input, &settings.inputs)
    } else {
        (&settings.output, &settings.voices)
    };
    let kind = if search {
        "FISH_AUDIO"
    } else if !input {
        req["provider"].as_str().unwrap_or(kind)
    } else {
        kind
    };
    let profile = if !input && let Some(draft) = req.get("preview") {
        let mut p: Profile = serde_json::from_value(draft.clone()).map_err(|_| Code::Invalid)?;
        p.resolve(profiles.get(kind))?;
        p
    } else {
        profiles.get(kind).ok_or(Code::Invalid)?.clone()
    };
    let mut url = endpoint(&profile, kind, input)?;
    let mut headers = Vec::new();
    if !search || (!official(&url) && !profile.api_key.is_empty()) {
        if profile.api_key.is_empty() {
            return Err(Code::Denied);
        }
        headers.push(("Authorization", format!("Bearer {}", profile.api_key)));
    }
    let body = match action {
        "voices" => {
            directory(&mut url, req)?;
            Vec::new()
        }
        "transcribe" => {
            let (content, body) = multipart(audio, &profile, kind == "OPENAI")?;
            headers.push(("Content-Type", content));
            body
        }
        "speak" => super::voice::payload(&profile, kind, req, &mut headers)?,
        _ => return Err(Code::Invalid),
    };
    let request = HttpRequest {
        url: url.as_str(),
        headers: &headers,
        body: &body,
        proxy: None,
        cancel,
    };
    let (status, reader) = (if search {
        http.get(&request)
    } else {
        http.post(&request)
    })
    .map_err(|fail| match fail {
        Dispatch::NotSent => Code::Unavailable,
        Dispatch::Unknown => Code::Unconfirmed,
    })?;
    if !(200..300).contains(&status) {
        return Err(if matches!(status, 401 | 403) {
            Code::Denied
        } else {
            Code::Content
        });
    }
    let cap = if action == "speak" { 16 << 20 } else { 2 << 20 };
    let mut result = vec![];
    reader
        .take(cap + 1)
        .read_to_end(&mut result)
        .map_err(|_| Code::Unconfirmed)?;
    if result.len() as u64 > cap {
        return Err(Code::Budget);
    }
    if action == "speak" {
        if result.len() <= 10
            || !(result.starts_with(b"ID3") || result[0] == 255 && result[1] & 0xe6 == 0xe2)
        {
            return Err(Code::Content);
        }
        return Ok(result);
    }
    let row: Value = serde_json::from_slice(&result).map_err(|_| Code::Content)?;
    if input {
        let text = row["text"]
            .as_str()
            .map(str::trim)
            .filter(|t| !t.is_empty())
            .ok_or(Code::Content)?;
        return Ok(text.as_bytes().to_vec());
    }
    let mut seen = HashSet::new();
    let rows = row["items"].as_array().ok_or(Code::Content)?;
    let voices: Vec<_> = rows
        .iter()
        .filter_map(|row| {
            let id = row["_id"].as_str()?.trim();
            if id.is_empty() || !seen.insert(id) {
                return None;
            }
            let tags: Vec<_> = row["tags"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .collect();
            Some(
                json!({"id":id,"title":row["title"].as_str().unwrap_or("").trim(),
        "description":row["description"].as_str().unwrap_or(""),"tags":tags}),
            )
        })
        .collect();
    Ok(json!({"voices":voices,"hasMore":rows.len()==50})
        .to_string()
        .into_bytes())
}
