//! Only images resolved by the kernel can reach an edit endpoint.
use super::{Engine, Profile};
use dalapp_kernel::{Error, Result, resources::ImageReference};
use serde_json::{Value, json};

pub struct Upload {
    pub url: String,
    pub content_type: String,
    pub bytes: Vec<u8>,
}

impl Profile {
    pub fn portrait_policy(&self) -> dalapp_kernel::resources::PortraitPolicy {
        use dalapp_kernel::resources::PortraitPolicy;
        let name = self.model.trim_start_matches("models/");
        let photos = self.reference_limit();
        let people = match self.engine {
            Engine::Gemini if name.starts_with("gemini-2.5-flash-image") => 3,
            Engine::Gemini
                if name.starts_with("gemini-3-pro-image")
                    || name.starts_with("gemini-3.1-pro-image") =>
            {
                5
            }
            Engine::Gemini
                if name.starts_with("gemini-3.1-flash-image")
                    || matches!(name, "gemini-nano-banana-3" | "gemini-nano-banana-2.1") =>
            {
                4
            }
            Engine::Gemini => 0,
            Engine::Novelai
                if self.stream()
                    || matches!(name, "nai-diffusion-4-5-full" | "nai-diffusion-4-5-curated") =>
            {
                return PortraitPolicy {
                    people: 1,
                    photos: 1,
                    novel: true,
                };
            }
            _ => photos,
        };
        PortraitPolicy {
            people,
            photos,
            novel: self.engine == Engine::Novelai,
        }
    }
    pub fn reference_limit(&self) -> usize {
        match self.engine {
            Engine::Gemini
                if self
                    .model
                    .trim_start_matches("models/")
                    .starts_with("gemini-2.5-flash-image") =>
            {
                3
            }
            Engine::Gemini | Engine::Responses => 14,
            Engine::Images
                if self.model.starts_with("gpt-image-") || self.model == "chatgpt-image-latest" =>
            {
                14
            }
            _ => 0,
        }
    }

    pub fn upload(
        &self,
        endpoint: &str,
        spec: &Value,
        parameters: &Value,
        references: &[ImageReference],
        preview: bool,
    ) -> Result<Upload> {
        let mut input = spec.clone();
        let fields = input.as_object_mut().ok_or(Error::Invalid)?;
        let named = fields.remove("reference_names");
        let recent = fields.remove("use_recent_images");
        let depicted = fields.remove("depicted").is_some();
        let mode = fields.remove("portrait_mode");
        let portrait = depicted && mode.as_ref().is_some_and(|m| m == "photos");
        let limit = if portrait {
            self.portrait_policy().photos
        } else {
            self.reference_limit()
        };
        if named.is_some() && recent.is_some()
            || references.len() > limit
            || (portrait || named.is_some() || recent.is_some()) == references.is_empty()
        {
            return Err(Error::Invalid);
        }
        let bytes = self.body(&input, parameters, preview)?;
        let mut output = Upload {
            url: endpoint.to_owned(),
            content_type: "application/json".into(),
            bytes,
        };
        if self.engine == Engine::Novelai {
            return novel_upload(output, references, self.stream());
        }
        if references.is_empty() {
            return Ok(output);
        }
        let mut request: Value =
            serde_json::from_slice(&output.bytes).map_err(|_| Error::Invalid)?;
        match self.engine {
            Engine::Images => return multipart(endpoint, &request, references),
            Engine::Responses => {
                request["tools"][0]["action"] = json!("edit");
                let content = request["input"][0]["content"]
                    .as_array_mut()
                    .ok_or(Error::Invalid)?;
                for image in references {
                    content.push(json!({"type":"input_image","image_url":format!("data:{};base64,{}",image.mime,image.base64())}));
                }
            }
            Engine::Gemini => {
                let parts = request["contents"][0]["parts"]
                    .as_array_mut()
                    .ok_or(Error::Invalid)?;
                let text = parts.pop().ok_or(Error::Invalid)?;
                for image in references {
                    parts.push(json!({"inlineData":{"mimeType":image.mime,"data":image.base64()}}));
                }
                parts.push(text);
            }
            _ => return Err(Error::Invalid),
        }
        output.bytes = serde_json::to_vec(&request).map_err(|_| Error::Invalid)?;
        Ok(output)
    }
}

