use super::{
    Account, Devices,
    asset::{Catalog, Entry},
    reply::{SshLogin, SshOutcome, SshSetup},
};
use crate::network::Network;
use dalapp_kernel::resources::{Control, Item, RemoteShell};
use dalapp_kernel::{Error, Result};
use dalapp_resident::McpExchange;
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JByteArray, JObject, JValue},
};
use serde_json::{Value, json};
use std::{
    io::Cursor,
    sync::{Arc, atomic::AtomicBool},
    time::{Duration, Instant},
};

pub(super) struct Pipe {
    vm: Arc<JavaVM>,
    channel: GlobalRef,
    closed: bool,
    network: Arc<Network>,
    epoch: u64,
    timeout: Instant,
    pending: Vec<u8>,
}

// Only the transport knows whether it started writing this particular
// request. Never infer that fact from a remote error code or a failed lookup.
pub(super) enum Delivery {
    Before(Result<Value>),
    Attempted(Result<Value>),
}

impl Delivery {
    pub(super) fn finish(self, read: bool) -> Result<Value> {
        match self {
            Self::Before(Err(Error::Io(_) | Error::Unconfirmed)) => {
                Ok(json!({"status":"connection"}))
            }
            Self::Before(Err(Error::Content)) => Ok(json!({"status":"error","code":"PACKAGE"})),
            Self::Attempted(Err(_)) if !read => Ok(json!({"status":"error","code":"UNCONFIRMED"})),
            // A remote frame can never challenge Android for permission to
            // resubmit this action. A missing value is not an explicit null.
            Self::Attempted(Ok(reply)) if !dalapp_resident::management::valid_reply(&reply) => {
                if read { Err(Error::Content) } else { Ok(json!({"status":"error","code":"UNCONFIRMED"})) }
            }
            Self::Before(result) | Self::Attempted(result) => result,
        }
    }
}

pub(super) fn deliver(
    channel: &mut Option<Pipe>,
    open: impl FnOnce() -> Result<(Pipe, Value)>,
    frame: &Value,
    frame_limit: usize,
    cancel: &dyn Fn() -> bool,
) -> Delivery {
    if cancel() {
        return Delivery::Before(Err(Error::Stale));
    }
    let bytes = match serde_json::to_vec(frame) {
        // send() appends the newline counted by the remote line reader.
        Ok(bytes) if bytes.len() < frame_limit => bytes,
        Ok(_) => return Delivery::Before(Err(Error::Budget)),
        Err(_) => return Delivery::Before(Err(Error::Invalid)),
    };
    let pipe = match channel {
        Some(pipe) => pipe,
        None => match open() {
            Ok((pipe, status)) if status["status"] == "connected" => channel.insert(pipe),
            Ok((_, status)) => return Delivery::Before(Ok(status)),
            Err(error) => return Delivery::Before(Err(error)),
        },
    };
    // Stale can only occur at the cancellation / retired-channel checks
    // before write. Once submitted, cancellation yields Unconfirmed.
    match pipe.request_bounded(&bytes, cancel, 16 << 20) {
        Err(Error::Stale) => Delivery::Before(Err(Error::Stale)),
        result => Delivery::Attempted(result),
    }
}

pub(super) const BACKOFF: [Duration; 3] = [
    Duration::from_millis(400),
    Duration::from_millis(1500),
    Duration::from_secs(4),
];

pub(super) fn pause(delay: Duration, cancel: &dyn Fn() -> bool) -> Result<()> {
    let until = Instant::now() + delay;
    loop {
        if cancel() {
            return Err(Error::Stale);
        }
        let remaining = until.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Ok(());
        }
        std::thread::sleep(remaining.min(Duration::from_millis(75)));
    }
}

