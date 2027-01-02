//! Project only checked, owner-visible facts; never interpret the model's arguments here.
use super::{Error, Result, wire};
use dalapp_kernel::resources::{FileVersion, ReviewDetail, ReviewedTransfer, ShellReview};
use wire::ReviewField as Field;

fn version(file: FileVersion) -> String {
    format!(
        "{} / {} · r{} · {} B · {}",
        file.project, file.path, file.revision, file.size, file.digest
    )
}

pub(super) fn facts(detail: ReviewDetail) -> Result<Vec<wire::ReviewFact>> {
    let mut out = Vec::new();
    let mut add = |field, value| out.push(wire::ReviewFact { field, value });
    match detail {
        ReviewDetail::Import {
            project,
            path,
            file,
        } => {
            add(
                Field::Source,
                format!("{} · {} · {} B", file.name, file.mime, file.size),
            );
            add(Field::Project, project);
            add(Field::Path, path);
        }
        ReviewDetail::Delete {
            project,
            path,
            target,
        } => {
            add(Field::Project, project.name);
            add(Field::Path, path);
            add(Field::Target, version(target));
        }
        ReviewDetail::Office {
            project,
            path,
            service,
            format,
            preview,
            previous,
            source,
        } => {
            add(Field::Service, service);
            add(Field::Project, project);
            add(Field::Path, path);
            add(Field::Format, format);
            if preview {
                add(Field::Preview, String::new());
            }
            if let Some(v) = source {
                add(Field::Source, version(v));
            }
            if let Some(v) = previous {
                add(Field::Previous, version(v));
            }
        }
        ReviewDetail::Speech {
            path,
            text,
            options,
        } => {
            add(Field::Path, path);
            add(Field::Text, text);
            for v in options {
                add(Field::Options, v);
            }
        }
        ReviewDetail::Generate {
            project,
            path,
            scene,
            references,
            service,
            preview,
            previous,
            prompt,
            options,
        } => {
            add(Field::Service, service);
            add(Field::Project, project);
            add(Field::Path, path);
            if preview {
                add(Field::Preview, String::new());
            }
            if let Some(v) = previous {
                add(Field::Previous, version(v));
            }
            if let Some(v) = prompt {
                add(Field::Prompt, v);
            }
            if let Some(scene) = scene {
                for person in scene.people {
                    add(Field::Portrait, person.name);
                }
                if scene.surcharge {
                    add(Field::Surcharge, String::new());
                }
            }
            for v in references {
                add(
                    Field::Reference,
                    format!("{} · {} B · {}", v.name, v.bytes, v.sha256),
                );
            }
            if let Some(v) = options {
                add(Field::Options, v);
            }
        }
        ReviewDetail::Shell { review } => match review {
            ShellReview::Launch {
                account, command, ..
            } => {
                add(Field::Account, account);
                add(Field::Command, command);
            }
            ShellReview::Stop {
                account,
                command_id,
            } => {
                add(Field::Account, account);
                add(Field::Stop, command_id);
            }
        },
        ReviewDetail::Command {
            project,
            service,
            source,
            ..
        } => {
            add(Field::Project, project);
            add(Field::Service, service);
            if let Some(v) = source {
                add(Field::Source, version(v));
            }
        }
        ReviewDetail::Mcp { remote, device } => {
            add(Field::Remote, remote);
            if let Some(v) = device {
                add(Field::Account, v.account);
                add(
                    Field::Device,
                    format!("{} · {} · {}", v.package, v.version, v.entry),
                );
            }
        }
        ReviewDetail::Browser {
            page,
            url,
            interactive,
            incognito,
            private_network,
            transfer,
            path,
            source,
            options,
        } => {
            if let Some(v) = page {
                add(Field::Page, v);
            }
            if let Some(v) = url {
                add(Field::Url, v);
            }
            if interactive {
                add(Field::Interactive, String::new());
            }
            if incognito {
                add(Field::Incognito, String::new());
            }
            if private_network {
                add(Field::PrivateNetwork, String::new());
            }
            if let Some(v) = transfer {
                add(
                    match v {
                        ReviewedTransfer::Upload => Field::Upload,
                        ReviewedTransfer::Download => Field::Download,
                        ReviewedTransfer::WriteDownload => Field::WriteDownload,
                    },
                    String::new(),
                );
            }
            if let Some(v) = path {
                add(Field::Path, v);
            }
            if let Some(v) = source {
                add(Field::Source, v);
            }
            if let Some(v) = options {
                add(Field::Options, v);
            }
        }
        ReviewDetail::Fetch { urls } => {
            for url in urls {
                add(Field::Url, url);
            }
        }
        ReviewDetail::Query { service, query, .. } => {
            add(Field::Service, service);
            add(Field::Query, query);
        }
        ReviewDetail::Other { previous, source } => {
            if let Some(v) = previous {
                add(Field::Previous, version(v));
            }
            if let Some(v) = source {
                add(Field::Source, version(v));
            }
        }
        // Writes and deliveries require their own content-bound approval, never a plain call.
        ReviewDetail::Write { .. } | ReviewDetail::Delivery { .. } => return Err(Error::Content),
    }
    Ok(out)
}
