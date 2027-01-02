//! Keep the owner's proxy path and query on the wire, never in a hint.
use super::{Engine, Profile};
use crate::discovery::is_version_segment;
use dalapp_kernel::{Error, Result};

const GOOGLE_DEFAULT: &str = "/v1beta";
const GENERATE: &str = "/images/generations";
const EDIT: &str = "/images/edits";
const RESPONSES: &str = "/responses";
const NOVEL: &str = "/ai/generate-image";
const NOVEL_STREAM: &str = "/ai/generate-image-stream";
const OP: &str = ":generateContent";

fn parts(address: &str) -> (&str, &str) {
    address.split_once('?').unwrap_or((address, ""))
}

pub fn image_route(base: &str, path: &str) -> String {
    let (prefix, query) = parts(base);
    with_query(format!("{prefix}{path}"), query)
}

fn with_query(mut url: String, query: &str) -> String {
    if !query.is_empty() {
        url.push(if url.contains('?') { '&' } else { '?' });
        url.push_str(query);
    }
    url
}

pub(super) fn edit_route(endpoint: &str) -> Result<String> {
    let (root, query) = parts(endpoint);
    let base = root.strip_suffix(GENERATE).ok_or(Error::Invalid)?;
    Ok(with_query(format!("{base}{EDIT}"), query))
}

impl Profile {
    pub fn api_base(&self, address: &str) -> Result<String> {
        if address.len() > 2048
            || address.contains(['#', '\\'])
            || address.chars().any(|c| c.is_control() || c.is_whitespace())
        {
            return Err(Error::Invalid);
        }
        let (address, query) = parts(address);
        let (_, rest) = address
            .split_once("://")
            .filter(|(scheme, _)| matches!(*scheme, "http" | "https"))
            .ok_or(Error::Invalid)?;
        let host = rest.split('/').next().ok_or(Error::Invalid)?;
        if host.is_empty() || host.contains('@') {
            return Err(Error::Invalid);
        }
        let origin_end = address.len() - rest.len() + host.len();
        let origin = &address[..origin_end];
        let path = address[origin_end..].trim_end_matches('/');
        let suffix = |end: &str| path.strip_suffix(end).unwrap_or(path);
        let path = match self.engine {
            Engine::Images => path.strip_suffix(GENERATE).unwrap_or_else(|| suffix(EDIT)),
            Engine::Responses => suffix(RESPONSES),
            Engine::Gemini => path
                .rsplit_once("/models/")
                .filter(|(_, operation)| {
                    operation.ends_with(OP) || operation.ends_with(":streamGenerateContent")
                })
                .map_or(path, |(p, _)| p),
            Engine::Comfly => suffix("/prompt"),
            Engine::Novelai => [NOVEL_STREAM, NOVEL]
                .iter()
                .find_map(|s| {
                    path.get(path.len().checked_sub(s.len())?..)?
                        .eq_ignore_ascii_case(s)
                        .then(|| &path[..path.len() - s.len()])
                })
                .unwrap_or(path),
        };
        let mut base = format!("{origin}{path}");
        if self.engine == Engine::Gemini && !path.rsplit('/').next().is_some_and(is_version_segment)
        {
            base.push_str(GOOGLE_DEFAULT);
        }
        Ok(with_query(base, query))
    }

    pub(super) fn google_hint(&self, endpoint: &str) -> Result<super::choices::AddressHint> {
        let base = self.api_base(endpoint)?;
        let version = parts(&base).0.rsplit('/').next().ok_or(Error::Invalid)?;
        Ok(super::choices::AddressHint::Route {
            path: format!("/{version}/models/…{OP}"),
            review: version.eq_ignore_ascii_case("v1"),
            default: GOOGLE_DEFAULT.to_owned(),
        })
    }

    pub fn path(&self, base: &str) -> Result<String> {
        if [
            &self.model,
            &self.main_model,
            &self.size,
            &self.background,
            &self.quality,
            &self.format,
            &self.aspect,
        ]
        .iter()
        .any(|s| s.len() > 256 || s.chars().any(char::is_control))
            || (self.engine != Engine::Comfly && self.model.trim().is_empty())
            || (self.engine == Engine::Responses && self.main_model.trim().is_empty())
        {
            return Err(Error::Invalid);
        }
        let base = self.api_base(base)?;
        let suffix = match self.engine {
            Engine::Novelai if self.stream() => NOVEL_STREAM,
            Engine::Novelai => NOVEL,
            Engine::Comfly => {
                self.graph(&serde_json::json!({"seed":0}), "")?;
                return Ok(base);
            }
            Engine::Images => GENERATE,
            Engine::Responses => RESPONSES,
            Engine::Gemini => {
                let name = self.model.trim_start_matches("models/");
                if name.is_empty()
                    || !name
                        .bytes()
                        .all(|c| c.is_ascii_alphanumeric() || b"-_.@/".contains(&c))
                {
                    return Err(Error::Invalid);
                }
                let name = name.replace('/', "%2F");
                return Ok(image_route(&base, &format!("/models/{name}{OP}")));
            }
        };
        Ok(image_route(&base, suffix))
    }
}
