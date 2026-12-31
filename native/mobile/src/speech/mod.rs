//! Device-local input and playback settings. Only the encrypted device vault holds secrets.
mod protocol;
mod upgrade37;
mod voice;
pub(crate) use upgrade37::restore as restore37;
pub(super) use voice::Voice;

use super::{
    Bridge, Code,
    assembly::{load_bytes, stage, transport},
    length, output, slot,
};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject},
    sys::jbyteArray,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

const KEY: &str = "!speech";
const BUDGET: usize = 256 << 10;

#[derive(Serialize, Deserialize, Default, Clone)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Profile {
    base_url: String,
    api_key: String,
    model: String,
    voice_id: String,
    language: String,
    has_key: bool,
}

impl Profile {
    fn resolve(&mut self, prior: Option<&Self>) -> Bridge<()> {
        for field in [
            &mut self.model,
            &mut self.api_key,
            &mut self.base_url,
            &mut self.voice_id,
            &mut self.language,
        ] {
            *field = field.trim().to_owned();
            if field.len() > 4096 || field.chars().any(char::is_control) {
                return Err(Code::Invalid);
            }
        }
        if self.api_key.is_empty() && self.has_key {
            let saved = prior
                .filter(|old| old.base_url == self.base_url && !old.api_key.is_empty())
                .ok_or(Code::Denied)?;
            self.api_key = saved.api_key.clone();
        }
        self.has_key = false;
        if !self.api_key.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(Code::Invalid);
        }
        Ok(())
    }
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct Settings {
    revision: u64,
    input: String,
    output: String,
    inputs: BTreeMap<String, Profile>,
    voices: BTreeMap<String, Profile>,
    fish_favorites: BTreeMap<String, String>,
    auto_speak: bool,
    rate: f32,
}
impl Default for Settings {
    fn default() -> Self {
        Self {
            revision: 0,
            input: "SYSTEM".into(),
            output: "SYSTEM".into(),
            inputs: Default::default(),
            voices: Default::default(),
            fish_favorites: Default::default(),
            auto_speak: false,
            rate: 1.0,
        }
    }
}
impl Settings {
    fn resolve(&mut self, old: &Self) -> Bridge<()> {
        if !(0.6..=2.0).contains(&self.rate)
            || self.fish_favorites.iter().any(|(id, name)| {
                id.trim().is_empty()
                    || id.len() > 256
                    || name.trim().is_empty()
                    || name.len() > 512
                    || id.chars().any(char::is_control)
            })
        {
            return Err(Code::Invalid);
        }
        for (inputs, profiles, prior, selected) in [
            (true, &mut self.inputs, &old.inputs, &self.input),
            (false, &mut self.voices, &old.voices, &self.output),
        ] {
            for (kind, profile) in profiles.iter_mut() {
                profile.resolve(prior.get(kind))?;
                protocol::endpoint(profile, kind, inputs)?;
            }
            if selected != "SYSTEM"
                && (inputs || selected != "DISABLED")
                && profiles.get(selected).is_none_or(|p| p.api_key.is_empty())
            {
                return Err(Code::Invalid);
            }
        }
        Ok(())
    }
    fn view(mut self) -> Bridge<Vec<u8>> {
        for p in self.inputs.values_mut().chain(self.voices.values_mut()) {
            p.has_key = !p.api_key.is_empty();
            p.api_key.clear();
        }
        serde_json::to_vec(&self).map_err(|_| Code::Storage)
    }
}

/// Never restored from disk. In-flight operations are registered before
/// scheduling IO so a stop cannot race ahead of their first byte.
pub(super) struct Audio {
    jobs: BTreeMap<String, Arc<AtomicBool>>,
    clips: VecDeque<([u8; 32], Vec<u8>)>,
}
impl Audio {
    pub(super) const fn new() -> Self {
        Self {
            jobs: BTreeMap::new(),
            clips: VecDeque::new(),
        }
    }
    pub(super) fn reset(&mut self) {
        for task in self.jobs.values() {
            task.store(true, Ordering::Release)
        }
        self.jobs.clear();
        self.clips.clear();
    }
    fn keep(&mut self, key: [u8; 32], bytes: Vec<u8>) {
        let mut size = self.clips.iter().map(|(_, b)| b.len()).sum::<usize>() + bytes.len();
        while size > 16 << 20 || self.clips.len() >= 128 {
            let Some((_, old)) = self.clips.pop_front() else {
                return;
            };
            size -= old.len();
        }
        self.clips.push_back((key, bytes));
    }
}

fn delivery(resident: &dalapp_resident::Resident, req: &Value) -> Bridge<Option<String>> {
    let Some(source) = req.get("delivery") else {
        return Ok(None);
    };
    let assistant = req["assistant"].as_str().ok_or(Code::Invalid)?;
    let run = source["run"].as_i64().ok_or(Code::Invalid)?;
    let audience = serde_json::from_value(source["audience"].clone()).map_err(|_| Code::Invalid)?;
    resident
        .written_reply(assistant, run, audience)
        .map(Some)
        .map_err(|e| match e {
            // This is a withdrawn local reply, not a rejected service credential.
            dalapp_kernel::Error::Denied | dalapp_kernel::Error::Missing => Code::Stale,
            e => Code::from(e),
        })
}

