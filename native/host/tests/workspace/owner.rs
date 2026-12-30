//! Losing an original or exposing a private file cannot be repaired by
//! replaying a request. Exercise the real local launcher with isolated data.
use dalapp_host::{self as host, commands::Commands};
use dalapp_kernel::{
    Error, Result,
    resources::{Kind, Resources},
};
use serde_json::{Value, json};
use std::{
    env, fs,
    io::{self, BufRead, BufReader, Read, Write},
    os::unix::fs::{MetadataExt, PermissionsExt},
    path::Path,
    process::{Child, ChildStdout, Command, Stdio},
};

struct Session {
    child: Child,
    output: BufReader<ChildStdout>,
}

impl Session {
    fn begin(root: &Path, action: &str, selection: &Value) -> io::Result<(Self, Value)> {
        let mut child = Command::new(env!("CARGO_BIN_EXE_dalapp-host"))
            .arg(action)
            .arg(root)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()?;
        let output = BufReader::new(child.stdout.take().unwrap());
        let mut session = Self { child, output };
        writeln!(session.child.stdin.as_mut().unwrap(), "{selection}")?;
        let first = session.line()?;
        Ok((session, first))
    }

    fn line(&mut self) -> io::Result<Value> {
        let mut text = String::new();
        self.output.read_line(&mut text)?;
        serde_json::from_str(&text).map_err(io::Error::other)
    }

    fn finish(mut self, decision: Option<Value>) -> io::Result<Value> {
        if let Some(answer) = decision {
            writeln!(self.child.stdin.as_mut().unwrap(), "{answer}")?;
        }
        drop(self.child.stdin.take());
        let result = self.line()?;
        assert_eq!(self.child.wait()?.success(), result.get("ok").is_some());
        Ok(result)
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        if matches!(self.child.try_wait(), Ok(None)) {
            let _ = self.child.kill();
            let _ = self.child.wait();
        }
    }
}

fn consent(first: &Value) -> Value {
    let id = first["preview"]["confirmation"].as_str().unwrap();
    json!({"approve":true,"preview":id})
}

