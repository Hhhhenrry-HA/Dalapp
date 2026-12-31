//! The desktop owns a pipe client, not an open Home. Only init can create
//! data. A disappearing or damaged home is never recreated on reconnect.
use dalapp_host::local::desktop::{Call, Window};
use serde_json::Value;
use std::{
    env, fs, io,
    os::windows::{
        io::{AsRawHandle, FromRawHandle, OwnedHandle},
        process::CommandExt,
    },
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::Mutex,
    thread,
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::WAIT_OBJECT_0,
    System::Threading::{CREATE_NO_WINDOW, OpenProcess, PROCESS_SYNCHRONIZE, WaitForSingleObject},
};

pub fn base() -> io::Result<PathBuf> {
    let local = env::var_os("LOCALAPPDATA")
        .map(PathBuf::from)
        .filter(|p| p.is_absolute())
        .ok_or(io::ErrorKind::NotFound)?;
    Ok(local.join(r"Dalapp\Native"))
}

fn host(root: &Path, verb: &str) -> io::Result<Command> {
    let mut cmd = Command::new(env::current_exe()?.with_file_name("dalapp-host.exe"));
    cmd.arg(verb)
        .arg(root)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    Ok(cmd)
}

fn connect(root: &Path) -> io::Result<Window> {
    match Window::connect(root) {
        Err(e) if e.kind() == io::ErrorKind::NotFound => {}
        result => return result,
    }
    // Only attempt to start a missing listener. The resident's writer lock
    // arbitrates a race with another login. Never replace a busy instance.
    let mut child = host(root, "serve")?.spawn()?;
    let until = Instant::now() + Duration::from_secs(15);
    loop {
        match Window::connect(root) {
            Err(e) if e.kind() == io::ErrorKind::NotFound && Instant::now() < until => {
                if child.try_wait()?.is_some() {
                    return Window::connect(root);
                }
                thread::sleep(Duration::from_millis(80))
            }
            result => return result,
        }
    }
}

pub struct Host {
    root: PathBuf,
    home: String,
    state: Mutex<Session>,
}
struct Session {
    connected: Option<Window>,
    stopping: bool,
}

impl Host {
    pub fn start() -> io::Result<Self> {
        let base = base()?;
        fs::create_dir_all(&base)?;
        let root = base.join("resident");
        if !root.join("home").try_exists()? {
            let old = base
                .parent()
                .ok_or(io::ErrorKind::InvalidData)?
                .join("data");
            let mut launch = if old.try_exists()? {
                let mut command = host(&root, "upgrade37")?;
                command.arg(old);
                command
            } else {
                host(&root, "init")?
            };
            if !launch.status()?.success() {
                return Err(io::ErrorKind::InvalidData.into());
            }
        }
        let window = connect(&root)?;
        Ok(Self {
            root,
            home: window.home().into(),
            state: Mutex::new(Session {
                connected: Some(window),
                stopping: false,
            }),
        })
    }
    pub fn call(&self, call: Call) -> io::Result<Value> {
        let mut state = self.state.lock().map_err(|_| io::ErrorKind::Other)?;
        if state.stopping {
            return Err(io::ErrorKind::NotConnected.into());
        }
        if state.connected.is_none() {
            let window = connect(&self.root)?;
            if window.home() != self.home {
                return Err(io::ErrorKind::PermissionDenied.into());
            }
            state.connected = Some(window)
        }
        let window = state
            .connected
            .as_ref()
            .ok_or(io::ErrorKind::NotConnected)?;
        let result = window.request(call);
        if result.is_err() || result.as_ref().is_ok_and(|r| r["error"] == "unavailable") {
            // Never replay a write. Next call re-establishes the handoff.
            state.connected = None;
        }
        result
    }
    pub fn retire(&self) {
        // MSI stops the resident after closing the window. Do not reconnect
        // from a notification poll between those two actions.
        if let Ok(mut state) = self.state.lock() {
            state.stopping = true
        }
    }
    pub fn stop(&self) -> io::Result<()> {
        let mut state = self.state.lock().map_err(|_| io::ErrorKind::Other)?;
        if state.stopping {
            return Err(io::ErrorKind::WouldBlock.into());
        }
        let window = state.connected.take().ok_or(io::ErrorKind::NotConnected)?;
        finish(&window)?;
        state.stopping = true;
        Ok(())
    }
    pub fn resume(&self) -> io::Result<()> {
        self.state
            .lock()
            .map_err(|_| io::ErrorKind::Other)?
            .stopping = false;
        self.call(Call::Session).map(|_| ())
    }
}
fn finish(window: &Window) -> io::Result<()> {
    // SAFETY: this handle only allows waiting for the authenticated process.
    let raw = unsafe { OpenProcess(PROCESS_SYNCHRONIZE, 0, window.pid) };
    if raw.is_null() {
        return Err(io::Error::last_os_error());
    }
    let owned = unsafe { OwnedHandle::from_raw_handle(raw) };
    if !window
        .request(Call::Shutdown)?
        .get("ok")
        .is_some_and(Value::is_null)
    {
        return Err(io::ErrorKind::PermissionDenied.into());
    }
    // SAFETY: owned remains live until the wait ends. No forced termination.
    if unsafe { WaitForSingleObject(owned.as_raw_handle(), 30_000) } != WAIT_OBJECT_0 {
        return Err(io::ErrorKind::TimedOut.into());
    }
    Ok(())
}

pub fn stop_existing() -> io::Result<()> {
    let root = base()?.join("resident");
    if !root.try_exists()? {
        return Ok(());
    }
    match Window::connect(&root) {
        Ok(window) => finish(&window),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e),
    }
}
