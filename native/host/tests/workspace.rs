#![cfg(any(windows, target_os = "linux"))]

use dalapp_host::workspace::Workspace;
use dalapp_kernel::resources::MAX_FILE_BYTES;
use std::{fs, io, path::Path};
use tempfile::TempDir;

#[cfg(target_os = "linux")]
#[path = "workspace/owner.rs"]
mod owner;

fn project() -> io::Result<TempDir> {
    // Canonicalize only the test harness parent (e.g. a redirected Windows
    // temp directory); production must reject nonliteral selected roots.
    let parent = Path::new(env!("CARGO_TARGET_TMPDIR")).canonicalize()?;
    tempfile::tempdir_in(parent)
}

#[test]
fn approval_binds_workspace_chain_exact_object_content_and_limits() -> io::Result<()> {
    let dir = project()?;
    let note = dir.path().join("sub/note.txt");
    fs::create_dir(note.parent().unwrap())?;
    fs::write(&note, b"first")?;
    let workspace = Workspace::open(dir.path())?;
    for illegal in [
        "",
        "../note.txt",
        "/note.txt",
        "sub/./note.txt",
        "sub//note.txt",
        "sub\\note.txt",
        "sub/note.txt:extra",
        "sub/note.txt.",
    ] {
        assert!(workspace.preview(illegal).is_err());
    }
    let approved = workspace.preview("sub/note.txt")?;
    assert_eq!(approved.size(), 5);
    assert_eq!(
        approved.digest(),
        "a7937b64b8caa58f03721bb6bacf5c78cb235febe0e70b1b84cd99541461a08e"
    );
    assert_eq!(workspace.read(&approved)?, b"first");
    assert!(Workspace::open(dir.path())?.read(&approved).is_err());

    fs::write(&note, b"other")?;
    assert!(workspace.read(&approved).is_err());
    let approved = workspace.preview("sub/note.txt")?;
    let replacement = dir.path().join("sub/replacement.txt");
    fs::write(&replacement, b"other")?;
    let old = dir.path().join("old.txt");
    fs::rename(&note, &old)?;
    fs::rename(replacement, &note)?;
    assert!(workspace.read(&approved).is_err());
    assert_eq!(
        workspace.read(&workspace.preview("sub/note.txt")?)?,
        b"other"
    );

    let approved = workspace.preview("sub/note.txt")?;
    fs::hard_link(&note, dir.path().join("second-name"))?;
    assert!(workspace.read(&approved).is_err());
    assert!(workspace.preview("second-name").is_err());
    fs::File::create(dir.path().join("over-budget"))?.set_len(MAX_FILE_BYTES as u64 + 1)?;
    assert!(workspace.preview("over-budget").is_err());
    Ok(())
}

#[test]
fn picker_import_cannot_overwrite_changes_on_either_side() -> dalapp_kernel::Result<()> {
    use dalapp_host::{commands::Commands, workspace::Import};
    use dalapp_kernel::{
        Credential, Error, Home,
        resources::{Kind, Resources},
    };
    use dalapp_resident::{Ports, Resident};
    let container = project()?;
    let selected = project()?;
    let note = selected.path().join("note");
    fs::write(&note, b"first")?;
    let workspace = Workspace::open(selected.path())?;
    let owner = Credential::issue()?;
    let h = Home::create(&container.path().join("home"), &owner)?;
    let t = h.create_assistant(&owner, "A")?;
    let id = Resources::new(&h, &owner, &Commands::default())
        .create(Kind::Project, Some(&t), "P", "")?
        .id;
    let resident = Resident::start(h, owner, Ports::default())?;
    let choose = || {
        let choice = resident.prepare_import(&t, &id, "report", None)?;
        Ok::<_, dalapp_kernel::Error>(Import::prepare(&workspace, "note", &resident, choice)?)
    };
    let pending = choose()?;
    fs::write(&note, b"other")?;
    assert!(pending.confirm().is_err());
    let stale = choose()?;
    let approved = choose()?;
    let expected = approved.snapshot().digest().to_string();
    let saved = approved.confirm()?;
    assert_eq!(saved.digest, expected);
    assert_eq!(saved.revision, 1);
    assert!(matches!(stale.confirm(), Err(Error::Stale)));
    assert_eq!(fs::read(note)?, b"other");
    resident.close()
}

