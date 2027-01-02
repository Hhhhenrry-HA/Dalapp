use super::{Engine, Profile};
use dalapp_kernel::{Error, Result};
use serde::Serialize;
use serde_json::{Value, json};
use std::collections::{BTreeMap, HashSet};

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

/// Where the owner should point the drawing address for this engine.
#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
pub enum AddressHint {
    /// Gemini: requests go to `path`; `review` when the chosen version
    /// is not the default one.
    Route {
        path: String,
        review: bool,
        default: String,
    },
    /// Gemini: the address cannot be used.
    Invalid,
    Novel,
    /// ComfyUI: a logged-in service address.
    Login,
}

#[derive(Serialize)]
pub struct WorkflowNode {
    pub id: String,
    pub title: String,
}

/// NovelAI's medium model runs with these, and the page cannot change them.
#[derive(Serialize)]
pub struct FixedSampling {
    pub steps: u64,
    pub sampler: String,
}

/// The drawing settings form. A missing list means the control is not shown.
#[derive(Serialize, Default)]
pub struct DrawingControls {
    pub size: Vec<String>,
    pub custom_size: bool,
    pub model: Option<Vec<String>>,
    pub aspect: Option<Vec<String>>,
    pub quality: Option<Vec<String>>,
    pub background: Option<Vec<String>>,
    pub format: Option<Vec<String>>,
    pub sampler: Option<Vec<String>>,
    pub scheduler: Option<Vec<String>>,
    /// ComfyUI workflow nodes each role may be mapped to.
    pub roles: Option<BTreeMap<String, Vec<WorkflowNode>>>,
    pub assignments: Option<BTreeMap<String, String>>,
    /// The model comes from the service's model list.
    pub catalog: bool,
    pub main_model: bool,
    pub workflow: bool,
    pub bad_graph: bool,
    pub fixed: Option<FixedSampling>,
    pub address: Option<AddressHint>,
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
        let values = |list: Option<Vec<String>>| -> Result<Value> {
            let choices: Vec<_> = list
                .ok_or(Error::Invalid)?
                .into_iter()
                .filter(|v| !v.is_empty())
                .collect();
            Ok(json!({"type":"string","enum":choices}))
        };
        match self.engine {
            Engine::Responses | Engine::Images => {
                let choices = self.choices()?;
                fields["size"] = json!({"type":"string","description":"WIDTHxHEIGHT or auto"});
                fields["quality"] = values(choices.quality)?;
                fields["background"] =
                    json!({"type":"string","enum":["auto","opaque","transparent"]});
                fields["output_format"] = values(choices.format)?;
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
                fields["aspect_ratio"] = values(choices.aspect)?;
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

    /// The settings form for this profile. Rust decides which controls
    /// exist; the page only renders them.
    pub fn controls(&self, endpoint: &str) -> Result<DrawingControls> {
        let mut fields = match self.choices() {
            Ok(options) => options,
            Err(Error::Invalid) if self.engine == Engine::Comfly => {
                let mut draft = self.clone();
                draft.workflow.clear();
                let mut options = draft.choices()?;
                options.bad_graph = true;
                options
            }
            Err(error) => return Err(error),
        };
        fields.custom_size = self.engine != Engine::Gemini;
        fields.catalog = matches!(
            self.engine,
            Engine::Gemini | Engine::Images | Engine::Responses
        );
        match self.engine {
            Engine::Gemini => {
                fields.address = Some(match self.google_hint(endpoint) {
                    Ok(route) => route,
                    Err(Error::Invalid) => AddressHint::Invalid,
                    Err(error) => return Err(error),
                })
            }
            Engine::Responses => fields.main_model = true,
            Engine::Comfly => {
                fields.workflow = true;
                fields.assignments =
                    serde_json::from_str::<serde_json::Map<String, Value>>(&self.nodes)
                        .ok()
                        .map(|values| {
                            values
                                .into_iter()
                                .filter_map(|(role, entry)| {
                                    assignment(&entry).map(|id| (role, id.to_owned()))
                                })
                                .collect()
                        });
                fields.address = Some(AddressHint::Login);
            }
            Engine::Novelai => {
                fields.address = Some(AddressHint::Novel);
                if self.model == MEDIUM {
                    fields.fixed = Some(FixedSampling {
                        steps: MEDIUM_STEPS,
                        sampler: MEDIUM_SAMPLER.into(),
                    });
                }
            }
            Engine::Images => (),
        }
        Ok(fields)
    }

    /// Only replace selected roles. An untouched external mapping can carry
    /// adapter-specific input names and must not be reconstructed by the UI.
    pub fn remap(nodes: &str, role: &str, node: String) -> Result<String> {
        if !ROLES.iter().any(|(name, _)| *name == role) { return Err(Error::Invalid); }
        let mut map: serde_json::Map<String, Value> = serde_json::from_str(nodes).map_err(|_| Error::Invalid)?;
        if node.is_empty() && role == "negative" {
            map.remove(role);
        } else if node.is_empty() {
            return Err(Error::Invalid);
        } else {
            map.insert(role.to_owned(), Value::String(node));
        }
        Ok(Value::Object(map).to_string())
    }

    pub(super) fn choices(&self) -> Result<DrawingControls> {
        let list = |items: &[&str]| Some(items.iter().map(|s| (*s).to_owned()).collect());
        let mut options = DrawingControls::default();
        match self.engine {
            Engine::Responses | Engine::Images => {
                options.size =
                    list(&["auto", "1024x1024", "1536x1024", "1024x1536"]).unwrap_or_default();
                options.quality = if self.engine == Engine::Responses {
                    list(&["auto", "low", "medium", "high", "xhigh", "max"])
                } else {
                    list(&["auto", "low", "medium", "high"])
                };
                options.background = list(&["", "opaque", "transparent"]);
                options.format = list(&["", "png", "jpeg", "webp"]);
            }
            Engine::Gemini => {
                options.aspect = list(&[
                    "", "1:1", "2:3", "3:2", "3:4", "4:3", "4:5", "5:4", "9:16", "16:9", "21:9",
                    "1:4", "4:1", "1:8", "8:1",
                ]);
                options.size = list(&["", "1K", "2K", "4K", "8K"]).unwrap_or_default();
                options.background = list(&["", "opaque", "transparent"]);
            }
            Engine::Novelai => {
                options.model = list(&[
                    "nai-diffusion-5-full",
                    MEDIUM,
                    "nai-diffusion-5-curated",
                    "nai-diffusion-4-5-full",
                    "nai-diffusion-4-5-curated",
                    "nai-diffusion-4-full",
                    V3,
                    FURRY_V3,
                ]);
                options.sampler = list(&[
                    "k_euler_ancestral",
                    "k_euler",
                    "k_dpmpp_2m",
                    "k_dpmpp_2s_ancestral",
                    "k_dpmpp_sde",
                    "ddim",
                ]);
                options.scheduler = list(&["native", "karras", "exponential", "polyexponential"]);
                options.size = list(&["832x1216", "1216x832", "1024x1024", "768x1280", "1280x768"])
                    .unwrap_or_default();
            }
            Engine::Comfly => {
                options.size = list(&[
                    "1024x1024",
                    "832x1216",
                    "1216x832",
                    "768x1344",
                    "1344x768",
                    "512x512",
                ])
                .unwrap_or_default();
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
                    let mut roles = BTreeMap::new();
                    for (role, keys) in ROLES {
                        let candidates = nodes
                            .iter()
                            .filter(|(_, v)| target(role, keys, v).is_some())
                            .map(|(id, node)| WorkflowNode {
                                id: (*id).clone(),
                                title: node["_meta"]["title"]
                                    .as_str()
                                    .filter(|s| !s.is_empty())
                                    .or_else(|| node["class_type"].as_str())
                                    .unwrap_or_default()
                                    .to_owned(),
                            })
                            .collect();
                        roles.insert(role.to_owned(), candidates);
                    }
                    options.roles = Some(roles);
                }
            }
        }
        Ok(options)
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

fn assignment(entry: &Value) -> Option<&str> {
    entry.as_str().or_else(|| entry["node"].as_str())
}

pub(super) fn resolve(graph: &Value, raw: &str) -> Result<Value> {
    let mut map: Value = serde_json::from_str(raw).map_err(|_| Error::Invalid)?;
    let mut writes = HashSet::new();
    for (role, keys) in ROLES {
        if role == "negative" && map.get(role).is_none() {
            continue;
        }
        let entry = &map[role];
        let node = assignment(entry).ok_or(Error::Invalid)?;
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
