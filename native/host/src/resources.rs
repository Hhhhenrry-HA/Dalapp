//! Per-user encrypted host bindings for external tools and local commands.
//! Stored under `<root>/resources/<sha256(item_id)>` using the same DPAPI / 0600
//! protection as service connections. Never stored in the home database or logs.
//! Every start assembles only bindings whose `(id, revision, kind)` match the
//! home's current registration, and prunes bindings for deleted items.
use crate::{commands::Commands, connections::platform};
use dalapp_kernel::{
    Credential, Error, Home, Result, Target,
    resources::{Access, Item, Kind, ResourceHost, Resources},
};
use dalapp_resident::{Http, Ports, SavedTool, ToolBinding, ToolConfig, ToolHost};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::{
    collections::BTreeMap,
    fmt::Write as _,
    fs,
    io::{self, Read, Write},
    path::{Path, PathBuf},
    process::Command,
    sync::Arc,
    time::Duration,
};

const DIRECTORY: &str = "resources";
const LIMIT: u64 = 4 << 20;

struct Inert;
impl ResourceHost for Inert {}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "binding", rename_all = "snake_case", deny_unknown_fields)]
pub enum HostResource {
    Tool(ToolBinding),
    Command {
        id: String,
        revision: i64,
        project: String,
        program: String,
        #[serde(default)]
        args: Vec<String>,
        #[serde(default)]
        env: BTreeMap<String, String>,
        cwd: String,
        timeout_ms: u64,
        #[serde(default)]
        allow_input: bool,
    },
}

/// Owner configuration payload for `configure-resource` (stopped home only).
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ResourceSetting {
    pub home: String,
    /// When `None`, registers a new resource item; when `Some`, updates that exact item revision.
    #[serde(default)]
    pub id: Option<String>,
    #[serde(default)]
    pub revision: Option<i64>,
    pub kind: Kind,
    pub name: String,
    /// Optional private owner assistant; `None` creates a shared owner resource.
    #[serde(default)]
    pub owner: Option<Target>,
    /// Assistants to grant `Access::Write` to after saving.
    #[serde(default)]
    pub grant: Vec<Target>,
    pub spec: ResourceSpec,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case", deny_unknown_fields)]
pub enum ResourceSpec {
    WebSearch {
        endpoint: String,
        credential: String,
        #[serde(default)]
        proxy: Option<String>,
        #[serde(default = "default_max_results")]
        max_results: usize,
    },
    WebFetch {
        #[serde(default)]
        proxy: Option<String>,
    },
    Mcp {
        endpoint: String,
        #[serde(default)]
        credential: Option<String>,
        #[serde(default)]
        proxy: Option<String>,
    },
    Retrieval {
        documents: Vec<dalapp_resident::RetrievalDoc>,
    },
    MediaGen {
        endpoint: String,
        credential: String,
        #[serde(default)]
        proxy: Option<String>,
        model: String,
    },
    Command {
        project: String,
        program: String,
        #[serde(default)]
        args: Vec<String>,
        #[serde(default)]
        env: BTreeMap<String, String>,
        cwd: String,
        timeout_ms: u64,
        #[serde(default)]
        allow_input: bool,
    },
}

fn default_max_results() -> usize {
    5
}

fn directory(root: &Path) -> PathBuf {
    root.join(DIRECTORY)
}

fn file(root: &Path, id: &str) -> PathBuf {
    let digest = Sha256::digest(id.as_bytes());
    let mut name = String::with_capacity(64);
    for byte in digest {
        let _ = write!(name, "{byte:02x}");
    }
    directory(root).join(name)
}

fn load_raw(root: &Path, id: &str) -> Result<Option<HostResource>> {
    let mut bytes = Vec::new();
    match fs::File::open(file(root, id)) {
        Ok(f) => f.take(LIMIT + 1).read_to_end(&mut bytes)?,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(e.into()),
    };
    if bytes.len() as u64 > LIMIT {
        return Ok(None);
    }
    let Ok(clear) = platform::unprotect(&mut bytes) else {
        return Ok(None);
    };
    Ok(serde_json::from_slice::<HostResource>(&clear).ok())
}

fn save_raw(root: &Path, id: &str, record: &HostResource) -> Result<()> {
    let dir = directory(root);
    platform::create_dir(&dir)?;
    let mut clear = serde_json::to_vec(record).map_err(|_| Error::Invalid)?;
    let sealed = platform::protect(&mut clear);
    clear.fill(0);
    let sealed = sealed?;
    let target = file(root, id);
    let staging = target.with_extension("new");
    {
        let mut out = platform::create_file(&staging)?;
        out.write_all(&sealed)?;
        out.sync_all()?;
    }
    fs::rename(&staging, &target)?;
    Ok(())
}

fn forget(root: &Path, id: &str) -> Result<()> {
    match fs::remove_file(file(root, id)) {
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e.into()),
        _ => Ok(()),
    }
}

