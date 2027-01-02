//! The only process allowed to launch a job owns a temporary abstract socket.
//! No command, secret or output is persisted. Later readers can only query or
//! stop it, using the same login and the original, unguessable command ID.
use super::output::Output;
use crate::process::{self, Outcome};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    env,
    io::{self, BufRead, BufReader, Read, Write},
    mem::size_of,
    os::{
        fd::AsRawFd,
        linux::net::SocketAddrExt,
        unix::net::{SocketAddr, UnixListener, UnixStream},
    },
    path::PathBuf,
    process::Command,
    sync::{
        Arc, Condvar, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Launch {
    op: String,
    command_id: String,
    #[serde(default)]
    directory: String,
    command: String,
    timeout_ms: u64,
    wait_ms: u64,
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields, tag = "op", rename_all = "snake_case")]
enum Query {
    Shell {
        command_id: String,
        wait_ms: u64,
    },
    ShellOutput {
        command_id: String,
        wait_ms: u64,
        offset: u64,
        limit_bytes: usize,
        stream: String,
    },
    ShellStop {
        command_id: String,
    },
}

impl Query {
    fn check(&self, id: &str) -> Option<Duration> {
        let delay = match self {
            Self::ShellOutput {
                command_id,
                wait_ms,
                stream,
                limit_bytes,
                ..
            } if command_id == id
                && matches!(stream.as_str(), "stdout" | "stderr")
                && (4..=16384).contains(limit_bytes) =>
            {
                *wait_ms
            }
            Self::Shell {
                command_id,
                wait_ms,
            } if command_id == id => *wait_ms,
            Self::ShellStop { command_id } if command_id == id => 2200,
            _ => return None,
        };
        (delay <= 30000).then(|| Duration::from_millis(delay))
    }
}

fn error(status: &str, id: &str) -> Value {
    json!({"status":status,"command_id":id,"ok":false,"state":"unconfirmed",
        "terminationConfirmed":false,"timedOut":false,"outputRead":false})
}

fn same_login(peer: &UnixStream) -> bool {
    let mut cred = libc::ucred {
        pid: 0,
        uid: 0,
        gid: 0,
    };
    let mut size = size_of::<libc::ucred>() as libc::socklen_t;
    // SAFETY: the socket stays open; the output buffer has exactly the size supplied.
    unsafe {
        libc::getsockopt(
            peer.as_raw_fd(),
            libc::SOL_SOCKET,
            libc::SO_PEERCRED,
            (&mut cred as *mut libc::ucred).cast(),
            &mut size,
        ) == 0
            && size as usize == size_of::<libc::ucred>()
            && cred.uid == libc::geteuid()
    }
}

pub(super) fn exchange(frame: Value) -> Value {
    let Some(id) = frame["command_id"]
        .as_str()
        .filter(|s| {
            s.len() == 64
                && s.bytes()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
        })
        .map(String::from)
    else {
        return error("invalid", "");
    };
    let address = format!(
        "dalapp-command-{}",
        crate::hex_digest(&Sha256::digest(id.as_bytes()))
    );
    let Ok(address) = SocketAddr::from_abstract_name(address) else {
        return error("invalid", &id);
    };
    let starting = frame["op"] == "shell";
    let query: Query = if starting {
        let Ok(plan) = serde_json::from_value::<Launch>(frame) else {
            return error("invalid", &id);
        };
        if plan.op != "shell"
            || plan.command_id != id
            || plan.command.trim().is_empty()
            || plan.command.len() > 65536
            || plan.command.contains('\0')
            || plan.directory.contains('\0')
            || !(1000..=600000).contains(&plan.timeout_ms)
            || plan.wait_ms > 30000
        {
            return error("invalid", &id);
        }
        let query = Query::Shell {
            command_id: id.clone(),
            wait_ms: plan.wait_ms,
        };
        if let Err(e) = launch(&address, plan) {
            return error(
                if e.kind() == io::ErrorKind::AddrInUse {
                    "busy"
                } else {
                    "unconfirmed"
                },
                &id,
            );
        }
        query
    } else {
        let Ok(q) = serde_json::from_value(frame) else {
            return error("invalid", &id);
        };
        q
    };
    let Some(delay) = query.check(&id) else {
        return error("invalid", &id);
    };
    let mut peer = match UnixStream::connect_addr(&address) {
        Ok(peer) if same_login(&peer) => peer,
        Err(e) if !starting && e.kind() == io::ErrorKind::ConnectionRefused => {
            return error("missing", &id);
        }
        _ => return error("unconfirmed", &id),
    };
    let result = (|| -> io::Result<Value> {
        peer.set_write_timeout(Some(Duration::from_secs(1)))?;
        peer.set_read_timeout(Some(delay + Duration::from_secs(4)))?;
        serde_json::to_writer(&mut peer, &query)?;
        peer.write_all(b"\n")?;
        let mut response = Vec::new();
        BufReader::new(peer)
            .take(128 << 10)
            .read_until(b'\n', &mut response)?;
        Ok(serde_json::from_slice(&response)?)
    })();
    result.unwrap_or_else(|_| error("unconfirmed", &id))
}

