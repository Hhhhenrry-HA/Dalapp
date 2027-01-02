//! Account identity, private paths, split owner/service privileges.
use super::*;
use std::os::fd::AsRawFd;

const SERVICE: &str = "dalapp-host";
const HOME: &str = "/var/lib/dalapp-host";
const LABEL: &str = "Dalapp private service";
const SHELL: &str = "/usr/sbin/nologin";

pub(super) fn uid() -> u32 {
    // SAFETY: scalar system query.
    unsafe { libc::geteuid() }
}
pub(super) fn exists(path: &Path) -> Result<bool> {
    match path.symlink_metadata() {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e.into()),
    }
}
pub(super) fn private(path: &Path) -> Result<()> {
    let entry = path.symlink_metadata()?;
    require(
        entry.is_dir() && entry.uid() == uid() && entry.mode() & 0o7777 == 0o700,
        "PRIVATE_DIR",
    )
}
pub(super) fn read(path: &Path, limit: usize, modes: &[u32]) -> Result<Vec<u8>> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    let meta = file.metadata()?;
    require(
        meta.is_file() && meta.nlink() == 1 && meta.len() <= limit as u64,
        "PRIVATE_FILE",
    )?;
    if !modes.is_empty() {
        require(
            meta.uid() == uid() && modes.contains(&(meta.mode() & 0o7777)),
            "PRIVATE_FILE",
        )?;
    }
    let mut bytes = Vec::with_capacity(meta.len() as usize);
    (&file).take(limit as u64 + 1).read_to_end(&mut bytes)?;
    let current = path.symlink_metadata()?;
    require(
        meta.dev() == current.dev()
            && meta.ino() == current.ino()
            && meta.ctime() == current.ctime()
            && meta.ctime_nsec() == current.ctime_nsec()
            && current.nlink() == 1
            && bytes.len() as u64 == meta.len(),
        "CHANGED",
    )?;
    Ok(bytes)
}
pub(super) fn sync(path: &Path) -> Result<()> {
    OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
        .open(path)?
        .sync_all()?;
    Ok(())
}
pub(super) fn exclusive(path: &Path, bytes: &[u8], mode: u32) -> Result<()> {
    let mut f = OpenOptions::new()
        .create_new(true)
        .write(true)
        .mode(0o600)
        .open(path)?;
    f.write_all(bytes)?;
    if mode != 0o600 {
        f.set_permissions(fs::Permissions::from_mode(mode))?;
    }
    f.sync_all()?;
    Ok(())
}
pub(super) fn write_atomic(base: &Path, name: &str, bytes: &[u8]) -> Result<()> {
    let tmp = base.join(format!(".{name}-{}", nonce()?));
    exclusive(&tmp, bytes, 0o600)?;
    fs::rename(tmp, base.join(name))?;
    sync(base)
}

struct User {
    id: u32,
    group: u32,
    name: String,
    home: PathBuf,
    label: String,
    shell: String,
}
fn user(name: &str) -> Result<Option<User>> {
    let (status, bytes) = invoke(
        "account",
        command("/usr/bin/getent").args(["passwd", name]),
        10,
        &[0, 2],
        None,
    )?;
    if status == 2 {
        return Ok(None);
    }
    let error = || Failure::new("account", "SERVICE_ACCOUNT");
    let text = std::str::from_utf8(&bytes)
        .map_err(|_| error())?
        .trim_end_matches('\n');
    let parts: Vec<_> = text.split(':').collect();
    let [name, _, id, group, label, home, shell] = parts.as_slice() else {
        return Err(error());
    };
    Ok(Some(User {
        id: id.parse().map_err(|_| error())?,
        group: group.parse().map_err(|_| error())?,
        name: (*name).into(),
        home: PathBuf::from(*home),
        label: (*label).into(),
        shell: (*shell).into(),
    }))
}

/// root only provisions a fixed nologin account. No caller supplies a path,
/// account, command or environment. All data and requests run unprivileged.
pub(super) fn enter_service(create: bool) -> Result<bool> {
    require(uid() == 0, "USER")?;
    let account = match user(SERVICE)? {
        Some(entry) => entry,
        None if create => {
            require(!exists(Path::new(HOME))?, "SERVICE_ACCOUNT")?;
            system(
                command("/usr/sbin/useradd").args([
                    "--system",
                    "--user-group",
                    "--create-home",
                    "--home-dir",
                    HOME,
                    "--comment",
                    LABEL,
                    "--shell",
                    SHELL,
                    SERVICE,
                ]),
                "account",
            )?;
            user(SERVICE)?.ok_or_else(|| Failure::new("account", "SERVICE_ACCOUNT"))?
        }
        None => return Ok(false),
    };
    let uid = account.id;
    let gid = account.group;
    require(
        uid > 0
            && gid > 0
            && account.name == SERVICE
            && account.home == Path::new(HOME)
            && account.shell == SHELL
            && account.label == LABEL
            && user(&uid.to_string())?.is_some_and(|u| u.name == SERVICE),
        "SERVICE_ACCOUNT",
    )?;
    let meta = account.home.symlink_metadata()?;
    require(
        meta.is_dir()
            && meta.uid() == uid
            && meta.gid() == gid
            && account.home.canonicalize()? == account.home,
        "SERVICE_ACCOUNT",
    )?;
    if create {
        fs::set_permissions(&account.home, fs::Permissions::from_mode(0o700))?;
        system(
            command("/usr/bin/loginctl").args(["enable-linger", SERVICE]),
            "linger",
        )?;
        invoke(
            "session",
            command("/usr/bin/systemctl")
                .arg("start")
                .arg(format!("user@{uid}.service")),
            45,
            &[0],
            None,
        )?;
    }
    // SAFETY: no threads; clear all supplementary groups and all real,
    // saved and effective IDs. No later request can regain privileges.
    if unsafe {
        libc::setgroups(0, std::ptr::null()) != 0
            || libc::setresgid(gid, gid, gid) != 0
            || libc::setresuid(uid, uid, uid) != 0
    } {
        return Err(Failure::new("account", "SERVICE_ACCOUNT"));
    }
    std::env::set_current_dir(&account.home)?;
    Ok(true)
}

