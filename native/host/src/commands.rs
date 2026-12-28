//! Only the trusted launcher can provide a command registration. Each binding
//! matches the exact resource, revision and project. An operation is a fixed
//! process, not a command prefix; no model argument is appended to the argv.
use crate::process::{self, Outcome as Exit};
use dalapp_kernel::{
    Error, Result,
    resources::{Control, Item, Kind, MAX_COMMAND_OUTPUT, Outcome, Request, ResourceHost},
};
use std::{collections::BTreeMap, process::Command, time::Duration};

struct Registered {
    item: Item,
    project: String,
    task: Command,
    timeout: Duration,
    allow_input: bool,
}
#[derive(Default)]
pub struct Commands(BTreeMap<String, Registered>);
impl Commands {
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
        if item.kind != Kind::Command
            || project.kind != Kind::Project
            || timeout.is_zero()
            || !std::path::Path::new(task.get_program()).is_absolute()
            || !task
                .get_current_dir()
                .is_some_and(std::path::Path::is_absolute)
        {
            return Err(Error::Invalid);
        }
        if self.0.contains_key(&item.id) {
            return Err(Error::Conflict);
        }
        self.0.insert(
            item.id.clone(),
            Registered {
                item,
                project: project.id.clone(),
                task,
                timeout,
                allow_input,
            },
        );
        Ok(())
    }
}
impl ResourceHost for Commands {
    fn available(&self, service: &Item) -> bool {
        self.0
            .get(&service.id)
            .is_some_and(|binding| &binding.item == service)
    }
    fn invoke(
        &self,
        operation: &str,
        service: &Item,
        request: Request<'_>,
        control: &Control<'_>,
    ) -> Result<Outcome> {
        let Some(binding) = self.0.get(&service.id).filter(|v| &v.item == service) else {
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
        if binding.project != project || control.cancelled() {
            return Ok(Outcome::NotSent);
        }
        // Rebuild from the registered literal arguments only. A Command can
        // contain stdio handles and pre-exec callbacks; neither is transferable.
        let spec = &binding.task;
        let mut task = Command::new(spec.get_program());
        task.args(spec.get_args())
            .current_dir(spec.get_current_dir().ok_or(Error::Invalid)?);
        for (key, value) in spec.get_envs() {
            if let Some(value) = value {
                task.env(key, value);
            }
        }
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
