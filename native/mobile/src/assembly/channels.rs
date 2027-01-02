//! Owner's channel selector. Each provider retains its own binding and grants;
//! selection is the active registry key, never a second preference file.
use super::protocol::{ChannelChange, ChannelEdit, ChannelSelection, DrawingDraft, ToolStamp};
use super::reply::{ChannelChoice, ChannelState, ChannelSummary, ToolFields, Trial};
use super::{ToolStatus, enabled, load_tool, slot_key};
use dalapp_kernel::{
    Error, Result, Target,
    resources::{Item, Kind, ResourceHost, Resources, ServiceEdit},
};
use dalapp_resident::{ImageEngine, ImageProfile, SavedTool, ToolBinding, ToolConfig, ToolHost};
use jni::{JNIEnv, objects::JObject};
use serde_json::Value;

pub(crate) struct Channel {
    key: String,
    pub(crate) provider: String,
    item: Option<Item>,
    grants: Vec<String>,
    config: ToolConfig,
    ready: bool,
}

impl Channel {
    fn selected(&self) -> bool {
        self.item.as_ref().is_some_and(enabled)
    }
    fn available(&self, host: &ToolHost) -> bool {
        self.ready && self.selected() && self.item.as_ref().is_some_and(|item| host.available(item))
    }
    fn summary(&self) -> Result<ChannelSummary> {
        let (config, has_key, _) = ToolFields::view(&self.config)?;
        Ok(ChannelSummary {
            provider: self.provider.clone(),
            config,
            has_key,
            item: self.item.clone(),
            grant: self.grants.clone(),
            max_results: dalapp_kernel::resources::MAX_WEB_RESULTS,
        })
    }
}

fn provider(config: &ToolConfig) -> Result<&'static str> {
    Ok(match config {
        ToolConfig::WebSearch { exa, .. } => {
            if *exa {
                "exa"
            } else {
                "tavily"
            }
        }
        ToolConfig::Image { profile, .. } => match profile.engine {
            ImageEngine::Responses => "responses",
            ImageEngine::Gemini => "gemini",
            ImageEngine::Novelai => "novelai",
            ImageEngine::Comfly => "comfly",
            ImageEngine::Images => "images",
        },
        ToolConfig::MediaGen { .. } => "images",
        _ => return Err(Error::Invalid),
    })
}

const NOVEL_ADDRESS: &str = "https://image.novelai.net/ai/generate-image-stream";
const OPENAI: &str = "https://api.openai.com/v1";

fn drawing(engine: ImageEngine, model: &str, size: &str) -> ImageProfile {
    ImageProfile {
        engine,
        model: model.into(),
        size: size.into(),
        main_model: String::new(),
        background: String::new(),
        quality: String::new(),
        format: String::new(),
        aspect: String::new(),
        sampler: String::new(),
        scheduler: String::new(),
        steps: String::new(),
        cfg: String::new(),
        workflow: String::new(),
        nodes: String::new(),
    }
}

// The order and initial values are those of the phone settings page.
fn defaults(kind: Kind) -> Result<Vec<Channel>> {
    let search = |exa, endpoint: &str| ToolConfig::search(exa, endpoint.into(), String::new());
    let image = |endpoint: &str, profile| ToolConfig::Image {
        endpoint: endpoint.into(),
        credential: String::new(),
        profile: Box::new(profile),
    };
    let templates = match kind {
        Kind::Web => vec![
            search(false, "https://api.tavily.com/search"),
            search(true, "https://api.exa.ai/search"),
        ],
        Kind::Image => vec![
            image(OPENAI, ImageProfile {
                main_model: "gpt-6-luna".into(), quality: "high".into(),
                ..drawing(ImageEngine::Responses, "gpt-image-2.6-flare", "1024x1024")
            }),
            image("https://generativelanguage.googleapis.com", drawing(ImageEngine::Gemini, "gemini-nano-banana-3", "")),
            image(NOVEL_ADDRESS, ImageProfile {
                steps: "28".into(), cfg: "6".into(), sampler: "k_euler_ancestral".into(), scheduler: "karras".into(),
                ..drawing(ImageEngine::Novelai, "nai-diffusion-5-full", "1216x832")
            }),
            image("", ImageProfile {
                nodes: r#"{"height":"4","negative":"2","positive":"1","save_image":"5","seed":"3","width":"4"}"#.into(),
                ..drawing(ImageEngine::Comfly, "", "1024x1024")
            }),
            image(OPENAI, drawing(ImageEngine::Images, "gpt-image-1", "1024x1024")),
        ],
        _ => return Err(Error::Invalid),
    };
    templates
        .into_iter()
        .map(|config| {
            let name = provider(&config)?.to_owned();
            Ok(Channel {
                key: name.clone(),
                provider: name,
                item: None,
                ready: false,
                grants: vec![],
                config,
            })
        })
        .collect()
}

