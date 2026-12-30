use std::{
    ffi::{OsStr, OsString, c_void},
    fs::File,
    io,
    mem::{size_of, zeroed},
    os::windows::{
        ffi::OsStrExt,
        io::{AsRawHandle, FromRawHandle},
    },
    path::{Component, Path, Prefix},
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::{HANDLE, INVALID_HANDLE_VALUE},
    Storage::FileSystem::{
        BY_HANDLE_FILE_INFORMATION, CreateFileW, FILE_ATTRIBUTE_DIRECTORY,
        FILE_ATTRIBUTE_REPARSE_POINT, FILE_BASIC_INFO, FILE_FLAG_BACKUP_SEMANTICS,
        FILE_FLAG_OPEN_REPARSE_POINT, FILE_GENERIC_READ, FILE_GENERIC_WRITE, FILE_ID_INFO,
        FILE_SHARE_DELETE, FILE_SHARE_READ, FILE_SHARE_WRITE, FILE_TYPE_DISK, FileBasicInfo,
        FileIdInfo, GetDriveTypeW, GetFileInformationByHandle, GetFileInformationByHandleEx,
        GetFileType, OPEN_EXISTING,
    },
};

const SHARE: u32 = FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE;
const FILE_OPEN: u32 = 1;
const DIRECTORY: u32 = 1;
const SYNCHRONOUS_NONALERT: u32 = 0x20;
const NON_DIRECTORY: u32 = 0x40;
const OPEN_REPARSE: u32 = 0x0020_0000;
const CASE_INSENSITIVE: u32 = 0x40;

#[repr(C)]
struct UnicodeString {
    length: u16,
    capacity: u16,
    buffer: *mut u16,
}

#[repr(C)]
struct ObjectAttributes {
    length: u32,
    root: HANDLE,
    name: *mut UnicodeString,
    attributes: u32,
    security_descriptor: *mut c_void,
    security_qos: *mut c_void,
}

#[repr(C)]
struct IoStatus {
    status_or_pointer: isize,
    information: usize,
}

#[link(name = "ntdll")]
unsafe extern "system" {
    fn NtCreateFile(
        handle: *mut HANDLE,
        access: u32,
        attrs: *mut ObjectAttributes,
        status: *mut IoStatus,
        allocation: *const i64,
        attributes: u32,
        share: u32,
        disposition: u32,
        options: u32,
        ea: *const c_void,
        ea_bytes: u32,
    ) -> i32;
    fn RtlNtStatusToDosError(status: i32) -> u32;
}

fn info(file: &File) -> io::Result<BY_HANDLE_FILE_INFORMATION> {
    let mut value = unsafe { zeroed() };
    if unsafe { GetFileInformationByHandle(file.as_raw_handle(), &mut value) } == 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(value)
}

fn checked(handle: HANDLE, directory: bool) -> io::Result<File> {
    // Both native opens transfer ownership on success.
    let file = unsafe { File::from_raw_handle(handle) };
    let attributes = info(&file)?.dwFileAttributes;
    if (attributes & FILE_ATTRIBUTE_DIRECTORY != 0) != directory
        || attributes & FILE_ATTRIBUTE_REPARSE_POINT != 0
        || unsafe { GetFileType(handle) } != FILE_TYPE_DISK
    {
        return Err(super::changed());
    }
    Ok(file)
}

fn child(parent: &File, component: &OsStr, directory: bool) -> io::Result<File> {
    let mut wide: Vec<u16> = component.encode_wide().collect();
    if wide.is_empty() || wide.contains(&0) || wide.len() > 255 {
        return Err(super::changed());
    }
    let bytes = (wide.len() * 2) as u16;
    let mut name = UnicodeString {
        length: bytes,
        capacity: bytes,
        buffer: wide.as_mut_ptr(),
    };
    let mut attrs = ObjectAttributes {
        length: size_of::<ObjectAttributes>() as u32,
        root: parent.as_raw_handle(),
        name: &mut name,
        attributes: CASE_INSENSITIVE,
        security_descriptor: null_mut(),
        security_qos: null_mut(),
    };
    let mut status = IoStatus {
        status_or_pointer: 0,
        information: 0,
    };
    let mut handle = null_mut();
    let result = unsafe {
        NtCreateFile(
            &mut handle,
            FILE_GENERIC_READ,
            &mut attrs,
            &mut status,
            null(),
            0,
            SHARE,
            FILE_OPEN,
            OPEN_REPARSE | SYNCHRONOUS_NONALERT | if directory { DIRECTORY } else { NON_DIRECTORY },
            null(),
            0,
        )
    };
    if result < 0 {
        return Err(io::Error::from_raw_os_error(
            unsafe { RtlNtStatusToDosError(result) } as i32,
        ));
    }
    checked(handle, directory)
}

