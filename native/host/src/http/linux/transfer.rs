//! Pull the libcurl multi interface from the resident's reader. One easy
//! handle, no background producer and no unbounded queue behind a slow reader.
use super::{
    HEAD, Method,
    curl::{Api, Before, Progress, Ptr, Write},
    proxy,
    public::{Open, open_socket},
};
use crate::http::{CONNECT_MS, IDLE_MS, SEND_MS};
use dalapp_resident::{Dispatch, HttpBody, HttpRequest};
use std::{
    cell::UnsafeCell,
    ffi::{CStr, CString, c_char, c_int, c_long},
    io::{self, BufRead, Read},
    ptr::null_mut,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

const POLL_MS: c_int = 25;
const CURL_WRITEFUNC_PAUSE: usize = 0x10000001;

pub(super) struct Exchange {
    api: &'static Api,
    multi: Ptr,
    easy: Ptr,
    headers: Ptr,
    attached: bool,
    complete: Option<bool>,
    // Stable address for callbacks even when the reader moves to another thread.
    state: Box<UnsafeCell<State>>,
    position: usize,
}

// SAFETY: each easy/multi pair has one exclusive owner. Callbacks are
// synchronous within that owner's libcurl calls; the stop flag is atomic.
unsafe impl Send for Exchange {}

impl Drop for Exchange {
    fn drop(&mut self) {
        // SAFETY: remove before cleanup. The callback storage and header list
        // outlive the easy handle, including on partial setup and cancellation.
        unsafe {
            if self.attached {
                (self.api.curl_multi_remove_handle)(self.multi, self.easy);
            }
            if !self.easy.is_null() {
                (self.api.curl_easy_cleanup)(self.easy);
            }
            if !self.multi.is_null() {
                (self.api.curl_multi_cleanup)(self.multi);
            }
            (self.api.curl_slist_free_all)(self.headers);
        }
    }
}

impl Exchange {
    pub(super) fn open(
        api: &'static Api,
        roots: &CStr,
        request: &HttpRequest<'_>,
        method: Method,
    ) -> Result<(u16, HttpBody, Option<String>), Dispatch> {
        // SAFETY: global initialization succeeded; both handles are owned below.
        let (multi, easy) = unsafe { ((api.curl_multi_init)(), (api.curl_easy_init)()) };
        let mut exchange = Self {
            api,
            multi,
            easy,
            headers: null_mut(),
            attached: false,
            complete: None,
            position: 0,
            state: Box::new(UnsafeCell::new(State::new(request, method))),
        };
        if easy.is_null() || multi.is_null() {
            return Err(Dispatch::NotSent);
        }
        exchange.configure(roots, request, method)?;
        // SAFETY: both handles are live and this is the sole registration.
        if unsafe { (api.curl_multi_add_handle)(multi, easy) } != 0 {
            return Err(Dispatch::NotSent);
        }
        exchange.attached = true;
        if exchange.drive().is_err() {
            return Err(if exchange.state.get_mut().dispatched {
                Dispatch::Unknown
            } else {
                Dispatch::NotSent
            });
        }
        let state = exchange.state.get_mut();
        let status = state.status.ok_or(Dispatch::Unknown)?;
        let session = state.session.take();
        Ok((status, Box::new(exchange), session))
    }

    fn append(&mut self, header: &CStr) -> Result<(), Dispatch> {
        // SAFETY: libcurl copies the string. Preserve the old list on failure.
        let list = unsafe { (self.api.curl_slist_append)(self.headers, header.as_ptr()) };
        if list.is_null() {
            return Err(Dispatch::NotSent);
        }
        self.headers = list;
        Ok(())
    }

    fn configure(
        &mut self,
        roots: &CStr,
        request: &HttpRequest<'_>,
        method: Method,
    ) -> Result<(), Dispatch> {
        let url = CString::new(request.url).map_err(|_| Dispatch::NotSent)?;
        let route = proxy(request.proxy).ok_or(Dispatch::NotSent)?;
        let mut remaining = HEAD;
        for (name, value) in request.headers {
            if name.is_empty()
                || !name
                    .bytes()
                    .all(|c| c.is_ascii_graphic() && !b":;".contains(&c))
                || value.contains(['\r', '\n', '\0'])
            {
                return Err(Dispatch::NotSent);
            }
            remaining = remaining
                .checked_sub(name.len() + value.len() + 4)
                .ok_or(Dispatch::NotSent)?;
            let line = if value.is_empty() {
                format!("{name};")
            } else {
                format!("{name}: {value}")
            };
            self.append(&CString::new(line).map_err(|_| Dispatch::NotSent)?)?;
        }
        // Suppress implicit Expect/417 resubmission even for a large upload.
        self.append(c"Expect:")?;
        let state = self.state.get().cast::<std::ffi::c_void>();
        macro_rules! set {
            ($name:literal, $value:expr) => {{
                let option = self.api.option($name).ok_or(Dispatch::NotSent)?;
                let value = $value;
                // SAFETY: each CURLOPT below is paired with its C argument
                // type. URL/proxy/roots/body are copied; other pointers are
                // owned by this exchange and outlive curl_easy_cleanup.
                if unsafe { (self.api.curl_easy_setopt)(self.easy, option, value) } != 0 {
                    return Err(Dispatch::NotSent);
                }
            }};
        }
        set!(c"URL", url.as_ptr());
        set!(c"DISALLOW_USERNAME_IN_URL", 1 as c_long);
        set!(c"PROTOCOLS", 3 as c_long); // CURLPROTO_HTTP | CURLPROTO_HTTPS
        set!(c"HTTP_VERSION", 2 as c_long); // CURL_HTTP_VERSION_1_1
        set!(c"FOLLOWLOCATION", 0 as c_long);
        set!(c"PROXY", route.as_ptr());
        set!(c"NOPROXY", c"".as_ptr());
        set!(c"HEADEROPT", 1 as c_long); // CURLHEADER_SEPARATE: never send origin headers on CONNECT
        set!(c"SUPPRESS_CONNECT_HEADERS", 1 as c_long);
        set!(c"SSL_VERIFYPEER", 1 as c_long);
        set!(c"SSL_VERIFYHOST", 2 as c_long);
        set!(c"CAINFO", roots.as_ptr());
        set!(c"NOSIGNAL", 1 as c_long);
        set!(c"CONNECTTIMEOUT_MS", c_long::from(CONNECT_MS));
        set!(c"HTTPHEADER", self.headers);
        if method == Method::Public {
            set!(c"OPENSOCKETFUNCTION", open_socket as Open);
        }
        if matches!(method, Method::Post | Method::Mcp) {
            set!(c"POSTFIELDSIZE_LARGE", request.body.len() as i64);
            let bytes = if request.body.is_empty() {
                c"".as_ptr()
            } else {
                request.body.as_ptr().cast::<c_char>()
            };
            set!(c"COPYPOSTFIELDS", bytes);
        }
        set!(c"PREREQDATA", state);
        set!(c"PREREQFUNCTION", before as Before);
        set!(c"XFERINFODATA", state);
        set!(c"XFERINFOFUNCTION", progress as Progress);
        set!(c"NOPROGRESS", 0 as c_long);
        set!(c"HEADERDATA", state);
        set!(c"HEADERFUNCTION", header as Write);
        set!(c"WRITEDATA", state);
        set!(c"WRITEFUNCTION", body as Write);
        Ok(())
    }

    /// Stop at the final response headers, then once per readable chunk.
    /// Preserve bytes already received even if the same poll detects a short body.
    fn drive(&mut self) -> io::Result<()> {
        let headers = self.state.get_mut().status.is_none();
        let mut wait = false;
        loop {
            let state = self.state.get_mut();
            if state.cancelled() {
                return Err(io::ErrorKind::ConnectionAborted.into());
            }
            if headers && state.status.is_some() || !state.chunk.is_empty() {
                return Ok(());
            }
            if let Some(ok) = self.complete {
                return if ok && !headers {
                    Ok(())
                } else {
                    Err(io::ErrorKind::UnexpectedEof.into())
                };
            }
            if state.timed_out() {
                return Err(io::ErrorKind::TimedOut.into());
            }
            if state.paused {
                state.paused = false;
                // SAFETY: resuming can synchronously refill the empty chunk.
                if unsafe { (self.api.curl_easy_pause)(self.easy, 0) } != 0 {
                    return Err(io::ErrorKind::ConnectionAborted.into());
                }
                wait = false;
                continue;
            }
            // SAFETY: single registered transfer, no extra file descriptors.
            // Poll, rather than blocking in easy_perform, also bounds the wait
            // for cancellation during DNS, TLS and first response headers.
            unsafe {
                let mut n = 0;
                if wait
                    && (self.api.curl_multi_poll)(self.multi, null_mut(), 0, POLL_MS, &mut n) != 0
                {
                    return Err(io::ErrorKind::ConnectionAborted.into());
                }
                if (self.api.curl_multi_perform)(self.multi, &mut n) != 0 {
                    return Err(io::ErrorKind::ConnectionAborted.into());
                }
                if n == 0 {
                    self.complete = Some(self.api.complete(self.multi, self.easy));
                }
            }
            wait = true;
        }
    }
}

impl BufRead for Exchange {
    fn fill_buf(&mut self) -> io::Result<&[u8]> {
        if self.state.get_mut().cancelled() {
            return Err(io::ErrorKind::ConnectionAborted.into());
        }
        if self.position == self.state.get_mut().chunk.len() {
            self.state.get_mut().chunk.clear();
            self.position = 0;
            self.drive()?;
        }
        Ok(&self.state.get_mut().chunk[self.position..])
    }

    fn consume(&mut self, n: usize) {
        self.position += n;
    }
}

impl Read for Exchange {
    fn read(&mut self, out: &mut [u8]) -> io::Result<usize> {
        if out.is_empty() {
            return Ok(0);
        }
        let n = self.fill_buf()?.read(out)?;
        self.consume(n);
        Ok(n)
    }
}

struct State {
    cancel: Arc<AtomicBool>,
    dispatched: bool,
    upload: i64,
    uploaded: i64,
    activity: Instant,
    remaining: usize,
    pending: u16,
    status: Option<u16>,
    mcp: bool,
    session: Option<String>,
    chunk: Vec<u8>,
    paused: bool,
}

impl State {
    fn new(request: &HttpRequest<'_>, method: Method) -> Self {
        Self {
            cancel: request.cancel.clone(),
            dispatched: false,
            upload: request.body.len() as i64,
            uploaded: 0,
            activity: Instant::now(),
            remaining: HEAD,
            pending: 0,
            status: None,
            mcp: method == Method::Mcp,
            session: None,
            chunk: Vec::new(),
            paused: false,
        }
    }

    fn cancelled(&self) -> bool {
        self.cancel.load(Ordering::Acquire)
    }

    fn timed_out(&self) -> bool {
        let ms = if self.status.is_none() && self.uploaded < self.upload {
            SEND_MS
        } else {
            IDLE_MS
        };
        self.dispatched && self.activity.elapsed() >= Duration::from_millis(ms.into())
    }

    fn line(&mut self, line: &[u8]) -> Option<()> {
        self.remaining = self.remaining.checked_sub(line.len())?;
        if self.status.is_some() {
            return Some(()); // trailers cannot replace a session id
        }
        if self.pending == 0 {
            let code = line.strip_prefix(b"HTTP/")?.split(|&b| b == b' ').nth(1)?;
            self.pending = std::str::from_utf8(code.trim_ascii()).ok()?.parse().ok()?;
            return (100..600).contains(&self.pending).then_some(());
        }
        if line == b"\r\n" || line == b"\n" {
            if self.pending >= 200 {
                self.status = Some(self.pending);
            }
            self.pending = 0; // 100 Continue / 103 Early Hints are not the reply
            return Some(());
        }
        const TOKEN: &[u8] = b"Mcp-Session-Id:";
        if self.mcp
            && (200..300).contains(&self.pending)
            && line
                .get(..TOKEN.len())
                .is_some_and(|s| s.eq_ignore_ascii_case(TOKEN))
        {
            let value = line[TOKEN.len()..].trim_ascii();
            if self.session.is_some()
                || !(1..=8192).contains(&value.len())
                || !value.iter().all(u8::is_ascii_graphic)
            {
                return None;
            }
            self.session = Some(std::str::from_utf8(value).ok()?.to_owned());
        }
        Some(())
    }
}

// SAFETY for all callbacks: the opaque pointer is this exchange's boxed
// state. libcurl calls serially; Rust's reader does not access it concurrently.
unsafe extern "C" fn before(ptr: Ptr, _: *mut c_char, _: *mut c_char, _: c_int, _: c_int) -> c_int {
    let state = unsafe { &mut *ptr.cast::<State>() };
    // After DNS, proxy tunnel and peer verification, immediately before
    // sending the request. Veto even an internal attempt to resend it.
    if state.dispatched || state.cancelled() {
        return 1;
    }
    state.dispatched = true;
    state.activity = Instant::now();
    0
}

unsafe extern "C" fn progress(ptr: Ptr, _: i64, _: i64, _: i64, uploaded: i64) -> c_int {
    let state = unsafe { &mut *ptr.cast::<State>() };
    if uploaded > state.uploaded {
        state.uploaded = uploaded;
        state.activity = Instant::now();
    }
    c_int::from(state.cancelled() || state.timed_out())
}

unsafe extern "C" fn header(data: *mut c_char, size: usize, len: usize, ptr: Ptr) -> usize {
    let state = unsafe { &mut *ptr.cast::<State>() };
    if size != 1 || len == 0 || state.cancelled() {
        return 0;
    }
    // SAFETY: the callback provides one entire header line of this length.
    let line = unsafe { std::slice::from_raw_parts(data.cast::<u8>(), len) };
    if state.line(line).is_none() {
        return 0;
    }
    state.activity = Instant::now();
    len
}

unsafe extern "C" fn body(data: *mut c_char, size: usize, len: usize, ptr: Ptr) -> usize {
    let state = unsafe { &mut *ptr.cast::<State>() };
    if size != 1 || len == 0 || len > HEAD || state.cancelled() || state.status.is_none() {
        return 0;
    }
    if !state.chunk.is_empty() {
        state.paused = true;
        return CURL_WRITEFUNC_PAUSE;
    }
    // SAFETY: the bytes are valid only for this invocation. libcurl replays
    // a paused chunk on resume, so copy only a chunk we accept in full.
    let bytes = unsafe { std::slice::from_raw_parts(data.cast::<u8>(), len) };
    state.chunk.extend_from_slice(bytes);
    state.activity = Instant::now();
    len
}
