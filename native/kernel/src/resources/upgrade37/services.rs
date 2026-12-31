//! Frozen 37 owner settings. Only ciphertext crosses into the platform reader;
//! neither an old MCP enable bit nor an assistant grant is an import field.
use super::{Credential, Error, Home, Result};
use crate::{
    Grant,
    resources::{Item, Kind, access},
};
use rusqlite::Connection;
use serde_json::Value;
use std::collections::BTreeMap;

pub struct Mcp37 {
    pub name: String,
    pub url: String,
    pub headers: String,
}

#[derive(Default)]
pub struct Services37 {
    pub mcp: Vec<Mcp37>,
    pub web_provider: String,
    pub web_profiles: String,
    pub image_provider: String,
    pub image_profiles: String,
    pub main_model: String,
    pub steps: Option<i64>,
    pub scale: Option<f64>,
    pub sampler: String,
    pub scheduler: String,
    pub workflow: String,
    pub node_map: String,
    pub speech: Option<String>,
    pub rate: Option<f64>,
    pub installations: Option<String>,
    pub roots: BTreeMap<String, String>,
}

impl Services37 {
    pub fn read(
        db: Option<&Connection>,
        prefs: &Value,
        speech: Option<&str>,
        installations: Option<&str>,
    ) -> Result<Self> {
        let mut roots = BTreeMap::new();
        let mcp = if let Some(db) = db {
            if installations.is_some() {
                roots = db
                    .prepare("SELECT id,remoteRootDir FROM ssh_environments")?
                    .query_map([], |row| Ok((row.get(0)?, row.get(1)?)))?
                    .collect::<rusqlite::Result<_>>()?;
            }
            let mut stmt = db.prepare(
                "SELECT name,url,encryptedHeadersJson FROM mcp_servers ORDER BY updatedAt DESC,id",
            )?;
            stmt.query_map([], |row| {
                Ok(Mcp37 {
                    name: row.get(0)?,
                    url: row.get(1)?,
                    headers: row.get(2)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?
        } else {
            Vec::new()
        };
        let text = |key: &str| prefs[key].as_str().unwrap_or_default().to_owned();
        Ok(Self {
            mcp,
            web_provider: text("web_search_provider"),
            web_profiles: text("web_search_profiles"),
            image_provider: text("image_gen_provider"),
            image_profiles: text("image_gen_profiles"),
            main_model: text("image_gen_main_model"),
            steps: prefs["image_gen_nai_steps"].as_i64(),
            scale: prefs["image_gen_nai_scale"].as_f64(),
            sampler: text("image_gen_nai_sampler"),
            scheduler: text("image_gen_nai_scheduler"),
            workflow: text("image_gen_comfly_workflow"),
            node_map: text("image_gen_comfly_node_map"),
            speech: speech.map(str::to_owned),
            rate: prefs["tts_speech_rate"].as_f64(),
            installations: installations.map(str::to_owned),
            roots,
        })
    }

    pub fn is_empty(&self) -> bool {
        self.mcp.is_empty()
            && self.web_profiles.is_empty()
            && self.image_profiles.is_empty()
            && self.speech.is_none()
            && self.rate.is_none()
            && self.installations.is_none()
    }

    // The installation id is also the remote account's directory and owner
    // marker. Never generate a new one for an already installed package.
    pub fn register_installation(
        home: &Home,
        owner: &Credential,
        id: &str,
        name: &str,
        label: &str,
        stage: impl FnOnce(&Item) -> Result<()>,
    ) -> Result<()> {
        if id.len() != 32
            || !id
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(Error::Content);
        }
        let mut state = home.state()?;
        let tx = state.db.transaction()?;
        Grant::owner(&tx, owner)?;
        if tx
            .prepare("SELECT 1 FROM res_items WHERE id=?")?
            .exists([id])?
        {
            return Ok(());
        }
        let item = access::insert_with_id(&tx, id, Kind::Mcp, None, name, label)?;
        stage(&item)?;
        tx.commit()?;
        Ok(())
    }
}
