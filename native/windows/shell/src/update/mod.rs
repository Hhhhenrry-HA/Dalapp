//! The offer and progress live only in this process. A restart never
//! installs leftover bytes or replays an interrupted installation.
mod installer;
mod source;
use crate::{
    MAIN,
    host::{Host, base},
    platform, words,
};
use dalapp_host::webui::contract::Operation;
use semver::Version;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    fs, io,
    path::{Path, PathBuf},
    sync::{
        Mutex,
        atomic::{AtomicBool, AtomicU64, Ordering},
    },
    thread,
    time::Duration,
};
use tauri::{AppHandle, Manager};

#[derive(Clone)]
struct Release {
    version: String,
    path: String,
    digest: String,
    size: u64,
}
#[derive(Default)]
struct Progress {
    bytes: AtomicU64,
    cancel: AtomicBool,
}
#[derive(Clone, Copy, PartialEq)]
enum Step {
    Idle,
    Checking,
    Available,
    Downloading,
    Ready,
    Installing,
    Failed(&'static str, Option<u32>),
    Incompatible,
}
impl Step {
    fn failure(stage: &'static str, error: &io::Error) -> Self {
        if error.kind() == io::ErrorKind::InvalidData {
            return Self::Incompatible;
        }
        let status = error
            .get_ref()
            .and_then(|cause| cause.downcast_ref::<source::HttpStatus>())
            .map(|http| http.0);
        Self::Failed(stage, status)
    }
}
struct Offer {
    step: Step,
    release: Option<Release>,
}
pub struct Updates {
    current: Version,
    offer: Mutex<Offer>,
    progress: Progress,
}

fn invalid() -> io::Error {
    io::ErrorKind::InvalidData.into()
}
fn hex(hash: Sha256) -> String {
    hash.finalize().iter().map(|b| format!("{b:02x}")).collect()
}
fn package() -> io::Result<PathBuf> {
    Ok(base()?.join("desktop-update.msi"))
}
// The installation helper holds this exact package open for reading until
// MSI finishes. An abandoned download has no live handle and is disposable.
pub fn in_progress() -> io::Result<bool> {
    use std::os::windows::fs::OpenOptionsExt;
    use windows_sys::Win32::Foundation::ERROR_SHARING_VIOLATION;
    match fs::OpenOptions::new()
        .read(true)
        .share_mode(0)
        .open(package()?)
    {
        Err(e) if e.raw_os_error() == Some(ERROR_SHARING_VIOLATION as i32) => Ok(true),
        Err(e) if e.kind() != io::ErrorKind::NotFound => Err(e),
        _ => Ok(false),
    }
}
fn discard() -> io::Result<()> {
    match fs::remove_file(package()?) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        other => other,
    }
}

impl Updates {
    pub fn new(current: Version) -> Self {
        Self {
            current,
            offer: Mutex::new(Offer {
                step: Step::Idle,
                release: None,
            }),
            progress: Progress::default(),
        }
    }
    fn lock(&self) -> io::Result<std::sync::MutexGuard<'_, Offer>> {
        self.offer.lock().map_err(|_| io::ErrorKind::Other.into())
    }
    pub fn status(&self) -> io::Result<Value> {
        let offer = self.lock()?;
        let phase = match offer.step {
            Step::Idle if self.current == Version::new(0, 0, 0) => "development",
            Step::Idle => "current",
            Step::Checking => "checking",
            Step::Available => "available",
            Step::Downloading => "downloading",
            Step::Ready => "ready",
            Step::Installing => "installing",
            Step::Failed(stage, _) => stage,
            Step::Incompatible => "incompatible",
        };
        let http = match offer.step {
            Step::Failed(_, status) => status,
            _ => None,
        };
        Ok(
            json!({"phase":phase,"http":http,"version":offer.release.as_ref().map(|r|&r.version),
        "size":offer.release.as_ref().map(|r|r.size),"bytes":self.progress.bytes.load(Ordering::Acquire)}),
        )
    }
}

