use super::{
    AsrProvider, Bridge, Code, FishLanguage, FishSort, FishVoice, FishVoiceType, SpeechOperation,
    TtsProvider, VoicePage, VoiceProfile, VoiceQuery, VoiceSettings,
};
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

#[derive(Clone, Copy)]
pub(super) enum Provider {
    Input(AsrProvider),
    Output(TtsProvider),
}

pub(super) fn endpoint(profile: &VoiceProfile, kind: Provider) -> Bridge<Url> {
    let fish = matches!(kind, Provider::Output(TtsProvider::FISH_AUDIO));
    let (base, suffix) = match kind {
        Provider::Input(AsrProvider::DEEPSEEK) => ("https://api.deepseek.com", "/tools/asr"),
        Provider::Input(AsrProvider::OPENAI) => ("https://api.openai.com", "/audio/transcriptions"),
        Provider::Output(TtsProvider::OPENAI) => ("https://api.openai.com", "/audio/speech"),
        Provider::Output(TtsProvider::FISH_AUDIO) => ("https://api.fish.audio", "/tts"),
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
    if fish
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
        } else if fish && !path.ends_with("/v1") {
            format!("{path}/v1")
        } else {
            path.to_owned()
        };
        url.set_path(&format!("{prefix}{suffix}"));
    }
    Ok(url)
}

fn directory(url: &mut Url, page: usize, filter: &VoiceQuery) -> Bridge<()> {
    if page == 0 {
        return Err(Code::Invalid);
    }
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
    let sort = match filter.sort {
        FishSort::POPULAR => "task_count",
        FishSort::SCORE => "score",
        FishSort::NEWEST => "created_at",
    };
    query.append_pair("sort_by", sort);
    if !filter.keyword.trim().is_empty() {
        query.append_pair("title", filter.keyword.trim());
    }
    let language = match filter.language {
        FishLanguage::CHINESE => "zh",
        FishLanguage::ENGLISH => "en",
        FishLanguage::JAPANESE => "ja",
        FishLanguage::ANY => "",
    };
    if !language.is_empty() {
        query.append_pair("language", language);
    }
    match filter.category {
        FishVoiceType::FEMALE => {
            query.append_pair("tag", "female");
        }
        FishVoiceType::MALE => {
            query.append_pair("tag", "male");
        }
        FishVoiceType::ALL => {}
    }
    Ok(())
}

fn multipart(audio: &[u8], profile: &VoiceProfile, openai: bool) -> Bridge<(String, Vec<u8>)> {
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
    settings: &VoiceSettings,
    operation: &SpeechOperation,
    audio: &[u8],
) -> Bridge<Vec<u8>> {
    use SpeechOperation::*;
    let input = matches!(operation, Transcribe);
    let search = matches!(operation, Voices { .. });
    let speaking = matches!(operation, Speak { .. } | Preview { .. });
    let (kind, draft) = match operation {
        Transcribe => (Provider::Input(settings.input), None),
        Speak { .. } => (Provider::Output(settings.output), None),
        Voices { preview, .. } => (Provider::Output(TtsProvider::FISH_AUDIO), Some(preview)),
        Preview {
            provider, preview, ..
        } => (Provider::Output(*provider), Some(preview)),
        _ => return Err(Code::Invalid),
    };
    let saved = match kind {
        Provider::Input(key) => settings.inputs.get(&key),
        Provider::Output(key) => settings.voices.get(&key),
    };
    let (profile, mut url) = if let Some(draft) = draft {
        let mut p = draft.clone();
        let url = p.resolve(saved, kind)?;
        (p, url)
    } else {
        let saved = saved.ok_or(Code::Missing)?;
        (saved.clone(), endpoint(saved, kind)?)
    };
    let mut headers = Vec::new();
    if !search || (!official(&url) && !profile.api_key.is_empty()) {
        if profile.api_key.is_empty() {
            return Err(Code::Missing);
        }
        headers.push(("Authorization", format!("Bearer {}", profile.api_key)));
    }
    let body = match operation {
        Voices { page, query, .. } => {
            directory(&mut url, *page, query)?;
            Vec::new()
        }
        Transcribe => {
            let (content, body) = multipart(
                audio,
                &profile,
                matches!(kind, Provider::Input(AsrProvider::OPENAI)),
            )?;
            headers.push(("Content-Type", content));
            body
        }
        Speak { text, .. } | Preview { text, .. } => {
            let Provider::Output(provider) = kind else {
                return Err(Code::Invalid);
            };
            super::voice::payload(&profile, provider, &json!({"text":text}), &mut headers)?
        }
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
        return Err(Code::WebHttp(status));
    }
    let cap = if speaking { 16 << 20 } else { 2 << 20 };
    let mut result = vec![];
    reader
        .take(cap + 1)
        .read_to_end(&mut result)
        .map_err(|_| Code::Unconfirmed)?;
    if result.len() as u64 > cap {
        return Err(Code::Budget);
    }
    if speaking {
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
            let tags = row["tags"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect();
            Some(FishVoice {
                id: id.to_owned(),
                title: row["title"].as_str().unwrap_or("").trim().to_owned(),
                description: row["description"].as_str().unwrap_or("").to_owned(),
                tags,
            })
        })
        .collect();
    let page = VoicePage {
        voices,
        has_more: rows.len() == 50,
    };
    serde_json::to_vec(&page).map_err(|_| Code::Storage)
}
