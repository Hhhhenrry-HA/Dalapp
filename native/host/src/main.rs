//! Non-interactive local launcher. Input goes through stdin, not the command
//! line. Browser access requires explicit phone approval on a private endpoint.
#![forbid(unsafe_code)]
mod maintenance;
use dalapp_host::{
    configure, configure_resource, create, discover_models, identify, local, open, remove,
    remove_resource, serve, shutdown,
};
use dalapp_kernel::{Error, Result};
use dalapp_resident::{PROTOCOL, Response};
use serde_json::{Value, json};
use std::{
    env,
    io::{self, Read, Write},
    path::Path,
    process::ExitCode,
};

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Provision {
    home: String,
    service: String,
    revision: i64,
    models: Vec<dalapp_kernel::chat::Preset>,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct Removal {
    home: String,
    service: String,
    revision: i64,
}

#[derive(serde::Deserialize)]
#[serde(deny_unknown_fields)]
struct ResourceRemoval {
    home: String,
    id: String,
    revision: i64,
}

fn input() -> Result<Vec<u8>> {
    bounded_input(1 << 20)
}

fn bounded_input(limit: usize) -> Result<Vec<u8>> {
    let mut bytes = Vec::new();
    io::stdin()
        .lock()
        .take(limit as u64 + 1)
        .read_to_end(&mut bytes)?;
    if bytes.len() > limit {
        return Err(Error::Budget);
    }
    Ok(bytes)
}

fn forward_input() -> io::Result<std::fs::File> {
    // Do not leave the binary prefix in Stdin's shared read-ahead buffer.
    let stdin = io::stdin();
    #[cfg(windows)]
    {
        use std::os::windows::io::AsHandle;
        Ok(stdin.as_handle().try_clone_to_owned()?.into())
    }
    #[cfg(target_os = "linux")]
    {
        use std::os::fd::AsFd;
        Ok(stdin.as_fd().try_clone_to_owned()?.into())
    }
}

fn execute(action: &str, root: &Path) -> Result<Vec<u8>> {
    if !root.is_absolute() || root.file_name().is_none() {
        return Err(Error::Invalid);
    }
    #[cfg(target_os = "linux")]
    dalapp_host::linux::prepare(matches!(action, "serve" | "serve-local-model"))?;
    let result = match action {
        #[cfg(target_os = "linux")]
        "check-runtime" => {
            dalapp_host::linux::check_runtime()?;
            Value::Null
        }
        #[cfg(target_os = "linux")]
        "import-copy" | "write-original" => dalapp_host::workspace::owner_file(action, root)?,
        #[cfg(target_os = "linux")]
        "wait-ready" => {
            let (id, pid) = dalapp_host::linux::wait_ready(root)?;
            json!({"home":id,"protocol":PROTOCOL,"pid":pid})
        }
        "init" => json!({"home": create(root)?, "protocol":PROTOCOL}),
        "serve" => {
            serve(root)?;
            Value::Null
        }
        "identify" => json!({"home": identify(root)?, "protocol":PROTOCOL}),
        "shutdown" => {
            shutdown(root)?;
            Value::Null
        }
        "register-models" => {
            let installed: Provision =
                serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            let (home, key) = open(root)?;
            if home.identity(&key)? != installed.home {
                return Err(Error::Denied);
            }
            let service = dalapp_kernel::chat::Service {
                id: installed.service,
                revision: installed.revision,
                models: installed.models,
            };
            dalapp_host::connections::register(root, &home, &key, &service)?;
            json!({"home":installed.home,"service":service.id,"revision":service.revision})
        }
        // Owner's settings: models plus the connection (address, protocol,
        // credential, proxy) for a new service revision. Stopped home only.
        "configure-service" => {
            let setting: dalapp_resident::Setting =
                serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            let reply = json!({"home":setting.home,"service":setting.service,
                "revision":setting.revision});
            configure(root, setting)?;
            reply
        }
        "remove-service" => {
            let removal: Removal = serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            remove(root, &removal.home, &removal.service, removal.revision)?;
            Value::Null
        }
        "configure-resource" => {
            let setting: dalapp_host::resources::ResourceSetting =
                serde_json::from_slice(&bounded_input(dalapp_host::resources::SETTING_LIMIT)?)
                    .map_err(|_| Error::Invalid)?;
            let item = configure_resource(root, setting)?;
            serde_json::to_value(item).map_err(|_| Error::Invalid)?
        }
        "remove-resource" => {
            let removal: ResourceRemoval =
                serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            remove_resource(root, &removal.home, &removal.id, removal.revision)?;
            Value::Null
        }
        "discover-models" => {
            let connection: dalapp_resident::Connection =
                serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            let models = discover_models(&connection)?;
            serde_json::to_value(models).map_err(|_| Error::Invalid)?
        }
        "serve-local-model" => {
            let binding = serde_json::from_slice(&input()?).map_err(|_| Error::Invalid)?;
            dalapp_host::serve_local_model(root, binding)?;
            Value::Null
        }
        "check-home" => {
            let (home, key) = open(root)?;
            json!({"home":home.identity(&key)?, "protocol":PROTOCOL})
        }
        #[cfg(target_os = "linux")]
        "web-admin" => return Ok(local::admin_request(root, &input()?)?),
        #[cfg(target_os = "linux")]
        "phone-request" => {
            let message = bounded_input(dalapp_resident::Envelope::MAX_WIRE)?;
            let request =
                dalapp_resident::Envelope::decode(&message).map_err(|_| Error::Invalid)?;
            if request.home.is_none() || request.intent.phone_read().is_none() {
                return Err(Error::Denied);
            }
            return local::owner_request(root, &message);
        }
        #[cfg(target_os = "linux")]
        "request" => {
            return local::owner_request(
                root,
                &bounded_input(dalapp_resident::Envelope::MAX_WIRE)?,
            );
        }
        #[cfg(windows)]
        "request" => return Ok(local::request(root, &input()?)?),
        "forward-stdio" => return local::forward_stdio(root, forward_input()?),
        "backup" | "inspect-backup" | "restore-copy" => maintenance::archive(action, root)?,
        // Snapshot under a private new directory while the scheduler is stopped.
        "export" | "sample" => {
            let (home, key) = open(root)?;
            let name = maintenance::name(action)?;
            let output = root.join(&name);
            if action == "sample" {
                json!({"directory":name,"seal":home.recovery_sample(&key, &output)?})
            } else {
                home.export_readable(&key, &output)?;
                json!({"directory":name})
            }
        }
        "rebuild-indexes" => {
            let (home, key) = open(root)?;
            home.rebuild_indexes(&key)?;
            Value::Null
        }
        _ => return Err(Error::Invalid),
    };
    Ok(Response::Ok(result).encode())
}

fn main() -> ExitCode {
    let args: Vec<_> = env::args_os().skip(1).collect();
    let response = match &args[..] {
        [action] if action == "build-info" => Ok(Response::Ok(json!({
            "protocol": PROTOCOL,
            "frontend": dalapp_host::webui::version(),
            "arch": env::consts::ARCH,
            "platform": env::consts::OS,
        }))
        .encode()),
        [action, root, source] if action == "upgrade37" => {
            dalapp_host::upgrade37::take_over(Path::new(root), Path::new(source))
                .map(|home| Response::Ok(json!({"home":home,"protocol":PROTOCOL})).encode())
        }
        [action, root] => action
            .to_str()
            .ok_or(Error::Invalid)
            .and_then(|action| execute(action, Path::new(root))),
        _ => Err(Error::Invalid),
    };
    let (mut bytes, status) = match response {
        Ok(reply) => (reply, ExitCode::SUCCESS),
        Err(error) => (
            Response::Error(dalapp_host::error_code(error)).encode(),
            ExitCode::FAILURE,
        ),
    };
    bytes.push(b'\n');
    if io::stdout().lock().write_all(&bytes).is_err() {
        return ExitCode::FAILURE;
    }
    status
}