struct Registry {
    channels: Vec<Channel>,
    missing: Vec<Item>,
}

fn load(env: &mut JNIEnv, res: &Resources<'_>, kind: Kind, vault: &JObject) -> Result<Registry> {
    let mut channels = defaults(kind)?;
    let mut missing = Vec::new();
    for item in res.service_items()?.into_iter().filter(|i| i.kind == kind) {
        let SavedTool::Found(binding) = load_tool(env, vault, &slot_key(&item.id, item.revision))?
        else {
            missing.push(item);
            continue;
        };
        if binding.id != item.id || binding.kind != kind || binding.revision != item.revision {
            missing.push(item);
            continue;
        }
        if matches!(&binding.config, ToolConfig::WebFetch { .. }) {
            continue;
        }
        let Ok(ready) = binding.channel_ready() else {
            missing.push(item);
            continue;
        };
        let config = binding.config;
        let key = provider(&config)?.to_owned();
        let grants = res.service_grants(&item.id)?;
        if let Some(channel) = channels
            .iter_mut()
            .find(|c| c.provider == key && c.item.is_none())
        {
            channel.config = config;
            channel.ready = ready;
            channel.grants = grants;
            channel.item = Some(item);
        } else {
            // Distinct configured endpoints remain individually selectable.
            channels.push(Channel {
                key: item.id.clone(),
                provider: key,
                item: Some(item),
                grants,
                config,
                ready,
            });
        }
    }
    Ok(Registry { channels, missing })
}

fn stamp(channels: &[Channel]) -> Vec<ToolStamp> {
    channels
        .iter()
        .filter_map(|c| {
            c.item.as_ref().map(|item| ToolStamp {
                id: item.id.clone(),
                revision: item.revision,
                grant: c.grants.clone(),
            })
        })
        .collect()
}

fn trial_access(channel: Option<&Channel>, host: &ToolHost, target: &Target) -> Trial {
    match channel {
        Some(c) if matches!(&c.config, ToolConfig::Image { .. }) && c.available(host) => {
            if c.grants.contains(&target.assistant) {
                Trial::Allowed
            } else {
                Trial::Unauthorized
            }
        }
        _ => Trial::Unavailable,
    }
}

fn present(registry: &Registry, host: &ToolHost, target: Option<&Target>) -> Result<ChannelState> {
    let channels = &registry.channels;
    let mut selected = channels.iter().filter(|c| c.selected());
    let active = selected.next();
    let multiple = selected.next().is_some();
    let choices: Vec<_> = channels
        .iter()
        .map(|c| ChannelChoice {
            key: c.key.clone(),
            provider: c.provider.clone(),
            name: (c.provider != c.key)
                .then(|| c.item.as_ref().map(|i| i.name.clone()))
                .flatten(),
        })
        .collect();
    let current = active.filter(|_| !multiple);
    let available = current.is_some_and(|c| c.available(host));
    let status = match current {
        None if multiple => ToolStatus::Multiple,
        None => ToolStatus::Disabled,
        Some(c) if !c.ready => ToolStatus::Incomplete,
        Some(_) if !available => ToolStatus::Offline,
        Some(c) => ToolStatus::access(&c.grants),
    };
    let portrait = current
        .and_then(|c| c.item.as_ref())
        .map(|i| host.portrait_policy(i));
    Ok(ChannelState {
        portrait_limit: portrait.map_or(0, |p| if p.people == 0 { 0 } else { p.photos }),
        surcharge: portrait.is_some_and(|p| p.novel && p.people > 0),
        choices,
        stamp: stamp(channels),
        missing: registry.missing.clone(),
        status,
        authorized: current.map_or(0, |c| c.grants.len()),
        trial: target.map(|t| trial_access(current, host, t)),
        selected: current.map(|c| c.key.clone()).unwrap_or_default(),
        current: current.map(Channel::summary).transpose()?,
        available,
    })
}

