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
use std::{
    io::{self, BufReader, Read},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};

const MAX_CHUNK: usize = 64 << 10;
const MAX_URL_BYTES: usize = 8 << 10;
const MAX_REQUEST_BYTES: usize = 16 << 20;
const CANCEL_POLL: Duration = Duration::from_millis(20);

pub(super) struct JavaHttp {
    vm: Arc<JavaVM>,
    channel: GlobalRef,
}

impl JavaHttp {
    pub(super) fn new(env: &JNIEnv, channel: &JObject) -> Bridge<Self> {
        if channel.is_null() {
            return Err(Code::Invalid);
        }
        let vm = Arc::new(env.get_java_vm().map_err(|_| Code::Storage)?);
        let channel = env.new_global_ref(channel).map_err(|_| Code::Storage)?;
        Ok(Self { vm, channel })
    }

    fn send(
        &self,
        method: &'static str,
        req: &HttpRequest<'_>,
    ) -> std::result::Result<(u16, HttpBody), Dispatch> {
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

        let pending = env.with_local_frame(12, |env| -> jni::errors::Result<GlobalRef> {
            let m = env.byte_array_from_slice(method.as_bytes())?;
            let u = env.byte_array_from_slice(req.url.as_bytes())?;
            let h = env.byte_array_from_slice(&headers_json)?;
            let b = env.byte_array_from_slice(req.body)?;
            let p = match req.proxy {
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
        let connected = env
            .call_method(call, "connect", "()Z", &[])
            .and_then(|v| v.z());
        if env.exception_check().unwrap_or(true) {
            let _ = env.exception_clear();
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
        Ok((status as u16, Box::new(BufReader::new(stream))))
    }
}

impl Http for JavaHttp {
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
            let _ = env.exception_clear();
            self.eof = true;
            if self.cancel.load(Ordering::Acquire) {
                return Err(io::Error::new(
                    io::ErrorKind::ConnectionAborted,
                    "cancelled",
                ));
            }
            return Err(io::Error::other("stream_read"));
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
