use crate::{Credential, Error, Grant, Home, Result, Target};
use rusqlite::{Connection, OptionalExtension, params};
use serde::{Deserialize, Serialize};
use std::collections::HashSet;

/// Reasoning intensity requested from a reasoning-capable model.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReasoningEffort {
    Off,
    Auto,
    Low,
    Medium,
    High,
    Xhigh,
}

impl ReasoningEffort {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Off => "off",
            Self::Auto => "auto",
            Self::Low => "low",
            Self::Medium => "medium",
            Self::High => "high",
            Self::Xhigh => "xhigh",
        }
    }

    pub fn is_enabled(self) -> bool {
        matches!(self, Self::Low | Self::Medium | Self::High | Self::Xhigh)
    }
}

/// Only finite values enter the model; keep the value the editor saved.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Temperature(u64);

impl Temperature {
    pub fn from_hundredths(value: u16) -> Result<Self> {
        if value > 200 {
            return Err(Error::Invalid);
        }
        Ok(Self((f64::from(value) / 100.0).to_bits()))
    }

    pub fn as_f64(self) -> f64 {
        f64::from_bits(self.0)
    }
}

impl Serialize for Temperature {
    fn serialize<S: serde::Serializer>(
        &self,
        serializer: S,
    ) -> std::result::Result<S::Ok, S::Error> {
        serializer.serialize_f64(self.as_f64())
    }
}

impl<'de> Deserialize<'de> for Temperature {
    fn deserialize<D: serde::Deserializer<'de>>(
        deserializer: D,
    ) -> std::result::Result<Self, D::Error> {
        let value = f64::deserialize(deserializer)?;
        if !value.is_finite() || !(0.0..=2.0).contains(&value) {
            return Err(serde::de::Error::custom("temperature out of range"));
        }
        Ok(Self(value.to_bits()))
    }
}

/// Per-request model generation settings copied from the selected preset.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Settings {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_output: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning_effort: Option<ReasoningEffort>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub temperature: Option<Temperature>,
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub reasoning: bool,
}

/// A relay prefix is not the selected model. Both the journal projection
/// and the two wire adapters must agree about this replay requirement.
pub fn is_deepseek(model: &str) -> bool {
    model
        .rsplit('/')
        .next()
        .is_some_and(|part| part.to_ascii_lowercase().contains("deepseek"))
}

impl Settings {
    pub fn needs_tool_thinking(&self, model: &str, has_tools: bool) -> bool {
        has_tools
            && is_deepseek(model)
            && !(self.reasoning && self.reasoning_effort == Some(ReasoningEffort::Off))
    }

    pub fn is_default(&self) -> bool {
        self.max_output.is_none()
            && self.reasoning_effort.is_none()
            && self.temperature.is_none()
            && !self.reasoning
    }
}

/// Editable record identity is independent of the model name sent on the wire.
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ModelRecord {
    pub id: String,
    pub display_name: String,
}
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Preset {
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub record: Option<ModelRecord>,
    /// Window and output reserve use the same unit. The Android editor uses
    /// tokens, while byte-constrained runtimes specify the exact byte budget.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub token_budget: bool,
    pub window: usize,
    pub reserve: usize,
    pub tools: bool,
    pub reasoning: bool,
    #[serde(default)]
    pub vision: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_output: Option<u32>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reasoning_effort: Option<ReasoningEffort>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub temperature: Option<Temperature>,
}

impl Preset {
    // With an inherited switch DeepSeek may stream reasoning even when a
    // manually configured preset does not advertise a thinking control.
    pub(super) fn accepts_reasoning(&self) -> bool {
        self.reasoning || is_deepseek(&self.name)
    }

    const BYTES: usize = 335;
    const TOKENS: usize = 100;

    pub(crate) fn units(&self, bytes: usize) -> usize {
        if !self.token_budget {
            return bytes;
        }
        (((bytes as u128 + 1) * Self::TOKENS as u128).div_ceil(Self::BYTES as u128)) as usize
    }

    pub(super) fn bytes(&self, units: usize) -> usize {
        if !self.token_budget {
            return units;
        }
        let bytes = (units as u128 * Self::BYTES as u128 / Self::TOKENS as u128).saturating_sub(1);
        usize::try_from(bytes).unwrap_or(usize::MAX)
    }

    pub(super) fn input_bytes(&self) -> usize {
        self.bytes(self.window.saturating_sub(self.reserve))
    }