#[cfg(windows)]
#[test]
fn a_directory_junction_is_not_a_workspace_directory() -> io::Result<()> {
    use std::os::windows::{fs::OpenOptionsExt, io::AsRawHandle};
    use windows_sys::Win32::{
        Storage::FileSystem::{FILE_FLAG_BACKUP_SEMANTICS, FILE_FLAG_OPEN_REPARSE_POINT},
        System::IO::DeviceIoControl,
    };
    let parent = project()?;
    let root = parent.path().join("project");
    let target = parent.path().join("other");
    let junction = root.join("junction");
    fs::create_dir_all(&junction)?;
    fs::create_dir(&target)?;
    fs::write(target.join("note"), b"outside project")?;
    let target_name = target
        .to_str()
        .ok_or_else(|| io::Error::other("test path is not Unicode"))?;
    let print = target_name.strip_prefix(r"\\?\").unwrap_or(target_name);
    let substitute: Vec<_> = format!(r"\??\{print}").encode_utf16().collect();
    let print: Vec<_> = print.encode_utf16().collect();
    let substitute_bytes = u16::try_from(substitute.len() * 2).map_err(io::Error::other)?;
    let print_bytes = u16::try_from(print.len() * 2).map_err(io::Error::other)?;
    let mut data = Vec::new();
    data.extend_from_slice(&0xa000_0003_u32.to_le_bytes()); // IO_REPARSE_TAG_MOUNT_POINT
    for field in [
        8 + substitute_bytes + print_bytes + 4,
        0,
        0,
        substitute_bytes,
        substitute_bytes + 2,
        print_bytes,
    ] {
        data.extend_from_slice(&field.to_le_bytes());
    }
    for word in substitute.into_iter().chain([0]).chain(print).chain([0]) {
        data.extend_from_slice(&word.to_le_bytes());
    }
    let handle = fs::OpenOptions::new()
        .write(true)
        .custom_flags(FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT)
        .open(&junction)?;
    let mut returned = 0;
    // FSCTL_SET_REPARSE_POINT against a directory created by this test only.
    if unsafe {
        DeviceIoControl(
            handle.as_raw_handle(),
            0x0009_00a4,
            data.as_ptr().cast(),
            data.len() as u32,
            std::ptr::null_mut(),
            0,
            &mut returned,
            std::ptr::null_mut(),
        )
    } == 0
    {
        return Err(io::Error::last_os_error());
    }
    drop(handle);
    assert_eq!(fs::read(junction.join("note"))?, b"outside project");
    let workspace = Workspace::open(&root)?;
    assert!(workspace.preview("junction/note").is_err());
    assert!(Workspace::open(&junction).is_err());
    fs::remove_dir(junction)?;
    assert!(target.join("note").is_file());
    Ok(())
}

#[cfg(target_os = "linux")]
#[test]
fn root_and_intermediate_links_cannot_redirect_import() -> io::Result<()> {
    use std::os::unix::fs::symlink;
    let parent = project()?;
    let root = parent.path().join("project");
    let other = parent.path().join("other");
    fs::create_dir_all(root.join("sub"))?;
    fs::create_dir_all(other.join("sub"))?;
    fs::write(root.join("sub/note"), b"same")?;
    fs::write(other.join("sub/note"), b"same")?;
    let workspace = Workspace::open(&root)?;
    let snapshot = workspace.preview("sub/note")?;
    symlink(other.join("sub/note"), root.join("shortcut"))?;
    assert!(workspace.preview("shortcut").is_err());
    fs::rename(root.join("sub"), root.join("previous"))?;
    symlink(other.join("sub"), root.join("sub"))?;
    assert!(workspace.read(&snapshot).is_err());
    fs::rename(&root, parent.path().join("moved"))?;
    symlink(&other, &root)?;
    assert!(Workspace::open(&root).is_err());
    assert!(workspace.read(&snapshot).is_err());
    Ok(())
}

#[test]
fn direct_edit_separates_managed_copy_from_original_rejects_replacement_and_writes_pinned_receipt()
-> io::Result<()> {
    use dalapp_host::workspace::DirectEdit;
    let parent = project()?;
    let root = parent.path().join("proj");
    fs::create_dir_all(root.join("src"))?;
    let target = root.join("src/app.txt");
    fs::write(&target, b"original v1")?;
    let workspace = Workspace::open(&root)?;

    // 1. Preparing DirectEdit pins original without modifying disk; dropping without confirm leaves original untouched.
    let draft = DirectEdit::prepare(&workspace, "src/app.txt", b"proposed v2".to_vec())?;
    assert_eq!(draft.relative(), "src/app.txt");
    assert_eq!(draft.snapshot().size(), b"original v1".len());
    assert_eq!(draft.after_size(), b"proposed v2".len());
    assert_ne!(draft.snapshot().digest(), draft.after_digest());
    assert_eq!(fs::read(&target)?, b"original v1");
    drop(draft);
    assert_eq!(fs::read(&target)?, b"original v1");

    // 2. Target replacement (different file moved into place with SAME content!) must be rejected on confirm!
    let edit_before_swap = DirectEdit::prepare(&workspace, "src/app.txt", b"swap write".to_vec())?;
    let replacement = root.join("src/other.txt");
    fs::write(&replacement, b"original v1")?;
    fs::remove_file(&target)?;
    fs::rename(&replacement, &target)?;
    let err = edit_before_swap.confirm().unwrap_err();
    assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    assert_eq!(fs::read(&target)?, b"original v1");

    // 3. Hardlink added to target between prepare and confirm must be rejected!
    let edit_before_link = DirectEdit::prepare(&workspace, "src/app.txt", b"link write".to_vec())?;
    let alias = root.join("src/alias.txt");
    fs::hard_link(&target, &alias)?;
    let err = edit_before_link.confirm().unwrap_err();
    assert_eq!(err.kind(), io::ErrorKind::InvalidData);
    assert_eq!(fs::read(&target)?, b"original v1");
    fs::remove_file(&alias)?;

    // 4. Clean owner-confirmed DirectEdit writes pinned original and returns exact before/after receipt!
    let approved = DirectEdit::prepare(&workspace, "src/app.txt", b"owner approved v2".to_vec())?;
    let before_digest = approved.snapshot().digest().to_owned();
    let expected_after = approved.after_digest().to_owned();
    let receipt = approved.confirm()?;
    assert_eq!(receipt.relative, "src/app.txt");
    assert_eq!(receipt.before_digest, before_digest);
    assert_eq!(receipt.after_digest, expected_after);
    assert_eq!(receipt.bytes_written, b"owner approved v2".len());
    assert_eq!(fs::read(&target)?, b"owner approved v2");
    Ok(())
}