/// Register or update one external tool or host command while the home is stopped.
pub fn configure(
    root: &Path,
    home: &Home,
    owner: &Credential,
    setting: ResourceSetting,
) -> Result<Item> {
    if home.identity(owner)? != setting.home {
        return Err(Error::Denied);
    }
    let res = Resources::new(home, owner, &Inert);
    // Validate binding semantics before mutating the home.
    match (&setting.kind, &setting.spec) {
        (
            Kind::Command,
            ResourceSpec::Command {
                project,
                program,
                cwd,
                timeout_ms,
                ..
            },
        ) => {
            if *timeout_ms == 0
                || !Path::new(program).is_absolute()
                || !Path::new(cwd).is_absolute()
            {
                return Err(Error::Invalid);
            }
            let proj = res.item(project)?;
            if proj.kind != Kind::Project {
                return Err(Error::Invalid);
            }
        }
        (kind, spec) => {
            let preview = to_tool_binding("check", 1, *kind, spec)?;
            preview.check()?;
        }
    }
    if let Some(ref own) = setting.owner {
        home.chat_preconditions(owner, own)?;
    }
    for target in &setting.grant {
        home.chat_preconditions(owner, target)?;
    }
    // Non-secret opaque label stored in `res_items.body`; real endpoints/keys stay in `<root>/resources/`.
    let body_label = match &setting.spec {
        ResourceSpec::WebSearch { .. } => "host_web_search",
        ResourceSpec::WebFetch { .. } => "host_web_fetch",
        ResourceSpec::Mcp { .. } => "host_mcp",
        ResourceSpec::Retrieval { .. } => "host_retrieval",
        ResourceSpec::MediaGen { .. } => "host_media_gen",
        ResourceSpec::Command { .. } => "host_command",
    };
    let created = setting.id.is_none() && setting.revision.is_none();
    let item = match (setting.id.as_deref(), setting.revision) {
        (None, None) => res.create(
            setting.kind,
            setting.owner.as_ref(),
            &setting.name,
            body_label,
        )?,
        (Some(id), Some(rev)) => {
            let existing = res.item(id)?;
            if existing.kind != setting.kind {
                return Err(Error::Invalid);
            }
            if existing.revision != rev {
                return Err(Error::Stale);
            }
            // Bump revision even when name/body label stayed identical so old bindings cannot alias.
            let next_body = format!("{body_label}_r{}", rev + 1);
            res.update(id, rev, &setting.name, &next_body)?
        }
        _ => return Err(Error::Invalid),
    };
    let commit = (|| -> Result<()> {
        for target in &setting.grant {
            res.grant(target, &item.id, Access::Write)?;
        }
        let record = match setting.spec {
            ResourceSpec::Command {
                project,
                program,
                args,
                env,
                cwd,
                timeout_ms,
                allow_input,
            } => HostResource::Command {
                id: item.id.clone(),
                revision: item.revision,
                project,
                program,
                args,
                env,
                cwd,
                timeout_ms,
                allow_input,
            },
            other => {
                HostResource::Tool(to_tool_binding(&item.id, item.revision, item.kind, &other)?)
            }
        };
        save_raw(root, &item.id, &record)
    })();
    if let Err(err) = commit {
        if created {
            let _ = res.delete(&item.id, item.revision);
        }
        return Err(err);
    }
    Ok(item)
}

