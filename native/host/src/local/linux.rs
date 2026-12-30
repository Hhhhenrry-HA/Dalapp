use super::*;
use std::{
    ffi::OsStr,
    fs::{self, DirBuilder, File, Metadata, OpenOptions},
    mem::{size_of, zeroed},
    os::{
        fd::{AsRawFd, FromRawFd, OwnedFd, RawFd},
        unix::{
            ffi::OsStrExt,
            fs::{DirBuilderExt, FileTypeExt, MetadataExt, OpenOptionsExt, PermissionsExt},
            net::{UnixListener, UnixStream},
        },
    },
    path::{Path, PathBuf},
    thread,
};

fn socket(channel: Channel) -> &'static str {
    match channel {
        Channel::Owner => "api.sock",
        Channel::Model => "model.sock",
        Channel::Forward => "forward.sock",
        Channel::Web => "web.sock",
    }
}

fn uid() -> libc::uid_t {
    // SAFETY: geteuid has no arguments, side effects or failure mode.
    unsafe { libc::geteuid() }
}

pub(crate) struct Root(File);
impl Root {
    pub(crate) fn open(path: &Path) -> io::Result<Self> {
        let file = OpenOptions::new()
            .read(true)
            .custom_flags(libc::O_DIRECTORY | libc::O_NOFOLLOW)
            .open(path)?;
        let info = file.metadata()?;
        if info.uid() != uid() || info.mode() & 0o7777 != 0o700 {
            return Err(denied());
        }
        Ok(Self(file))
    }

    // Linux resolves this magic link to the held directory, not its mutable
    // original name. Child opens still use O_NOFOLLOW. It also gives a bounded
    // sockaddr_un length independently of the caller's data-directory spelling.
    pub(crate) fn child(&self, name: &str) -> PathBuf {
        PathBuf::from(format!("/proc/self/fd/{}/{}", self.0.as_raw_fd(), name))
    }

    pub(crate) fn sync(&self) -> io::Result<()> {
        self.0.sync_all()
    }
}

pub fn initialize(root: &Path) -> io::Result<Credential> {
    let credential = issue()?;
    DirBuilder::new().mode(0o700).create(root)?;
    let directory = Root::open(root)?;
    let mut key = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(directory.child(KEY))?;
    require_private_file(&key)?;
    key.write_all(credential.key_bytes())?;
    key.sync_all()?;
    directory.sync()?;
    Ok(credential)
}

pub(crate) fn require_private_file(key: &File) -> io::Result<()> {
    let info = key.metadata()?;
    if !info.is_file() || info.uid() != uid() || info.mode() & 0o7777 != 0o600 || info.nlink() != 1
    {
        return Err(denied());
    }
    Ok(())
}

pub fn unlock(root: &Path) -> io::Result<Credential> {
    let directory = Root::open(root)?;
    let mut key = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(directory.child(KEY))?;
    require_private_file(&key)?;
    let mut bytes = [0; 32];
    key.read_exact(&mut bytes)?;
    if key.read(&mut [0])? != 0 {
        return Err(io::ErrorKind::InvalidData.into());
    }
    Ok(Credential::restore(bytes))
}

fn socket_info(path: &Path) -> io::Result<Metadata> {
    let info = fs::symlink_metadata(path)?;
    if !info.file_type().is_socket()
        || info.uid() != uid()
        || info.mode() & 0o7777 != 0o600
        || info.nlink() != 1
    {
        return Err(denied());
    }
    Ok(info)
}

fn identity(info: &Metadata) -> (u64, u64) {
    (info.dev(), info.ino())
}