pub(super) fn root(path: &Path) -> io::Result<Vec<File>> {
    let mut parts = path.components();
    let Some(Component::Prefix(prefix)) = parts.next() else {
        return Err(super::changed());
    };
    let (Prefix::Disk(drive) | Prefix::VerbatimDisk(drive)) = prefix.kind() else {
        return Err(super::changed());
    };
    if parts.next() != Some(Component::RootDir) {
        return Err(super::changed());
    }
    // A mapped network share can also have a DOS drive letter. Only use
    // drives reported as local (removable, fixed, optical, RAM disk).
    let letter = [u16::from(drive), b':' as u16, b'\\' as u16, 0];
    if !matches!(unsafe { GetDriveTypeW(letter.as_ptr()) }, 2 | 3 | 5 | 6) {
        return Err(super::changed());
    }
    let mut anchor = OsString::from(prefix.as_os_str());
    anchor.push("\\");
    let wide: Vec<u16> = anchor.encode_wide().chain([0]).collect();
    let handle = unsafe {
        CreateFileW(
            wide.as_ptr(),
            FILE_GENERIC_READ,
            SHARE,
            null(),
            OPEN_EXISTING,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
            null_mut(),
        )
    };
    if handle == INVALID_HANDLE_VALUE {
        return Err(io::Error::last_os_error());
    }
    let mut chain = vec![checked(handle, true)?];
    for part in parts {
        let Component::Normal(name) = part else {
            return Err(super::changed());
        };
        chain.push(child(chain.last().ok_or_else(super::changed)?, name, true)?);
    }
    Ok(chain)
}

pub(super) fn walk(root: &File, parts: &[&str]) -> io::Result<Vec<File>> {
    let mut chain = Vec::new();
    for (index, part) in parts.iter().enumerate() {
        chain.push(child(
            chain.last().unwrap_or(root),
            OsStr::new(part),
            index + 1 != parts.len(),
        )?);
    }
    Ok(chain)
}

pub(super) fn id(file: &File) -> io::Result<(u64, [u8; 16])> {
    let mut value: FILE_ID_INFO = unsafe { zeroed() };
    if unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileIdInfo,
            (&mut value as *mut FILE_ID_INFO).cast(),
            size_of::<FILE_ID_INFO>() as u32,
        )
    } == 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok((value.VolumeSerialNumber, value.FileId.Identifier))
}

#[derive(PartialEq, Eq)]
pub(super) struct Stamp(u64, i64, i64, i64);

pub(super) fn stamp(file: &File) -> io::Result<(Stamp, u64)> {
    let m = info(file)?;
    if m.nNumberOfLinks != 1
        || m.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT) != 0
    {
        return Err(super::changed());
    }
    let mut basic: FILE_BASIC_INFO = unsafe { zeroed() };
    if unsafe {
        GetFileInformationByHandleEx(
            file.as_raw_handle(),
            FileBasicInfo,
            (&mut basic as *mut FILE_BASIC_INFO).cast(),
            size_of::<FILE_BASIC_INFO>() as u32,
        )
    } == 0
    {
        return Err(io::Error::last_os_error());
    }
    let size = (u64::from(m.nFileSizeHigh) << 32) | u64::from(m.nFileSizeLow);
    Ok((
        Stamp(
            size,
            basic.CreationTime,
            basic.LastWriteTime,
            basic.ChangeTime,
        ),
        size,
    ))
}

pub(super) fn reader(file: &File) -> io::Result<File> {
    // Each walk created its own file pointer; only this read shares that pointer.
    file.try_clone()
}

/// During dispatch, deny renames on each already validated directory. The
/// original read-only selection remains movable between commands.
pub(super) fn hold(file: &File) -> io::Result<File> {
    use windows_sys::Win32::Storage::FileSystem::{FILE_READ_ATTRIBUTES, ReOpenFile};
    // SAFETY: file is live, opened on a directory. ReOpenFile returns a new owned handle.
    let pinned = unsafe {
        ReOpenFile(
            file.as_raw_handle(),
            FILE_READ_ATTRIBUTES,
            FILE_SHARE_READ | FILE_SHARE_WRITE,
            FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT,
        )
    };
    if pinned == INVALID_HANDLE_VALUE {
        return Err(io::Error::last_os_error());
    }
    checked(pinned, true)
}

/// Open a direct write handle relative to the already-verified parent directory handle,
/// refusing reparse points, hardlinks, replaced files, or concurrent stamp changes
/// before truncating or writing a single byte.
pub(super) fn writer(
    parent: &File,
    leaf: &str,
    expected: &File,
    expected_stamp: &Stamp,
) -> io::Result<File> {
    let mut wide: Vec<u16> = OsStr::new(leaf).encode_wide().collect();
    if wide.is_empty() || wide.contains(&0) || wide.len() > 255 {
        return Err(super::changed());
    }
    let bytes = (wide.len() * 2) as u16;
    let mut name = UnicodeString {
        length: bytes,
        capacity: bytes,
        buffer: wide.as_mut_ptr(),
    };
    let mut attrs = ObjectAttributes {
        length: size_of::<ObjectAttributes>() as u32,
        root: parent.as_raw_handle(),
        name: &mut name,
        attributes: CASE_INSENSITIVE,
        security_descriptor: null_mut(),
        security_qos: null_mut(),
    };
    let mut status = IoStatus {
        status_or_pointer: 0,
        information: 0,
    };
    let mut handle = null_mut();
    let result = unsafe {
        NtCreateFile(
            &mut handle,
            FILE_GENERIC_READ | FILE_GENERIC_WRITE,
            &mut attrs,
            &mut status,
            null(),
            0,
            SHARE,
            FILE_OPEN,
            OPEN_REPARSE | SYNCHRONOUS_NONALERT | NON_DIRECTORY,
            null(),
            0,
        )
    };
    if result < 0 {
        return Err(io::Error::from_raw_os_error(
            unsafe { RtlNtStatusToDosError(result) } as i32,
        ));
    }
    let file = checked(handle, false)?;
    if id(&file)? != id(expected)? {
        return Err(super::changed());
    }
    let (current, _) = stamp(&file)?;
    if &current != expected_stamp {
        return Err(super::changed());
    }
    Ok(file)
}
