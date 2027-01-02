//! Binding edits are initiated by the management phone or by a native
//! confirmation, never by a model, a web grant, or a remote shell command.
use super::*;
use crate::{
    commands::Commands,
    connections,
    resources::{self, ResourceSetting, ResourceSpec},
};
use dalapp_kernel::{Target, resources::Kind};
use dalapp_resident::management::settings::{ResourceRemoval, ResourceRevision, ServiceRevision};
use std::collections::BTreeMap;

pub(super) struct Settings {
    pub root: PathBuf,
    pub commands: Commands,
}

impl Settings {
    pub(super) fn use_case(
        &self,
        host: &Resident,
        grant: &Grant,
        data: WebRequest,
    ) -> Result<Value> {
        web::actions::owner_case(host, grant, data, &self.root, false)
    }
    pub(super) fn commands(&self, host: &Resident, assistant: &str) -> Result<Value> {
        host.tool_settings(host.identity(), |res, _| {
            let mut rows = Vec::new();
            for item in res.service_items()? {
                if item.kind == Kind::Command && item.owner.as_deref() == Some(assistant) {
                    rows.push(json!(resources::command_info(
                        &self.root,
                        &item.id,
                        item.revision,
                        &item.name,
                    )?));
                }
            }
            Ok(Value::Array(rows))
        })
    }
    pub(super) fn register(
        &self,
        host: &Resident,
        assistant: String,
        project: String,
        folder: PathBuf,
        name: String,
        script: String,
    ) -> Result<Value> {
        if script.trim().is_empty()
            || script.len() > 8192
            || name.trim().is_empty()
            || !folder.is_absolute()
            || folder.parent().is_none()
        {
            return Err(Error::Invalid);
        }
        let system = std::env::var("SystemRoot").map_err(|_| Error::Missing)?;
        let program = Path::new(&system).join(r"System32\WindowsPowerShell\v1.0\powershell.exe");
        if !program.is_file() {
            return Err(Error::Missing);
        }
        let home = host.identity().to_owned();
        let target = Target {
            home: home.clone(),
            assistant,
        };
        let mut env = BTreeMap::new();
        env.insert("SystemRoot".into(), system);
        for key in [
            "PATH",
            "USERPROFILE",
            "TEMP",
            "TMP",
            "LOCALAPPDATA",
            "APPDATA",
        ] {
            if let Ok(value) = std::env::var(key) {
                env.insert(key.into(), value);
            }
        }
        let binding = ResourceSetting {
            home,
            id: None,
            revision: None,
            kind: Kind::Command,
            name,
            owner: Some(target.clone()),
            grant: vec![target],
            spec: ResourceSpec::Command {
                project,
                program: program.to_str().ok_or(Error::Invalid)?.into(),
                cwd: folder.to_str().ok_or(Error::Invalid)?.into(),
                env,
                args: vec![
                    "-NoProfile".into(),
                    "-NonInteractive".into(),
                    "-Command".into(),
                    script,
                ],
                timeout_ms: 600_000,
                allow_input: false,
            },
        };
        let item = resources::save_live(&self.root, host, binding, &mut self.commands.clone())?;
        Ok(json!(ResourceRevision {
            id: item.id,
            revision: item.revision
        }))
    }
    pub(super) fn forget(
        &self,
        host: &Resident,
        assistant: &str,
        id: &str,
        revision: i64,
    ) -> Result<()> {
        resources::remove_live(
            &self.root,
            host,
            id,
            revision,
            Some(assistant),
            &self.commands,
        )
    }
    pub(super) fn apply(&self, host: &Resident, method: &str, data: Value) -> Result<Value> {
        let (value, runtime) = self.apply_committed(host, method, data)?;
        runtime?;
        self.cleanup(host, method)?;
        Ok(value)
    }

    pub(super) fn apply_committed(
        &self,
        host: &Resident,
        method: &str,
        mut data: Value,
    ) -> Result<(Value, Result<()>)> {
        if !data.is_object() {
            return Err(Error::Invalid);
        }
        data["home"] = json!(host.identity());
        let runtime = match method {
            "configure-service" => connections::publish(
                &self.root,
                host,
                serde_json::from_value(data).map_err(|_| Error::Invalid)?,
            )?,
            "remove-service" => {
                let removal: ServiceRevision =
                    serde_json::from_value(data).map_err(|_| Error::Invalid)?;
                host.remove_service_committed(host.identity(), &removal.service, removal.revision)?
            }
            "configure-resource" => {
                let binding: ResourceSetting =
                    serde_json::from_value(data).map_err(|_| Error::Invalid)?;
                if !matches!(binding.spec, ResourceSpec::Tool(_)) || binding.kind == Kind::Command {
                    return Err(Error::Denied);
                }
                let (item, runtime) = resources::save_live_tool(&self.root, host, binding)?;
                return Ok((
                    json!(ResourceRevision {
                        id: item.id,
                        revision: item.revision
                    }),
                    runtime,
                ));
            }
            "remove-resource" => {
                let removal: ResourceRemoval =
                    serde_json::from_value(data).map_err(|_| Error::Invalid)?;
                resources::remove_live_committed(
                    host,
                    &removal.id,
                    removal.revision,
                    &self.commands,
                )?
            }
            _ => return Err(Error::Denied),
        };
        Ok((Value::Null, runtime))
    }

    pub(super) fn cleanup(&self, host: &Resident, method: &str) -> Result<()> {
        match method {
            "configure-service" | "remove-service" => connections::cleanup(&self.root, host),
            "configure-resource" | "remove-resource" => resources::cleanup_live(&self.root, host),
            _ => Err(Error::Denied),
        }
    }
}