struct Status {
    state: &'static str,
    exit: Option<i32>,
    timed_out: bool,
    output: [Output; 2],
}
struct Job {
    id: String,
    status: Mutex<Status>,
    finished: Condvar,
    stop: AtomicBool,
}

impl Job {
    fn reader(&self, mut peer: UnixStream) -> io::Result<()> {
        if !same_login(&peer) {
            return Ok(());
        }
        peer.set_read_timeout(Some(Duration::from_millis(500)))?;
        peer.set_write_timeout(Some(Duration::from_millis(500)))?;
        let mut bytes = Vec::new();
        BufReader::new(&peer)
            .take(1024)
            .read_until(b'\n', &mut bytes)?;
        if bytes.last() != Some(&b'\n') {
            return Ok(());
        }
        let request: Query = serde_json::from_slice(&bytes)?;
        let Some(delay) = request.check(&self.id) else {
            return Ok(());
        };
        let stop = matches!(request, Query::ShellStop { .. });
        if stop {
            self.stop.store(true, Ordering::Release);
        }
        let status = self.status.lock().map_err(|_| io::ErrorKind::Other)?;
        let (info, _) = self
            .finished
            .wait_timeout_while(status, delay, |s| s.state == "running")
            .map_err(|_| io::ErrorKind::Other)?;
        let ended = info.state != "running";
        let ok = !ended
            || info.state == "exited" && info.exit == Some(0)
            || stop && info.state == "stopped";
        let mut value = json!({"status":"ok","ok":ok,"command_id":self.id,"state":info.state,
            "timedOut":info.timed_out,"terminationConfirmed":ended && info.state!="unconfirmed"});
        if let Some(code) = info.exit {
            value["exitCode"] = json!(code);
        }
        match request {
            Query::ShellOutput {
                stream,
                offset,
                limit_bytes,
                ..
            } => {
                let output = &info.output[usize::from(stream == "stderr")];
                let page = output.page(offset, limit_bytes, ended);
                value["stream"] = json!(stream);
                value["outputRead"] = json!(true);
                if let (Some(to), Value::Object(map)) = (value.as_object_mut(), page) {
                    to.extend(map);
                }
            }
            Query::Shell { .. } => {
                for (index, name) in ["stdout", "stderr"].iter().enumerate() {
                    let (text, details) = info.output[index].preview(ended);
                    value[*name] = text;
                    value[format!("{name}Info")] = details;
                }
            }
            Query::ShellStop { .. } => (),
        }
        drop(info);
        writeln!(peer, "{value}")
    }

