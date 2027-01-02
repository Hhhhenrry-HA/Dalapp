//! Streaming, multi-slot, per-request cancellable JNI HTTP transport (A1).
//! Each in-flight request owns its own Java `HttpChannel.Stream`, so multiple
//! assistants stream concurrently without a process-wide single slot, without
//! an 8 MiB whole-body cap, and without a 10-second total-response cutoff.
//! When the isolated candidate package passes no `HttpChannel`, `NoNetwork` is
//! used instead and no network permission is requested.
use super::Bridge;
use dalapp_resident::{Code, Dispatch, Http, HttpBody, HttpRequest};
use jni::{
    JNIEnv, JavaVM,
    objects::{GlobalRef, JByteArray, JObject, JValue},
};
use serde::Deserialize;
use std::{
    io::{self, BufReader, Read},
    net::IpAddr,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};

const MAX_CHUNK: usize = 64 << 10;
const MAX_URL_BYTES: usize = 8 << 10;
// The original reference budget is measured in bytes, before base64 and JSON.
const MAX_REQUEST_BYTES: usize =
    dalapp_kernel::resources::MAX_INPUT_BYTES.div_ceil(3) * 4 + (64 << 10);
const CANCEL_POLL: Duration = Duration::from_millis(20);

// Consume the pending exception without forwarding platform messages or URLs.
fn take_io_error(env: &mut JNIEnv) -> io::ErrorKind {
    let exception = env.exception_occurred();
    if env.exception_clear().is_err() {
        return io::ErrorKind::Other;
    }
    if let Ok(exception) = exception {
        for (class, kind) in [
            ("java/net/UnknownHostException", io::ErrorKind::NotFound),
            ("java/net/SocketTimeoutException", io::ErrorKind::TimedOut),
            ("javax/net/ssl/SSLException", io::ErrorKind::InvalidData),
        ] {
            if env.is_instance_of(&exception, class).unwrap_or(false) {
                return kind;
            }
        }
    }
    io::ErrorKind::Other
}

pub(super) fn web_error(kind: io::ErrorKind) -> Code {
    match kind {
        io::ErrorKind::NotFound => Code::WebDns,
        io::ErrorKind::TimedOut => Code::WebTimeout,
        io::ErrorKind::InvalidData => Code::WebTls,
        _ => Code::Unavailable,
    }
}

/// Observations from Android, not a decision to permit this address.
#[derive(Deserialize)]
pub(crate) struct WebSystem {
    pub r#type: String,
    #[serde(default)]
    pub server: Option<String>,
    #[serde(default)]
    pub port: Option<i32>,
    #[serde(default)]
    pub network: Option<i64>,
    pub vpn: bool,
    pub registrable: bool,
    pub addresses: Vec<IpAddr>,
}

/// Only public HTTP metadata may be returned for an anonymous response.
#[derive(Deserialize)]
pub(crate) struct WebMetadata {
    #[serde(default)]
    pub mime: Option<String>,
    #[serde(default)]
    pub encoding: Option<String>,
    #[serde(default)]
    pub location: Option<String>,
    #[serde(default)]
    pub disposition: Option<String>,
    #[serde(default)]
    pub filename: Option<String>,
    #[serde(default)]
    pub policies: Vec<String>,
}

pub(super) struct JavaHttp {
    vm: Arc<JavaVM>,
    channel: GlobalRef,
    network: Option<Arc<super::network::Network>>,
}

impl JavaHttp {
    pub(super) fn new(
        env: &JNIEnv,
        channel: &JObject,
        network: Option<Arc<super::network::Network>>,
    ) -> Bridge<Self> {
        if channel.is_null() {
            return Err(Code::Invalid);
        }
        let vm = Arc::new(env.get_java_vm().map_err(|_| Code::Storage)?);
        let channel = env.new_global_ref(channel).map_err(|_| Code::Storage)?;
        Ok(Self {
            vm,
            channel,
            network,
        })
    }

    pub(crate) fn linux_assets(&self) -> (&JavaVM, &JObject<'static>) {
        (&self.vm, self.channel.as_obj())
    }