    pub fn settings(&self) -> Settings {
        Settings {
            max_output: self.max_output,
            reasoning_effort: self.reasoning.then_some(self.reasoning_effort).flatten(),
            temperature: self.temperature,
            reasoning: self.reasoning,
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Service {
    pub id: String,
    pub revision: i64,
    pub models: Vec<Preset>,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub struct Selection {
    pub revision: i64,
    pub service: String,
    pub model: Preset,
}

/// Read the assistant's choice and authority under the same home lock.
/// A later permission change must invalidate an older permission editor.
#[derive(Debug, Serialize)]
pub struct Composer {
    pub revision: i64,
    pub selected: Option<Selection>,
    pub policy: i64,
    pub mode: crate::channels::ApprovalMode,
    pub writable: bool,
    pub history_epoch: i64,
    pub input_limit: usize,
    pub trigger: Option<usize>,
}

fn load(db: &Connection, id: &str) -> Result<Service> {
    let (revision, json): (i64, String) = db
        .query_row(
            "SELECT revision,presets FROM chat_services WHERE id=? AND presets IS NOT NULL",
            [id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()?
        .ok_or(Error::Missing)?;
    Ok(Service {
        id: id.to_owned(),
        revision,
        models: serde_json::from_str(&json).map_err(|_| Error::Storage)?,
    })
}

fn preset(db: &Connection, service: &str, model: &str) -> Result<Preset> {
    load(db, service)?
        .models
        .into_iter()
        .find(|m| m.name == model)
        .ok_or(Error::Missing)
}

pub(super) fn preset_for(
    db: &Connection,
    service: &str,
    revision: i64,
    model: &str,
) -> Result<Option<Selection>> {
    let loaded = match load(db, service) {
        Ok(svc) if svc.revision == revision => svc,
        Ok(_) | Err(Error::Missing) => return Ok(None),
        Err(error) => return Err(error),
    };
    Ok(loaded
        .models
        .into_iter()
        .find(|m| m.name == model)
        .map(|preset| Selection {
            revision,
            service: service.to_owned(),
            model: preset,
        }))
}

fn current(db: &Connection, assistant: &str) -> Result<(i64, Option<Selection>)> {
    let entry = db
        .query_row(
            "SELECT revision,service,model,effort FROM chat_selection WHERE assistant=?",
            [assistant],
            |r| {
                Ok((
                    r.get::<_, i64>(0)?,
                    r.get::<_, Option<String>>(1)?,
                    r.get::<_, Option<String>>(2)?,
                    r.get::<_, Option<String>>(3)?,
                ))
            },
        )
        .optional()?;
    match entry {
        Some((revision, Some(service), Some(name), effort)) => {
            let mut model = preset(db, &service, &name)?;
            if let Some(saved) = effort
                && model.reasoning
            {
                model.reasoning_effort =
                    Some(serde_json::from_str(&saved).map_err(|_| Error::Storage)?);
            }
            Ok((
                revision,
                Some(Selection {
                    revision,
                    model,
                    service,
                }),
            ))
        }
        Some((revision, None, None, None)) => Ok((revision, None)),
        None => Ok((0, None)),
        _ => Err(Error::Storage),
    }
}

pub(crate) fn selection(db: &Connection, assistant: &str) -> Result<Option<Selection>> {
    Ok(current(db, assistant)?.1)
}

pub(crate) fn bind_turn_model(
    db: &Connection,
    run: i64,
    revision: i64,
    service: &str,
    model: &str,
) -> Result<()> {
    db.execute(
        "INSERT INTO chat_turns(run,root,selection,service,model) VALUES (?1,?1,?2,?3,?4)",
        params![run, revision, service, model],
    )?;
    Ok(())
}

pub(crate) fn bind_turn(
    db: &Connection,
    assistant: &str,
    run: i64,
    requires_model: bool,
) -> Result<()> {
    let Some(chosen) = selection(db, assistant)? else {
        // Only an assistant created for the document path can work without a model.
        if requires_model
            || !db
                .prepare(
                    "SELECT 1 FROM assistants a WHERE id=? AND has_source=1
              AND NOT EXISTS(SELECT 1 FROM chat_selection WHERE assistant=a.id)",
                )?
                .exists([assistant])?
        {
            return Err(Error::Missing);
        }
        return Ok(());
    };
    bind_turn_model(
        db,
        run,
        chosen.revision,
        &chosen.service,
        &chosen.model.name,
    )
}

fn valid_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 256
        && value.trim() == value
        && !value.chars().any(char::is_control)
}

pub(crate) fn conditions(db: &Connection, assistant: &str) -> Result<(i64, bool, i64)> {
    Ok(db.query_row(
        "SELECT a.policy + coalesce(m.revision,0), a.writable, a.history_epoch
         FROM assistants a LEFT JOIN ch_modes m ON m.assistant=a.id
         WHERE a.id=?",
        [assistant],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )?)
}

impl Home {
    /// Model adapters and credentials are host resources, not serialized service fields.
    pub fn register_service(&self, owner: &Credential, service: &Service) -> Result<()> {
        self.register_service_with(owner, service, || Ok(()))
    }

    /// Stage a new host connection after validation but before publishing
    /// the service revision. The stage must not reenter the home.
    pub fn register_service_with(
        &self,
        owner: &Credential,
        service: &Service,
        stage: impl FnOnce() -> Result<()>,
    ) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut names = HashSet::new();
        let mut records = HashSet::new();
        if !valid_id(&service.id)
            || service.revision < 1
            || service.models.len() > 1024
            || service.models.iter().any(|p| {
                !valid_id(&p.name)
                    || !names.insert(&p.name)
                    || p.window > 8 << 20
                    || p.reserve == 0
                    || p.window == 0
                    || (!p.token_budget && p.reserve >= p.window)
                    || p.record
                        .as_ref()
                        .is_some_and(|r| !valid_id(&r.id) || !records.insert(&r.id))
                    || p.max_output.is_some_and(|n| n == 0 || n > 1_048_576)
                    || (p.record.is_none()
                        && p.reasoning_effort.is_some_and(ReasoningEffort::is_enabled)
                        && !p.reasoning)
            })
        {
            return Err(Error::Invalid);
        }
        let tx = state.db.transaction()?;
        let old = match load(&tx, &service.id) {
            Ok(v) => Some(v),
            Err(Error::Missing) if !service.models.is_empty() => None,
            Err(Error::Missing) => return Err(Error::Invalid),
            Err(e) => return Err(e),
        };
        let payload = serde_json::to_string(&service.models).map_err(|_| Error::Invalid)?;
        if tx.execute(
            "INSERT INTO chat_services(id,revision,presets) VALUES (?1,?2,?3)
            ON CONFLICT(id) DO UPDATE SET revision=?2,presets=?3 WHERE revision<?2",
            params![service.id, service.revision, payload],
        )? == 0
        {
            return match load(&tx, &service.id) {
                Ok(old) if old == *service => Ok(()),
                Ok(_) | Err(Error::Missing) => Err(Error::Stale),
                Err(error) => Err(error),
            };
        }
        // Changing the request name follows the same editor record. Reusing
        // a name for a new record must never silently redirect an old chat.
        if let Some(old) = old {
            let mut replacements = std::collections::HashMap::new();
            for prior in old.models {
                let next = service
                    .models
                    .iter()
                    .find(|p| match (&prior.record, &p.record) {
                        (Some(a), Some(b)) => a.id == b.id,
                        (None, None) => p.name == prior.name,
                        _ => false,
                    });
                if let Some(next) = next {
                    replacements.insert(prior.name, &next.name);
                }
            }
            let changes = serde_json::to_string(&replacements).map_err(|_| Error::Invalid)?;
            tx.execute(
                "UPDATE chat_selection SET revision=revision+1,
                service=CASE WHEN model IN (SELECT key FROM json_each(?1)) THEN service END,
                effort=CASE WHEN model IN (SELECT key FROM json_each(?1)) THEN effort END,
                model=(SELECT value FROM json_each(?1) WHERE key=chat_selection.model)
                WHERE service=?2",
                params![changes, service.id],
            )?;
        }
        stage()?;
        tx.commit()?;
        state.compression.service_changed(&service.id);
        Ok(())
    }

    /// Retiring clears the presets, but a reused name must still advance the revision.
    pub fn service_definition(
        &self,
        owner: &Credential,
        id: &str,
    ) -> Result<(i64, Option<Service>)> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let row = state
            .db
            .query_row(
                "SELECT revision,presets IS NOT NULL FROM chat_services WHERE id=?",
                [id],
                |r| Ok((r.get::<_, i64>(0)?, r.get::<_, bool>(1)?)),
            )
            .optional()?;
        match row {
            None => Ok((0, None)),
            Some((revision, false)) => Ok((revision, None)),
            Some((revision, true)) => Ok((revision, Some(load(&state.db, id)?))),
        }
    }

    pub fn services(&self, owner: &Credential) -> Result<Vec<Service>> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let mut stmt = state
            .db
            .prepare("SELECT id FROM chat_services WHERE presets IS NOT NULL ORDER BY id")?;
        stmt.query_map([], |r| r.get::<_, String>(0))?
            .map(|id| load(&state.db, &id?))
            .collect()
    }

    pub fn retire_service(&self, owner: &Credential, id: &str, revision: i64) -> Result<()> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        let tx = state.db.transaction()?;
        if tx.execute("UPDATE chat_services SET presets=NULL WHERE id=? AND revision=? AND presets IS NOT NULL",params![id,revision])?!=1 {
            return Err(Error::Stale);
        }
        tx.execute(
            "UPDATE chat_selection SET revision=revision+1,service=NULL,model=NULL,effort=NULL WHERE service=?",
            [id],
        )?;
        tx.commit()?;
        state.compression.service_changed(id);
        Ok(())
    }

    pub fn model_selection(
        &self,
        owner: &Credential,
        target: &Target,
    ) -> Result<(i64, Option<Selection>)> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        current(&state.db, &target.assistant)
    }

