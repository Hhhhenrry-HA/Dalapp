//! Device-local input and playback settings. Only the encrypted device vault holds secrets.
mod protocol;
mod voice;
pub(super) use voice::Voice;

use super::{
    Bridge, Code,
    assembly::{load_bytes, stage, transport},
    length, output, slot,
};
use dalapp_kernel::{chat::TtsProvider, resources::Audience};
use jni::{
    JNIEnv,
    objects::{JByteArray, JObject},
    sys::jbyteArray,
};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, VecDeque},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
};

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord, Deserialize, Serialize)]
enum AsrProvider {
    SYSTEM,
    OPENAI,
    DEEPSEEK,
}

#[derive(Serialize)]
struct SpeechSegments<'a> {
    parts: Vec<&'a str>,
}

// Android supplies the local audio events in the same presentation vocabulary.
#[allow(non_camel_case_types, dead_code)]
#[derive(Serialize)]
enum SpeechError {
    WRONG_VOICE,
    NOT_CONFIGURED,
    INVALID_CREDENTIALS,
    STORAGE,
    NETWORK,
    HTTP,
    INVALID_RESPONSE,
    STALE,
    UNCONFIRMED,
    BUSY,
    LIMIT,
    INVALID_REQUEST,
    BINDING,
    PLAYBACK,
    AUDIO_FOCUS,
    MICROPHONE_UNAVAILABLE,
    PERMISSION_DENIED,
    NO_AUDIO,
}

#[derive(Serialize)]
pub(super) struct SpeechFailure {
    error: SpeechError,
    code: Code,
}

impl From<Code> for SpeechFailure {
    fn from(code: Code) -> Self {
        use SpeechError::*;
        let error = match code {
            Code::Storage | Code::Locked => STORAGE,
            Code::Stale => STALE,
            Code::Conflict => WRONG_VOICE,
            Code::Missing => NOT_CONFIGURED,
            Code::WebHttp(401 | 403) => INVALID_CREDENTIALS,
            Code::WebHttp(_) => HTTP,
            Code::Unavailable
            | Code::WebDns
            | Code::WebTls
            | Code::WebTimeout
            | Code::WebRedirect
            | Code::WebSocks => NETWORK,
            Code::Content | Code::Format => INVALID_RESPONSE,
            Code::Unconfirmed => UNCONFIRMED,
            Code::Busy | Code::Retryable => BUSY,
            Code::Budget => LIMIT,
            Code::Invalid | Code::Denied | Code::Unsupported => INVALID_REQUEST,
        };
        Self { error, code }
    }
}

const KEY: &str = "!speech";
const BUDGET: usize = 256 << 10;

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct SpeechRequest {
    request: String,
    revision: u64,
    operation: SpeechOperation,
}