fn novel_upload(mut upload: Upload, references: &[ImageReference], stream: bool) -> Result<Upload> {
    let portrait = references.first();
    if let Some(image) = portrait {
        if references.len() != 1 || image.mime != "image/png" {
            return Err(Error::Invalid);
        }
        let mut request: Value =
            serde_json::from_slice(&upload.bytes).map_err(|_| Error::Invalid)?;
        let p = &mut request["parameters"];
        let mut id = [0u8; 16];
        getrandom::fill(&mut id).map_err(|_| Error::Random)?;
        id[6] = id[6] & 15 | 64;
        id[8] = id[8] & 63 | 128;
        let key = format!("{:032x}", u128::from_be_bytes(id));
        let key = format!(
            "{}-{}-{}-{}-{}",
            &key[..8],
            &key[8..12],
            &key[12..16],
            &key[16..20],
            &key[20..]
        );
        let data = if stream {
            "director_ref_0".to_owned()
        } else {
            image.base64()
        };
        p["director_reference_images_cached"] = json!([{"cache_secret_key":key,"data":data}]);
        p["director_reference_descriptions"] =
            json!([{"caption":{"base_caption":"character","char_captions":[]},"legacy_uc":false}]);
        p["director_reference_information_extracted"] = json!([1]);
        p["director_reference_strength_values"] = json!([1]);
        p["director_reference_secondary_strength_values"] = json!([0]);
        upload.bytes = serde_json::to_vec(&request).map_err(|_| Error::Invalid)?;
    }
    if stream {
        let boundary = format!(
            "dalapp-{:016x}{:016x}",
            getrandom::u64().map_err(|_| Error::Random)?,
            getrandom::u64().map_err(|_| Error::Random)?
        );
        upload.content_type = format!("multipart/form-data; boundary={boundary}");
        let mut bytes = Vec::new();
        let mut part = |name: &str, mime: &str, data: &[u8]| {
            bytes.extend_from_slice(format!("--{boundary}\r\nContent-Disposition: form-data; name=\"{name}\"; filename=\"blob\"\r\nContent-Type: {mime}\r\n\r\n").as_bytes());
            bytes.extend_from_slice(data);
            bytes.extend_from_slice(b"\r\n");
        };
        part("request", "application/json", &upload.bytes);
        if let Some(image) = portrait {
            part("director_ref_0", "image/png", &image.bytes);
        }
        bytes.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());
        upload.bytes = bytes;
    }
    Ok(upload)
}

fn multipart(endpoint: &str, fields: &Value, images: &[ImageReference]) -> Result<Upload> {
    let url = super::routes::edit_route(endpoint)?;
    let boundary = format!(
        "dalapp-{:016x}{:016x}",
        getrandom::u64().map_err(|_| Error::Random)?,
        getrandom::u64().map_err(|_| Error::Random)?
    );
    let mut bytes = Vec::new();
    for (key, value) in fields.as_object().ok_or(Error::Invalid)? {
        let text = match value {
            Value::String(s) => s.clone(),
            Value::Number(n) => n.to_string(),
            _ => return Err(Error::Invalid),
        };
        bytes.extend_from_slice(
            format!(
                "--{boundary}\r\nContent-Disposition: form-data; name=\"{key}\"\r\n\r\n{text}\r\n"
            )
            .as_bytes(),
        );
    }
    for (i, image) in images.iter().enumerate() {
        let ext = match image.mime.as_str() {
            "image/png" => "png",
            "image/jpeg" => "jpg",
            "image/webp" => "webp",
            _ => return Err(Error::Content),
        };
        bytes.extend_from_slice(format!("--{boundary}\r\nContent-Disposition: form-data; name=\"image[]\"; filename=\"reference-{}.{ext}\"\r\nContent-Type: {}\r\n\r\n",i+1,image.mime).as_bytes());
        bytes.extend_from_slice(&image.bytes);
        bytes.extend_from_slice(b"\r\n");
    }
    bytes.extend_from_slice(format!("--{boundary}--\r\n").as_bytes());
    Ok(Upload {
        url,
        content_type: format!("multipart/form-data; boundary={boundary}"),
        bytes,
    })
}