    pub(crate) fn ssh(&self) -> dalapp_kernel::Result<(Arc<JavaVM>, GlobalRef)> {
        use dalapp_kernel::Error;
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Error::Storage)?;
        let result = env.with_local_frame(2, |env| -> jni::errors::Result<_> {
            let stream = env
                .call_method(
                    self.channel.as_obj(),
                    "ssh",
                    "()Lcom/henry/dalapp/mobile/AndroidSsh;",
                    &[],
                )?
                .l()?;
            env.new_global_ref(stream)
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Error::Denied);
        }
        Ok((self.vm.clone(), result.map_err(|_| Error::Denied)?))
    }

    fn exchange(
        &self,
        method: &'static str,
        req: &HttpRequest<'_>,
        web: Option<&mut Code>,
        selected: Option<(&crate::network::Network, u64)>,
    ) -> std::result::Result<(u16, JavaStream), Dispatch> {
        if req.cancel.load(Ordering::Acquire)
            || req.url.is_empty()
            || req.url.len() > MAX_URL_BYTES
            || req.body.len() > MAX_REQUEST_BYTES
        {
            return Err(Dispatch::NotSent);
        }
        let headers_json = serde_json::to_vec(&req.headers).map_err(|_| Dispatch::NotSent)?;
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Dispatch::NotSent)?;

        // Anonymous pages and DNS have already selected and validated the
        // actual address. They use the raw channel but share the dispatch check.
        let (route, selection) = if let Some(network) = self.network.as_ref() {
            let epoch = network.route_epoch().map_err(|_| Dispatch::NotSent)?;
            (
                network.proxy(req.url, req.proxy, req.cancel)?,
                Some((network.as_ref(), epoch)),
            )
        } else {
            (req.proxy.map(str::to_string), selected)
        };
        let pending = env.with_local_frame(12, |env| -> jni::errors::Result<GlobalRef> {
            let m = env.byte_array_from_slice(method.as_bytes())?;
            let u = env.byte_array_from_slice(req.url.as_bytes())?;
            let h = env.byte_array_from_slice(&headers_json)?;
            let b = env.byte_array_from_slice(req.body)?;
            let p = match route.as_deref() {
                Some(proxy) => env.byte_array_from_slice(proxy.as_bytes())?,
                None => JByteArray::default(),
            };
            let prepared = env
                .call_method(
                    self.channel.as_obj(),
                    "prepare",
                    "([B[B[B[B[B)Lcom/henry/dalapp/mobile/HttpChannel$Request;",
                    &[
                        JValue::Object(&m),
                        JValue::Object(&u),
                        JValue::Object(&h),
                        JValue::Object(&b),
                        JValue::Object(&p),
                    ],
                )?
                .l()?;
            env.new_global_ref(prepared)
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Dispatch::NotSent);
        }
        let stream = JavaStream::new(
            Arc::clone(&self.vm),
            pending.map_err(|_| Dispatch::NotSent)?,
            Arc::clone(req.cancel),
        )?;
        if req.cancel.load(Ordering::Acquire) {
            return Err(Dispatch::NotSent);
        }
        let call = stream.handle.stream.as_obj();
        // Starting the local gateway may take seconds. A switch in that
        // interval must reject the prepared request before passing it to HTTP.
        let prepared = env
            .call_method(call, "ready", "()Z", &[])
            .and_then(|v| v.z());
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Dispatch::NotSent);
        }
        if !prepared.map_err(|_| Dispatch::NotSent)?
            || req.cancel.load(Ordering::Acquire)
            || selection.is_some_and(|(net, epoch)| net.route_epoch().ok() != Some(epoch))
        {
            return Err(Dispatch::NotSent);
        }
        let connected = env
            .call_method(
                call,
                if web.is_some() {
                    "connectWeb"
                } else {
                    "connect"
                },
                "()Z",
                &[],
            )
            .and_then(|v| v.z());
        if env.exception_check().unwrap_or(true) {
            let kind = take_io_error(&mut env);
            if let Some(code) = web {
                *code = web_error(kind);
            }
            return Err(Dispatch::Unknown);
        }
        if !connected.map_err(|_| Dispatch::Unknown)? {
            return Err(Dispatch::NotSent);
        }
        if req.cancel.load(Ordering::Acquire) {
            stream.handle.cancel_once();
            return Err(Dispatch::Unknown);
        }
        let status = env
            .call_method(call, "status", "()I", &[])
            .and_then(|v| v.i());
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Dispatch::Unknown);
        }
        let status = status.map_err(|_| Dispatch::Unknown)?;
        if !(100..=599).contains(&status) || req.cancel.load(Ordering::Acquire) {
            stream.handle.cancel_once();
            return Err(Dispatch::Unknown);
        }
        Ok((status as u16, stream))
    }

    fn send(
        &self,
        method: &'static str,
        req: &HttpRequest<'_>,
    ) -> Result<(u16, HttpBody), Dispatch> {
        let (status, stream) = self.exchange(method, req, None, None)?;
        Ok((status, Box::new(BufReader::new(stream))))
    }

    pub(crate) fn web(
        &self,
        head: bool,
        req: &HttpRequest<'_>,
        selection: (&crate::network::Network, u64),
    ) -> Bridge<(u16, WebMetadata, HttpBody)> {
        let mut issue = Code::Unavailable;
        let (status, stream) = self
            .exchange(
                if head { "HEAD" } else { "GET" },
                req,
                Some(&mut issue),
                Some(selection),
            )
            .map_err(|_| issue)?;
        let fields = self.metadata(stream.handle.stream.as_obj(), "webMetadata")?;
        Ok((status, fields, Box::new(BufReader::new(stream))))
    }

    pub(crate) fn web_system(&self, url: &str) -> Bridge<WebSystem> {
        let mut env = self.vm.attach_current_thread().map_err(|_| Code::Storage)?;
        let metadata = env.with_local_frame(5, |env| -> jni::errors::Result<Vec<u8>> {
            let input = env.byte_array_from_slice(url.as_bytes())?;
            let raw = env
                .call_method(
                    self.channel.as_obj(),
                    "webSystem",
                    "([B)[B",
                    &[JValue::Object(&input)],
                )?
                .l()?;
            env.convert_byte_array(JByteArray::from(raw))
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Code::Unavailable);
        }
        serde_json::from_slice(&metadata.map_err(|_| Code::Unavailable)?).map_err(|_| Code::Content)
    }

    pub(crate) fn device_addresses(&self) -> Bridge<Vec<IpAddr>> {
        self.metadata(self.channel.as_obj(), "deviceAddresses")
    }

    fn metadata<T: serde::de::DeserializeOwned>(
        &self,
        source: &JObject,
        method: &str,
    ) -> Bridge<T> {
        let mut env = self.vm.attach_current_thread().map_err(|_| Code::Storage)?;
        let metadata = env.with_local_frame(4, |env| -> jni::errors::Result<Vec<u8>> {
            let raw = env.call_method(source, method, "()[B", &[])?.l()?;
            env.convert_byte_array(JByteArray::from(raw))
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Code::Content);
        }
        serde_json::from_slice(&metadata.map_err(|_| Code::Content)?).map_err(|_| Code::Content)
    }
}

