use super::{Credential, KEY, Read, Write, denied, io, issue, owned};
use std::{
    ffi::{OsStr, c_void},
    fs::File,
    mem::{size_of, size_of_val},
    os::windows::{
        ffi::OsStrExt,
        io::{AsRawHandle, OwnedHandle},
    },
    path::{Path, PathBuf},
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::{ERROR_SUCCESS, GENERIC_READ, GENERIC_WRITE, HANDLE, LocalFree},
    Security::{
        ACCESS_ALLOWED_ACE, ACL, ACL_SIZE_INFORMATION, AclSizeInformation,
        Authorization::{
            ConvertSidToStringSidW, ConvertStringSecurityDescriptorToSecurityDescriptorW,
            ConvertStringSidToSidW, GetSecurityInfo, SE_FILE_OBJECT,
        },
        CONTAINER_INHERIT_ACE,
        Cryptography::{
            CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
        },
        DACL_SECURITY_INFORMATION, EqualSid, GetAce, GetAclInformation,
        GetSecurityDescriptorControl, GetTokenInformation, OBJECT_INHERIT_ACE,
        OWNER_SECURITY_INFORMATION, PSID, SE_DACL_PROTECTED, SECURITY_ATTRIBUTES, TOKEN_QUERY,
        TOKEN_USER, TokenUser,
    },
    Storage::FileSystem::{
        BY_HANDLE_FILE_INFORMATION, CREATE_NEW, CreateDirectoryW, CreateFileW,
        FILE_ATTRIBUTE_DIRECTORY, FILE_ATTRIBUTE_REPARSE_POINT, FILE_FLAG_BACKUP_SEMANTICS,
        FILE_FLAG_OPEN_REPARSE_POINT, FILE_READ_ATTRIBUTES, FILE_SHARE_READ, FILE_SHARE_WRITE,
        FILE_TYPE_DISK, GetFileInformationByHandle, GetFileType, OPEN_EXISTING, READ_CONTROL,
    },
    System::Threading::{GetCurrentProcess, OpenProcessToken},
};

const KEY_SIZE_LIMIT: usize = 16 << 10;
const ALLOW_ACE: u8 = 0;

pub(super) fn wide(value: &OsStr) -> Vec<u16> {
    value.encode_wide().chain([0]).collect()
}

fn path_name(path: &Path) -> io::Result<Vec<u16>> {
    let value = wide(path.as_os_str());
    if value[..value.len() - 1].contains(&0) {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    Ok(value)
}

pub(super) fn bool_result(result: i32) -> io::Result<()> {
    if result == 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(())
    }
}

struct Local(*mut c_void);
impl Drop for Local {
    fn drop(&mut self) {
        if !self.0.is_null() {
            // SAFETY: each constructor receives its own Win32 LocalAlloc block.
            unsafe {
                LocalFree(self.0);
            }
        }
    }
}

pub(super) struct Descriptor(Local);
impl Descriptor {
    pub(super) fn attributes(&self) -> SECURITY_ATTRIBUTES {
        SECURITY_ATTRIBUTES {
            nLength: size_of::<SECURITY_ATTRIBUTES>() as u32,
            lpSecurityDescriptor: self.0.0,
            bInheritHandle: 0,
        }
    }
}

pub(super) struct User {
    pub(super) text: String,
    sid: Local,
}