fn issue(code: &str) -> &'static str {
    match code {
        "connection" => "连不上 SSH 服务器。",
        "changed" => "SSH 服务器指纹已变化，已拒绝连接。",
        "login" => "SSH 服务器拒绝了登录。",
        "key" => "无法打开 SSH 私钥。",
        "route" => "SSH 连接线路不可用。",
        "missing" => "服务器找不到这条命令的输出，可能已过期。",
        "busy" => "服务器暂时无法读取命令状态。",
        "timeout" => "等待 SSH 服务器返回命令状态超时。",
        "invalid" => "SSH 服务器无法识别这次请求。",
        "disconnected" => "SSH 连接中断，未收到完整回执。",
        "invalid_reply" => "SSH 服务器返回的命令回执不完整。",
        _ => "SSH 服务器没有返回命令的结束状态。",
    }
}

fn failure(frame: &Value, code: &str, dispatched: bool, attempts: usize) -> Value {
    let read = frame["op"] == "shell_output";
    let state = if frame["op"] == "shell" && !dispatched {
        "not_sent"
    } else {
        "unconfirmed"
    };
    let mut report = json!({"ok":false,"error":code,"message":issue(code),"state":state,
        "command_id":frame["command_id"],"terminationConfirmed":false,"attempts":attempts,
        "next":if state=="not_sent" {"not_started"}else{"check_with_shell_output_only"}});
    if read {
        report["outputRead"] = json!(false);
        report["stream"] = frame["stream"].clone();
        report["offset"] = frame["offset"].clone();
        report["nextOffset"] = frame["offset"].clone();
    }
    report
}