pub(super) struct Account {
    pub home: PathBuf,
    pub base: PathBuf,
    pub root: PathBuf,
    pub unit: PathBuf,
    pub isolated: bool,
}

fn safe_directory(path: &Path) -> Result<()> {
    let info = path.symlink_metadata()?;
    require(
        info.is_dir() && (info.uid() == 0 || info.uid() == uid()) && info.mode() & 0o022 == 0,
        "ACCOUNT_PATH",
    )
}

impl Account {
    pub(super) fn current(preview: bool, protect: bool) -> Result<(Self, bool)> {
        let owner = user(&uid().to_string())?.ok_or_else(|| Failure::new("account", "USER"))?;
        let home = owner.home;
        require(
            uid() != 0
                && owner.id == uid()
                && home.is_absolute()
                && home.canonicalize()? == home
                && home.symlink_metadata()?.uid() == uid(),
            "ACCOUNT_PATH",
        )?;
        for dir in home.ancestors().collect::<Vec<_>>().into_iter().rev() {
            safe_directory(dir)?;
        }
        let mut needs_protection = false;
        for relative in [INSTALL, UNIT_DIR] {
            let mut path = home.clone();
            for part in Path::new(relative) {
                path.push(part);
                if !exists(&path)? {
                    break;
                }
                let info = path.symlink_metadata()?;
                if path == home.join(".local")
                    && info.is_dir()
                    && info.uid() == uid()
                    && info.gid() == owner.group
                    && info.mode() & 0o7777 == 0o775
                {
                    let dir = OpenOptions::new()
                        .read(true)
                        .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
                        .open(&path)?;
                    let meta = dir.metadata()?;
                    require(
                        meta.ino() == info.ino()
                            && meta.dev() == info.dev()
                            && meta.mode() == info.mode()
                            && meta.uid() == info.uid()
                            && meta.gid() == info.gid(),
                        "ACCOUNT_PATH",
                    )?;
                    // SAFETY: zero-length query on an owned open descriptor.
                    let acl = unsafe {
                        libc::fgetxattr(
                            dir.as_raw_fd(),
                            c"system.posix_acl_access".as_ptr(),
                            std::ptr::null_mut(),
                            0,
                        )
                    };
                    require(
                        acl == -1
                            && io::Error::last_os_error().raw_os_error() == Some(libc::ENODATA),
                        "ACCOUNT_PATH",
                    )?;
                    if preview {
                        needs_protection = true;
                        break;
                    }
                    require(protect, "LOCAL_GROUP_WRITE")?;
                    dir.set_permissions(fs::Permissions::from_mode(0o755))?;
                    let current = path.symlink_metadata()?;
                    require(
                        current.dev() == meta.dev() && current.ino() == meta.ino(),
                        "ACCOUNT_PATH",
                    )?;
                }
                safe_directory(&path)?;
            }
        }
        let base = home.join(INSTALL);
        let isolated = owner.name == SERVICE && home == Path::new(HOME) && owner.shell == SHELL;
        Ok((
            Self {
                unit: home.join(UNIT_DIR).join(UNIT),
                root: base.join("home"),
                home,
                base,
                isolated,
            },
            needs_protection,
        ))
    }

    pub(super) fn ensure(&self, relative: &str) -> Result<PathBuf> {
        let mut path = self.home.clone();
        for part in Path::new(relative) {
            path.push(part);
            if !exists(&path)? {
                fs::DirBuilder::new().mode(0o700).create(&path)?;
            }
            safe_directory(&path)?;
        }
        Ok(path)
    }

    pub(super) fn lock(&self) -> Result<File> {
        private(&self.base)?;
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
            .open(&self.base)?;
        // SAFETY: valid descriptor; file lifetime owns the lock, no stale lease.
        if unsafe { libc::flock(file.as_raw_fd(), libc::LOCK_EX | libc::LOCK_NB) } != 0 {
            return Err(Failure::new("manager", "BUSY"));
        }
        Ok(file)
    }

    pub(super) fn identity(&self) -> Result<String> {
        private(&self.root)?;
        let bytes = read(&self.base.join("identity.env"), 128, &[0o600])?;
        let value = std::str::from_utf8(&bytes)
            .ok()
            .and_then(|text| {
                text.strip_prefix("DALAPP_EXPECTED_HOME=")?
                    .strip_suffix('\n')
            })
            .ok_or_else(|| Failure::new("identity", "IDENTITY"))?;
        require(hex(value, 32), "IDENTITY")?;
        Ok(value.into())
    }
}