fn connect(path: &OsStr) -> io::Result<UnixStream> {
    // SAFETY: sockaddr_un is a plain C structure; zero fills its path terminator.
    let mut address: libc::sockaddr_un = unsafe { zeroed() };
    let path = path.as_bytes();
    if path.len() >= address.sun_path.len() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    address.sun_family = libc::AF_UNIX as libc::sa_family_t;
    for (&src, dst) in path.iter().zip(&mut address.sun_path) {
        *dst = src as libc::c_char;
    }
    // SAFETY: socket returns a fresh owned descriptor on success.
    let fd = unsafe {
        libc::socket(
            libc::AF_UNIX,
            libc::SOCK_STREAM | libc::SOCK_CLOEXEC | libc::SOCK_NONBLOCK,
            0,
        )
    };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    // SAFETY: fd was just allocated by socket, with no other owner.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    // SAFETY: address contains a terminated filesystem pathname and the buffer
    // length includes every C field. AF_UNIX nonblocking connect returns EAGAIN
    // when its accept queue is full; no blocking syscall is required.
    if unsafe {
        libc::connect(
            fd.as_raw_fd(),
            (&raw const address).cast(),
            size_of::<libc::sockaddr_un>() as libc::socklen_t,
        )
    } < 0
    {
        return Err(io::Error::last_os_error());
    }
    Ok(fd.into())
}

fn require_peer(fd: RawFd) -> io::Result<libc::pid_t> {
    // SAFETY: ucred is a plain C structure used solely as getsockopt output.
    let mut peer: libc::ucred = unsafe { zeroed() };
    let mut length = size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: the fd remains live in the caller, with space for the reported length.
    if unsafe {
        libc::getsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&raw mut peer).cast(),
            &raw mut length,
        )
    } < 0
    {
        return Err(io::Error::last_os_error());
    }
    if length as usize != size_of::<libc::ucred>() || peer.uid != uid() || peer.pid <= 0 {
        return Err(denied());
    }
    Ok(peer.pid)
}

struct Endpoint {
    listener: UnixListener,
    path: PathBuf,
    id: (u64, u64),
}

impl Endpoint {
    fn bind(path: PathBuf) -> io::Result<Self> {
        match socket_info(&path) {
            Ok(existing) => {
                match connect(path.as_os_str()) {
                    Err(e) if e.kind() == io::ErrorKind::ConnectionRefused => (),
                    _ => return Err(io::ErrorKind::AddrInUse.into()),
                }
                if identity(&socket_info(&path)?) != identity(&existing) {
                    return Err(denied());
                }
                fs::remove_file(&path)?;
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => (),
            Err(e) => return Err(e),
        }
        let listener = UnixListener::bind(&path)?;
        // The surrounding 0700 directory already excludes other users during
        // creation. Record the filesystem inode, not the anonymous socket fd.
        let info = fs::symlink_metadata(&path)?;
        let endpoint = Self {
            listener,
            path,
            id: identity(&info),
        };
        fs::set_permissions(&endpoint.path, fs::Permissions::from_mode(0o600))?;
        if identity(&socket_info(&endpoint.path)?) != endpoint.id {
            return Err(denied());
        }
        endpoint.listener.set_nonblocking(true)?;
        Ok(endpoint)
    }
}

impl Drop for Endpoint {
    fn drop(&mut self) {
        if fs::symlink_metadata(&self.path).is_ok_and(|info| {
            info.file_type().is_socket() && info.uid() == uid() && identity(&info) == self.id
        }) {
            let _ = fs::remove_file(&self.path);
        }
    }
}

struct Transfer<'a> {
    stream: UnixStream,
    deadline: Instant,
    stop: Option<Stop<'a>>,
}

impl Transfer<'_> {
    fn io<T>(&mut self, mut action: impl FnMut(&mut UnixStream) -> io::Result<T>) -> io::Result<T> {
        loop {
            boundary(self.deadline, self.stop.as_deref())?;
            match action(&mut self.stream) {
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(POLL),
                Err(e) if e.kind() == io::ErrorKind::Interrupted => (),
                result => return result,
            }
        }
    }
}

impl Read for Transfer<'_> {
    fn read(&mut self, data: &mut [u8]) -> io::Result<usize> {
        self.io(|stream| stream.read(data))
    }
}

impl Write for Transfer<'_> {
    fn write(&mut self, data: &[u8]) -> io::Result<usize> {
        self.io(|stream| stream.write(data))
    }
    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

impl Session for Transfer<'_> {
    fn reply_deadline(&mut self, timeout: Duration, final_owner_reply: bool) {
        if final_owner_reply {
            self.stop = None;
        }
        self.deadline = Instant::now() + timeout;
    }
}