enum Attempt {
    Before(&'static str),
    Lost(&'static str),
    Reply(Value),
}

/// Once stdin may have reached the server, every remaining attempt is a
/// read of the same handle. In particular, "missing" never re-arms a launch.
fn recover(
    frame: &Value,
    delays: &[Duration],
    cancel: &dyn Fn() -> bool,
    mut attempt: impl FnMut(&Value) -> Attempt,
) -> Result<Value> {
    let probe = json!({"op":"shell_output","command_id":frame["command_id"],"stream":"stdout",
        "offset":0,"limit_bytes":16384,"wait_ms":0});
    let mut query = frame;
    let mut dispatched = false;
    // Waiting for a long-running command is paid once, not once per reconnect.
    let deadline =
        Instant::now() + Duration::from_millis(frame["wait_ms"].as_u64().unwrap_or(0) + 45_000);
    for index in 0..=delays.len() {
        if cancel() {
            return Err(Error::Stale);
        }
        let result = attempt(query);
        if cancel() {
            return Err(Error::Stale);
        }
        let code = match result {
            Attempt::Before(code) => code,
            Attempt::Lost(code) => {
                dispatched = true;
                code
            }
            Attempt::Reply(mut reply) => {
                dispatched = true;
                if reply["command_id"] != frame["command_id"] {
                    "invalid_reply"
                } else if reply["status"] == "ok"
                    && reply["ok"].is_boolean()
                    && reply["terminationConfirmed"].is_boolean()
                    && reply["state"].is_string()
                    && (query["op"] != "shell_output" || reply["outputRead"] == true)
                {
                    reply["attempts"] = json!(index + 1);
                    if frame["op"] != query["op"] {
                        reply["recoveredBy"] = json!("shell_output");
                        if frame["op"] == "shell_stop" {
                            reply["ok"] = json!(
                                reply["state"] == "stopped"
                                    && reply["terminationConfirmed"] == true
                            );
                        }
                    }
                    return Ok(reply);
                } else {
                    match reply["status"].as_str() {
                        Some("missing") => "missing",
                        Some("busy") => "busy",
                        Some("invalid") => "invalid",
                        Some("unconfirmed") => "unconfirmed",
                        _ => "invalid_reply",
                    }
                }
            }
        };
        if index == delays.len()
            || Instant::now() + delays[index] >= deadline
            || matches!(code, "changed" | "key" | "login" | "invalid")
            || (code == "missing" && frame["op"] == "shell_output")
        {
            return Ok(failure(frame, code, dispatched, index + 1));
        }
        if dispatched && frame["op"] != "shell_output" {
            query = &probe;
        }
        pause(delays[index], cancel)?;
    }
    unreachable!()
}

impl RemoteShell for Devices {
    fn exchange(&self, item: &Item, frame: &Value, control: &Control<'_>) -> Result<Value> {
        let account = self.shell_account(item).ok_or(Error::Denied)?;
        let cancel = || control.cancelled() || !self.has_shell(item);
        let started = Instant::now();
        recover(frame, &BACKOFF, &cancel, |query| {
            let mut pipe = match Pipe::host(&self.0.network, &account, Entry::Tool, &cancel) {
                Ok((pipe, reply)) if reply["status"] == "connected" => pipe,
                Ok((_, reply)) => {
                    return Attempt::Before(match reply["status"].as_str() {
                        Some("changed") => "changed",
                        Some("login") => "login",
                        Some("key") => "key",
                        _ => "connection",
                    });
                }
                Err(Error::Denied) => return Attempt::Before("route"),
                Err(_) => return Attempt::Before("connection"),
            };
            let mut query = query.clone();
            let mut wait = 0;
            if query["op"] == "shell_output" {
                wait = query["wait_ms"]
                    .as_u64()
                    .unwrap_or(0)
                    .saturating_sub(started.elapsed().as_millis() as u64);
                query["wait_ms"] = json!(wait);
            } else if query["op"] == "shell" {
                wait = query["wait_ms"].as_u64().unwrap_or(0);
                if !account.root.is_empty() {
                    query["directory"] = json!(account.root);
                }
            }
            pipe.timeout = Instant::now() + Duration::from_millis(wait + 12_000);
            match pipe.request(&query, &cancel) {
                Ok(report) => Attempt::Reply(report),
                Err(Error::Io(e)) if e.kind() == std::io::ErrorKind::TimedOut => {
                    Attempt::Lost("timeout")
                }
                Err(Error::Content | Error::Budget) => Attempt::Lost("invalid_reply"),
                Err(_) => Attempt::Lost("disconnected"),
            }
        })
    }
}

impl Drop for Pipe {
    fn drop(&mut self) {
        let _ = self.close();
    }
}

impl Pipe {
    pub(super) fn close(&mut self) -> Result<()> {
        if self.closed {
            return Ok(());
        }
        self.closed = true;
        self.io(|env| {
            env.call_method(self.channel.as_obj(), "close", "()V", &[])?;
            Ok(())
        })
    }

    fn io<T>(&self, call: impl FnOnce(&mut JNIEnv) -> jni::errors::Result<T>) -> Result<T> {
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Error::Storage)?;
        let result = env.with_local_frame(6, call);
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Error::Unconfirmed);
        }
        result.map_err(|_| Error::Unconfirmed)
    }

    pub(super) fn open(
        network: &Arc<Network>,
        account: &Account,
        request: &Value,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Option<Self>, Value)> {
        let (mut pipe, status) = match Self::host(network, account, Entry::Tool, cancel) {
            Ok(pair) => pair,
            Err(error) => {
                return Delivery::Before(Err(error))
                    .finish(false)
                    .map(|status| (None, status));
            }
        };
        if status["status"] != "connected" {
            return Ok((None, status));
        }
        // A bootstrap refusal never carries a usable pipe. A request whose write
        // was attempted but has no valid receipt must not be reported as unsent.
        match pipe.request(request, cancel) {
            Ok(reply) if reply["status"].is_string() => Ok((Some(pipe), reply)),
            Err(Error::Stale) => Err(Error::Stale),
            _ => Err(Error::Unconfirmed),
        }
    }

    pub(super) fn terminal(
        network: &Arc<Network>,
        account: &Account,
    ) -> Result<(Self, SshOutcome)> {
        Self::channel(network, account, None, None, false, false, &|| false)
    }

    pub(super) fn manager(
        settings: &mut super::Settings<'_, '_, '_>,
        account: &Account,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Self, Value)> {
        Self::host(&settings.devices.0.network, account, Entry::Phone, cancel)
    }

    fn host(
        network: &Arc<Network>,
        account: &Account,
        entry: Entry,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Self, Value)> {
        let (vm, assets) = network.channel().map_err(|_| Error::Denied)?.linux_assets();
        let mut env = vm.attach_current_thread().map_err(|_| Error::Storage)?;
        let artifact = Catalog::open(&mut env, assets)?;
        let script = artifact.command(entry)?;
        let (mut pipe, status) = Self::connect(network, account, Some(&script), cancel)?;
        if status["status"] != "connected" {
            return Ok((pipe, status));
        }
        // No authorization, key or request may be sent until we have the
        // response of the exact executable from the signed phone package.
        pipe.timeout = Instant::now() + Duration::from_secs(25);
        let greeting = match pipe.line(cancel) {
            Ok(line) => line,
            _ if cancel() => return Err(Error::Stale),
            _ => return Ok((pipe, json!({"status":"error","code":"EXEC"}))),
        };
        pipe.timeout = Instant::now() + Duration::from_secs(600);
        if let Err(error) = artifact.prepare(&mut env, assets, entry, &mut pipe, &greeting, cancel)
        {
            if cancel() {
                return Err(Error::Stale);
            }
            let code = match error {
                Error::Content => "PACKAGE",
                Error::Invalid => "PLATFORM",
                Error::Unconfirmed | Error::Io(_) => "UPLOAD",
                _ => "EXEC",
            };
            return Ok((pipe, json!({"status":"error","code":code})));
        }
        Ok((pipe, status))
    }

    pub(super) fn connect(
        network: &Arc<Network>,
        account: &Account,
        program: Option<&str>,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Self, Value)> {
        Self::channel(network, account, program, None, false, false, cancel).map(Self::status)
    }

    pub(super) fn authenticate(network: &Arc<Network>, account: &Account) -> Result<SshOutcome> {
        Self::channel(network, account, None, None, true, false, &|| false).map(|(_, reply)| reply)
    }

    pub(super) fn sftp(network: &Arc<Network>, account: &Account) -> Result<(Self, SshOutcome)> {
        Self::channel(network, account, None, None, false, true, &|| false)
    }

    // Callers forward a refused channel's status unchanged.
    fn status((pipe, outcome): (Self, SshOutcome)) -> (Self, Value) {
        (pipe, json!(outcome))
    }

    pub(super) fn tunnel(
        network: &Arc<Network>,
        account: &Account,
        port: u16,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Self, Value)> {
        if port < 49152 {
            return Err(Error::Denied);
        }
        Self::channel(network, account, None, Some(port), false, false, cancel).map(Self::status)
    }

    fn channel(
        network: &Arc<Network>,
        account: &Account,
        program: Option<&str>,
        tunnel: Option<u16>,
        verify_only: bool,
        sftp: bool,
        cancel: &dyn Fn() -> bool,
    ) -> Result<(Self, SshOutcome)> {
        let epoch = network.route_epoch().map_err(|_| Error::Denied)?;
        let route = network
            .transport(&account.url(), &Arc::new(AtomicBool::new(false)))
            .map_err(|_| Error::Denied)?;
        let (vm, channel) = network.channel().map_err(|_| Error::Denied)?.ssh()?;
        let pipe = Self {
            vm,
            channel,
            closed: false,
            network: network.clone(),
            epoch,
            timeout: Instant::now() + Duration::from_secs(155),
            pending: Vec::new(),
        };
        let transport = serde_json::to_vec(&SshSetup {
            host: account.host.trim_matches(['[', ']']).to_owned(),
            port: account.port,
            user: account.user.clone(),
            route,
        })
        .map_err(|_| Error::Invalid)?;
        if cancel() || pipe.retired() {
            return Err(Error::Stale);
        }
        let ready = pipe.io(|env| {
            let setup = env.byte_array_from_slice(&transport)?;
            env.call_method(
                pipe.channel.as_obj(),
                "prepare",
                "([B)Z",
                &[JValue::Object(&setup)],
            )?
            .z()
        })?;
        if cancel() || pipe.retired() {
            return Err(Error::Stale);
        }
        if !ready {
            return Ok((pipe, SshOutcome::Connection));
        }
        let mut login = SshLogin {
            pin: account.pin.clone(),
            password: account.password.clone(),
            private_key: account.key.clone(),
            verify_only,
            sftp,
            loopback: tunnel,
            shell_start: None,
        };
        if !sftp
            && program.is_none()
            && tunnel.is_none()
            && !verify_only
            && !account.root.is_empty()
        {
            // An interactive shell is only started after changing directory.
            // Do not type a cd into the PTY: a failed cd would leave a shell
            // running in an unexpected location.
            let root = account.root.replace('\'', "'\\''");
            let path = if root.starts_with('/') {
                format!("'{root}'")
            } else {
                format!("\"$HOME\"/'{root}'")
            };
            login.shell_start = Some(format!("cd {path} && exec \"${{SHELL:-/bin/sh}}\" -i"));
        }
        let options = serde_json::to_vec(&login).map_err(|_| Error::Invalid)?;
        // Only a constant program can open an exec channel. A PTY starts with no input.
        let reply = pipe.io(|env| {
            let settings = env.byte_array_from_slice(&options)?;
            let script: JObject = match program {
                Some(command) => env.byte_array_from_slice(command.as_bytes())?.into(),
                None => JObject::null(),
            };
            let value = env
                .call_method(
                    pipe.channel.as_obj(),
                    "connect",
                    "([B[B)[B",
                    &[JValue::Object(&settings), JValue::Object(&script)],
                )?
                .l()?;
            env.convert_byte_array(JByteArray::from(value))
        })?;
        let status: SshOutcome = serde_json::from_slice(&reply).map_err(|_| Error::Content)?;
        if cancel() || pipe.retired() {
            return Err(Error::Stale);
        }
        Ok((pipe, status))
    }

    pub(super) fn request(&mut self, request: &Value, cancel: &dyn Fn() -> bool) -> Result<Value> {
        let bytes = serde_json::to_vec(request).map_err(|_| Error::Invalid)?;
        self.request_bounded(&bytes, cancel, 1 << 20)
    }

    fn request_bounded(
        &mut self,
        request: &[u8],
        cancel: &dyn Fn() -> bool,
        limit: usize,
    ) -> Result<Value> {
        if cancel() {
            return Err(Error::Stale);
        }
        self.send(request)?;
        let line = self.bounded_line(cancel, limit)?;
        serde_json::from_slice(&line).map_err(|_| Error::Content)
    }

    pub(super) fn retired(&self) -> bool {
        self.network.route_epoch().ok() != Some(self.epoch)
    }

    fn send(&self, body: &[u8]) -> Result<()> {
        let mut data = body.to_vec();
        data.push(b'\n');
        self.write(&data)
    }

    pub(super) fn write(&self, data: &[u8]) -> Result<()> {
        if self.retired() {
            return Err(Error::Stale);
        }
        self.io(|env| {
            let frame = env.byte_array_from_slice(data)?;
            env.call_method(
                self.channel.as_obj(),
                "write",
                "([B)V",
                &[JValue::Object(&frame)],
            )?;
            Ok(())
        })
    }

    pub(super) fn poll(&self) -> Result<Option<Vec<u8>>> {
        self.io(|env| {
            let data = env
                .call_method(self.channel.as_obj(), "poll", "()[B", &[])?
                .l()?;
            if data.is_null() {
                return Ok(None);
            }
            env.convert_byte_array(JByteArray::from(data)).map(Some)
        })
    }

    pub(super) fn sftp_bytes(&mut self, count: usize) -> Result<Vec<u8>> {
        while self.pending.len() < count {
            if self.retired() || Instant::now() >= self.timeout {
                return Err(Error::Unconfirmed);
            }
            let bytes = self.poll()?.ok_or(Error::Unconfirmed)?;
            if bytes.is_empty() {
                std::thread::sleep(Duration::from_millis(8));
            } else {
                self.pending.extend(bytes);
            }
        }
        Ok(self.pending.drain(..count).collect())
    }

    pub(super) fn line(&mut self, cancel: &dyn Fn() -> bool) -> Result<Vec<u8>> {
        self.bounded_line(cancel, 1 << 20)
    }
    fn bounded_line(&mut self, cancel: &dyn Fn() -> bool, limit: usize) -> Result<Vec<u8>> {
        let mut scanned = 0;
        loop {
            if Instant::now() >= self.timeout {
                return Err(Error::Io(std::io::ErrorKind::TimedOut.into()));
            }
            if cancel() || self.retired() {
                return Err(Error::Unconfirmed);
            }
            if let Some(n) = self.pending[scanned..].iter().position(|&b| b == b'\n') {
                if scanned + n > limit {
                    return Err(Error::Budget);
                }
                return Ok(self.pending.drain(..=scanned + n).collect());
            }
            scanned = self.pending.len();
            if scanned > limit {
                return Err(Error::Budget);
            }
            let bytes = self.poll()?.ok_or(Error::Unconfirmed)?;
            if bytes.is_empty() {
                std::thread::sleep(Duration::from_millis(30));
            } else {
                self.pending.extend(bytes);
            }
        }
    }

    pub(super) fn exchange(
        &mut self,
        body: &[u8],
        cancel: &dyn Fn() -> bool,
    ) -> Result<McpExchange<Cursor<Vec<u8>>>> {
        let message: Value = serde_json::from_slice(body).map_err(|_| Error::Invalid)?;
        if cancel() || self.retired() {
            return Ok(McpExchange::NotSent);
        }
        self.send(body)?;
        if message.get("id").is_none() {
            return Ok(McpExchange::Accepted);
        }
        let mut budget: usize = 1 << 20;
        for _ in 0..128 {
            let line = self.line(cancel)?;
            budget = budget.checked_sub(line.len()).ok_or(Error::Budget)?;
            let reply: Value = serde_json::from_slice(&line).map_err(|_| Error::Content)?;
            let Some(method) = reply.get("method") else {
                return Ok(McpExchange::Reply(Cursor::new(line)));
            };
            if reply["jsonrpc"] != "2.0" || !method.is_string() {
                return Err(Error::Content);
            }
            if let Some(id) = reply.get("id") {
                let response = if method == "ping" {
                    json!({"jsonrpc":"2.0","id":id,"result":{}})
                } else {
                    json!({"jsonrpc":"2.0","id":id,"error":{"code":-32601,"message":"Method not found"}})
                };
                self.send(response.to_string().as_bytes())?;
            }
        }
        Err(Error::Budget)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lost_launch_reply_reconnects_only_to_the_original_reader() -> Result<()> {
        let frame = json!({"op":"shell","command_id":"abc","command":"sample"});
        let mut requests = Vec::new();
        let reply = recover(&frame, &[Duration::ZERO; 3], &|| false, |query| {
            requests.push(query.clone());
            match requests.len() {
                1 => Attempt::Before("connection"),
                2 => Attempt::Lost("disconnected"),
                3 => Attempt::Before("route"),
                _ => Attempt::Reply(
                    json!({"status":"ok","ok":true,"state":"exited","exitCode":0,
                    "terminationConfirmed":true,"command_id":"abc","outputRead":true,
                    "stream":"stdout","text":"done","offset":0,"nextOffset":4,"skippedBytes":0}),
                ),
            }
        })?;
        assert_eq!(requests[..2], [frame.clone(), frame]);
        assert!(requests[2..].iter().all(|q| q["op"] == "shell_output"
            && q["command_id"] == "abc"
            && q.get("command").is_none()));
        assert_eq!(reply["text"], "done");
        Ok(())
    }

    #[test]
    fn persistent_loss_preserves_cursor_and_never_retries_a_revoked_login() -> Result<()> {
        let query = json!({"op":"shell_output","command_id":"abc","stream":"stderr","offset":251});
        let mut n = 0;
        let result = recover(&query, &[Duration::ZERO; 2], &|| false, |q| {
            n += 1;
            assert_eq!(q, &query);
            Attempt::Lost("timeout")
        })?;
        assert_eq!(n, 3);
        assert_eq!(result["nextOffset"], 251);
        assert_eq!(result["outputRead"], false);
        let stop = std::cell::Cell::new(false);
        let result = recover(&query, &BACKOFF, &|| stop.get(), |_| {
            assert!(!stop.replace(true));
            Attempt::Lost("disconnected")
        });
        assert!(matches!(result, Err(Error::Stale)));
        let result = recover(&query, &BACKOFF, &|| false, |_| Attempt::Before("changed"))?;
        assert_eq!(result["attempts"], 1);
        Ok(())
    }
}