impl Http for JavaHttp {
    fn mcp_post(
        &self,
        request: &HttpRequest<'_>,
    ) -> Result<(u16, HttpBody, Option<String>), Dispatch> {
        let (status, stream) = self.exchange("POST", request, None, None)?;
        let mut env = self
            .vm
            .attach_current_thread()
            .map_err(|_| Dispatch::Unknown)?;
        let token = env.with_local_frame(4, |env| -> jni::errors::Result<Option<Vec<u8>>> {
            let raw = env
                .call_method(stream.handle.stream.as_obj(), "mcpSession", "()[B", &[])?
                .l()?;
            if raw.is_null() {
                return Ok(None);
            }
            env.convert_byte_array(JByteArray::from(raw)).map(Some)
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return Err(Dispatch::Unknown);
        }
        let token = token
            .map_err(|_| Dispatch::Unknown)?
            .map(|bytes| {
                if bytes.is_empty() || bytes.len() > 8192 || !bytes.iter().all(u8::is_ascii_graphic)
                {
                    return Err(Dispatch::Unknown);
                }
                String::from_utf8(bytes).map_err(|_| Dispatch::Unknown)
            })
            .transpose()?;
        Ok((status, Box::new(BufReader::new(stream)), token))
    }
    fn post(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        self.send("POST", req)
    }

    fn get(&self, req: &HttpRequest<'_>) -> std::result::Result<(u16, HttpBody), Dispatch> {
        self.send("GET", req)
    }

    fn supports(&self, url: &str) -> bool {
        if url.is_empty() || url.len() > MAX_URL_BYTES {
            return false;
        }
        let Ok(mut env) = self.vm.attach_current_thread() else {
            return false;
        };
        let ok = env.with_local_frame(4, |env| -> jni::errors::Result<bool> {
            let u = env.byte_array_from_slice(url.as_bytes())?;
            env.call_method(
                self.channel.as_obj(),
                "supports",
                "([B)Z",
                &[JValue::Object(&u)],
            )?
            .z()
        });
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
            return false;
        }
        ok.unwrap_or(false)
    }
}

struct StreamHandle {
    vm: Arc<JavaVM>,
    stream: GlobalRef,
    cancelled: AtomicBool,
    closed: AtomicBool,
}

