//! Owner's channel selector. Each provider retains its own binding and grants;
//! selection is the active registry key, never a second preference file.
use super::{ToolStatus, enabled, load_tool, slot_key};
use dalapp_kernel::{
    Error, Result, Target,
    resources::{Item, Kind, ResourceHost, Resources, ServiceEdit},
};
use dalapp_resident::{SavedTool, ToolBinding, ToolConfig, ToolHost};
use jni::{JNIEnv, objects::JObject};
use serde_json::{Value, json};

pub(crate) struct Channel {
    key: String,
    pub(crate) provider: String,
    item: Option<Item>,
    grants: Vec<String>,
    pub(crate) config: Value,
    ready: bool,
}

impl Channel {
    fn selected(&self) -> bool {
        self.item.as_ref().is_some_and(enabled)
    }
    fn available(&self, host: &ToolHost) -> bool {
        self.ready && self.selected() && self.item.as_ref().is_some_and(|item| host.available(item))
    }
    fn summary(&self) -> Value {
        let mut config = self.config.clone();
        if let Some(obj) = config.as_object_mut() {
            obj.remove("proxy");
        }
        let has_key = config
            .as_object_mut()
            .and_then(|v| v.remove("credential"))
            .is_some_and(|v| v.as_str().is_some_and(|s| !s.is_empty()));
        json!({"provider":self.provider,"config":config,"has_key":has_key,"item":self.item,"grant":self.grants,
            "max_results":dalapp_kernel::resources::MAX_WEB_RESULTS})
    }
}

pub(crate) fn provider(config: &Value) -> Result<&str> {
    match config["type"].as_str() {
        Some("web_search") => Ok(if config["exa"] == true {
            "exa"
        } else {
            "tavily"
        }),
        Some("image") => config["profile"]["engine"].as_str().ok_or(Error::Invalid),
        Some("media_gen") => Ok("images"),
        _ => Err(Error::Invalid),
    }
}

const NOVEL_ADDRESS: &str = "https://image.novelai.net/ai/generate-image-stream";