    pub fn composer(&self, owner: &Credential, target: &Target) -> Result<Composer> {
        let mut state = self.state()?;
        let db = &state.db;
        Grant::owner(db, owner)?;
        self.check_target(db, target)?;
        let who = &target.assistant;
        let (revision, selected) = current(db, who)?;
        let (policy, writable, history_epoch) = conditions(db, who)?;
        let mode = crate::channels::approval_mode(db, who)?;
        let input_limit = selected.as_ref().map_or(0, |selection| {
            selection
                .model
                .window
                .saturating_sub(selection.model.reserve)
        });
        let preference = super::compact::preference(state.device(self)?)?;
        let trigger = selected
            .as_ref()
            .and_then(|selection| super::compact::threshold(&selection.model, preference.percent));
        Ok(Composer {
            revision,
            selected,
            policy,
            writable,
            history_epoch,
            mode,
            input_limit,
            trigger,
        })
    }

    /// Snapshot of the assistant's execution settings (including approval mode)
    /// and history revision shown alongside the model selector, so stale windows
    /// refuse new sends.
    pub fn chat_preconditions(
        &self,
        owner: &Credential,
        target: &Target,
    ) -> Result<(i64, bool, i64)> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        conditions(&state.db, &target.assistant)
    }

    /// The context ring changes one chat, never the shared service preset.
    pub fn select_effort(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        effort: ReasoningEffort,
    ) -> Result<i64> {
        let state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        crate::work::all_idle(&state.db, &target.assistant)?;
        let chosen = selection(&state.db, &target.assistant)?.ok_or(Error::Missing)?;
        if chosen.revision != expected {
            return Err(Error::Stale);
        }
        if !chosen.model.reasoning {
            return Err(Error::Invalid);
        }
        let saved = serde_json::to_string(&effort).map_err(|_| Error::Invalid)?;
        let revision = expected.checked_add(1).ok_or(Error::Invalid)?;
        state.db.execute(
            "UPDATE chat_selection SET revision=?,effort=? WHERE assistant=?",
            params![revision, saved, target.assistant],
        )?;
        Ok(revision)
    }

    pub fn select_model(
        &self,
        owner: &Credential,
        target: &Target,
        expected: i64,
        service: &str,
        model: &str,
    ) -> Result<i64> {
        let mut state = self.state()?;
        Grant::owner(&state.db, owner)?;
        self.check_target(&state.db, target)?;
        let chosen = preset(&state.db, service, model)?;
        // An owner's change waits for the current turn; retiring a service does not.
        crate::work::all_idle(&state.db, &target.assistant)?;
        let revision = expected.checked_add(1).ok_or(Error::Invalid)?;
        // The editor supplies an initial level, not a live setting shared by
        // all assistants that use this service. Reselecting keeps the slider.
        let effort = chosen
            .settings()
            .reasoning_effort
            .map(|level| serde_json::to_string(&level))
            .transpose()
            .map_err(|_| Error::Invalid)?;
        if state.db.execute(
            "INSERT INTO chat_selection(assistant,revision,service,model,effort)
            SELECT ?1,?2,?3,?4,?6 WHERE ?5=0 OR EXISTS(SELECT 1 FROM chat_selection WHERE assistant=?1)
            ON CONFLICT(assistant) DO UPDATE SET revision=?2,service=?3,model=?4,
            effort=CASE WHEN service=?3 AND model=?4 THEN effort ELSE ?6 END WHERE revision=?5",
            params![target.assistant, revision, service, model, expected, effort],
        )? != 1
        {
            return Err(Error::Stale);
        }
        state.compression.reset(&target.assistant);
        Ok(revision)
    }
}