#[test]
fn local_owner_approves_one_direction_one_version_and_one_original() -> Result<()> {
    let account = env::home_dir().ok_or(Error::Denied)?;
    let isolated = tempfile::Builder::new()
        .prefix("dalapp-owner-")
        .tempdir_in(account)?;
    fs::set_permissions(isolated.path(), fs::Permissions::from_mode(0o700))?;
    let root = isolated.path().join("data");
    let folder = isolated.path().join("project");
    fs::create_dir(&folder)?;
    fs::set_permissions(&folder, fs::Permissions::from_mode(0o700))?;
    let file = folder.join("note");
    fs::write(&file, b"first")?;
    fs::set_permissions(&file, fs::Permissions::from_mode(0o640))?;
    host::create(&root)?;
    let (home, key) = host::open(&root)?;
    let target = home.create_assistant(&key, "owner")?;
    let project = Resources::new(&home, &key, &Commands::default()).create(
        Kind::Project,
        Some(&target),
        "work",
        "",
    )?;
    drop((home, key));
    let mut selection = json!({
        "target":target,"project":project.id,"managed":"copy","version":null,
        "directory":folder,"relative":"note"
    });

    // A private subtree or the home itself cannot be previewed or copied.
    let hidden = folder.join(".private");
    fs::create_dir(&hidden)?;
    fs::write(hidden.join("note"), b"not selected")?;
    for directory in [&hidden, &root] {
        let mut invalid = selection.clone();
        invalid["directory"] = json!(directory);
        let (_, result) = Session::begin(&root, "import-copy", &invalid)?;
        assert_eq!(result["error"], "denied");
    }
    let (pending, preview) = Session::begin(&root, "import-copy", &selection)?;
    assert_eq!(preview["preview"]["after"]["text"], "first");
    assert!(matches!(host::open(&root), Err(Error::Locked)));
    let stale = consent(&preview);
    assert_eq!(pending.finish(None)?["error"], "denied");
    let (pending, preview) = Session::begin(&root, "import-copy", &selection)?;
    let mut reject = consent(&preview);
    reject["approve"] = json!(false);
    assert_eq!(pending.finish(Some(reject))?["error"], "denied");
    let (pending, _) = Session::begin(&root, "import-copy", &selection)?;
    assert_eq!(pending.finish(Some(stale))?["error"], "stale");

    let (pending, preview) = Session::begin(&root, "import-copy", &selection)?;
    fs::write(&file, b"newer")?;
    assert_eq!(pending.finish(Some(consent(&preview)))?["error"], "stale");
    let (home, key) = host::open(&root)?;
    assert!(
        Resources::new(&home, &key, &Commands::default())
            .head(&project.id, "copy")?
            .is_none()
    );
    drop((home, key));

    let (pending, preview) = Session::begin(&root, "import-copy", &selection)?;
    let imported = pending.finish(Some(consent(&preview)))?["ok"]["managed"].clone();
    assert_eq!(fs::read(&file)?, b"newer");
    let (home, key) = host::open(&root)?;
    let commands = Commands::default();
    let resources = Resources::new(&home, &key, &commands);
    let version = resources.head(&project.id, "copy")?.unwrap();
    assert_eq!(imported["id"], version.id);
    assert_eq!(resources.file(&target, &version)?, b"newer");
    let edited = resources.upload(&project.id, "copy", Some(&version.id), b"approved")?;
    drop((home, key));

    selection["version"] = json!(version.id);
    let (_, stale) = Session::begin(&root, "write-original", &selection)?;
    assert_eq!(stale["error"], "stale");
    selection["version"] = json!(edited.id);
    let (pending, preview) = Session::begin(&root, "write-original", &selection)?;
    assert_eq!(preview["preview"]["before"]["text"], "newer");
    assert_eq!(preview["preview"]["after"]["text"], "approved");
    fs::rename(&file, folder.join("old"))?;
    fs::write(&file, b"newer")?;
    fs::set_permissions(&file, fs::Permissions::from_mode(0o640))?;
    assert_eq!(pending.finish(Some(consent(&preview)))?["error"], "stale");
    assert_eq!(fs::read(&file)?, b"newer");

    let mut old = fs::File::open(&file)?;
    let (pending, preview) = Session::begin(&root, "write-original", &selection)?;
    let receipt = pending.finish(Some(consent(&preview)))?;
    assert_eq!(receipt["ok"]["after_digest"], edited.digest);
    assert_eq!(fs::read(&file)?, b"approved");
    assert_eq!(file.metadata()?.mode() & 0o777, 0o640);
    let mut unchanged = Vec::new();
    old.read_to_end(&mut unchanged)?;
    assert_eq!(unchanged, b"newer");
    let (home, key) = host::open(&root)?;
    assert_eq!(
        Resources::new(&home, &key, &commands).head(&project.id, "copy")?,
        Some(edited)
    );
    Ok(())
}

#[test]
fn a_short_write_never_truncates_the_original() -> io::Result<()> {
    let folder = super::project()?;
    let status = Command::new(env::current_exe()?)
        .current_dir(folder.path())
        .env("DALAPP_LIMIT_EDIT", "isolated")
        .args(["--exact", "owner::limited_edit", "--ignored"])
        .status()?;
    assert!(status.success());
    assert!(folder.path().join("checked").is_file());
    Ok(())
}

#[test]
#[ignore = "file-size limit is process-wide; only the isolated parent runs this"]
fn limited_edit() -> io::Result<()> {
    if env::var("DALAPP_LIMIT_EDIT").as_deref() != Ok("isolated") {
        return Ok(());
    }
    let isolated = super::project()?;
    fs::write(isolated.path().join("note"), b"keep me")?;
    let workspace = super::Workspace::open(isolated.path())?;
    let edit = dalapp_host::workspace::DirectEdit::prepare(&workspace, "note", vec![b'x'; 8192])?;
    let limit = libc::rlimit {
        rlim_cur: 1024,
        rlim_max: 1024,
    };
    // Only this single-use child is limited. The kernel accepts a prefix,
    // then reports EFBIG while the original must still be recoverable.
    unsafe {
        if libc::signal(libc::SIGXFSZ, libc::SIG_IGN) == libc::SIG_ERR
            || libc::setrlimit(libc::RLIMIT_FSIZE, &limit) == -1
        {
            return Err(io::Error::last_os_error());
        }
    }
    assert_eq!(
        edit.confirm().unwrap_err().raw_os_error(),
        Some(libc::EFBIG)
    );
    assert_eq!(fs::read(isolated.path().join("note"))?, b"keep me");
    assert_eq!(fs::read_dir(isolated.path())?.count(), 1);
    fs::File::create_new("checked")?;
    Ok(())
}