pub(super) fn clean(mut profile: ImageProfile) -> ImageProfile {
    for field in [
        &mut profile.model,
        &mut profile.main_model,
        &mut profile.size,
        &mut profile.background,
        &mut profile.quality,
        &mut profile.format,
        &mut profile.aspect,
        &mut profile.sampler,
        &mut profile.scheduler,
        &mut profile.steps,
        &mut profile.cfg,
        &mut profile.workflow,
        &mut profile.nodes,
    ] {
        if field.len() != field.trim().len() {
            *field = field.trim().to_owned();
        }
    }
    profile
}

// The phone can edit a profile, never change an engine, a proxy or the
// provider that owns the old secret. Preview uses the exact same rules as save.
fn draft(config: &ToolConfig, fields: &ChannelEdit) -> Result<ToolConfig> {
    let mut updated = config.clone();
    let (address, secret) = match &mut updated {
        ToolConfig::WebSearch {
            endpoint,
            credential,
            max_results,
            ..
        } => {
            *max_results = fields
                .max_results
                .filter(|n| (1..=dalapp_kernel::resources::MAX_WEB_RESULTS).contains(n))
                .ok_or(Error::Invalid)?;
            (endpoint, credential)
        }
        ToolConfig::Image {
            endpoint,
            credential,
            profile,
        } => {
            let next = clean(fields.profile.clone().ok_or(Error::Invalid)?);
            if next.engine != profile.engine {
                return Err(Error::Invalid);
            }
            **profile = next;
            (endpoint, credential)
        }
        ToolConfig::MediaGen {
            endpoint,
            credential,
            model,
            ..
        } => {
            *model = fields
                .model
                .as_deref()
                .ok_or(Error::Invalid)?
                .trim()
                .to_owned();
            (endpoint, credential)
        }
        _ => return Err(Error::Invalid),
    };
    let endpoint = fields.endpoint.trim();
    let endpoint = if endpoint.is_empty()
        && matches!(config, ToolConfig::Image { profile, .. } if profile.engine == ImageEngine::Novelai)
    {
        NOVEL_ADDRESS
    } else {
        endpoint
    };
    let key = fields.token.trim();
    if fields.clear {
        secret.clear();
    } else if !key.is_empty() {
        *secret = key.to_owned();
    } else if !secret.is_empty() && address.as_str() != endpoint {
        return Err(Error::Denied);
    }
    *address = endpoint.to_owned();
    Ok(updated)
}

pub(super) fn preview(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    request: &DrawingDraft,
    vault: &JObject,
) -> Result<ToolConfig> {
    let channels = load(env, res, Kind::Image, vault)?.channels;
    let i = current(&channels, &request.seen)?.ok_or(Error::Stale)?;
    draft(&channels[i].config, &request.edit)
}

pub(super) fn trial(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: &ToolHost,
    seen: &ChannelSelection,
    target: &Target,
    revision: i64,
    prompt: &str,
    photos: bool,
    vault: &JObject,
) -> Result<(
    ToolConfig,
    Value,
    Vec<dalapp_kernel::resources::ImageReference>,
)> {
    let channels = load(env, res, Kind::Image, vault)?.channels;
    let channel = &channels[current(&channels, seen)?.ok_or(Error::Stale)?];
    let item = channel.item.as_ref().ok_or(Error::Missing)?;
    if !matches!(trial_access(Some(channel), host, target), Trial::Allowed) {
        return Err(Error::Denied);
    }
    let (spec, images) = res.portrait_trial(target, item, revision, prompt, photos)?;
    Ok((channel.config.clone(), spec, images))
}

