//! Read v37 local tools into the ordinary resource slots without installing
//! a transport. No discovery requests, shell installations or grants here.
use super::{Credential, Home, Services37, retain_valid};
use crate::assembly::{body_label, channels, load_bytes, slot_key, stage_tool};
use dalapp_kernel::{
    Error, Result,
    resources::{Kind, ResourceHost, Resources, ServiceEdit, upgrade37::Mcp37},
};
use dalapp_resident::{ToolBinding, ToolConfig};
use jni::{JNIEnv, objects::JObject};
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashSet};

struct Offline;
impl ResourceHost for Offline {}

#[derive(Default)]
struct Existing {
    kinds: HashSet<Kind>,
    blocked: HashSet<Kind>,
    providers: HashSet<String>,
    servers: Vec<(String, String)>,
}

impl Existing {
    fn load(env: &mut JNIEnv, vault: &JObject, res: &Resources<'_>) -> Result<Self> {
        let mut current = Self::default();
        for item in res.service_items()? {
            let kind = item.kind;
            if !matches!(kind, Kind::Mcp | Kind::Image | Kind::Web)
                || crate::devices::managed(&item)
            {
                continue;
            }
            let slot = slot_key(&item.id, item.revision);
            let binding = load_bytes(env, vault, &slot)?
                .and_then(|data| serde_json::from_slice::<ToolBinding>(&data).ok())
                .filter(|b| b.id == item.id && b.revision == item.revision && b.kind == kind);
            // An unreadable slot is not permission to reintroduce a secret.
            let Some(binding) = binding else {
                current.blocked.insert(kind);
                continue;
            };
            match binding.config {
                ToolConfig::WebFetch { .. } => continue,
                ToolConfig::Mcp { endpoint, .. } => current.servers.push((item.name, endpoint)),
                config => {
                    let value = serde_json::to_value(config).map_err(|_| Error::Storage)?;
                    current
                        .providers
                        .insert(channels::provider(&value)?.to_owned());
                }
            }
            current.kinds.insert(kind);
        }
        Ok(current)
    }
}

struct Draft {
    kind: Kind,
    name: String,
    config: ToolConfig,
    selected: bool,
}

impl Draft {
    fn save(self, env: &mut JNIEnv, vault: &JObject, res: &Resources<'_>) -> Result<()> {
        let edit = ServiceEdit {
            previous: None,
            private: None,
            kind: self.kind,
            name: &self.name,
            body: body_label(&self.config, self.selected),
            grants: &[],
        };
        res.configure_service(edit, |item| {
            let binding = ToolBinding {
                id: item.id.clone(),
                revision: item.revision,
                kind: item.kind,
                config: self.config,
            };
            if item.kind == Kind::Mcp {
                binding.check()?;
            } else {
                binding.channel_ready()?;
            }
            stage_tool(env, vault, &binding)?;
            let saved = load_bytes(env, vault, &slot_key(&item.id, item.revision))?
                .ok_or(Error::Storage)?;
            if serde_json::from_slice::<ToolBinding>(&saved).ok().as_ref() != Some(&binding) {
                return Err(Error::Storage);
            }
            Ok(())
        })
    }
}

fn decrypt<T: serde::de::DeserializeOwned>(
    env: &mut JNIEnv,
    unlock: &JObject,
    ciphertext: &str,
) -> Result<T> {
    let mut bytes = load_bytes(env, unlock, ciphertext)?.ok_or(Error::Content)?;
    let value = serde_json::from_slice(&bytes);
    bytes.fill(0);
    value.map_err(|_| Error::Content)
}

fn server(
    env: &mut JNIEnv,
    unlock: &JObject,
    existing: &Existing,
    row: Mcp37,
) -> Result<Option<Draft>> {
    if existing.servers.iter().any(|(name, _)| name == &row.name) {
        return Ok(None);
    }
    let endpoint = if let Some(encrypted) = row.url.strip_prefix("private-url:") {
        let bytes = load_bytes(env, unlock, encrypted)?.ok_or(Error::Content)?;
        let value = String::from_utf8(bytes).map_err(|_| Error::Content)?;
        value.strip_prefix("url:").ok_or(Error::Content)?.to_owned()
    } else {
        row.url
    };
    if existing.servers.iter().any(|(_, url)| url == &endpoint) {
        return Ok(None);
    }
    let headers = if row.headers.is_empty() {
        BTreeMap::new()
    } else {
        // A headerless placeholder would shadow the real credentials by
        // name and URL on every subsequent recovery attempt.
        decrypt(env, unlock, &row.headers)?
    };
    Ok(Some(Draft {
        kind: Kind::Mcp,
        name: row.name,
        config: ToolConfig::Mcp {
            endpoint,
            headers,
            credential: None,
            proxy: None,
        },
        selected: false,
    }))
}

// AgentJson wrote all default-valued fields too. Keep the old serialization
// names local to this conversion rather than adding aliases to ToolConfig.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Search37 {
    endpoint_override: String,
    api_key: String,
    max_results: i64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Image37 {
    base_url: String,
    api_key: String,
    model: String,
    size: String,
    quality: String,
    background: String,
    output_format: String,
    aspect_ratio: String,
}

fn override_text(value: &mut Value, key: &str, text: &str) {
    if !text.trim().is_empty() {
        value[key] = json!(text.trim());
    }
}