pub(super) struct Listener {
    endpoint: Endpoint,
    _root: Root,
    owner: bool,
}

impl Listener {
    pub(super) fn bind(root: &Path, channel: Channel) -> io::Result<Self> {
        let root = Root::open(root)?;
        let endpoint = Endpoint::bind(root.child(socket(channel)))?;
        Ok(Self {
            endpoint,
            _root: root,
            owner: matches!(channel, Channel::Owner | Channel::Web),
        })
    }

    pub(super) fn serve(self, stop: &AtomicBool, handler: &Handler<'_>) -> io::Result<()> {
        // An owner message can wait for that assistant's background summary.
        // Other assistants, approvals and stop must still reach the writer.
        // The model and forwarding protocols remain single-lane.
        thread::scope(|scope| {
            let mut active: Vec<thread::ScopedJoinHandle<'_, ()>> = Vec::new();
            const OWNER_PEERS: usize = 8;
            // Exiting either listener asks the resident to close admission,
            // cancel ongoing operations and join its workers before process exit.
            while !stop.load(Ordering::Acquire) && !crate::linux::terminating() {
                while let Some(index) = active.iter().position(|task| task.is_finished()) {
                    active
                        .swap_remove(index)
                        .join()
                        .map_err(|_| io::ErrorKind::Other)?;
                }
                if active.len() == OWNER_PEERS {
                    thread::sleep(POLL);
                    continue;
                }
                let stream = match self.endpoint.listener.accept() {
                    Ok((stream, _)) => stream,
                    Err(e) if e.kind() == io::ErrorKind::WouldBlock => {
                        thread::sleep(POLL);
                        continue;
                    }
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(e),
                };
                if require_peer(stream.as_raw_fd()).is_err()
                    || stream.set_nonblocking(true).is_err()
                {
                    continue;
                }
                let transfer = Transfer {
                    stream,
                    deadline: Instant::now() + TRANSFER,
                    stop: Some(Stop::Listener(stop)),
                };
                // A peer may disconnect at any point. Do not replay its request.
                let exchange = move || {
                    let mut peer = transfer;
                    let _ = handler(&mut peer);
                };
                if self.owner {
                    active.push(
                        thread::Builder::new()
                            .name("dalapp-owner".into())
                            .spawn_scoped(scope, exchange)?,
                    );
                } else {
                    exchange();
                }
            }
            Ok(())
        })
    }
}

pub(super) fn connect_local(
    root: &Path,
    channel: Channel,
    cancel: Option<Arc<AtomicBool>>,
) -> io::Result<impl Session + use<>> {
    Ok(connect_verified(root, channel, cancel)?.0)
}

pub(crate) fn request_with_peer(root: &Path, message: &[u8]) -> io::Result<(Vec<u8>, i32)> {
    let (mut stream, pid) = connect_verified(root, Channel::Owner, None)?;
    write_frame(&mut stream, message, REQUEST_LIMIT)?;
    Ok((receive(&mut stream)?, pid))
}

fn connect_verified(
    root: &Path,
    channel: Channel,
    cancel: Option<Arc<AtomicBool>>,
) -> io::Result<(impl Session + use<>, libc::pid_t)> {
    let root = Root::open(root)?;
    let path = root.child(socket(channel));
    let deadline = Instant::now() + TRANSFER;
    let stream = loop {
        boundary(deadline, cancel.as_deref())?;
        let info = socket_info(&path)?;
        match connect(path.as_os_str()) {
            Ok(stream) => {
                if identity(&socket_info(&path)?) != identity(&info) {
                    return Err(denied());
                }
                break stream;
            }
            Err(e) if e.kind() == io::ErrorKind::WouldBlock => thread::sleep(POLL),
            Err(e) => return Err(e),
        }
    };
    let pid = require_peer(stream.as_raw_fd())?;
    Ok((
        Transfer {
            stream,
            deadline: Instant::now() + TRANSFER,
            stop: cancel.map(Stop::Worker),
        },
        pid,
    ))
}