    fn run(&self, plan: Launch) {
        let home = env::var_os("HOME").map(PathBuf::from).unwrap_or_default();
        let mut command = Command::new("/bin/sh");
        command
            .current_dir(home.join(&plan.directory))
            .arg("-c")
            .arg(&plan.command)
            .env("HOME", &home)
            .env("LANG", "C.UTF-8")
            .env("PATH", "/usr/local/bin:/usr/bin:/bin");
        let timeout = Duration::from_millis(plan.timeout_ms);
        let result = process::run_streaming(
            &mut command,
            timeout,
            &|| self.stop.load(Ordering::Acquire),
            &|err, bytes| {
                let mut state = self.status.lock().unwrap_or_else(|e| e.into_inner());
                state.output[usize::from(err)].push(bytes);
            },
        );
        let mut state = self.status.lock().unwrap_or_else(|e| e.into_inner());
        state.state = match result {
            Ok(Outcome::Exited(code)) => {
                state.exit = code.code();
                "exited"
            }
            Ok(Outcome::Stopped) if self.stop.load(Ordering::Acquire) => "stopped",
            Ok(Outcome::Stopped) => {
                state.timed_out = true;
                "timed_out"
            }
            Ok(Outcome::Unknown) => "unconfirmed",
            Err(_) => "failed_to_start",
        };
        self.finished.notify_all();
    }
}

fn supervise(listener: UnixListener, plan: Launch) -> io::Result<()> {
    let job = Arc::new(Job {
        id: plan.command_id.clone(),
        status: Mutex::new(Status {
            state: "running",
            exit: None,
            timed_out: false,
            output: Default::default(),
        }),
        finished: Condvar::new(),
        stop: AtomicBool::new(false),
    });
    let worker = job.clone();
    let mut running = Some(thread::Builder::new().spawn(move || worker.run(plan))?);
    let mut keep_until = None;
    loop {
        if running.as_ref().is_some_and(|t| t.is_finished()) {
            if let Some(worker) = running.take() {
                worker.join().map_err(|_| io::ErrorKind::Other)?;
            }
            keep_until = Some(Instant::now() + Duration::from_secs(120));
        }
        if keep_until.is_some_and(|until| Instant::now() >= until) {
            return Ok(());
        }
        let mut event = libc::pollfd {
            fd: listener.as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: listener outlives the poll; there is exactly one descriptor.
        if unsafe { libc::poll(&mut event, 1, 500) } <= 0 {
            continue;
        }
        if let Ok((peer, _)) = listener.accept()
            && Arc::strong_count(&job) < 36
            && same_login(&peer)
        {
            let reader = job.clone();
            // A slow or disconnected reader must not hold up the command or other reads.
            let _ = thread::Builder::new().spawn(move || reader.reader(peer));
        }
    }
}

fn launch(address: &SocketAddr, plan: Launch) -> io::Result<()> {
    let listener = UnixListener::bind_addr(address)?;
    listener.set_nonblocking(true)?;
    // SAFETY: the ssh-tool CLI is single threaded before launch. Only the child
    // becomes a new session and drops stdio. No inherited SSH reader is retained.
    unsafe {
        libc::signal(libc::SIGHUP, libc::SIG_IGN);
        match libc::fork() {
            -1 => return Err(io::Error::last_os_error()),
            0 => (),
            _ => return Ok(()),
        }
        if libc::setsid() == -1 || libc::prctl(libc::PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) == -1 {
            libc::_exit(1)
        }
        libc::signal(libc::SIGHUP, libc::SIG_DFL);
        libc::signal(libc::SIGCHLD, libc::SIG_DFL);
        let null = libc::open(c"/dev/null".as_ptr(), libc::O_RDWR);
        if null < 0 {
            libc::_exit(1)
        }
        for fd in 0..3 {
            if libc::dup2(null, fd) == -1 {
                libc::_exit(1)
            }
        }
        if null > 2 {
            libc::close(null);
        }
        let result = supervise(listener, plan);
        libc::_exit(i32::from(result.is_err()))
    }
}
