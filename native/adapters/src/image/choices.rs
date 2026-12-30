use super::{Engine, Profile};
use dalapp_kernel::{Error, Result};
use serde_json::{Value, json};
use std::collections::HashSet;

pub(super) const V3: &str = "nai-diffusion-3";
pub(super) const FURRY_V3: &str = "nai-diffusion-furry-3";
pub(super) const MEDIUM_STEPS: u64 = 14;
pub(super) const MEDIUM_SAMPLER: &str = "k_euler_ancestral";
pub(super) const MEDIUM: &str = "nai-diffusion-5-full-medium";
const ROLES: [(&str, &[&str]); 6] = [
    ("positive", &["text", "prompt", "positive"]),
    ("negative", &["text", "negative", "prompt"]),
    ("seed", &["seed", "noise_seed"]),
    ("width", &["width"]),
    ("height", &["height"]),
    ("save_image", &[]),
];

fn target<'a>(role: &str, keys: &[&'a str], node: &Value) -> Option<&'a str> {
    let inputs = node["inputs"].as_object()?;
    if role == "save_image" {
        return (node["class_type"]
            .as_str()
            .is_some_and(|s| s.to_ascii_lowercase().contains("save"))
            || inputs.get("images").is_some_and(Value::is_array))
        .then_some("");
    }
    keys.iter().copied().find(|key| {
        inputs.get(*key).is_some_and(|v| {
            v.is_string()
                || !matches!(role, "positive" | "negative") && (v.is_number() || v.is_boolean())
        })
    })
}

pub(super) const SAMPLING: [(&str, &str); 4] = [
    ("steps", "steps"),
    ("cfg", "cfg"),
    ("sampler", "sampler_name"),
    ("scheduler", "scheduler"),
];

impl Profile {
    /// Derived from the owner's profile. Never put a workflow, credentials
    /// or a destination on the model's parameter list.
    pub fn parameters(&self) -> Result<Value> {
        let mut fields = json!({"prompt":{"type":"string","minLength":1}});
        let string = json!({"type":"string","minLength":1});
        let values = |list: &Value| -> Result<Value> {
            let choices: Vec<_> = list
                .as_array()
                .ok_or(Error::Invalid)?
                .iter()
                .filter(|v| **v != "")
                .collect();
            Ok(json!({"type":"string","enum":choices}))
        };
        match self.engine {
            Engine::Responses | Engine::Images => {
                let choices = self.choices()?;
                fields["size"] = json!({"type":"string","description":"WIDTHxHEIGHT or auto"});
                fields["quality"] = values(&choices["quality"])?;
                fields["background"] =
                    json!({"type":"string","enum":["auto","opaque","transparent"]});
                fields["output_format"] = values(&choices["format"])?;
                if self.engine == Engine::Responses {
                    fields["output_format"]["enum"]
                        .as_array_mut()
                        .ok_or(Error::Invalid)?
                        .push(json!("gif"));
                    fields["frame_count"] =
                        json!({"type":"integer","minimum":2,"maximum":16,"description":"GIF only"});
                    fields["frame_duration_ms"] = json!({"type":"integer","minimum":20,"maximum":2000,"description":"GIF only"});
                }
            }
            Engine::Gemini => {
                let choices = self.choices()?;
                fields["image_size"] = json!({"type":"string","description":"1K, 2K, 4K, 8K or WIDTHxHEIGHT (512–2048 per side); omit aspect_ratio for custom dimensions."});
                fields["aspect_ratio"] = values(&choices["aspect"])?;
                fields["background"] =
                    json!({"type":"string","enum":["auto","opaque","transparent"]});
                fields["output_format"] = json!({"type":"string","enum":["png","jpeg"]});
                fields["thinking_level"] =
                    json!({"type":"string","enum":["minimal","medium","high"]});
            }
            Engine::Novelai | Engine::Comfly => {
                fields["size"] = json!({"type":"string","description":"WIDTHxHEIGHT"});
                fields["seed"] = json!({"type":"integer","minimum":0,"maximum":u32::MAX});
                let inputs = if self.engine == Engine::Comfly {
                    let graph: Value =
                        serde_json::from_str(self.workflow.trim_start_matches('\u{feff}'))
                            .map_err(|_| Error::Invalid)?;
                    let mapping = resolve(&graph, &self.nodes)?;
                    if mapping.get("negative").is_some() {
                        fields["negative"] = string.clone();
                    }
                    let id = mapping["seed"]["node"].as_str().ok_or(Error::Invalid)?;
                    Some(graph[id]["inputs"].clone())
                } else {
                    fields["negative"] = string.clone();
                    None
                };
                for (name, key) in SAMPLING {
                    if self.engine == Engine::Novelai
                        && self.model == MEDIUM
                        && matches!(name, "steps" | "sampler")
                    {
                        continue;
                    }
                    if let Some(node) = &inputs
                        && !node
                            .get(key)
                            .is_some_and(|v| v.is_number() || v.is_string())
                    {
                        continue;
                    }
                    fields[name] = match name {
                        "steps" => json!({"type":"integer","minimum":1}),
                        "cfg" => json!({"type":"number","minimum":0}),
                        _ => string.clone(),
                    };
                }
            }
        }
        Ok(
            json!({"type":"object","properties":fields,"required":["prompt"],"additionalProperties":false}),
        )
    }

