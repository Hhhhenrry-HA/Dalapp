//! System WinHTTP: system TLS, the system (or named) proxy, no redirects.
//! Closing the request handle is the documented way to abort a blocked
//! synchronous call; a watcher does it when the worker's stop signal is set.
use super::{CONNECT_MS, IDLE_MS, SEND_MS, parse};
use dalapp_resident::{Dispatch, Http, HttpBody, HttpRequest};
use std::{
    ffi::c_void,
    io::{self, BufReader, Read},
    ptr::{null, null_mut},
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::Duration,
};
use windows_sys::Win32::{
    Foundation::GetLastError,
    Networking::WinHttp::{
        ERROR_WINHTTP_CANNOT_CONNECT, ERROR_WINHTTP_NAME_NOT_RESOLVED,
        ERROR_WINHTTP_SECURE_FAILURE, WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
        WINHTTP_ACCESS_TYPE_NAMED_PROXY, WINHTTP_FLAG_SECURE, WINHTTP_OPTION_REDIRECT_POLICY,
        WINHTTP_OPTION_REDIRECT_POLICY_NEVER, WINHTTP_QUERY_FLAG_NUMBER, WINHTTP_QUERY_STATUS_CODE,
        WinHttpCloseHandle, WinHttpConnect, WinHttpOpen, WinHttpOpenRequest, WinHttpQueryHeaders,
        WinHttpReadData, WinHttpReceiveResponse, WinHttpSendRequest, WinHttpSetOption,
        WinHttpSetTimeouts,
    },
};

const POLL: Duration = Duration::from_millis(25);

fn wide(value: &str) -> Vec<u16> {
    value.encode_utf16().chain([0]).collect()
}

/// Session, connection and request handles, closed exactly once.
struct Handles {
    open: Mutex<Option<[*mut c_void; 3]>>,
}
// SAFETY: WinHTTP handles may be used and closed from any thread.
unsafe impl Send for Handles {}
unsafe impl Sync for Handles {}
impl Handles {
    fn close(&self) {
        if let Some(handles) = self.open.lock().unwrap_or_else(|e| e.into_inner()).take() {
            for handle in handles.into_iter().rev().filter(|h| !h.is_null()) {
                // SAFETY: each handle came from WinHttp* and is closed once here.
                unsafe { WinHttpCloseHandle(handle) };
            }
        }
    }
    fn request(&self) -> Option<*mut c_void> {
        self.open
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .map(|h| h[2])
    }
}

struct Exchange {
    handles: Arc<Handles>,
    done: Arc<AtomicBool>,
}
impl Exchange {
    fn new(handles: [*mut c_void; 3], cancel: Arc<AtomicBool>) -> Self {
        let handles = Arc::new(Handles {
            open: Mutex::new(Some(handles)),
        });
        let done = Arc::new(AtomicBool::new(false));
        let (watched, finished) = (handles.clone(), done.clone());
        thread::spawn(move || {
            while !finished.load(Ordering::Acquire) {
                if cancel.load(Ordering::Acquire) {
                    watched.close();
                    return;
                }
                thread::sleep(POLL);
            }
        });
        Self { handles, done }
    }
}
impl Drop for Exchange {
    fn drop(&mut self) {
        self.done.store(true, Ordering::Release);
        self.handles.close();
    }
}
impl Read for Exchange {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        let request = self
            .handles
            .request()
            .ok_or(io::ErrorKind::ConnectionAborted)?;
        let mut read = 0;
        let len = buf.len().min(u32::MAX as usize) as u32;
        // SAFETY: buffer is valid for `len` bytes; the handle is open or WinHTTP
        // reports the abort as an error.
        if unsafe { WinHttpReadData(request, buf.as_mut_ptr().cast(), len, &mut read) } == 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(read as usize)
    }
}

pub(crate) struct WinHttp;