#[derive(Serialize, Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
enum SpeechOperation {
    Begin,
    Stop,
    ClearCache,
    Load,
    Save {
        value: VoiceSettings,
    },
    Clear,
    Favorites {
        names: BTreeMap<String, String>,
    },
    Transcribe,
    Playback {
        assistant: Option<String>,
        auto: bool,
    },
    Segments {
        system_limit: Option<usize>,
        assistant: Option<String>,
        delivery: Option<SpeechDelivery>,
    },
    Speak {
        text: String,
        assistant: Option<String>,
        delivery: Option<SpeechDelivery>,
        speaker: i64,
    },
    Preview {
        text: String,
        provider: TtsProvider,
        preview: VoiceProfile,
    },
    Voices {
        page: usize,
        query: VoiceQuery,
        preview: VoiceProfile,
    },
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct SpeechDelivery {
    run: i64,
    audience: Audience,
}

/// What one playback needs: the settings revision and the assistant's voice version.
#[derive(Serialize)]
struct SpeechPlayback {
    revision: u64,
    speaker: i64,
    output: TtsProvider,
    rate: f32,
}

/// One voice in the Fish Audio directory.
#[derive(Serialize)]
struct FishVoice {
    id: String,
    title: String,
    description: String,
    tags: Vec<String>,
}

#[derive(Serialize)]
struct VoicePage {
    voices: Vec<FishVoice>,
    has_more: bool,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
enum FishVoiceType {
    ALL,
    FEMALE,
    MALE,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
enum FishLanguage {
    CHINESE,
    ANY,
    JAPANESE,
    ENGLISH,
}

#[derive(Clone, Copy, Serialize, Deserialize)]
enum FishSort {
    POPULAR,
    SCORE,
    NEWEST,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct VoiceQuery {
    keyword: String,
    category: FishVoiceType,
    language: FishLanguage,
    sort: FishSort,
}

#[derive(Serialize, Deserialize, Default, Clone)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct VoiceProfile {
    base_url: String,
    api_key: String,
    model: String,
    voice_id: String,
    language: String,
    has_key: bool,
}

impl VoiceProfile {
    fn resolve(&mut self, prior: Option<&Self>, provider: protocol::Provider) -> Bridge<url::Url> {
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
        let endpoint = protocol::endpoint(self, provider)?;
        if self.api_key.is_empty() && self.has_key {
            let saved = prior
                .filter(|old| !old.api_key.is_empty())
                .ok_or(Code::Denied)?;
            if protocol::endpoint(saved, provider)? != endpoint {
                return Err(Code::Denied);
            }
            self.api_key = saved.api_key.clone();
        }
        self.has_key = false;
        if !self.api_key.bytes().all(|b| b.is_ascii_graphic()) {
            return Err(Code::Invalid);
        }
        Ok(endpoint)
    }
}

#[derive(Serialize, Deserialize, Clone)]
#[serde(default, deny_unknown_fields, rename_all = "camelCase")]
struct VoiceSettings {
    revision: u64,
    input: AsrProvider,
    output: TtsProvider,
    inputs: BTreeMap<AsrProvider, VoiceProfile>,
    voices: BTreeMap<TtsProvider, VoiceProfile>,
    fish_favorites: BTreeMap<String, String>,
    auto_speak: bool,
    rate: f32,
}
impl Default for VoiceSettings {
    fn default() -> Self {
        Self {
            revision: 0,
            input: AsrProvider::SYSTEM,
            output: TtsProvider::SYSTEM,
            inputs: Default::default(),
            voices: Default::default(),
            fish_favorites: Default::default(),
            auto_speak: false,
            rate: 1.0,
        }
    }
}
impl VoiceSettings {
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
        for (kind, profile) in &mut self.inputs {
            profile.resolve(old.inputs.get(kind), protocol::Provider::Input(*kind))?;
        }
        for (kind, profile) in &mut self.voices {
            profile.resolve(old.voices.get(kind), protocol::Provider::Output(*kind))?;
        }
        if (self.input != AsrProvider::SYSTEM
            && self
                .inputs
                .get(&self.input)
                .is_none_or(|p| p.api_key.is_empty()))
            || (self.output.cloud()
                && self
                    .voices
                    .get(&self.output)
                    .is_none_or(|p| p.api_key.is_empty()))
        {
            return Err(Code::Missing);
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

fn delivery(
    resident: &dalapp_resident::Resident,
    assistant: Option<&str>,
    source: Option<&SpeechDelivery>,
) -> Bridge<Option<String>> {
    let Some(source) = source else {
        return Ok(None);
    };
    resident
        .written_reply(assistant.ok_or(Code::Invalid)?, source.run, source.audience)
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
    use SpeechOperation::*;
    let SpeechRequest {
        request,
        revision,
        operation,
    } = serde_json::from_slice(&raw).map_err(|_| Code::Invalid)?;
    let id = request.as_str();
    if id.is_empty() || id.len() > 80 {
        return Err(Code::Invalid);
    }
    if let Segments {
        system_limit,
        assistant,
        delivery: source,
    } = &operation
    {
        let written = delivery(
            slot()?.resident(handle)?,
            assistant.as_deref(),
            source.as_ref(),
        )?;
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
        let parts = voice::segments(text, *system_limit)?;
        return output(
            env,
            &serde_json::to_vec(&SpeechSegments { parts }).map_err(|_| Code::Invalid)?,
        );
    }
    let cache_key = if matches!(operation, Speak { .. } | Preview { .. }) {
        Some(<[u8; 32]>::from(Sha256::digest(
            serde_json::to_vec(&(revision, &operation)).map_err(|_| Code::Invalid)?,
        )))
    } else {
        None
    };
    let (old, http, cancel) = {
        let mut slot = slot()?;
        slot.resident(handle)?;
        match &operation {
            Begin => {
                if slot.audio.jobs.contains_key(id) || slot.audio.jobs.len() >= 16 {
                    return Err(Code::Busy);
                }
                slot.audio
                    .jobs
                    .insert(id.to_owned(), Arc::new(AtomicBool::new(false)));
                return output(env, b"");
            }
            Stop => {
                if let Some(cancel) = slot.audio.jobs.remove(id) {
                    cancel.store(true, Ordering::Release)
                }
                return output(env, b"");
            }
            ClearCache => {
                slot.audio.reset();
                return output(env, b"");
            }
            _ => {}
        }
        let prior = load_bytes(env, vault, KEY).map_err(Code::from)?;
        let mut old: VoiceSettings = match prior {
            None => VoiceSettings::default(),
            Some(bytes) => serde_json::from_slice(&bytes).map_err(|_| Code::Storage)?,
        };
        if let Playback { assistant, .. } | Speak { assistant, .. } = &operation {
            if matches!(operation, Playback { auto: true, .. })
                && (!old.auto_speak || old.output == TtsProvider::DISABLED)
            {
                return output(env, b"null");
            }
            if old.output == TtsProvider::DISABLED {
                return Err(Code::Missing);
            }
            let (current, voice) = match assistant {
                Some(id) => slot.resident(handle)?.contact_voice(id)?,
                None => (0, None),
            };
            if let Speak {
                speaker,
                delivery: source,
                ..
            } = &operation
            {
                if *speaker != current {
                    return Err(Code::Stale);
                }
                delivery(
                    slot.resident(handle)?,
                    assistant.as_deref(),
                    source.as_ref(),
                )?;
                old.select_voice(voice.as_ref())?;
            } else {
                old.select_voice(voice.as_ref())?;
                let view = SpeechPlayback {
                    revision: old.revision,
                    speaker: current,
                    output: old.output,
                    rate: old.rate,
                };
                let view = serde_json::to_vec(&view).map_err(|_| Code::Storage)?;
                return output(env, &view);
            }
        }
        if matches!(operation, Load) {
            return output(env, &old.view()?);
        }
        if revision != old.revision {
            return Err(Code::Stale);
        }
        let edit = match &operation {
            Save { value } => Some(value.clone()),
            Clear => Some(VoiceSettings::default()),
            Favorites { names } => Some(VoiceSettings {
                fish_favorites: names.clone(),
                ..old.clone()
            }),
            _ => None,
        };
        if let Some(mut next) = edit {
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
    let audio = if matches!(operation, Transcribe) {
        if data.is_null() || !(45..=8 << 20).contains(&length(env, data)?) {
            return Err(Code::Invalid);
        }
        env.convert_byte_array(data).map_err(|_| Code::Invalid)?
    } else {
        Vec::new()
    };
    let result = protocol::run(http.as_ref(), &cancel, &old, &operation, &audio)?;
    let mut slot = slot()?;
    let resident = slot.resident(handle)?;
    if cancel.load(Ordering::Acquire) {
        return Err(Code::Stale);
    }
    if let Speak {
        assistant,
        delivery: source,
        speaker,
        ..
    } = &operation
    {
        delivery(resident, assistant.as_deref(), source.as_ref())?;
        if let Some(author) = assistant
            && *speaker != resident.contact_voice(author)?.0
        {
            return Err(Code::Stale);
        }
    }
    let bytes = output(env, &result)?;
    if let Some(key) = cache_key {
        slot.audio.keep(key, result)
    }
    Ok(bytes)
}