impl Updates {
    fn start_check(&self, app: &AppHandle) -> io::Result<()> {
        let mut offer = self.lock()?;
        if self.current == Version::new(0, 0, 0)
            || matches!(
                offer.step,
                Step::Checking | Step::Downloading | Step::Ready | Step::Installing
            )
        {
            return Ok(());
        }
        offer.step = Step::Checking;
        let app = app.clone();
        tauri::async_runtime::spawn_blocking(move || {
            if app.state::<Updates>().check().is_err() {
                platform::alert(words::UPDATE_FAILED)
            }
        });
        Ok(())
    }
    fn check(&self) -> io::Result<()> {
        let result = source::check(&self.current);
        let mut offer = self.lock()?;
        *offer = match result {
            Ok(Some(release)) => Offer {
                step: Step::Available,
                release: Some(release),
            },
            Ok(None) => Offer {
                step: Step::Idle,
                release: None,
            },
            Err(e) => Offer {
                step: Step::failure("checkFailed", &e),
                release: None,
            },
        };
        Ok(())
    }
    fn download(&self, release: Release) -> io::Result<()> {
        let result = discard().and_then(|_| source::fetch(&release, &self.progress, &package()?));
        let mut offer = self.lock()?;
        if self.progress.cancel.load(Ordering::Acquire) {
            offer.step = Step::Available;
            discard()?
        } else if let Err(error) = result {
            offer.step = Step::failure("downloadFailed", &error);
            discard()?
        } else {
            offer.step = Step::Ready;
        }
        Ok(())
    }
    pub fn action(&self, app: &AppHandle, op: Operation, version: &str) -> io::Result<Value> {
        let stale = json!({"error":"stale"});
        if op == Operation::Check {
            self.start_check(app)?;
            return Ok(json!({"ok":null}));
        }
        let mut offer = self.lock()?;
        let Some(release) = offer.release.clone().filter(|r| version == r.version) else {
            return Ok(stale);
        };
        match (op, offer.step) {
            (Operation::DownloadUpdate, Step::Available | Step::Failed(_, _)) => {
                self.progress.bytes.store(0, Ordering::Release);
                self.progress.cancel.store(false, Ordering::Release);
                offer.step = Step::Downloading;
                let app = app.clone();
                tauri::async_runtime::spawn_blocking(move || {
                    if app.state::<Updates>().download(release).is_err() {
                        platform::alert(words::UPDATE_FAILED)
                    }
                });
            }
            (Operation::Cancel, Step::Downloading) => {
                self.progress.cancel.store(true, Ordering::Release)
            }
            (Operation::Cancel, Step::Ready) => {
                discard()?;
                offer.step = Step::Available;
            }
            (Operation::Install, Step::Ready) => {
                let hwnd = app
                    .get_webview_window(MAIN)
                    .ok_or_else(invalid)?
                    .hwnd()
                    .map_err(io::Error::other)?;
                if !platform::confirm(
                    hwnd,
                    &format!("Dalapp {}\n\n{}", release.version, words::INSTALL),
                ) {
                    return Ok(json!({"error":"cancelled"}));
                }
                offer.step = Step::Installing;
                drop(offer);
                if let Err(error) = installer::begin(app, &release, &package()?) {
                    self.lock()?.step = Step::failure("installFailed", &error);
                    return Ok(json!({"error":"install"}));
                }
                app.exit(0);
            }
            _ => return Ok(stale),
        }
        Ok(json!({"ok":null}))
    }
}

pub fn watch(app: AppHandle) -> io::Result<()> {
    thread::Builder::new()
        .name("desktop-release".into())
        .spawn(move || {
            if discard().is_err() {
                platform::alert(words::UPDATE_FAILED)
            }
            loop {
                if app.state::<Updates>().start_check(&app).is_err() {
                    platform::alert(words::UPDATE_FAILED)
                }
                thread::sleep(Duration::from_secs(30 * 60))
            }
        })?;
    Ok(())
}
