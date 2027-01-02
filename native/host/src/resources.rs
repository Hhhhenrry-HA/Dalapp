//! Owner-selected host tools. Only the non-secret label and current revision
//! enter the home. Startup binds that revision or reports the item unavailable.
use crate::{commands::Commands, vault::Vault};
use dalapp_kernel::{
    Credential, Error, Home, Result,
    resources::{Item, Kind, ResourceHost, Resources, ServiceEdit},
};
pub use dalapp_resident::management::settings::{ResourceSetting, ResourceSpec};
use dalapp_resident::{Http, Ports, SavedTool, ToolBinding, ToolHost};
use serde::{Deserialize, Serialize};
use std::{collections::BTreeMap, path::Path, process::Command, sync::Arc, time::Duration};

pub const SETTING_LIMIT: usize = 4 << 20;
const STORE: Vault = Vault {
    directory: "resources",
    limit: SETTING_LIMIT as u64,
};

struct Inert;
impl ResourceHost for Inert {}

#[derive(Serialize, Deserialize)]
#[serde(tag = "binding", rename_all = "snake_case", deny_unknown_fields)]
enum HostResource {
    Tool(ToolBinding),
    Command {
        #[cfg(windows)]
        folder_id: (u64, [u8; 16]),
        id: String,
        revision: i64,
        project: String,
        program: String,
        args: Vec<String>,
        env: BTreeMap<String, String>,
        cwd: String,
        timeout_ms: u64,
        allow_input: bool,
    },
}

fn task(
    program: &str,
    args: &[String],
    env: &BTreeMap<String, String>,
    cwd: &str,
) -> Result<Command> {
    if program.contains('\0')
        || cwd.contains('\0')
        || args.iter().any(|s| s.contains('\0'))
        || env
            .iter()
            .any(|(k, v)| k.contains('\0') || v.contains('\0'))
    {
        return Err(Error::Invalid);
    }
    let mut cmd = Command::new(program);
    cmd.args(args).envs(env).current_dir(cwd);
    Ok(cmd)
}

fn slots(items: &[Item]) -> impl Iterator<Item = (&str, i64)> {
    items.iter().map(|item| (item.id.as_str(), item.revision))
}

fn retain(root: &Path, items: &[Item]) -> Result<()> {
    STORE.retain(root, slots(items))
}

pub fn configure(
    root: &Path,
    home: &Home,
    owner: &Credential,
    setting: ResourceSetting,
) -> Result<Item> {
    let item = configure_committed(root, home, owner, setting)?;
    cleanup_stopped(root, home, owner)?;
    Ok(item)
}

pub fn configure_committed(
    root: &Path,
    home: &Home,
    owner: &Credential,
    setting: ResourceSetting,
) -> Result<Item> {
    if home.identity(owner)? != setting.home {
        return Err(Error::Denied);
    }
    save(root, &Resources::new(home, owner, &Inert), setting, |_| {
        Ok(())
    })
}

pub fn cleanup_stopped(root: &Path, home: &Home, owner: &Credential) -> Result<()> {
    retain(root, &Resources::new(home, owner, &Inert).service_items()?)
}

fn save(
    root: &Path,
    res: &Resources<'_>,
    setting: ResourceSetting,
    staged: impl FnOnce(&Item) -> Result<()>,
) -> Result<Item> {
    let previous = match (setting.id.as_deref(), setting.revision) {
        (None, None) => None,
        (Some(id), Some(rev)) => Some((id, rev)),
        _ => return Err(Error::Invalid),
    };
    if let ResourceSpec::Command { project, .. } = &setting.spec
        && (setting.kind != Kind::Command || res.item(project)?.kind != Kind::Project)
    {
        return Err(Error::Invalid);
    }
    // A proxy resolves the destination out of sight of the public-IP check.
    #[cfg(target_os = "linux")]
    if matches!(
        &setting.spec,
        ResourceSpec::Tool(dalapp_resident::ToolConfig::WebFetch { proxy: Some(_) })
    ) {
        return Err(Error::Io(std::io::ErrorKind::Unsupported.into()));
    }
    let body = setting.spec.registry_key();
    retain(root, &res.service_items()?)?;
    let edit = ServiceEdit {
        previous,
        kind: setting.kind,
        private: setting.owner.as_ref(),
        name: &setting.name,
        body,
        grants: &setting.grant,
    };
    res.configure_service(edit, |item| {
        let record = match setting.spec {
            ResourceSpec::Command {
                project,
                program,
                args,
                env,
                cwd,
                timeout_ms,
                allow_input,
            } => {
                Commands::validate_for_root(
                    &task(&program, &args, &env, &cwd)?,
                    Duration::from_millis(timeout_ms),
                    root,
                )?;
                HostResource::Command {
                    #[cfg(windows)]
                    folder_id: crate::workspace::Workspace::command_folder(Path::new(&cwd), root)?
                        .directory_id()?,
                    id: item.id.clone(),
                    revision: item.revision,
                    project,
                    program,
                    args,
                    env,
                    cwd,
                    timeout_ms,
                    allow_input,
                }
            }
            ResourceSpec::Tool(config) => {
                let binding = ToolBinding {
                    id: item.id.clone(),
                    revision: item.revision,
                    kind: item.kind,
                    config,
                };
                binding.check()?;
                HostResource::Tool(binding)
            }
        };
        STORE.stage(root, &item.id, item.revision, &record)?;
        staged(item)?;
        Ok(item.clone())
    })
}