impl User {
    pub(super) fn current() -> io::Result<Self> {
        let mut handle = null_mut();
        // SAFETY: GetCurrentProcess returns a live pseudo-handle, output is writable.
        bool_result(unsafe { OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &mut handle) })?;
        let token = owned(handle)?;
        // TOKEN_USER is followed by one SID, whose maximum size is 68 bytes.
        // Reserve aligned storage well beyond that maximum on both view widths.
        let mut storage = [0usize; 32];
        let mut used = 0;
        // SAFETY: buffer is aligned and valid for the stated length.
        bool_result(unsafe {
            GetTokenInformation(
                token.as_raw_handle(),
                TokenUser,
                storage.as_mut_ptr().cast(),
                size_of_val(&storage) as u32,
                &mut used,
            )
        })?;
        // SAFETY: a successful TokenUser call initialized TOKEN_USER and its SID.
        let user = unsafe { &*storage.as_ptr().cast::<TOKEN_USER>() };
        let mut text = null_mut();
        // SAFETY: pointer remains valid while storage is live. Output is LocalAlloc.
        bool_result(unsafe { ConvertSidToStringSidW(user.User.Sid, &mut text) })?;
        let allocated = Local(text.cast());
        // SAFETY: ConvertSidToStringSidW returns a live NUL-terminated UTF-16 string.
        let length = (0..).take_while(|&i| unsafe { *text.add(i) != 0 }).count();
        let string = String::from_utf16(unsafe { std::slice::from_raw_parts(text, length) })
            .map_err(|_| io::ErrorKind::InvalidData)?;
        let mut sid = null_mut();
        // SAFETY: allocation is live and terminated; independently allocated output.
        bool_result(unsafe { ConvertStringSidToSidW(text, &mut sid) })?;
        drop(allocated);
        Ok(Self {
            text: string,
            sid: Local(sid),
        })
    }

    pub(super) fn descriptor(&self, directory: bool) -> io::Result<Descriptor> {
        let flags = if directory { "OICI" } else { "" };
        let sddl = format!("O:{sid}D:P(A;{flags};GA;;;{sid})", sid = self.text);
        let sddl = wide(OsStr::new(&sddl));
        let mut descriptor = null_mut();
        // SAFETY: terminated SDDL, writable allocated-output pointer.
        bool_result(unsafe {
            ConvertStringSecurityDescriptorToSecurityDescriptorW(
                sddl.as_ptr(),
                1,
                &mut descriptor,
                null_mut(),
            )
        })?;
        Ok(Descriptor(Local(descriptor)))
    }

    pub(super) fn verify(&self, handle: HANDLE, directory: bool) -> io::Result<()> {
        let mut owner: PSID = null_mut();
        let mut dacl: *mut ACL = null_mut();
        let mut sd = null_mut();
        // SAFETY: read-only security query of a live handle, with writable outputs.
        let result = unsafe {
            GetSecurityInfo(
                handle,
                SE_FILE_OBJECT,
                OWNER_SECURITY_INFORMATION | DACL_SECURITY_INFORMATION,
                &mut owner,
                null_mut(),
                &mut dacl,
                null_mut(),
                &mut sd,
            )
        };
        if result != ERROR_SUCCESS {
            return Err(io::Error::from_raw_os_error(result as i32));
        }
        let descriptor = Local(sd);
        // SAFETY: owner and DACL, if non-null, belong to the live descriptor.
        if owner.is_null() || dacl.is_null() || unsafe { EqualSid(owner, self.sid.0) } == 0 {
            return Err(denied());
        }
        let mut control = 0;
        let mut revision = 0;
        bool_result(unsafe {
            GetSecurityDescriptorControl(descriptor.0, &mut control, &mut revision)
        })?;
        if control & SE_DACL_PROTECTED == 0 {
            return Err(denied());
        }
        let mut size = ACL_SIZE_INFORMATION::default();
        // SAFETY: size is the right class and size for AclSizeInformation.
        bool_result(unsafe {
            GetAclInformation(
                dacl,
                (&raw mut size).cast(),
                size_of_val(&size) as u32,
                AclSizeInformation,
            )
        })?;
        if size.AceCount != 1 {
            return Err(denied());
        }
        let mut raw = null_mut();
        bool_result(unsafe { GetAce(dacl, 0, &mut raw) })?;
        if raw.is_null() {
            return Err(denied());
        }
        // SAFETY: GetAce returns at least a valid ACE header; the descriptor
        // owns the full ACE. Check its kind and minimum length before SID use.
        let header = unsafe { &*raw.cast::<windows_sys::Win32::Security::ACE_HEADER>() };
        let expected = if directory {
            (OBJECT_INHERIT_ACE | CONTAINER_INHERIT_ACE) as u8
        } else {
            0
        };
        if header.AceType != ALLOW_ACE
            || usize::from(header.AceSize) < size_of::<ACCESS_ALLOWED_ACE>() + 4
            || header.AceFlags != expected
        {
            return Err(denied());
        }
        let ace = raw.cast::<ACCESS_ALLOWED_ACE>();
        // SAFETY: ACCESS_ALLOWED_ACE stores its SID inline beginning at SidStart.
        let ace_sid = unsafe { (&raw mut (*ace).SidStart).cast() };
        if unsafe { EqualSid(ace_sid, self.sid.0) } == 0 {
            return Err(denied());
        }
        Ok(())
    }
}

pub(super) struct Root {
    pub(super) info: BY_HANDLE_FILE_INFORMATION,
    path: PathBuf,
    _handle: OwnedHandle,
}

fn info(handle: &OwnedHandle) -> io::Result<BY_HANDLE_FILE_INFORMATION> {
    let mut info = BY_HANDLE_FILE_INFORMATION::default();
    // SAFETY: live handle and output buffer of the required type.
    if unsafe { GetFileType(handle.as_raw_handle()) } != FILE_TYPE_DISK {
        return Err(denied());
    }
    bool_result(unsafe { GetFileInformationByHandle(handle.as_raw_handle(), &mut info) })?;
    Ok(info)
}