impl WinHttp {
    fn send(&self, method: &str, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        let url = parse(request.url).map_err(|_| Dispatch::NotSent)?;
        let agent = wide("Dalapp");
        let proxy = request.proxy.map(wide);
        // SAFETY: all strings are NUL-terminated and outlive the call.
        let session = unsafe {
            match &proxy {
                Some(p) => WinHttpOpen(
                    agent.as_ptr(),
                    WINHTTP_ACCESS_TYPE_NAMED_PROXY,
                    p.as_ptr(),
                    null(),
                    0,
                ),
                None => WinHttpOpen(
                    agent.as_ptr(),
                    WINHTTP_ACCESS_TYPE_AUTOMATIC_PROXY,
                    null(),
                    null(),
                    0,
                ),
            }
        };
        if session.is_null() {
            return Err(Dispatch::NotSent);
        }
        let host = wide(url.host);
        // SAFETY: live session handle and NUL-terminated host.
        let connection = unsafe { WinHttpConnect(session, host.as_ptr(), url.port, 0) };
        let verb = wide(method);
        let path = wide(url.path);
        let flags = if url.secure { WINHTTP_FLAG_SECURE } else { 0 };
        let handle = if connection.is_null() {
            null_mut()
        } else {
            // SAFETY: live connection handle; strings outlive the call.
            unsafe {
                WinHttpOpenRequest(
                    connection,
                    verb.as_ptr(),
                    path.as_ptr(),
                    null(),
                    null(),
                    null(),
                    flags,
                )
            }
        };
        let exchange = Exchange::new([session, connection, handle], request.cancel.clone());
        if handle.is_null() {
            return Err(Dispatch::NotSent);
        }
        let never = WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
        // SAFETY: live handles; the option buffer is a u32 of the stated size.
        let configured = unsafe {
            WinHttpSetTimeouts(
                handle,
                CONNECT_MS as i32,
                CONNECT_MS as i32,
                SEND_MS as i32,
                IDLE_MS as i32,
            ) != 0
                && WinHttpSetOption(
                    handle,
                    WINHTTP_OPTION_REDIRECT_POLICY,
                    (&raw const never).cast(),
                    4,
                ) != 0
        };
        if !configured || request.cancel.load(Ordering::Acquire) {
            return Err(Dispatch::NotSent);
        }
        let mut headers = String::new();
        for (name, value) in request.headers {
            headers.push_str(&format!("{name}: {value}\r\n"));
        }
        let headers = wide(&headers);
        let body_len = u32::try_from(request.body.len()).map_err(|_| Dispatch::NotSent)?;
        let body_ptr = if request.body.is_empty() {
            null()
        } else {
            request.body.as_ptr().cast()
        };
        // SAFETY: header and body buffers outlive this synchronous call.
        let sent = unsafe {
            WinHttpSendRequest(
                handle,
                headers.as_ptr(),
                u32::MAX,
                body_ptr,
                body_len,
                body_len,
                0,
            )
        } != 0;
        if !sent {
            // SAFETY: reads this thread's last error.
            let error = unsafe { GetLastError() };
            // Name, connect and TLS failures happen before any request byte leaves.
            return Err(
                if matches!(
                    error,
                    ERROR_WINHTTP_NAME_NOT_RESOLVED
                        | ERROR_WINHTTP_CANNOT_CONNECT
                        | ERROR_WINHTTP_SECURE_FAILURE
                ) && !request.cancel.load(Ordering::Acquire)
                {
                    Dispatch::NotSent
                } else {
                    Dispatch::Unknown
                },
            );
        }
        // SAFETY: live request handle.
        if unsafe { WinHttpReceiveResponse(handle, null_mut()) } == 0 {
            return Err(Dispatch::Unknown);
        }
        let mut status = 0u32;
        let mut size = 4u32;
        // SAFETY: numeric query into a u32 buffer of the stated size.
        if unsafe {
            WinHttpQueryHeaders(
                handle,
                WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER,
                null(),
                (&raw mut status).cast(),
                &mut size,
                null_mut(),
            )
        } == 0
        {
            return Err(Dispatch::Unknown);
        }
        let status = u16::try_from(status).map_err(|_| Dispatch::Unknown)?;
        Ok((status, Box::new(BufReader::new(exchange))))
    }
}

impl Http for WinHttp {
    fn supports(&self, url: &str) -> bool {
        parse(url).is_ok()
    }

    fn post(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.send("POST", request)
    }

    fn get(&self, request: &HttpRequest<'_>) -> Result<(u16, HttpBody), Dispatch> {
        self.send("GET", request)
    }
}
