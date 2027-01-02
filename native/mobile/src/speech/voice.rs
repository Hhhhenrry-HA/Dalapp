//! Both the approved tool and the foreground player use the same wire format.
use super::{KEY, VoiceProfile, VoiceSettings, protocol};
use crate::{Bridge, Code};
use dalapp_kernel::{
    Error, Result,
    chat::{ContactVoice, TtsProvider},
    resources::{Control, Outcome, Review, VoiceGenerator},
};
use dalapp_resident::{Dispatch, Http, ToolHost};
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JObject},
};
use serde_json::{Value, json};
use std::sync::Arc;

const OPENAI: &str = "gpt-4o-mini-tts";
const FISH: &str = "s3-pro";
const SPEECH_LIMIT: usize = 4096;
const STYLE_LIMIT: usize = 1000;

/// Android measures utterances in UTF-16 units. The cloud protocol measures
/// Unicode scalars and uses the same limit as the approved voice tool.
pub(super) fn segments(text: &str, system_limit: Option<usize>) -> Bridge<Vec<&str>> {
    let limit = system_limit.unwrap_or(SPEECH_LIMIT);
    if limit < 2 || text.contains('\0') {
        return Err(Code::Invalid);
    }
    let mut result = Vec::new();
    let mut remaining = text;
    while !remaining.is_empty() {
        let mut size = 0;
        let mut end = remaining.len();
        let mut sentence = None;
        for (i, c) in remaining.char_indices() {
            size += if system_limit.is_some() {
                c.len_utf16()
            } else {
                1
            };
            if size > limit {
                end = sentence.unwrap_or(i);
                break;
            }
            if size >= limit / 2 && matches!(c, '。' | '！' | '？' | '.' | '!' | '?' | '\n') {
                sentence = Some(i + c.len_utf8());
            }
        }
        let (line, rest) = remaining.split_at(end);
        if !line.trim().is_empty() {
            result.push(line);
        }
        remaining = rest;
    }
    Ok(result)
}

pub(crate) struct Voice {
    vm: JavaVM,
    vault: GlobalRef,
    http: Arc<dyn Http>,
}

impl Voice {
    pub(crate) fn new(env: &mut JNIEnv, vault: &JObject, http: Arc<dyn Http>) -> Bridge<Self> {
        Ok(Self {
            vm: env.get_java_vm().map_err(|_| Code::Storage)?,
            vault: env.new_global_ref(vault).map_err(|_| Code::Storage)?,
            http,
        })
    }

    fn settings(&self, binding: Option<&ContactVoice>) -> Result<Option<VoiceSettings>> {
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Error::Storage)?;
        let Some(bytes) = crate::assembly::load_bytes(&mut env, self.vault.as_obj(), KEY)? else {
            return Ok(None);
        };
        let mut saved: VoiceSettings =
            serde_json::from_slice(&bytes).map_err(|_| Error::Storage)?;
        if !saved.output.cloud() {
            return Ok(None);
        }
        match saved.select_voice(binding) {
            Ok(()) => Ok(Some(saved)),
            Err(Code::Conflict | Code::Missing) => Ok(None),
            Err(_) => Err(Error::Storage),
        }
    }
}

impl VoiceSettings {
    // The binding is only a selection, never a second copy of a service or credential.
    pub(super) fn select_voice(&mut self, binding: Option<&ContactVoice>) -> Bridge<()> {
        if binding.is_some_and(|v| v.provider != self.output) {
            return Err(Code::Conflict);
        }
        if !self.output.cloud() {
            return Ok(());
        }
        let profile = self.voices.get_mut(&self.output).ok_or(Code::Storage)?;
        if let Some(choice) = binding {
            profile.voice_id.clone_from(&choice.voice_id);
        }
        if profile.api_key.is_empty()
            || self.output == TtsProvider::FISH_AUDIO && profile.voice_id.is_empty()
        {
            return Err(Code::Missing);
        }
        Ok(())
    }
}