#[cfg(windows)]
pub(crate) fn save_live(
    root: &Path,
    host: &dalapp_resident::Resident,
    setting: ResourceSetting,
    commands: &mut Commands,
) -> Result<Item> {
    host.tool_settings(&setting.home.clone(), |res, tools| {
        if let ResourceSpec::Command { project, .. } = &setting.spec {
            let target = setting.owner.as_ref().ok_or(Error::Denied)?;
            if !res.project_permissions(target)?.iter().any(|p| {
                p.item.id == *project && p.access == dalapp_kernel::resources::Access::Write
            }) {
                return Err(Error::Denied);
            }
        }
        let item = save(root, res, setting, |_| Ok(()))?;
        retain(root, &res.service_items()?)?;
        match STORE
            .load(root, &item.id, item.revision)?
            .ok_or(Error::Missing)?
        {
            HostResource::Tool(binding) => tools.replace(&item, binding)?,
            command => bind_command(res, &item, commands, command)?,
        };
        Ok(item)
    })
}

#[cfg(windows)]
pub(crate) fn save_live_tool(
    root: &Path,
    host: &dalapp_resident::Resident,
    setting: ResourceSetting,
) -> Result<(Item, Result<()>)> {
    host.tool_settings(&setting.home.clone(), |res, tools| {
        tools.replace_on_commit(|prepare| {
            save(root, res, setting, |item| {
                let record = STORE
                    .load(root, &item.id, item.revision)?
                    .ok_or(Error::Missing)?;
                let HostResource::Tool(binding) = record else {
                    return Err(Error::Content);
                };
                prepare(item, binding)
            })
        })
    })
}

#[cfg(windows)]
pub(crate) fn cleanup_live(root: &Path, host: &dalapp_resident::Resident) -> Result<()> {
    host.tool_settings(host.identity(), |res, _| {
        retain(root, &res.service_items()?)
    })
}

#[cfg(windows)]
pub(crate) fn remove_live(
    root: &Path,
    host: &dalapp_resident::Resident,
    id: &str,
    revision: i64,
    assistant: Option<&str>,
    commands: &Commands,
) -> Result<()> {
    host.tool_settings(host.identity(), |res, tools| {
        remove_live_edit(res, tools, id, revision, assistant, commands)??;
        retain(root, &res.service_items()?)
    })
}

#[cfg(windows)]
pub(crate) fn remove_live_committed(
    host: &dalapp_resident::Resident,
    id: &str,
    revision: i64,
    commands: &Commands,
) -> Result<Result<()>> {
    host.tool_settings(host.identity(), |res, tools| {
        remove_live_edit(res, tools, id, revision, None, commands)
    })
}

#[cfg(windows)]
fn remove_live_edit(
    res: &Resources<'_>,
    tools: &ToolHost,
    id: &str,
    revision: i64,
    assistant: Option<&str>,
    commands: &Commands,
) -> Result<Result<()>> {
    let item = res
        .service_items()?
        .into_iter()
        .find(|i| i.id == id)
        .ok_or(Error::Missing)?;
    match assistant {
        Some(a) if item.kind == Kind::Command && item.owner.as_deref() == Some(a) => {}
        None if item.kind != Kind::Command => {}
        _ => return Err(Error::Denied),
    }
    res.delete(id, revision)?;
    tools.unbind(id);
    Ok(commands.forget(id))
}

#[cfg(windows)]
pub(crate) fn command_info(
    root: &Path,
    service: &str,
    expected: i64,
    name: &str,
) -> Result<crate::webui::contract::Command> {
    let Some(HostResource::Command {
        project,
        cwd,
        args,
        revision,
        id,
        ..
    }) = STORE.load(root, service, expected)?
    else {
        return Err(Error::Missing);
    };
    if revision != expected || id != service {
        return Err(Error::Stale);
    }
    Ok(crate::webui::contract::Command {
        id,
        revision,
        name: name.to_owned(),
        project,
        folder: cwd,
        script: args.last().cloned().ok_or(Error::Content)?,
    })
}

