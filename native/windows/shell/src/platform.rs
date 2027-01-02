use crate::{host::Host, words};
use dalapp_host::{
    local::desktop::Call,
    webui::contract::{AssistantRef, Empty, Request},
    workspace::Workspace,
};
use serde_json::{Value, json};
use std::{io, path::PathBuf};
use windows::{
    Win32::{
        Foundation::{ERROR_CANCELLED, HWND},
        System::Com::*,
        UI::Shell::{
            FOS_DONTADDTORECENT, FOS_FORCEFILESYSTEM, FOS_PICKFOLDERS, FileOpenDialog,
            IFileOpenDialog, SIGDN_FILESYSPATH, SetCurrentProcessExplicitAppUserModelID,
        },
    },
    core::PCWSTR,
};
use windows_sys::Win32::UI::WindowsAndMessaging::*;
use winreg::{RegKey, enums::HKEY_CURRENT_USER};

const SETTINGS: &str = r"Software\Dalapp\Native";
pub const START: &str = "StartAtLogin";
pub const NOTIFY: &str = "Notifications";

pub fn enabled(key: &str) -> io::Result<bool> {
    let result = RegKey::predef(HKEY_CURRENT_USER)
        .open_subkey(SETTINGS)
        .and_then(|k| k.get_value::<u32, _>(key));
    match result {
        Ok(n) => Ok(n != 0),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(true),
        Err(e) => Err(e),
    }
}
pub fn set(key: &str, on: bool) -> io::Result<()> {
    RegKey::predef(HKEY_CURRENT_USER)
        .create_subkey(SETTINGS)?
        .0
        .set_value(key, &u32::from(on))
}
pub fn wide(text: &str) -> Vec<u16> {
    text.encode_utf16().chain(Some(0)).collect()
}
pub fn identity(id: &str) -> windows::core::Result<()> {
    // SAFETY: the identifier is the one on the installed Start menu link.
    unsafe { SetCurrentProcessExplicitAppUserModelID(PCWSTR(wide(id).as_ptr())) }
}
pub fn alert(text: &str) {
    unsafe {
        MessageBoxW(
            std::ptr::null_mut(),
            wide(text).as_ptr(),
            wide(words::TITLE).as_ptr(),
            MB_OK | MB_ICONERROR,
        );
    }
}
pub fn confirm(parent: HWND, text: &str) -> bool {
    if text.contains('\0') {
        return false;
    }
    // SAFETY: this call owns the UTF-16 buffers until the user dismisses it.
    unsafe {
        MessageBoxW(
            parent.0,
            wide(text).as_ptr(),
            wide(words::TITLE).as_ptr(),
            MB_YESNO | MB_DEFBUTTON2 | MB_ICONWARNING,
        ) == IDYES
    }
}

fn folder(owner: HWND) -> windows::core::Result<Option<PathBuf>> {
    struct Apartment;
    impl Drop for Apartment {
        fn drop(&mut self) {
            unsafe { CoUninitialize() }
        }
    }
    // SAFETY: only called on the shell's blocking worker, balanced on all exits.
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok()?;
        let _guard = Apartment;
        let dialog: IFileOpenDialog =
            CoCreateInstance(&FileOpenDialog, None, CLSCTX_INPROC_SERVER)?;
        dialog.SetOptions(
            dialog.GetOptions()? | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_DONTADDTORECENT,
        )?;
        dialog.SetTitle(PCWSTR(wide(words::CHOOSE).as_ptr()))?;
        if let Err(error) = dialog.Show(Some(owner)) {
            if error.code() == ERROR_CANCELLED.to_hresult() {
                return Ok(None);
            }
            return Err(error);
        }
        let raw = dialog.GetResult()?.GetDisplayName(SIGDN_FILESYSPATH)?;
        let path = raw
            .to_string()
            .map_err(|_| windows::core::Error::from(windows::Win32::Foundation::E_INVALIDARG));
        CoTaskMemFree(Some(raw.0.cast()));
        Ok(Some(PathBuf::from(path?)))
    }
}

fn value(d: &Value, key: &str) -> io::Result<String> {
    d[key]
        .as_str()
        .filter(|s| !s.trim().is_empty() && !s.contains('\0'))
        .map(String::from)
        .ok_or(io::ErrorKind::InvalidInput.into())
}

pub fn authorize(host: &Host, owner: HWND, data: Request) -> io::Result<Value> {
    let cancelled = json!({"error":"cancelled"});
    let required = |value: String| -> io::Result<String> {
        if value.trim().is_empty() || value.contains('\0') {
            Err(io::ErrorKind::InvalidInput.into())
        } else {
            Ok(value)
        }
    };
    let registration = match data {
        Request::Forget(d) => {
            if !confirm(owner, words::FORGET) {
                return Ok(cancelled);
            }
            return host.call(Call::Forget {
                assistant: required(d.assistant)?,
                id: required(d.id)?,
                revision: d.revision,
            });
        }
        Request::Register(d) => d,
        _ => return Err(io::ErrorKind::InvalidInput.into()),
    };
    let assistant = required(registration.assistant)?;
    let project = required(registration.project)?;
    let script = required(registration.script)?;
    let name = required(registration.name)?;
    let Some(folder) = folder(owner).map_err(io::Error::other)? else {
        return Ok(cancelled);
    };
    let _pin = Workspace::open(&folder)?.hold()?;
    // Use the resident's names, not labels supplied by the page.
    let directory = host.call(Call::Use {
        data: Request::Directory(Empty {}),
    })?;
    let projects = host.call(Call::Use {
        data: Request::Projects(AssistantRef {
            assistant: assistant.clone(),
        }),
    })?;
    let person = directory["ok"]["people"]
        .as_array()
        .and_then(|rows| rows.iter().find(|p| p["id"] == assistant))
        .ok_or(io::ErrorKind::NotFound)?;
    let space = projects["ok"]["items"]
        .as_array()
        .and_then(|rows| rows.iter().find(|p| p["item"]["id"] == project))
        .ok_or(io::ErrorKind::NotFound)?;
    let text = words::register(
        &format!("{} · {}", value(person, "name")?, assistant),
        &value(&space["item"], "name")?,
        folder.to_str().ok_or(io::ErrorKind::InvalidInput)?,
        &name,
        &script,
    );
    if !confirm(owner, &text) {
        return Ok(cancelled);
    }
    host.call(Call::Register {
        assistant,
        project,
        folder,
        name,
        script,
    })
}