// The order and initial values are those of the phone settings page.
pub(crate) fn defaults(kind: Kind) -> Result<Vec<Channel>> {
    let templates = match kind {
        Kind::Web => json!([
            {"type":"web_search","credential":"","exa":false,"endpoint":"https://api.tavily.com/search","max_results":5},
            {"type":"web_search","credential":"","exa":true,"endpoint":"https://api.exa.ai/search","max_results":5}
        ]),
        Kind::Image => json!([
            {"type":"image","credential":"","endpoint":"https://api.openai.com/v1","profile":{"engine":"responses","main_model":"gpt-6-luna","model":"gpt-image-2.6-flare","size":"1024x1024","quality":"high"}},
            {"type":"image","credential":"","endpoint":"https://generativelanguage.googleapis.com","profile":{"engine":"gemini","model":"gemini-nano-banana-3"}},
            {"type":"image","credential":"","endpoint":NOVEL_ADDRESS,"profile":{"engine":"novelai","model":"nai-diffusion-5-full","size":"1216x832","steps":"28","cfg":"6","sampler":"k_euler_ancestral","scheduler":"karras"}},
            {"type":"image","credential":"","endpoint":"","profile":{"engine":"comfly","model":"","size":"1024x1024","workflow":"","nodes":json!({"positive":"1","negative":"2","seed":"3","width":"4","height":"4","save_image":"5"}).to_string()}},
            {"type":"image","credential":"","endpoint":"https://api.openai.com/v1","profile":{"engine":"images","model":"gpt-image-1","size":"1024x1024"}}
        ]),
        _ => return Err(Error::Invalid),
    };
    templates
        .as_array()
        .ok_or(Error::Invalid)?
        .iter()
        .map(|config| {
            let name = provider(config)?.to_owned();
            Ok(Channel {
                key: name.clone(),
                provider: name,
                item: None,
                ready: false,
                grants: vec![],
                config: config.clone(),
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
        let config = serde_json::to_value(binding.config).map_err(|_| Error::Storage)?;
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

fn stamp(channels: &[Channel]) -> Value {
    Value::Array(
        channels
            .iter()
            .filter_map(|c| {
                c.item
                    .as_ref()
                    .map(|item| json!([item.id, item.revision, c.grants]))
            })
            .collect(),
    )
}

#[derive(serde::Serialize)]
#[serde(rename_all = "snake_case")]
enum Trial {
    Unavailable,
    Unauthorized,
    Allowed,
}

fn friend(request: &Value) -> Result<Target> {
    let target: Target =
        serde_json::from_value(request["friend"].clone()).map_err(|_| Error::Invalid)?;
    if request["home"] != target.home {
        return Err(Error::Denied);
    }
    Ok(target)
}

fn trial_access(channel: Option<&Channel>, host: &ToolHost, target: &Target) -> Trial {
    match channel {
        Some(c) if c.config["type"] == "image" && c.available(host) => {
            if c.grants.contains(&target.assistant) {
                Trial::Allowed
            } else {
                Trial::Unauthorized
            }
        }
        _ => Trial::Unavailable,
    }
}

fn present(registry: &Registry, host: &ToolHost, target: Option<&Target>) -> Value {
    let channels = &registry.channels;
    let mut selected = channels.iter().filter(|c| c.selected());
    let active = selected.next();
    let multiple = selected.next().is_some();
    let choices: Vec<_> = channels
        .iter()
        .map(|c| {
            json!({
                "key":c.key,"provider":c.provider,
                "name":(c.provider!=c.key).then(||c.item.as_ref().map(|i|&i.name))
            })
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
    json!({"portrait_limit":portrait.map_or(0,|p|if p.people==0{0}else{p.photos}),
        "surcharge":portrait.is_some_and(|p|p.novel && p.people>0),"choices":choices,"stamp":stamp(channels),
        "missing":registry.missing,"status":status,"authorized":current.map_or(0,|c|c.grants.len()),
        "trial":target.map(|t|trial_access(current,host,t)),
        "selected":current.map(|c|c.key.as_str()).unwrap_or(""),
        "current":current.map(Channel::summary),
        "available":available})
}

// A form submits edits only. Neither preview nor save accepts a replacement
// engine, provider, proxy or stored credential from the settings page.
fn draft(config: &Value, fields: &Value) -> Result<ToolConfig> {
    let mut updated = config.clone();
    let endpoint = fields["endpoint"].as_str().ok_or(Error::Invalid)?.trim();
    let key = fields["token"].as_str().ok_or(Error::Invalid)?.trim();
    if !key.is_empty() || fields["clear"] == true || config["endpoint"] != endpoint {
        updated["credential"] = json!(key);
    }
    updated["endpoint"] = if endpoint.is_empty() && config["profile"]["engine"] == "novelai" {
        json!(NOVEL_ADDRESS)
    } else {
        json!(endpoint)
    };
    match config["type"].as_str() {
        Some("web_search") => {
            let n = fields["max_results"]
                .as_u64()
                .filter(|n| (1..=dalapp_kernel::resources::MAX_WEB_RESULTS as u64).contains(n))
                .ok_or(Error::Invalid)?;
            updated["max_results"] = json!(n);
        }
        Some("image") => {
            for (name, value) in fields["fields"].as_object().ok_or(Error::Invalid)? {
                if name == "engine" || config["profile"].get(name).is_none() {
                    return Err(Error::Invalid);
                }
                updated["profile"][name] = json!(value.as_str().ok_or(Error::Invalid)?.trim());
            }
        }
        Some("media_gen") => {
            updated["model"] = json!(
                fields["fields"]["model"]
                    .as_str()
                    .ok_or(Error::Invalid)?
                    .trim()
            )
        }
        _ => return Err(Error::Invalid),
    }
    serde_json::from_value(updated).map_err(|_| Error::Invalid)
}

pub(super) fn preview(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    request: &Value,
    vault: &JObject,
) -> Result<ToolConfig> {
    let channels = load(env, res, Kind::Image, vault)?.channels;
    let i = current(&channels, request)?.ok_or(Error::Stale)?;
    draft(&channels[i].config, &request["edit"])
}

pub(super) fn trial(
    env: &mut JNIEnv,
    res: &Resources<'_>,
    host: &ToolHost,
    req: &Value,
    vault: &JObject,
) -> Result<(
    ToolConfig,
    Value,
    Vec<dalapp_kernel::resources::ImageReference>,
)> {
    let channels = load(env, res, Kind::Image, vault)?.channels;
    let channel = &channels[current(&channels, req)?.ok_or(Error::Stale)?];
    let item = channel.item.as_ref().ok_or(Error::Missing)?;
    let target = friend(req)?;
    if !matches!(trial_access(Some(channel), host, &target), Trial::Allowed) {
        return Err(Error::Denied);
    }
    let (spec, images) = res.portrait_trial(&target, item, req)?;
    let config = serde_json::from_value(channel.config.clone()).map_err(|_| Error::Invalid)?;
    Ok((config, spec, images))
}

fn current(channels: &[Channel], request: &Value) -> Result<Option<usize>> {
    if request["stamp"] != stamp(channels) {
        return Err(Error::Stale);
    }
    let mut active = channels.iter().enumerate().filter(|(_, c)| c.selected());
    let index = active.next().map(|(i, _)| i);
    let index = index.filter(|_| active.next().is_none());
    if index.map(|i| channels[i].key.as_str()).unwrap_or("")
        != request["selected"].as_str().ok_or(Error::Invalid)?
    {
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

fn changes(channels: Vec<Channel>, request: &Value) -> Result<Vec<Change>> {
    let home = request["home"].as_str().ok_or(Error::Invalid)?;
    let current = current(&channels, request)?;
    let next = request["next"].as_str().ok_or(Error::Invalid)?;
    if !next.is_empty() && !channels.iter().any(|c| c.key == next) {
        return Err(Error::Invalid);
    }
    let mut changes = vec![];
    for (i, c) in channels.into_iter().enumerate() {
        let active = c.key == next;
        let edit = request.get("edit").filter(|_| Some(i) == current);
        if active == c.selected() && edit.is_none() {
            continue;
        }
        let (name, config, grants) = if let Some(edit) = edit {
            let config = draft(&c.config, edit)?;
            let name = edit["name"].as_str().ok_or(Error::Invalid)?.trim();
            let mut grants: Vec<String> =
                serde_json::from_value(edit["grant"].clone()).map_err(|_| Error::Invalid)?;
            grants.sort();
            if active
                && c.item.as_ref().is_some_and(|item| item.name == name)
                && grants == c.grants
                && json!(config) == c.config
            {
                continue;
            }
            (name.to_owned(), config, grants)
        } else {
            let name = match &c.item {
                Some(item) => item.name.clone(),
                None => request["label"].as_str().ok_or(Error::Invalid)?.to_owned(),
            };
            (
                name,
                serde_json::from_value(c.config).map_err(|_| Error::Invalid)?,
                c.grants,
            )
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
    request: &Value,
    vault: &JObject,
) -> Result<Value> {
    let kind = serde_json::from_value(request["kind"].clone()).map_err(|_| Error::Invalid)?;
    let registry = load(env, res, kind, vault)?;
    if request["action"] == "channels" {
        let target = request.get("friend").map(|_| friend(request)).transpose()?;
        return Ok(present(&registry, host, target.as_ref()));
    }
    let changes = changes(registry.channels, request)?;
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