    pub fn controls(&self, endpoint: &str) -> Result<Value> {
        let mut fields = match self.choices() {
            Ok(options) => options,
            Err(Error::Invalid) if self.engine == Engine::Comfly => {
                let mut draft = self.clone();
                draft.workflow.clear();
                let mut options = draft.choices()?;
                options["bad_graph"] = json!(true);
                options
            }
            Err(error) => return Err(error),
        };
        fields["custom_size"] = json!(self.engine != Engine::Gemini);
        fields["catalog"] = json!(matches!(
            self.engine,
            Engine::Gemini | Engine::Images | Engine::Responses
        ));
        match self.engine {
            Engine::Gemini => {
                fields["route"] = match self.google_hint(endpoint) {
                    Ok(hint) => hint,
                    Err(Error::Invalid) => Value::Null,
                    Err(error) => return Err(error),
                }
            }
            Engine::Responses => fields["main_model"] = json!(true),
            Engine::Comfly => fields["workflow"] = json!(true),
            Engine::Novelai if self.model == MEDIUM => {
                fields["steps"] = json!(MEDIUM_STEPS);
                fields["fixed_sampler"] = json!(MEDIUM_SAMPLER);
            }
            _ => (),
        }
        Ok(fields)
    }

    pub fn choices(&self) -> Result<Value> {
        Ok(match self.engine {
            Engine::Responses | Engine::Images => {
                let mut options = json!({
                    "size":["auto","1024x1024","1536x1024","1024x1536"],
                    "quality":["auto","low","medium","high"],
                    "background":["","opaque","transparent"],"format":["","png","jpeg","webp"]
                });
                if self.engine == Engine::Responses {
                    options["quality"] = json!(["auto", "low", "medium", "high", "xhigh", "max"]);
                }
                options
            }
            Engine::Gemini => json!({
                "aspect":["","1:1","2:3","3:2","3:4","4:3","4:5","5:4","9:16","16:9","21:9","1:4","4:1","1:8","8:1"],
                "size":["","1K","2K","4K","8K"],"background":["","opaque","transparent"]
            }),
            Engine::Novelai => json!({
                "model":["nai-diffusion-5-full",MEDIUM,"nai-diffusion-5-curated","nai-diffusion-4-5-full",
                    "nai-diffusion-4-5-curated","nai-diffusion-4-full",V3,FURRY_V3],
                "sampler":["k_euler_ancestral","k_euler","k_dpmpp_2m","k_dpmpp_2s_ancestral","k_dpmpp_sde","ddim"],
                "scheduler":["native","karras","exponential","polyexponential"],
                "size":["832x1216","1216x832","1024x1024","768x1280","1280x768"]
            }),
            Engine::Comfly => {
                let mut options = json!({"size":["1024x1024","832x1216","1216x832","768x1344","1344x768","512x512"]});
                if !self.workflow.trim().is_empty() {
                    let graph: Value =
                        serde_json::from_str(self.workflow.trim_start_matches('\u{feff}'))
                            .map_err(|_| Error::Invalid)?;
                    let mut nodes = graph
                        .as_object()
                        .ok_or(Error::Invalid)?
                        .iter()
                        .filter(|(_, v)| v["inputs"].is_object())
                        .collect::<Vec<_>>();
                    if nodes.is_empty() {
                        return Err(Error::Invalid);
                    }
                    nodes.sort_by_key(|(id, _)| id.parse::<u64>().unwrap_or(u64::MAX));
                    for (role, keys) in ROLES {
                        let candidates = nodes
                            .iter()
                            .filter(|(_, v)| target(role, keys, v).is_some())
                            .map(|(id, node)| {
                                let label = node["_meta"]["title"]
                                    .as_str()
                                    .filter(|s| !s.is_empty())
                                    .or_else(|| node["class_type"].as_str())
                                    .unwrap_or_default();
                                json!({"id":id,"title":label})
                            })
                            .collect::<Vec<_>>();
                        options["roles"][role] = json!(candidates);
                    }
                }
                options
            }
        })
    }
}

/// The callable fields are the same ones advertised for this installed profile.
pub(super) fn check(spec: &Value, parameters: &Value) -> Result<()> {
    for (key, value) in spec.as_object().ok_or(Error::Invalid)? {
        let field = parameters["properties"].get(key).ok_or(Error::Invalid)?;
        match field["type"].as_str() {
            Some("string") if value.as_str().is_some_and(|s| !s.trim().is_empty()) => {
                if field["enum"]
                    .as_array()
                    .is_some_and(|choices| !choices.contains(value))
                {
                    return Err(Error::Invalid);
                }
            }
            Some("integer") if value.is_u64() => {
                let number = value.as_u64().ok_or(Error::Invalid)?;
                if field["minimum"].as_u64().is_some_and(|min| number < min)
                    || field["maximum"].as_u64().is_some_and(|max| number > max)
                {
                    return Err(Error::Invalid);
                }
            }
            Some("number") if value.as_f64().is_some_and(|n| n.is_finite() && n >= 0.) => (),
            _ => return Err(Error::Invalid),
        }
    }
    Ok(())
}

pub(super) fn resolve(graph: &Value, raw: &str) -> Result<Value> {
    let mut map: Value = serde_json::from_str(raw).map_err(|_| Error::Invalid)?;
    let mut writes = HashSet::new();
    for (role, keys) in ROLES {
        if role == "negative" && map.get(role).is_none() {
            continue;
        }
        let entry = &map[role];
        let node = entry
            .as_str()
            .or_else(|| entry["node"].as_str())
            .ok_or(Error::Invalid)?;
        let input = target(role, keys, &graph[node]).ok_or(Error::Invalid)?;
        if role != "save_image" {
            if !writes.insert((node.to_string(), input)) {
                return Err(Error::Invalid);
            }
            map[role] = json!({"node":node,"input":input});
        }
    }
    Ok(map)
}