/// Remove a resource from the home and erase its protected host binding.
pub fn remove(
    root: &Path,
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
    res.delete(id, revision)?;
    forget(root, id)
}

/// Ordinary startup assembly: binds every valid saved Web/MCP/Retrieval/MediaGen
/// service and host Command into a single `ToolHost`, and prunes deleted files.
pub fn assemble(
    root: &Path,
    home: &Home,
    owner: &Credential,
    ports: Ports,
    http: &Arc<dyn Http>,
) -> Result<Ports> {
    let res = Resources::new(home, owner, &Inert);
    let items = res.service_items()?;
    let mut tool_host = ToolHost::new(Arc::clone(http));
    let mut commands = Commands::default();
    for item in &items {
        let Some(record) = load_raw(root, &item.id)? else {
            continue;
        };
        match record {
            HostResource::Tool(binding) => {
                let _ = tool_host.bind(item, binding);
            }
            HostResource::Command {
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
                if item.kind != Kind::Command || id != item.id || revision != item.revision {
                    continue;
                }
                let Ok(proj_item) = res.item(&project) else {
                    continue;
                };
                let mut cmd = Command::new(program);
                cmd.args(args).current_dir(cwd);
                for (k, v) in env {
                    cmd.env(k, v);
                }
                let timeout = Duration::from_millis(timeout_ms);
                let _ = if allow_input {
                    commands.register_with_input(item.clone(), &proj_item, cmd, timeout)
                } else {
                    commands.register(item.clone(), &proj_item, cmd, timeout)
                };
            }
        }
    }
    prune(root, &items)?;
    Ok(ports.with_resources(tool_host.with_extra(commands)))
}

/// Helper for assembling saved tools without commands (e.g. mobile/test loaders).
pub fn load_saved_tool(root: &Path, id: &str) -> Result<SavedTool> {
    match load_raw(root, id)? {
        Some(HostResource::Tool(binding)) => Ok(SavedTool::Found(binding)),
        Some(HostResource::Command { .. }) => Ok(SavedTool::Absent),
        None => {
            if file(root, id).exists() {
                Ok(SavedTool::Unreadable)
            } else {
                Ok(SavedTool::Absent)
            }
        }
    }
}

fn prune(root: &Path, items: &[Item]) -> Result<()> {
    let entries = match fs::read_dir(directory(root)) {
        Ok(entries) => entries,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(()),
        Err(e) => return Err(e.into()),
    };
    let keep: Vec<_> = items.iter().map(|i| file(root, &i.id)).collect();
    for entry in entries {
        let path = entry?.path();
        if !keep.contains(&path) {
            let _ = fs::remove_file(&path);
        }
    }
    Ok(())
}

fn to_tool_binding(
    id: &str,
    revision: i64,
    kind: Kind,
    spec: &ResourceSpec,
) -> Result<ToolBinding> {
    let config = match spec {
        ResourceSpec::WebSearch {
            endpoint,
            credential,
            proxy,
            max_results,
        } => ToolConfig::WebSearch {
            exa: false,
            endpoint: endpoint.clone(),
            credential: credential.clone(),
            proxy: proxy.clone(),
            max_results: *max_results,
        },
        ResourceSpec::WebFetch { proxy } => ToolConfig::WebFetch {
            proxy: proxy.clone(),
        },
        ResourceSpec::Mcp {
            endpoint,
            credential,
            proxy,
        } => ToolConfig::Mcp {
            headers: Default::default(),
            endpoint: endpoint.clone(),
            credential: credential.clone(),
            proxy: proxy.clone(),
        },
        ResourceSpec::Retrieval { documents } => ToolConfig::Retrieval {
            documents: documents.clone(),
        },
        ResourceSpec::MediaGen {
            endpoint,
            credential,
            proxy,
            model,
        } => ToolConfig::MediaGen {
            endpoint: endpoint.clone(),
            credential: credential.clone(),
            proxy: proxy.clone(),
            model: model.clone(),
        },
        ResourceSpec::Command { .. } => return Err(Error::Invalid),
    };
    Ok(ToolBinding {
        id: id.into(),
        revision,
        kind,
        config,
    })
}
