//! Owner's image profile. Auth, retries and destination are not model input.
mod choices;
mod input;
mod novel;
mod output;
mod routes;
pub use choices::{AddressHint, DrawingControls, FixedSampling, WorkflowNode};
use dalapp_kernel::{Error, Result};
pub use input::Upload;
pub use routes::image_route;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Engine {
    Images,
    Responses,
    Gemini,
    Novelai,
    Comfly,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Profile {
    pub engine: Engine,
    pub model: String,
    #[serde(default)]
    pub main_model: String,
    #[serde(default)]
    pub size: String,
    #[serde(default)]
    pub background: String,
    #[serde(default)]
    pub quality: String,
    #[serde(default)]
    pub format: String,
    #[serde(default)]
    pub aspect: String,
    #[serde(default)]
    pub sampler: String,
    #[serde(default)]
    pub scheduler: String,
    #[serde(default)]
    pub steps: String,
    #[serde(default)]
    pub cfg: String,
    #[serde(default)]
    pub workflow: String,
    #[serde(default)]
    pub nodes: String,
}

impl Profile {
    pub fn stream(&self) -> bool {
        self.engine == Engine::Novelai
            && matches!(
                self.model.as_str(),
                "nai-diffusion-5-full" | choices::MEDIUM | "nai-diffusion-5-curated"
            )
    }

    fn sampling(&self, spec: &Value) -> Result<(u32, u32, u32)> {
        let dimensions = spec["size"].as_str().unwrap_or(&self.size);
        let (w, h) = dimensions.split_once('x').ok_or(Error::Invalid)?;
        let size = |s: &str| {
            s.parse::<u32>()
                .ok()
                .filter(|n| *n > 0)
                .ok_or(Error::Invalid)
        };
        let seed = if let Some(value) = spec.get("seed") {
            value
                .as_u64()
                .and_then(|v| u32::try_from(v).ok())
                .ok_or(Error::Invalid)?
        } else {
            getrandom::u32().map_err(|_| Error::Random)?
        };
        Ok((size(w)?, size(h)?, seed))
    }

    fn novel(&self, spec: &Value, prompt: &str) -> Result<Value> {
        let (w, h, seed) = self.sampling(spec)?;
        let medium = self.model == choices::MEDIUM;
        let steps = if medium {
            choices::MEDIUM_STEPS
        } else {
            spec["steps"]
                .as_u64()
                .or_else(|| self.steps.parse().ok())
                .filter(|n| *n >= 1)
                .ok_or(Error::Invalid)?
        };
        let cfg = spec["cfg"]
            .as_f64()
            .or_else(|| self.cfg.parse().ok())
            .filter(|f| f.is_finite() && *f >= 0.)
            .ok_or(Error::Invalid)?;
        let sampler = if medium {
            choices::MEDIUM_SAMPLER
        } else {
            spec["sampler"].as_str().unwrap_or(&self.sampler)
        };
        let scheduler = spec["scheduler"].as_str().unwrap_or(&self.scheduler);
        let negative = spec["negative"].as_str().unwrap_or("");
        let v5 = self.stream();
        let mut p = json!({"width":w,"height":h,"scale":cfg,"seed":seed,"sampler":sampler,"noise_schedule":scheduler,
            "steps":steps,"n_samples":1,"dynamic_thresholding":false,"negative_prompt":negative});
        if matches!(self.model.as_str(), choices::V3 | choices::FURRY_V3) {
            p["ucPreset"] = json!(0);
            p["sm"] = json!(false);
            p["sm_dyn"] = json!(false);
            return Ok(
                json!({"action":"generate","input":prompt,"model":self.model,"parameters":p}),
            );
        }
        let versioned = json!({
            "params_version":if v5{4}else{3},"autoSmea":false,"cfg_rescale":0,"controlnet_strength":1,
            "legacy":false,"legacy_v3_extend":false,"use_coords":v5,"legacy_uc":false,
            "normalize_reference_strength_multiple":true,"deliberate_euler_ancestral_bug":false,
            "prefer_brownian":true,"image_format":"png","characterPrompts":[],
            "v4_prompt":{"caption":{"base_caption":prompt,"char_captions":[]},"use_coords":v5,"use_order":true},
            "v4_negative_prompt":{"caption":{"base_caption":negative,"char_captions":[]},"legacy_uc":false}});
        let extra = if v5 {
            json!({"ucPresetId":"none","qualityPresetId":"none","stream":"msgpack","straight_alpha":true,
            "add_original_image":true,"inpaintImg2ImgStrength":1})
        } else {
            json!({"ucPreset":0,"qualityToggle":true,"skip_cfg_above_sigma":null})
        };
        for block in [versioned, extra] {
            let Value::Object(fields) = block else {
                return Err(Error::Invalid);
            };
            p.as_object_mut().ok_or(Error::Invalid)?.extend(fields);
        }
        let mut doc = json!({"action":"generate","input":prompt,"model":self.model,"parameters":p});
        if v5 {
            doc["use_new_shared_trial"] = json!(true);
        }
        Ok(doc)
    }

    pub fn output_node(&self) -> Result<String> {
        let map: Value = serde_json::from_str(&self.nodes).map_err(|_| Error::Invalid)?;
        map["save_image"]
            .as_str()
            .filter(|id| !id.is_empty())
            .map(str::to_owned)
            .ok_or(Error::Invalid)
    }

    fn graph(&self, spec: &Value, prompt: &str) -> Result<Value> {
        let mut graph: Value = serde_json::from_str(self.workflow.trim_start_matches('\u{feff}'))
            .map_err(|_| Error::Invalid)?;
        let map = choices::resolve(&graph, &self.nodes)?;
        let (w, h, seed) = self.sampling(spec)?;
        if !graph[&self.output_node()?]["inputs"].is_object() {
            return Err(Error::Invalid);
        }
        let mut update = |role: &str, default: &str, value: Value| -> Result<()> {
            let entry = &map[role];
            let node = entry
                .as_str()
                .or_else(|| entry["node"].as_str())
                .ok_or(Error::Invalid)?;
            let input = if default == "seed" || role != "seed" {
                entry["input"].as_str().unwrap_or(default)
            } else {
                default
            };
            let inputs = graph
                .get_mut(node)
                .and_then(|g| g.get_mut("inputs"))
                .ok_or(Error::Invalid)?;
            let key = if input == "seed" && inputs.get(input).is_none() {
                "noise_seed"
            } else {
                input
            };
            let field = inputs.get_mut(key).ok_or(Error::Invalid)?;
            if !(field.is_number() || field.is_string() || field.is_boolean()) {
                return Err(Error::Invalid);
            }
            *field = value;
            Ok(())
        };
        update("positive", "text", json!(prompt))?;
        if let Some(negative) = spec["negative"].as_str().filter(|s| !s.is_empty()) {
            update("negative", "text", json!(negative))?;
        }
        update("width", "width", json!(w))?;
        update("height", "height", json!(h))?;
        update("seed", "seed", json!(seed))?;
        for (name, key) in choices::SAMPLING {
            if let Some(v) = spec.get(name) {
                if !v.is_number() && !v.is_string() {
                    return Err(Error::Invalid);
                }
                update("seed", key, v.clone())?;
            }
        }
        Ok(json!({"prompt":graph}))
    }

    pub fn output_options(&self, spec: &Value) -> Result<Value> {
        if matches!(self.engine, Engine::Comfly | Engine::Novelai) {
            return Ok(json!({}));
        }
        let field = |k: &str| {
            spec[k]
                .as_str()
                .filter(|v| !v.is_empty())
                .map(str::to_owned)
        };
        let mut options = json!({"model":self.model});
        for (k, default) in [
            ("size", &self.size),
            ("quality", &self.quality),
            ("background", &self.background),
            ("output_format", &self.format),
        ] {
            let value = field(k).unwrap_or_else(|| default.clone());
            if !value.is_empty() && value != "auto" {
                options[k] = json!(value);
            }
        }
        if options["background"] == "transparent"
            && matches!(options["output_format"].as_str(), Some("gif" | "jpeg"))
        {
            if field("background").is_some() {
                return Err(Error::Invalid);
            }
            options
                .as_object_mut()
                .ok_or(Error::Invalid)?
                .remove("background");
        }
        Ok(options)
    }

    fn body(&self, spec: &Value, parameters: &Value, preview: bool) -> Result<Vec<u8>> {
        choices::check(spec, parameters)?;
        let prompt = spec["prompt"]
            .as_str()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or(Error::Invalid)?;
        let field = |k: &str| {
            spec[k]
                .as_str()
                .filter(|v| !v.is_empty())
                .map(str::to_owned)
        };
        let mut options = self.output_options(spec)?;
        let request = match self.engine {
            Engine::Novelai => self.novel(spec, prompt)?,
            Engine::Comfly => self.graph(spec, prompt)?,
            Engine::Images => {
                options["prompt"] = json!(prompt);
                options["n"] = json!(1);
                if !self.model.starts_with("gpt-image") {
                    options["response_format"] = json!("b64_json");
                }
                options
            }
            Engine::Responses => {
                if options["output_format"] == "gif" {
                    if field("size").is_none() {
                        options["size"] = json!("512x512");
                    }
                    for (name, default, min, max) in [
                        ("frame_count", 8, 2, 16),
                        ("frame_duration_ms", 150, 20, 2000),
                    ] {
                        let value = match spec.get(name) {
                            None => default,
                            Some(n) => n
                                .as_u64()
                                .filter(|v| (min..=max).contains(v))
                                .ok_or(Error::Invalid)?,
                        };
                        options[name] = json!(value);
                    }
                } else if spec.get("frame_count").is_some()
                    || spec.get("frame_duration_ms").is_some()
                {
                    return Err(Error::Invalid);
                }
                options["type"] = json!("image_generation");
                options["action"] = json!("generate");
                let mut request = json!({"model":self.main_model,"input":[{"role":"user","content":[{"type":"input_text","text":prompt}]}],
                    "tools":[options],"tool_choice":"required","stream":true});
                if preview {
                    request["max_tool_calls"] = json!(1);
                }
                request
            }
            Engine::Gemini => {
                let mut config = json!({"responseModalities":["IMAGE"]});
                if let Some(size) = field("image_size") {
                    options["size"] = json!(size);
                }
                let custom = options["size"].as_str().is_some_and(|s| s.contains('x'));
                if custom {
                    let (width, height) = options["size"]
                        .as_str()
                        .and_then(|s| s.split_once('x'))
                        .ok_or(Error::Invalid)?;
                    for side in [width, height] {
                        if !side.parse::<u32>().is_ok_and(|n| (512..=2048).contains(&n)) {
                            return Err(Error::Invalid);
                        }
                    }
                    if field("aspect_ratio").is_some() {
                        return Err(Error::Invalid);
                    }
                }
                let aspect = if custom {
                    String::new()
                } else {
                    field("aspect_ratio").unwrap_or_else(|| self.aspect.clone())
                };
                if !aspect.is_empty() {
                    config["imageConfig"]["aspectRatio"] = json!(aspect);
                }
                if options["size"].is_string() {
                    config["imageConfig"]["imageSize"] = options["size"].clone();
                }
                if let Some(v) = options["background"].as_str() {
                    config["imageConfig"]["background"] = json!(v.to_ascii_uppercase());
                }
                if let Some(level) = field("thinking_level") {
                    if !matches!(level.as_str(), "minimal" | "medium" | "high") {
                        return Err(Error::Invalid);
                    }
                    config["thinkingConfig"] =
                        json!({"thinkingLevel":level.to_ascii_uppercase(),"includeThoughts":false});
                }
                if let Some(format) = options["output_format"].as_str() {
                    config["responseFormat"]["image"]["mimeType"] = json!(match format {
                        "png" => "IMAGE_PNG",
                        "jpeg" => "IMAGE_JPEG",
                        _ => return Err(Error::Invalid),
                    });
                }
                json!({"contents":[{"role":"user","parts":[{"text":prompt}]}],"generationConfig":config})
            }
        };
        let bytes = serde_json::to_vec(&request).map_err(|_| Error::Invalid)?;
        if bytes.len()
            > if self.engine == Engine::Comfly {
                1 << 20
            } else {
                32768
            }
        {
            return Err(Error::Budget);
        }
        Ok(bytes)
    }
}
