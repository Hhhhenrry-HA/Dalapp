use super::*;
use crate::platform::wide;
use std::{
    env,
    os::windows::{ffi::OsStrExt, process::CommandExt},
    process::{Command, Stdio},
};
use windows_sys::Win32::System::{
    ApplicationInstallationAndServicing::*, Threading::CREATE_NO_WINDOW,
};

#[derive(Default)]
struct Handle(MSIHANDLE);
impl Drop for Handle {
    fn drop(&mut self) {
        if self.0 != 0 {
            unsafe {
                MsiCloseHandle(self.0);
            }
        }
    }
}
fn property(db: &Handle, key: &str) -> io::Result<String> {
    let query = wide(&format!(
        "SELECT `Value` FROM `Property` WHERE `Property`='{key}'"
    ));
    let mut view = Handle::default();
    let mut row = Handle::default();
    let mut text = [0u16; 128];
    let mut len = text.len() as u32;
    // SAFETY: fixed, read-only property names. Strings are terminated, and
    // the MSI API gets an explicit output capacity including the terminator.
    unsafe {
        if MsiDatabaseOpenViewW(db.0, query.as_ptr(), &mut view.0) != 0
            || MsiViewExecute(view.0, 0) != 0
            || MsiViewFetch(view.0, &mut row.0) != 0
            || MsiRecordGetStringW(row.0, 1, text.as_mut_ptr(), &mut len) != 0
        {
            return Err(invalid());
        }
    }
    String::from_utf16(&text[..len as usize]).map_err(|_| invalid())
}
pub(super) fn verify(path: &Path, release: &Release) -> io::Result<()> {
    let mut db = Handle::default();
    let path: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
    if unsafe { MsiOpenDatabaseW(path.as_ptr(), MSIDBOPEN_READONLY, &mut db.0) } != 0 {
        return Err(invalid());
    }
    let code = format!("{{{}}}", env!("DALAPP_UPGRADE"));
    if !property(&db, "UpgradeCode")?.eq_ignore_ascii_case(&code)
        || property(&db, "ProductVersion")? != release.version
    {
        return Err(invalid());
    }
    Ok(())
}

pub(super) fn begin(app: &AppHandle, release: &Release, path: &Path) -> io::Result<()> {
    use std::io::Read;
    let mut file = fs::File::open(path)?;
    let mut hash = Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hash.update(&buf[..n]);
    }
    if file.metadata()?.len() != release.size || hex(hash) != release.digest {
        return Err(invalid());
    }
    verify(path, release)?;
    let system = env::var_os("SystemRoot")
        .map(PathBuf::from)
        .ok_or(io::ErrorKind::NotFound)?;
    let mut command = Command::new(system.join(r"System32\WindowsPowerShell\v1.0\powershell.exe"));
    command
        .args([
            "-NoProfile",
            "-NonInteractive",
            "-WindowStyle",
            "Hidden",
            "-Command",
            include_str!("install.ps1"),
        ])
        .env("DALAPP_PACKAGE", path)
        .env("DALAPP_EXPECTED", &release.digest)
        .env("DALAPP_WINDOW", env::current_exe()?)
        .env("DALAPP_PARENT", std::process::id().to_string())
        .env("DALAPP_FAILURE", words::INSTALL_FAILED)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());
    let host = app.state::<Host>();
    host.stop()?;
    if let Err(error) = command.spawn() {
        host.resume()?;
        return Err(error);
    }
    Ok(())
}