struct Model<'a> {
    fish: bool,
    name: &'a str,
    min: f64,
    max: f64,
    style: bool,
}
impl<'a> Model<'a> {
    fn choice(profile: &'a VoiceProfile, kind: TtsProvider) -> Self {
        let fish = kind == TtsProvider::FISH_AUDIO;
        let name = match (profile.model.as_str(), fish) {
            ("", true) => FISH,
            ("", false) => OPENAI,
            (name, _) => name,
        };
        let style = if fish {
            matches!(
                name,
                "s2-pro" | "s2.1-pro" | "s2.1-pro-free" | FISH | "s3-pro-free"
            )
        } else {
            name == OPENAI
                || name.strip_prefix(OPENAI).is_some_and(|date| {
                    date.len() == 11
                        && date.bytes().enumerate().all(|(i, b)| {
                            if matches!(i, 0 | 5 | 8) {
                                b == b'-'
                            } else {
                                b.is_ascii_digit()
                            }
                        })
                })
        };
        let (min, max) = if fish { (0.5, 2.0) } else { (0.25, 4.0) };
        Self {
            fish,
            name,
            min,
            max,
            style,
        }
    }
}
pub(super) fn payload(
    profile: &VoiceProfile,
    kind: TtsProvider,
    req: &Value,
    headers: &mut Vec<(&'static str, String)>,
) -> Bridge<Vec<u8>> {
    let model = Model::choice(profile, kind);
    let text = req["text"]
        .as_str()
        .map(str::trim)
        .filter(|t| !t.is_empty() && t.chars().count() <= SPEECH_LIMIT && !t.contains('\0'))
        .ok_or(Code::Invalid)?;
    let param = |key: &str, max: usize| -> Bridge<Option<&str>> {
        req.get(key)
            .map(|v| {
                v.as_str()
                    .map(str::trim)
                    .filter(|s| {
                        !s.is_empty()
                            && s.encode_utf16().count() <= max
                            && !s.chars().any(char::is_control)
                    })
                    .ok_or(Code::Invalid)
            })
            .transpose()
    };
    let voice = &profile.voice_id;
    let style = param("instructions", STYLE_LIMIT)?;
    let format = param("format", 3)?.unwrap_or("mp3");
    let mime = match format {
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        _ => return Err(Code::Invalid),
    };
    if style.is_some_and(|s| !model.style || model.fish && s.contains(['[', ']', '<', '>'])) {
        return Err(Code::Invalid);
    }
    let speed = req
        .get("speed")
        .map(|v| {
            v.as_f64()
                .filter(|s| (model.min..=model.max).contains(s))
                .ok_or(Code::Invalid)
        })
        .transpose()?;
    headers.push(("Content-Type", "application/json".into()));
    headers.push(("Accept", mime.into()));
    let body = if model.fish {
        if voice.is_empty() {
            return Err(Code::Invalid);
        }
        headers.push(("model", model.name.into()));
        let speech = style.map(|s| format!("[{s}] {text}"));
        let mut data =
            json!({"text":speech.as_deref().unwrap_or(text),"reference_id":voice,"format":format});
        if let Some(s) = speed {
            data["prosody"] = json!({"speed":s});
        }
        data
    } else {
        let mut data = json!({"input":text,"model":model.name,"voice":if voice.is_empty(){"alloy"}else{voice},"response_format":format});
        if let Some(s) = speed {
            data["speed"] = json!(s);
        }
        if let Some(s) = style {
            data["instructions"] = json!(s);
        }
        data
    };
    Ok(body.to_string().into_bytes())
}

impl VoiceGenerator for Voice {
    fn options(&self, binding: Option<&ContactVoice>) -> Result<Option<(u64, Value)>> {
        let Some(settings) = self.settings(binding)? else {
            return Ok(None);
        };
        let model = Model::choice(&settings.voices[&settings.output], settings.output);
        let mut fields = json!({
            "text":{"type":"string","minLength":1,"maxLength":SPEECH_LIMIT,"description":"Spoken words only, without markup."},
            "speed":{"type":"number","minimum":model.min,"maximum":model.max},
            "format":{"type":"string","enum":["mp3","wav"]}
        });
        if model.style {
            fields["instructions"] = json!({"type":"string","maxLength":STYLE_LIMIT,"description":"Style and emotion, not spoken."});
        }
        Ok(Some((settings.revision, fields)))
    }
    fn generate(&self, view: &Review, control: &Control<'_>) -> Result<Outcome> {
        let req = &view.call.arguments;
        let Some(settings) = self.settings(view.voice.as_ref())? else {
            return Ok(Outcome::NotSent);
        };
        if req["revision"] != settings.revision
            || req.as_object().is_none_or(|m| {
                m.keys().any(|k| {
                    !matches!(
                        k.as_str(),
                        "destination" | "revision" | "text" | "instructions" | "speed" | "format"
                    )
                })
            })
        {
            return Ok(Outcome::NotSent);
        }
        let profile = &settings.voices[&settings.output];
        let Ok(url) = protocol::endpoint(profile, protocol::Provider::Output(settings.output))
        else {
            return Ok(Outcome::NotSent);
        };
        let mut headers = vec![("Authorization", format!("Bearer {}", profile.api_key))];
        let Ok(body) = payload(profile, settings.output, req, &mut headers) else {
            return Ok(Outcome::NotSent);
        };
        match ToolHost::transfer(
            &self.http,
            url.as_str(),
            &headers,
            Some(&body),
            None,
            &|| control.cancelled(),
            dalapp_kernel::resources::MAX_FILE_BYTES,
        ) {
            Err(Dispatch::NotSent) => Ok(Outcome::NotSent),
            Err(Dispatch::Unknown) => Err(Error::Unconfirmed),
            Ok((status, bytes)) => {
                let receipt = format!("speech:{}:{status}", view.operation);
                if (200..300).contains(&status) {
                    Ok(Outcome::Bytes { receipt, bytes })
                } else {
                    Ok(Outcome::Failed { receipt })
                }
            }
        }
    }
}