fn apply_search(config: &mut Value, profile: Value) -> Result<()> {
    let old: Search37 = serde_json::from_value(profile).map_err(|_| Error::Content)?;
    override_text(config, "endpoint", &old.endpoint_override);
    config["credential"] = json!(old.api_key.trim());
    let limit = dalapp_kernel::resources::MAX_WEB_RESULTS as i64;
    config["max_results"] = json!(old.max_results.clamp(1, limit));
    Ok(())
}

fn apply_image(config: &mut Value, profile: Value, settings: &Services37) -> Result<()> {
    let old: Image37 = serde_json::from_value(profile).map_err(|_| Error::Content)?;
    override_text(config, "endpoint", &old.base_url);
    config["credential"] = json!(old.api_key.trim());
    let image = &mut config["profile"];
    override_text(image, "model", &old.model);
    image["size"] = json!(old.size.trim());
    image["quality"] = json!(old.quality.trim());
    image["background"] = json!(old.background.trim());
    image["format"] = json!(old.output_format.trim());
    image["aspect"] = json!(old.aspect_ratio.trim());
    if image["engine"] == "responses" {
        override_text(image, "main_model", &settings.main_model);
    } else if image["engine"] == "novelai" {
        if let Some(steps) = settings.steps {
            image["steps"] = json!(steps.clamp(1, 50).to_string());
        }
        if let Some(scale) = settings.scale {
            image["cfg"] = json!(scale.clamp(0., 20.).to_string());
        }
        override_text(image, "sampler", &settings.sampler);
        override_text(image, "scheduler", &settings.scheduler);
    } else if image["engine"] == "comfly" {
        image["workflow"] = json!(settings.workflow);
        override_text(image, "nodes", &settings.node_map);
    }
    Ok(())
}

fn channel(
    existing: &Existing,
    kind: Kind,
    old: &Services37,
    key: &str,
    value: Value,
) -> Result<Option<Draft>> {
    let (provider, label) = match (kind, key) {
        (Kind::Web, "TAVILY") => ("tavily", "Tavily Search"),
        (Kind::Web, "EXA") => ("exa", "Exa Search"),
        (Kind::Image, "GPT_RESPONSES") => ("responses", "GPT 绘图"),
        (Kind::Image, "GEMINI") => ("gemini", "Gemini 原生"),
        (Kind::Image, "NOVELAI") => ("novelai", "NovelAI"),
        (Kind::Image, "COMFLY") => ("comfly", "Comfly 工作流"),
        (Kind::Image, "OPENAI") => ("images", "OpenAI Images"),
        _ => return Err(Error::Content),
    };
    if existing.providers.contains(provider) {
        return Ok(None);
    }
    let mut config = channels::defaults(kind)?
        .into_iter()
        .find(|c| c.provider == provider)
        .ok_or(Error::Content)?
        .config;
    let selected = if kind == Kind::Web {
        apply_search(&mut config, value)?;
        old.web_provider == key
    } else {
        apply_image(&mut config, value, old)?;
        old.image_provider == key
    };
    Ok(Some(Draft {
        kind,
        name: label.to_owned(),
        config: serde_json::from_value(config).map_err(|_| Error::Content)?,
        // An existing selection, including "none", takes precedence.
        selected: selected && !existing.kinds.contains(&kind),
    }))
}

pub(super) fn restore(
    env: &mut JNIEnv,
    vault: &JObject,
    unlock: &JObject,
    home: &Home,
    owner: &Credential,
    old: Services37,
    partial: &mut bool,
) -> Result<()> {
    let res = Resources::new(home, owner, &Offline);
    let current = Existing::load(env, vault, &res)?;
    if let Some(cipher) = &old.installations {
        match decrypt::<Vec<Value>>(env, unlock, cipher) {
            Ok(rows) => {
                let accounts =
                    super::load_accounts(env, vault, &super::accounts_key(home.identity(owner)?))?;
                for row in rows {
                    let result = super::installations::register(
                        env, vault, home, owner, &old, &accounts, row,
                    );
                    retain_valid(partial, result)?;
                }
            }
            Err(Error::Content) => *partial = true,
            Err(error) => return Err(error),
        }
    }
    for (kind, data, selected) in [
        (Kind::Web, &old.web_profiles, &old.web_provider),
        (Kind::Image, &old.image_profiles, &old.image_provider),
    ] {
        if data.is_empty() {
            continue;
        }
        if current.blocked.contains(&kind) {
            *partial = true;
            continue;
        }
        let profiles = match decrypt::<BTreeMap<String, Value>>(env, unlock, data) {
            Ok(values) => values,
            Err(Error::Content) => {
                *partial = true;
                continue;
            }
            Err(error) => return Err(error),
        };
        // Commit the active one first. A restart must not mistake a partially
        // imported group of dormant profiles for an owner's "disabled" choice.
        let mut ordered = profiles.into_iter().collect::<Vec<_>>();
        ordered.sort_by_key(|(name, _)| name != selected);
        for (name, value) in ordered {
            let result = channel(&current, kind, &old, &name, value)
                .and_then(|draft| draft.map_or(Ok(()), |d| d.save(env, vault, &res)));
            retain_valid(partial, result)?;
        }
    }
    if !old.mcp.is_empty() && current.blocked.contains(&Kind::Mcp) {
        *partial = true;
        return Ok(());
    }
    for row in old.mcp {
        let result = server(env, unlock, &current, row)
            .and_then(|draft| draft.map_or(Ok(()), |d| d.save(env, vault, &res)));
        retain_valid(partial, result)?;
    }
    Ok(())
}