fn current(channels: &[Channel], request: &ChannelSelection) -> Result<Option<usize>> {
    if request.stamp != stamp(channels) {
        return Err(Error::Stale);
    }
    let mut active = channels.iter().enumerate().filter(|(_, c)| c.selected());
    let index = active.next().map(|(i, _)| i);
    let index = index.filter(|_| active.next().is_none());
    if index.map(|i| channels[i].key.as_str()).unwrap_or("") != request.selected.as_str() {
        return Err(Error::Stale);
    }
    Ok(index)
}

struct Change {
    previous: Option<Item>,
    name: String,
    config: ToolConfig,
    grants: Vec<Target>,
    active: bool,
}

impl Change {
    fn registration(&self, kind: Kind) -> ServiceEdit<'_> {
        ServiceEdit {
            previous: self.previous.as_ref().map(|i| (i.id.as_str(), i.revision)),
            // Updates preserve the original owner. New public channels have
            // no access until the owner explicitly selects friends.
            private: None,
            name: &self.name,
            grants: &self.grants,
            kind,
            body: super::body_label(&self.config, self.active),
        }
    }
}

fn changes(channels: Vec<Channel>, home: &str, request: &ChannelChange) -> Result<Vec<Change>> {
    let current = current(&channels, &request.seen)?;
    let next = request.next.as_str();
    if !next.is_empty() && !channels.iter().any(|c| c.key == next) {
        return Err(Error::Invalid);
    }
    let mut changes = vec![];
    for (i, c) in channels.into_iter().enumerate() {
        let active = c.key == next;
        let edit = request.edit.as_ref().filter(|_| Some(i) == current);
        if active == c.selected() && edit.is_none() {
            continue;
        }
        let (name, config, grants) = if let Some(edit) = edit {
            let config = draft(&c.config, edit)?;
            let name = edit.name.trim();
            let mut grants = edit.grant.clone();
            grants.sort();
            if active
                && c.item.as_ref().is_some_and(|item| item.name == name)
                && grants == c.grants
                && config == c.config
            {
                continue;
            }
            (name.to_owned(), config, grants)
        } else {
            let name = match &c.item {
                Some(item) => item.name.clone(),
                None => request.label.clone(),
            };
            (name, c.config, c.grants)
        };
        changes.push(Change {
            previous: c.item,
            name,
            config,
            active,
            grants: grants
                .into_iter()
                .map(|assistant| Target {
                    home: home.to_owned(),
                    assistant,
                })
                .collect(),
        });
    }
    Ok(changes)
}

pub(super) fn settings(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: &ToolHost,
    kind: Kind,
    target: Option<&Target>,
    vault: &JObject,
) -> Result<ChannelState> {
    present(&load(env, res, kind, vault)?, host, target)
}

pub(super) fn select(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: &ToolHost,
    home: &str,
    request: &ChannelChange,
    vault: &JObject,
) -> Result<Value> {
    let kind = request.kind;
    let registry = load(env, res, kind, vault)?;
    let changes = changes(registry.channels, home, request)?;
    if changes.is_empty() {
        return Ok(Value::Null);
    }
    let edits: Vec<_> = changes
        .iter()
        .map(|change| change.registration(kind))
        .collect();
    let staged = res.configure_services(&edits, |items| {
        items
            .iter()
            .zip(&changes)
            .map(|(item, change)| {
                let binding = ToolBinding {
                    id: item.id.clone(),
                    revision: item.revision,
                    kind,
                    config: change.config.clone(),
                };
                let ready = binding.channel_ready()?;
                super::stage_tool(env, vault, &binding)?;
                Ok((item.clone(), (change.active && ready).then_some(binding)))
            })
            .collect::<Result<Vec<_>>>()
    })?;
    for (item, _) in &staged {
        host.unbind(&item.id);
    }
    for (item, binding) in staged {
        if let Some(binding) = binding {
            // Offline transports cannot advertise this channel.
            match host.replace(&item, binding) {
                Ok(()) | Err(Error::Denied) => (),
                Err(error) => return Err(error),
            }
        }
    }
    Ok(Value::Null)
}
