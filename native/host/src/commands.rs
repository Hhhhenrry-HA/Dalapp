//! Only the trusted launcher can provide a command registration. Each binding
//! matches the exact resource, revision and project. An operation is a fixed
//! process, not a command prefix; no model argument is appended to the argv.
use crate::process::{self, Outcome as Exit};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Item, Kind, MAX_COMMAND_OUTPUT, Outcome, Request, ResourceHost},
};
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    process::Command,
    sync::{Arc, RwLock},
    time::Duration,
};

#[cfg(target_os = "linux")]
mod linux;

/// Configuration and startup have the same contract. Only startup retains
/// the handles, for the lifetime of this exact registration.
struct Location {
    #[cfg(windows)]
    folder: Option<crate::workspace::Workspace>,
    #[cfg(target_os = "linux")]
    pinned: linux::Pinned,
}

impl Location {
    fn open(task: &Command, timeout: Duration, _root: Option<&Path>) -> Result<Self> {
        if timeout.is_zero() || !process::absolute_paths(task) {
            return Err(Error::Invalid);
        }
        Ok(Self {
            #[cfg(windows)]
            folder: _root
                .map(|root| {
                    crate::workspace::Workspace::command_folder(
                        task.get_current_dir().expect("absolute paths"),
                        root,
                    )
                })
                .transpose()?,
            #[cfg(target_os = "linux")]
            pinned: linux::Pinned::open(task, _root)?,
        })
    }

    fn command(&self, spec: &Command) -> Result<Command> {
        #[cfg(target_os = "linux")]
        let mut task = self.pinned.command(spec)?;
        #[cfg(windows)]
        let mut task = {
            let mut command = Command::new(spec.get_program());
            command.current_dir(spec.get_current_dir().ok_or(Error::Invalid)?);
            command
        };
        // Rebuild only the registered literals. Neither inherited stdio nor
        // caller-supplied pre-exec callbacks are part of the registration.
        task.args(spec.get_args());
        for (key, value) in spec.get_envs() {
            if let Some(value) = value {
                task.env(key, value);
            }
        }
        Ok(task)
    }
}

struct Registered {
    item: Item,
    project: String,
    task: Command,
    location: Location,
    timeout: Duration,
    allow_input: bool,
}
#[derive(Default, Clone)]
pub struct Commands {
    bindings: Arc<RwLock<BTreeMap<String, Arc<Registered>>>>,
    root: Option<PathBuf>,
}
impl Commands {
    fn lookup(&self, service: &Item) -> Option<Arc<Registered>> {
        self.bindings
            .read()
            .ok()?
            .get(&service.id)
            .filter(|v| &v.item == service)
            .cloned()
    }

    #[cfg(windows)]
    pub(crate) fn forget(&self, id: &str) -> Result<()> {
        self.bindings
            .write()
            .map_err(|_| Error::Poisoned)?
            .remove(id);
        Ok(())
    }
    pub(crate) fn for_root(root: &Path) -> Self {
        Self {
            root: Some(root.to_owned()),
            ..Self::default()
        }
    }

    pub(crate) fn validate_for_root(task: &Command, timeout: Duration, root: &Path) -> Result<()> {
        Location::open(task, timeout, Some(root)).map(|_| ())
    }

    /// Only register a trusted, isolated executable with an explicit working
    /// directory. Its lifetime must stay within the host's job/process group.
    pub fn register(
        &mut self,
        item: Item,
        project: &Item,
        task: Command,
        timeout: Duration,
    ) -> Result<()> {
        self.add(item, project, task, timeout, false)
    }

    /// Register a trusted fixed command that may also receive an approved
    /// immutable project file snapshot on stdin (still never a path or extra argv).
    pub fn register_with_input(
        &mut self,
        item: Item,
        project: &Item,
        task: Command,
        timeout: Duration,
    ) -> Result<()> {
        self.add(item, project, task, timeout, true)
    }

    fn add(
        &mut self,
        item: Item,
        project: &Item,
        task: Command,
        timeout: Duration,
        allow_input: bool,
    ) -> Result<()> {
        if item.kind != Kind::Command || project.kind != Kind::Project {
            return Err(Error::Invalid);
        }
        let location = Location::open(&task, timeout, self.root.as_deref())?;
        let mut registry = self.bindings.write().map_err(|_| Error::Poisoned)?;
        if registry.contains_key(&item.id) {
            return Err(Error::Conflict);
        }
        registry.insert(
            item.id.clone(),
            Arc::new(Registered {
                item,
                project: project.id.clone(),
                task,
                location,
                timeout,
                allow_input,
            }),
        );
        Ok(())
    }
}
impl ResourceHost for Commands {
    fn available(&self, service: &Item) -> bool {
        self.lookup(service).is_some()
    }
    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Some(binding) = self.lookup(service) else {
            return Ok(Outcome::NotSent);
        };
        let Request::Command {
            project,
            input,
            arguments: [],
        } = request
        else {
            return Ok(Outcome::NotSent);
        };
        if input.is_some() && !binding.allow_input {
            return Ok(Outcome::NotSent);
        }
        if input.is_some_and(|file| file.version.project != project) {
            return Ok(Outcome::NotSent);
        }
        if binding.project != project || control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        let Ok(mut task) = binding.location.command(&binding.task) else {
            return Ok(Outcome::NotSent);
        };
        #[cfg(windows)]
        let Ok(_hold) = binding
            .location
            .folder
            .as_ref()
            .map(|f| f.hold())
            .transpose()
        else {
            return Ok(Outcome::NotSent);
        };
        let receipt = operation.to_owned();
        match process::run_captured(
            &mut task,
            binding.timeout,
            Duration::from_secs(5),
            &|| control.cancelled(),
            MAX_COMMAND_OUTPUT,
            &|bytes| control.output(bytes).is_ok(),
            input.map(|file| file.bytes.as_slice()),
        ) {
            Err(_) => Ok(Outcome::NotSent),
            Ok((Exit::Stopped, _)) => Ok(Outcome::Stopped { receipt }),
            Ok((Exit::Unknown, _)) => Err(Error::Unconfirmed),
            Ok((Exit::Exited(status), output)) => match (status.code(), output) {
                (Some(code), Some(output)) => Ok(Outcome::Exited {
                    receipt,
                    code,
                    stdout: output.stdout,
                    stderr: output.stderr,
                }),
                _ => Ok(Outcome::Failed { receipt }),
            },
        }
    }
}