impl StreamHandle {
    fn invoke(&self, method: &str) {
        if let Ok(mut env) = self.vm.attach_current_thread() {
            let _ = env.call_method(self.stream.as_obj(), method, "()V", &[]);
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_clear();
            }
        }
    }

    fn cancel_once(&self) {
        if !self.cancelled.swap(true, Ordering::AcqRel) {
            self.invoke("cancel");
        }
    }

    fn close_once(&self) {
        if !self.closed.swap(true, Ordering::AcqRel) {
            self.invoke("close");
        }
    }
}

struct JavaStream {
    handle: Arc<StreamHandle>,
    cancel: Arc<AtomicBool>,
    watcher: Option<thread::JoinHandle<()>>,
    done: Arc<AtomicBool>,
    pending: Vec<u8>,
    offset: usize,
    eof: bool,
}

impl JavaStream {
    fn new(
        vm: Arc<JavaVM>,
        stream: GlobalRef,
        cancel: Arc<AtomicBool>,
    ) -> std::result::Result<Self, Dispatch> {
        let handle = Arc::new(StreamHandle {
            vm,
            stream,
            cancelled: AtomicBool::new(false),
            closed: AtomicBool::new(false),
        });
        let done = Arc::new(AtomicBool::new(false));
        let watched = Arc::clone(&handle);
        let watch_cancel = Arc::clone(&cancel);
        let finished = Arc::clone(&done);
        // The same handle owns open, status, first byte and every later read.
        let watcher = thread::Builder::new()
            .name("dalapp-http-cancel".into())
            .spawn(move || {
                while !finished.load(Ordering::Acquire) {
                    if watch_cancel.load(Ordering::Acquire) {
                        watched.cancel_once();
                        return;
                    }
                    thread::park_timeout(CANCEL_POLL);
                }
            })
            .map_err(|_| {
                handle.close_once();
                Dispatch::NotSent
            })?;
        Ok(Self {
            handle,
            watcher: Some(watcher),
            cancel,
            done,
            pending: Vec::new(),
            offset: 0,
            eof: false,
        })
    }
}

impl Read for JavaStream {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        if self.cancel.load(Ordering::Acquire) {
            self.eof = true;
            self.handle.cancel_once();
            return Err(io::Error::new(
                io::ErrorKind::ConnectionAborted,
                "cancelled",
            ));
        }
        if self.offset < self.pending.len() {
            let avail = &self.pending[self.offset..];
            let n = avail.len().min(out.len());
            out[..n].copy_from_slice(&avail[..n]);
            self.offset += n;
            if self.offset == self.pending.len() {
                self.pending.clear();
                self.offset = 0;
            }
            return Ok(n);
        }
        if self.eof {
            return Ok(0);
        }
        let max_len = out.len().min(MAX_CHUNK) as i32;
        let mut env = self
            .handle
            .vm
            .attach_current_thread()
            .map_err(|_| io::Error::other("jni_attach"))?;
        let chunk = env.with_local_frame(4, |env| -> jni::errors::Result<Option<Vec<u8>>> {
            let bytes = env
                .call_method(
                    self.handle.stream.as_obj(),
                    "read",
                    "(I)[B",
                    &[JValue::Int(max_len)],
                )?
                .l()?;
            if bytes.is_null() {
                return Ok(None);
            }
            let array = JByteArray::from(bytes);
            let len = env.get_array_length(&array)?;
            if !(0..=MAX_CHUNK as i32).contains(&len) {
                return Err(jni::errors::Error::NullPtr("chunk_limit"));
            }
            Ok(Some(env.convert_byte_array(array)?))
        });
        if env.exception_check().unwrap_or(true) {
            let kind = take_io_error(&mut env);
            self.eof = true;
            if self.cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(
                    io::ErrorKind::ConnectionAborted,
                    "cancelled",
                ));
            }
            return Err(io::Error::new(kind, "stream_read"));
        }
        if self.cancel.load(Ordering::Acquire) {
            self.eof = true;
            self.handle.cancel_once();
            return Err(io::Error::new(
                io::ErrorKind::ConnectionAborted,
                "cancelled",
            ));
        }
        match chunk.map_err(|_| io::Error::other("stream_read"))? {
            None => {
                self.eof = true;
                Ok(0)
            }
            Some(bytes) if bytes.is_empty() => Ok(0),
            Some(bytes) => {
                let n = bytes.len().min(out.len());
                out[..n].copy_from_slice(&bytes[..n]);
                if n < bytes.len() {
                    self.pending = bytes;
                    self.offset = n;
                }
                Ok(n)
            }
        }
    }
}

impl Drop for JavaStream {
    fn drop(&mut self) {
        self.done.store(true, Ordering::Release);
        if let Some(watcher) = self.watcher.take() {
            watcher.thread().unpark();
            let _ = watcher.join();
        }
        self.handle.close_once();
    }
}
