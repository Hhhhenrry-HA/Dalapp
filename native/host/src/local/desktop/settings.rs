//! Binding edits are initiated by the management phone or by a native
//! confirmation, never by a model, a web grant, or a remote shell command.
use super::*;
use crate::{
    commands::Commands,
    connections,
    resources::{self, ResourceSetting, ResourceSpec},
};
use dalapp_kernel::{Target, resources::Kind};
use std::collections::BTreeMap;

pub(super) struct Settings {
    pub root: PathBuf,
    pub commands: Commands,
}

impl Settings {
    // The local owner and their paired phone see the exact saved script.
    // Resolve only kernel-supplied ids, never an id from the client.
    pub(super) fn use_case(&self, host: &Resident, grant: &Grant, data: &Value) -> Result<Value> {
        let mut result = web::actions::use_case(host, grant, data)?;
        if data["op"] == "approvals" {
            for row in result.as_array_mut().ok_or(Error::Format)? {
                let detail = &mut row["detail"];
                let Some(command) = detail["resources"]
                    .as_array()
                    .and_then(|items| items.iter().find(|i| i["kind"] == "command"))
                else {
                    continue;
                };
                let saved = resources::command_info(
                    &self.root,
                    field(command, "id")?,
                    command["revision"].as_i64().ok_or(Error::Format)?,
                    field(command, "name")?,
                );
                match saved {
                    Ok(info) => detail["command"] = info,
                    Err(Error::Missing | Error::Stale) => detail["unavailable"] = json!(true),
                    Err(e) => return Err(e),
                }
            }
        }
        Ok(result)
    }
    pub(super) fn commands(&self, host: &Resident, assistant: &str) -> Result<Value> {
        host.tool_settings(host.identity(), |res, _| {
            let mut rows = Vec::new();
            for item in res.service_items()? {
                if item.kind == Kind::Command && item.owner.as_deref() == Some(assistant) {
                    rows.push(resources::command_info(
                        &self.root,
                        &item.id,
                        item.revision,
                        &item.name,
                    )?);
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
        Ok(json!({"id":item.id,"revision":item.revision}))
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
    pub(super) fn apply(&self, host: &Resident, method: &str, mut data: Value) -> Result<Value> {
        if !data.is_object() {
            return Err(Error::Invalid);
        }
        data["home"] = json!(host.identity());
        let revision = |d: &Value| d["revision"].as_i64().ok_or(Error::Invalid);
        match method {
            "configure-service" => connections::publish(
                &self.root,
                host,
                serde_json::from_value(data).map_err(|_| Error::Invalid)?,
            )?,
            "remove-service" => {
                host.remove_service(host.identity(), field(&data, "service")?, revision(&data)?)?;
                connections::cleanup(&self.root, host)?;
            }
            "configure-resource" => {
                let binding: ResourceSetting =
                    serde_json::from_value(data).map_err(|_| Error::Invalid)?;
                if !matches!(binding.spec, ResourceSpec::Tool(_)) || binding.kind == Kind::Command {
                    return Err(Error::Denied);
                }
                let item =
                    resources::save_live(&self.root, host, binding, &mut self.commands.clone())?;
                return Ok(json!({"id":item.id,"revision":item.revision}));
            }
            "remove-resource" => resources::remove_live(
                &self.root,
                host,
                field(&data, "id")?,
                revision(&data)?,
                None,
                &self.commands,
            )?,
            _ => return Err(Error::Denied),
        }
        Ok(Value::Null)
    }
}
