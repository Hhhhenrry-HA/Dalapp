//! Per-user DPAPI wrapping, the same scheme `owner.key` uses. The data root's
//! private inherited DACL already restricts the directory and files to the user.
use dalapp_kernel::{Error, Result};
use std::{
    fs::{self, File},
    io,
    path::Path,
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::LocalFree,
    Security::Cryptography::{
        CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
    },
};

struct Blob(CRYPT_INTEGER_BLOB);
impl Drop for Blob {
    fn drop(&mut self) {
        if !self.0.pbData.is_null() {
            // SAFETY: DPAPI-owned output; cleared before LocalFree.
            unsafe {
                for i in 0..self.0.cbData as usize {
                    self.0.pbData.add(i).write_volatile(0);
                }
                LocalFree(self.0.pbData.cast());
            }
        }
    }
}

fn dpapi(input: &mut [u8], encrypt: bool) -> Result<Vec<u8>> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: u32::try_from(input.len()).map_err(|_| Error::Invalid)?,
        pbData: input.as_mut_ptr(),
    };
    let mut output = Blob(CRYPT_INTEGER_BLOB::default());
    // SAFETY: buffers live through these synchronous calls. User scope, no UI,
    // no caller description or extra entropy.
    let ok = unsafe {
        if encrypt {
            CryptProtectData(
                &input,
                null(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output.0,
            )
        } else {
            CryptUnprotectData(
                &input,
                null_mut(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output.0,
            )
        }
    };
    if ok == 0 || output.0.pbData.is_null() {
        return Err(io::Error::last_os_error().into());
    }
    // SAFETY: DPAPI returned cbData bytes at pbData.
    Ok(unsafe { std::slice::from_raw_parts(output.0.pbData, output.0.cbData as usize) }.to_vec())
}

pub(crate) fn protect(clear: &mut [u8]) -> Result<Vec<u8>> {
    dpapi(clear, true)
}

pub(crate) fn unprotect(sealed: &mut [u8]) -> Result<Vec<u8>> {
    dpapi(sealed, false)
}

pub(crate) fn create_dir(dir: &Path) -> Result<()> {
    match fs::create_dir(dir) {
        Err(e) if e.kind() != io::ErrorKind::AlreadyExists => Err(e.into()),
        _ => Ok(()),
    }
}

pub(crate) fn create_file(path: &Path) -> Result<File> {
    // Vault owns this exact .new name under the writer lock. Unlink an
    // interrupted stage rather than opening and truncating its target.
    match File::create_new(path) {
        Err(e) if e.kind() == io::ErrorKind::AlreadyExists => {
            fs::remove_file(path)?;
            Ok(File::create_new(path)?)
        }
        other => Ok(other?),
    }
}