pub fn remove(
    root: &Path,
    home: &Home,
    owner: &Credential,
    expected_home: &str,
    id: &str,
    revision: i64,
) -> Result<()> {
    remove_committed(home, owner, expected_home, id, revision)?;
    cleanup_stopped(root, home, owner)
}

pub fn remove_committed(
    home: &Home,
    owner: &Credential,
    expected_home: &str,
    id: &str,
    revision: i64,
) -> Result<()> {
    if home.identity(owner)? != expected_home {
        return Err(Error::Denied);
    }
    let res = Resources::new(home, owner, &Inert);
    #[cfg(target_os = "linux")]
    if !res.service_items()?.iter().any(|item| item.id == id) {
        return Err(Error::Missing);
    }
    res.delete(id, revision)
}

fn bind(
    root: &Path,
    res: &Resources<'_>,
    item: &Item,
    tools: &mut ToolHost,
    commands: &mut Commands,
) -> Result<()> {
    let record: HostResource = STORE
        .load(root, &item.id, item.revision)?
        .ok_or(Error::Missing)?;
    match record {
        HostResource::Tool(binding) => tools.bind(item, binding),
        command => bind_command(res, item, commands, command),
    }
}

fn bind_command(
    res: &Resources<'_>,
    item: &Item,
    commands: &mut Commands,
    record: HostResource,
) -> Result<()> {
    match record {
        HostResource::Tool(_) => Err(Error::Invalid),
        HostResource::Command {
            #[cfg(windows)]
            folder_id,
            id,
            revision,
            project,
            program,
            args,
            env,
            cwd,
            timeout_ms,
            allow_input,
        } => {
            if item.kind != Kind::Command || item.id != id || item.revision != revision {
                return Err(Error::Stale);
            }
            let project = res.item(&project)?;
            #[cfg(windows)]
            let _pin = {
                let folder = crate::workspace::Workspace::open(Path::new(&cwd))?;
                if folder.directory_id()? != folder_id {
                    return Err(Error::Stale);
                }
                folder.hold()?
            };
            let cmd = task(&program, &args, &env, &cwd)?;
            let timeout = Duration::from_millis(timeout_ms);
            if allow_input {
                commands.register_with_input(item.clone(), &project, cmd, timeout)
            } else {
                commands.register(item.clone(), &project, cmd, timeout)
            }
        }
    }
}

/// A damaged binding is not authority to dispatch. Report just its opaque
/// identity and reason; never the endpoint, environment, arguments or key.
pub fn assemble(
    root: &Path,
    home: &Home,
    owner: &Credential,
    ports: Ports,
    http: &Arc<dyn Http>,
) -> Result<Ports> {
    Ok(startup(root, home, owner, ports, http)?.0)
}

pub(crate) fn startup(
    root: &Path,
    home: &Home,
    owner: &Credential,
    ports: Ports,
    http: &Arc<dyn Http>,
) -> Result<(Ports, Commands)> {
    let res = Resources::new(home, owner, &Inert);
    let items = res.service_items()?;
    STORE.recover(root, slots(&items))?;
    let mut tools = ToolHost::new(Arc::clone(http));
    let mut commands = Commands::for_root(root);
    for item in &items {
        if matches!(item.kind, Kind::Office | Kind::Vision) {
            continue;
        }
        if let Err(error) = bind(root, &res, item, &mut tools, &mut commands) {
            if matches!(error, Error::Database(_) | Error::Poisoned) {
                return Err(error);
            }
            eprintln!(
                "{}",
                serde_json::json!({
                    "resource": item.id, "revision": item.revision,
                    "error": crate::error_code(error)
                })
            );
        }
    }
    #[cfg(target_os = "linux")]
    let ports = ports.with_public_http(Arc::clone(http));
    let tools = tools.with_extra(commands.clone());
    #[cfg(windows)]
    let ports = ports.with_editable_tools(tools);
    #[cfg(target_os = "linux")]
    let ports = ports.with_resources(tools);
    Ok((ports, commands))
}

/// Inspect the registered slot without exposing other revisions.
pub fn load_saved_tool(root: &Path, item: &Item) -> Result<SavedTool> {
    Ok(match STORE.load(root, &item.id, item.revision) {
        Ok(Some(HostResource::Tool(binding)))
            if binding.id == item.id
                && binding.revision == item.revision
                && binding.kind == item.kind =>
        {
            SavedTool::Found(binding)
        }
        Ok(Some(HostResource::Command { .. }) | None) => SavedTool::Absent,
        _ => SavedTool::Unreadable,
    })
}