pub(super) fn request(
    env: &mut JNIEnv,
    handle: i64,
    request: &JByteArray,
    data: &JByteArray,
    vault: &JObject,
    channel: &JObject,
) -> Bridge<jbyteArray> {
    if !(1..=BUDGET).contains(&length(env, request)?) {
        return Err(Code::Budget);
    }
    let raw = env.convert_byte_array(request).map_err(|_| Code::Invalid)?;
    let mut req: Value = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let job = req
        .as_object_mut()
        .and_then(|m| m.remove("request"))
        .ok_or(Code::Invalid)?;
    let id = job
        .as_str()
        .filter(|s| !s.is_empty() && s.len() <= 80)
        .ok_or(Code::Invalid)?;
    let action = req["action"].as_str().ok_or(Code::Invalid)?;
    if action == "segments" {
        let written = delivery(slot()?.resident(handle)?, &req)?;
        if data.is_null() || length(env, data)? > dalapp_kernel::resources::MAX_FILE_BYTES {
            return Err(Code::Budget);
        }
        let bytes = env.convert_byte_array(data).map_err(|_| Code::Invalid)?;
        let body = std::str::from_utf8(&bytes).map_err(|_| Code::Invalid)?;
        // Only one source: ordered text parts, or the separate final answer.
        // A voice transcript is never a source for synthesis.
        let text = written
            .as_deref()
            .filter(|s| !s.trim().is_empty())
            .unwrap_or(body);
        let limit = req
            .get("systemLimit")
            .map(|v| {
                v.as_u64()
                    .and_then(|n| usize::try_from(n).ok())
                    .ok_or(Code::Invalid)
            })
            .transpose()?;
        let parts = voice::segments(text, limit)?;
        return output(env, &serde_json::to_vec(&parts).map_err(|_| Code::Invalid)?);
    }
    let cache_key = (action == "speak").then(|| <[u8; 32]>::from(Sha256::digest(req.to_string())));
    let (old, http, cancel) = {
        let mut slot = slot()?;
        slot.resident(handle)?;
        match action {
            "begin" => {
                if slot.audio.jobs.contains_key(id) || slot.audio.jobs.len() >= 16 {
                    return Err(Code::Busy);
                }
                slot.audio
                    .jobs
                    .insert(id.to_owned(), Arc::new(AtomicBool::new(false)));
                return output(env, b"");
            }
            "stop" => {
                if let Some(cancel) = slot.audio.jobs.remove(id) {
                    cancel.store(true, Ordering::Release)
                }
                return output(env, b"");
            }
            "clear_cache" => {
                slot.audio.reset();
                return output(env, b"");
            }
            _ => {}
        }
        let prior = load_bytes(env, vault, KEY).map_err(Code::from)?;
        let mut old: Settings = match prior {
            None => Settings::default(),
            Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Code::Storage)?,
        };
        if action == "playback" || action == "speak" && req.get("preview").is_none() {
            if action == "playback"
                && req["auto"] == true
                && (!old.auto_speak || old.output == "DISABLED")
            {
                return output(env, b"null");
            }
            let (revision, voice) = match req.get("assistant") {
                Some(id) => slot
                    .resident(handle)?
                    .contact_voice(id.as_str().ok_or(Code::Invalid)?)?,
                None => (0, None),
            };
            if action == "playback" {
                old.select_voice(voice.as_ref())?;
                let view = serde_json::json!({"revision":old.revision,"speaker":revision,
                    "output":old.output,"rate":old.rate});
                return output(env, view.to_string().as_bytes());
            }
            if req["speaker"] != revision || req.get("provider").is_some() {
                return Err(Code::Stale);
            }
            delivery(slot.resident(handle)?, &req)?;
            old.select_voice(voice.as_ref())?;
        }
        if action == "load" {
            return output(env, &old.view()?);
        }
        if req["revision"].as_u64() != Some(old.revision) {
            return Err(Code::Stale);
        }
        if matches!(action, "save" | "clear" | "favorites") {
            let mut next: Settings = match action {
                "save" => {
                    serde_json::from_value(req["value"].clone()).map_err(|_| Code::Invalid)?
                }
                "clear" => Settings::default(),
                _ => Settings {
                    fish_favorites: serde_json::from_value(req["value"].clone())
                        .map_err(|_| Code::Invalid)?,
                    ..old.clone()
                },
            };
            next.resolve(&old)?;
            next.revision = old.revision.checked_add(1).ok_or(Code::Budget)?;
            let bytes = serde_json::to_vec(&next).map_err(|_| Code::Invalid)?;
            if bytes.len() > BUDGET {
                return Err(Code::Budget);
            }
            stage(env, vault, KEY, &bytes).map_err(Code::from)?;
            slot.audio.reset();
            return output(env, &next.view()?);
        }
        let cancel = slot.audio.jobs.get(id).ok_or(Code::Stale)?.clone();
        if let Some(key) = cache_key
            && let Some((_, clip)) = slot.audio.clips.iter().find(|(digest, _)| *digest == key)
        {
            return output(env, clip);
        }
        (old, transport(env, channel, slot.network.clone())?, cancel)
    };
    let audio = if action == "transcribe" {
        if data.is_null() || !(45..=8 << 20).contains(&length(env, data)?) {
            return Err(Code::Invalid);
        }
        env.convert_byte_array(data).map_err(|_| Code::Invalid)?
    } else {
        Vec::new()
    };
    let result = protocol::run(http.as_ref(), &cancel, &old, action, &req, &audio)?;
    let mut slot = slot()?;
    let resident = slot.resident(handle)?;
    if cancel.load(Ordering::Acquire) {
        return Err(Code::Stale);
    }
    if action == "speak" && req.get("preview").is_none() {
        delivery(resident, &req)?;
    }
    if action == "speak"
        && req.get("preview").is_none()
        && let Some(author) = req.get("assistant")
        && req["speaker"]
            != resident
                .contact_voice(author.as_str().ok_or(Code::Invalid)?)?
                .0
    {
        return Err(Code::Stale);
    }
    let bytes = output(env, &result)?;
    if let Some(key) = cache_key {
        slot.audio.keep(key, result)
    }
    Ok(bytes)
}