impl Root {
    pub(super) fn open(path: &Path, user: &User) -> io::Result<Self> {
        // The embedding host owns the trusted parent. Resolve only that parent,
        // not the untrusted final component, before the no-reparse open.
        let parent = path.parent().ok_or_else(denied)?;
        let leaf = path.file_name().ok_or_else(denied)?;
        let parent = if parent.as_os_str().is_empty() {
            Path::new(".")
        } else {
            parent
        };
        let path = parent.canonicalize()?.join(leaf);
        let name = path_name(&path)?;
        // SAFETY: verified local name and no delete share; check the opened object below.
        let handle = owned(unsafe {
            CreateFileW(
                name.as_ptr(),
                READ_CONTROL | FILE_READ_ATTRIBUTES,
                FILE_SHARE_READ | FILE_SHARE_WRITE,
                null(),
                OPEN_EXISTING,
                FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS,
                null_mut(),
            )
        })?;
        let info = info(&handle)?;
        if info.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)
            != FILE_ATTRIBUTE_DIRECTORY
        {
            return Err(denied());
        }
        user.verify(handle.as_raw_handle(), true)?;
        Ok(Self {
            path,
            info,
            _handle: handle,
        })
    }
}

fn key_file(root: &Root, user: &User, create: bool) -> io::Result<File> {
    let name = path_name(&root.path.join(KEY))?;
    let descriptor = user.descriptor(false)?;
    let attributes = descriptor.attributes();
    let (access, share, disposition, security) = if create {
        (
            GENERIC_WRITE | READ_CONTROL | FILE_READ_ATTRIBUTES,
            0,
            CREATE_NEW,
            &raw const attributes,
        )
    } else {
        (
            GENERIC_READ | READ_CONTROL,
            FILE_SHARE_READ,
            OPEN_EXISTING,
            null(),
        )
    };
    // SAFETY: root is pinned; no final symlink following or delete sharing.
    let key = owned(unsafe {
        CreateFileW(
            name.as_ptr(),
            access,
            share,
            security,
            disposition,
            FILE_FLAG_OPEN_REPARSE_POINT,
            null_mut(),
        )
    })?;
    let meta = info(&key)?;
    if meta.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT) != 0
        || meta.nNumberOfLinks != 1
    {
        return Err(denied());
    }
    user.verify(key.as_raw_handle(), false)?;
    Ok(key.into())
}

struct Dpapi(CRYPT_INTEGER_BLOB);
impl Dpapi {
    fn bytes(&self) -> io::Result<&[u8]> {
        if self.0.pbData.is_null() || self.0.cbData == 0 || self.0.cbData as usize > KEY_SIZE_LIMIT
        {
            return Err(io::ErrorKind::InvalidData.into());
        }
        // SAFETY: CryptProtectData/CryptUnprotectData returned a buffer of cbData bytes.
        Ok(unsafe { std::slice::from_raw_parts(self.0.pbData, self.0.cbData as usize) })
    }
}
impl Drop for Dpapi {
    fn drop(&mut self) {
        if !self.0.pbData.is_null() {
            // SAFETY: owned DPAPI output. Clear the returned region before LocalFree.
            unsafe {
                for i in 0..self.0.cbData as usize {
                    self.0.pbData.add(i).write_volatile(0);
                }
                LocalFree(self.0.pbData.cast());
            }
        }
    }
}

fn dpapi(input: &mut [u8], encrypt: bool) -> io::Result<Dpapi> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: input.len() as u32,
        pbData: input.as_mut_ptr(),
    };
    let mut output = Dpapi(CRYPT_INTEGER_BLOB::default());
    // SAFETY: buffers live through these synchronous calls. No machine scope,
    // UI fallback, caller-controlled data description, or persistent entropy.
    bool_result(unsafe {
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
    })?;
    Ok(output)
}

pub fn initialize(root: &Path) -> io::Result<Credential> {
    let user = User::current()?;
    let credential = issue()?;
    let name = path_name(root)?;
    let descriptor = user.descriptor(true)?;
    let mut bytes = *credential.key_bytes();
    let protected = dpapi(&mut bytes, true);
    for byte in &mut bytes {
        // SAFETY: one exclusive pointer to each byte of the temporary key copy.
        unsafe {
            std::ptr::write_volatile(byte, 0);
        }
    }
    let protected = protected?;
    // SAFETY: a new exclusive directory with a private, inherited DACL.
    bool_result(unsafe { CreateDirectoryW(name.as_ptr(), &descriptor.attributes()) })?;
    let root = Root::open(root, &user)?;
    let mut key = key_file(&root, &user, true)?;
    key.write_all(protected.bytes()?)?;
    key.sync_all()?;
    Ok(credential)
}

pub fn unlock(root: &Path) -> io::Result<Credential> {
    let user = User::current()?;
    let root = Root::open(root, &user)?;
    let key = key_file(&root, &user, false)?;
    let mut bytes = Vec::new();
    key.take((KEY_SIZE_LIMIT + 1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.is_empty() || bytes.len() > KEY_SIZE_LIMIT {
        return Err(io::ErrorKind::InvalidData.into());
    }
    let clear = dpapi(&mut bytes, false)?;
    let key = clear
        .bytes()?
        .try_into()
        .map_err(|_| io::ErrorKind::InvalidData)?;
    Ok(Credential::restore(key))
}
