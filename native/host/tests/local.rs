#![cfg(any(windows, target_os = "linux"))]

use dalapp_host::local;
use std::{
    fs,
    io::{self, Write},
    path::Path,
    sync::atomic::{AtomicBool, AtomicUsize, Ordering},
    thread,
    time::{Duration, Instant},
};

#[test]
fn missing_or_altered_credentials_never_create_a_replacement() -> io::Result<()> {
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = temp.path().join("host");
    assert!(local::unlock(&root).is_err());
    assert!(!root.exists());
    let original = local::initialize(&root)?;
    assert!(local::initialize(&root).is_err());
    assert!(local::unlock(&root)?.key_bytes() == original.key_bytes());
    let key = root.join("owner.key");
    let alias = root.join("alias.key");
    fs::hard_link(&key, &alias)?;
    assert!(local::unlock(&root).is_err());
    fs::remove_file(alias)?;
    #[cfg(windows)]
    assert!(fs::read(&key)?.as_slice() != original.key_bytes());
    fs::OpenOptions::new()
        .write(true)
        .truncate(true)
        .open(&key)?
        .write_all(b"invalid")?;
    assert!(local::unlock(&root).is_err());
    assert!(local::initialize(&root).is_err());
    assert_eq!(fs::read(key)?, b"invalid");
    Ok(())
}

fn when_ready(root: &Path, message: &[u8]) -> io::Result<Vec<u8>> {
    let end = Instant::now() + Duration::from_secs(3);
    loop {
        // NotFound is returned only before any bytes were sent. A failed frame
        // is never retried; it may have reached the handler before disconnect.
        match local::request(root, message) {
            Err(e) if e.kind() == io::ErrorKind::NotFound && Instant::now() < end => {
                thread::sleep(Duration::from_millis(10));
            }
            other => return other,
        }
    }
}

#[test]
fn only_one_listener_and_shutdown_returns_a_complete_reply() -> io::Result<()> {
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = temp.path().join("host");
    local::initialize(&root)?;
    let stop = AtomicBool::new(false);
    let duplicate_stop = AtomicBool::new(true);
    let calls = AtomicUsize::new(0);
    let (client, server) = thread::scope(|scope| {
        let handler = |message: &[u8]| {
            calls.fetch_add(1, Ordering::Relaxed);
            if message == b"stop" {
                stop.store(true, Ordering::Release);
                return vec![0x7b; 160 * 1024];
            }
            message.to_vec()
        };
        let server_root = &root;
        let server_stop = &stop;
        let task = scope.spawn(move || local::serve(server_root, server_stop, &handler));
        let client = (|| -> io::Result<_> {
            let hello = when_ready(&root, b"ready")?;
            let duplicate = local::serve(&root, &duplicate_stop, &|_| Vec::new());
            let oversized = local::request(&root, &vec![0; (1 << 20) + 1]);
            let ack = local::request(&root, b"stop")?;
            Ok((hello, duplicate, oversized, ack))
        })();
        stop.store(true, Ordering::Release);
        (client, task.join().expect("listener panic"))
    });
    server?;
    let (hello, duplicate, oversized, ack) = client?;
    assert_eq!(hello, b"ready");
    assert!(duplicate.is_err());
    assert_eq!(oversized.unwrap_err().kind(), io::ErrorKind::InvalidData);
    assert_eq!(ack, vec![0x7b; 160 * 1024]);
    assert_eq!(calls.load(Ordering::Relaxed), 2);
    assert!(local::request(&root, b"after stop").is_err());
    Ok(())
}

#[cfg(target_os = "linux")]
#[test]
fn rejects_non_private_root_key_and_unrelated_socket_entries() -> io::Result<()> {
    use std::os::unix::fs::{PermissionsExt, symlink};
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = temp.path().join("host");
    local::initialize(&root)?;
    let socket = root.join("api.sock");
    fs::write(&socket, b"unrelated")?;
    assert!(local::serve(&root, &AtomicBool::new(true), &|_| Vec::new()).is_err());
    assert_eq!(fs::read(&socket)?, b"unrelated");
    let alias = temp.path().join("alias");
    symlink(&root, &alias)?;
    assert!(local::unlock(&alias).is_err());
    fs::set_permissions(root.join("owner.key"), fs::Permissions::from_mode(0o640))?;
    assert!(local::unlock(&root).is_err());
    fs::set_permissions(root.join("owner.key"), fs::Permissions::from_mode(0o600))?;
    fs::set_permissions(&root, fs::Permissions::from_mode(0o750))?;
    assert!(local::unlock(&root).is_err());
    Ok(())
}

#[cfg(target_os = "linux")]
#[test]
fn an_incomplete_frame_never_dispatches_or_prevents_local_stop() -> io::Result<()> {
    use std::{os::unix::net::UnixStream, sync::mpsc};
    let temp = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR"))?;
    let root = temp.path().join("host");
    local::initialize(&root)?;
    let stop = AtomicBool::new(false);
    let calls = AtomicUsize::new(0);
    let (done, finished) = mpsc::channel();
    thread::scope(|scope| -> io::Result<()> {
        scope.spawn(|| {
            let result = local::serve(&root, &stop, &|_| {
                calls.fetch_add(1, Ordering::Relaxed);
                Vec::new()
            });
            let _ = done.send(result);
        });
        let end = Instant::now() + Duration::from_secs(3);
        let partial = loop {
            match UnixStream::connect(root.join("api.sock")) {
                Ok(mut socket) => break socket.write_all(&[0, 0]).map(|()| socket),
                Err(e) if e.kind() == io::ErrorKind::NotFound && Instant::now() < end => {
                    thread::sleep(Duration::from_millis(10));
                }
                Err(e) => break Err(e),
            }
        };
        // Keep the partial client connected until after observing the stop.
        stop.store(true, Ordering::Release);
        let _socket = partial?;
        finished
            .recv_timeout(Duration::from_secs(1))
            .expect("partial frame blocked shutdown")?;
        assert_eq!(calls.load(Ordering::Relaxed), 0);
        Ok(())
    })
}
