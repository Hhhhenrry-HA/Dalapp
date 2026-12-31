//! v37 SpeechStore encrypted the complete SpeechConfig with the old device
//! key. Convert once; the current settings slot also records an owner reset.
use super::{BUDGET, KEY, Profile, Settings, load_bytes, protocol, stage};
use dalapp_kernel::{Error, Result};
use jni::{JNIEnv, objects::JObject};
use serde::Deserialize;
use std::collections::BTreeMap;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Endpoint37 {
    provider: String,
    base_url: String,
    api_key: String,
    model: String,
    language: String,
    voice_id: String,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Speech37 {
    asr: Endpoint37,
    tts: Endpoint37,
    asr_profiles: BTreeMap<String, Endpoint37>,
    tts_profiles: BTreeMap<String, Endpoint37>,
    fish_favorites: BTreeMap<String, String>,
    auto_speak: bool,
}

fn channels(
    current: Endpoint37,
    mut stored: BTreeMap<String, Endpoint37>,
    input: bool,
    partial: &mut bool,
) -> (String, BTreeMap<String, Profile>) {
    // v37 syncedAsrProfiles/syncedTtsProfiles: the visible selection wins
    // over its saved copy, including an intentionally cleared credential.
    let mut selected = match current.provider.as_str() {
        "" | "SYSTEM" => "SYSTEM".to_owned(),
        "DISABLED" if input => "SYSTEM".to_owned(),
        "DISABLED" => "DISABLED".to_owned(),
        _ => {
            let key = current.provider.clone();
            stored.insert(key.clone(), current);
            key
        }
    };
    let mut profiles = BTreeMap::new();
    for (name, old) in stored {
        let mut profile = Profile {
            base_url: old.base_url,
            api_key: old.api_key,
            model: old.model,
            language: old.language,
            voice_id: old.voice_id,
            has_key: false,
        };
        if profile.resolve(None).is_err() || protocol::endpoint(&profile, &name, input).is_err() {
            // Do not substitute an official host for a private endpoint.
            *partial = true;
            continue;
        }
        profiles.insert(name, profile);
    }
    if !matches!(selected.as_str(), "SYSTEM" | "DISABLED")
        && profiles.get(&selected).is_none_or(|p| p.api_key.is_empty())
    {
        selected = if input { "SYSTEM" } else { "DISABLED" }.to_owned();
    }
    (selected, profiles)
}

pub(crate) fn restore(
    env: &mut JNIEnv,
    vault: &JObject,
    unlock: &JObject,
    speech: Option<&str>,
    rate: Option<f64>,
) -> Result<()> {
    if speech.is_none() && rate.unwrap_or(1.0) == 1.0 {
        return Ok(());
    }
    let saved = load_bytes(env, vault, KEY)?;
    // Every owner write (including clear) advances the revision. Keep a
    // partially recovered draft at revision zero so it remains retryable.
    if let Some(value) = &saved
        && serde_json::from_slice::<Settings>(value)
            .map_err(|_| Error::Storage)?
            .revision
            > 0
    {
        return Ok(());
    }
    let old: Speech37 = if let Some(cipher) = speech {
        let mut bytes = load_bytes(env, unlock, cipher)?.ok_or(Error::Content)?;
        let parsed = serde_json::from_slice(&bytes);
        bytes.fill(0);
        parsed.map_err(|_| Error::Content)?
    } else {
        Speech37::default()
    };
    let mut partial = false;
    let (input, inputs) = channels(old.asr, old.asr_profiles, true, &mut partial);
    let (output, voices) = channels(old.tts, old.tts_profiles, false, &mut partial);
    let mut next = Settings {
        revision: u64::from(!partial),
        input,
        inputs,
        auto_speak: old.auto_speak && output == "SYSTEM",
        output,
        voices,
        fish_favorites: old.fish_favorites,
        rate: rate.unwrap_or(1.0).clamp(0.6, 2.0) as f32,
    };
    next.resolve(&Settings::default())
        .map_err(|_| Error::Content)?;
    let bytes = serde_json::to_vec(&next).map_err(|_| Error::Storage)?;
    if bytes.len() > BUDGET {
        return Err(Error::Content);
    }
    if saved.as_deref() != Some(bytes.as_slice()) {
        stage(env, vault, KEY, &bytes)?;
        if load_bytes(env, vault, KEY)?.as_deref() != Some(bytes.as_slice()) {
            return Err(Error::Storage);
        }
    }
    if partial { Err(Error::Content) } else { Ok(()) }
}
