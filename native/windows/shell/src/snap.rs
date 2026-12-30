//! Snap Layouts: an invisible native child HWND over the page's maximize button that answers
//! WM_NCHITTEST with HTMAXBUTTON (tauri#4531 workaround). It owns the mouse in that rectangle,
//! so hover and click are reported back through the handler.

use std::sync::OnceLock;
use std::sync::atomic::{AtomicBool, Ordering};
use tauri::WebviewWindow;
use windows_sys::Win32::Foundation::{HWND, LPARAM, LRESULT, RECT, WPARAM};
use windows_sys::Win32::Graphics::Gdi::{GetStockObject, HBRUSH, NULL_BRUSH};
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    TME_LEAVE, TME_NONCLIENT, TRACKMOUSEEVENT, TrackMouseEvent,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, GetClientRect, HTMAXBUTTON, HWND_TOP, IDC_ARROW, LoadCursorW,
    RegisterClassExW, SWP_NOACTIVATE, SWP_SHOWWINDOW, SetWindowPos, WM_NCHITTEST,
    WM_NCLBUTTONDBLCLK, WM_NCLBUTTONDOWN, WM_NCLBUTTONUP, WM_NCMOUSELEAVE, WM_NCMOUSEMOVE,
    WNDCLASSEXW, WS_CHILD, WS_CLIPSIBLINGS, WS_VISIBLE,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    IsZoomed, PostMessageW, SC_MAXIMIZE, SC_RESTORE, WM_SYSCOMMAND,
};

pub struct Caption {
    parent: isize,
    overlay: isize,
}
impl Caption {
    pub fn create(window: &WebviewWindow) -> tauri::Result<Self> {
        let parent = window.hwnd()?.0;
        let view = window.clone();
        let address = parent as isize;
        let overlay = create(
            parent,
            Box::new(move |event| match event {
                SnapEvent::Click => {
                    // SAFETY: only the still-live child of this window can invoke us.
                    let hwnd = address as HWND;
                    unsafe {
                        let cmd = if IsZoomed(hwnd) != 0 {
                            SC_RESTORE
                        } else {
                            SC_MAXIMIZE
                        };
                        PostMessageW(hwnd, WM_SYSCOMMAND, cmd as usize, 0);
                    }
                }
                SnapEvent::Hover(on) => {
                    // Fixed presentation-only event; never evaluate a page payload.
                    let _ = view.eval(if on {
                        "document.body.classList.add('snap-hover')"
                    } else {
                        "document.body.classList.remove('snap-hover')"
                    });
                }
            }),
        );
        if overlay.is_null() {
            return Err(std::io::Error::last_os_error().into());
        }
        Ok(Self {
            parent: address,
            overlay: overlay as isize,
        })
    }
    pub fn place(&self, right: i32, width: i32, height: i32) -> std::io::Result<()> {
        if !(1..=512).contains(&width)
            || !(1..=320).contains(&height)
            || !(1..=512).contains(&right)
        {
            return Err(std::io::ErrorKind::InvalidInput.into());
        }
        let parent = self.parent;
        let child = self.overlay;
        // SAFETY: the child dies with the main window. All measurements
        // are physical pixels, derived from the actual CSS button rectangle.
        unsafe {
            let mut rc: RECT = std::mem::zeroed();
            if GetClientRect(parent as HWND, &mut rc) == 0
                || SetWindowPos(
                    child as HWND,
                    HWND_TOP,
                    rc.right - right - width,
                    0,
                    width,
                    height,
                    SWP_NOACTIVATE | SWP_SHOWWINDOW,
                ) == 0
            {
                return Err(std::io::Error::last_os_error());
            }
        }
        Ok(())
    }
}

enum SnapEvent {
    Hover(bool),
    Click,
}

type Handler = Box<dyn Fn(SnapEvent) + Send + Sync>;
static HANDLER: OnceLock<Handler> = OnceLock::new();
static HOVER: AtomicBool = AtomicBool::new(false);
static PRESSED: AtomicBool = AtomicBool::new(false);

fn wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(Some(0)).collect()
}

fn create(parent: HWND, handler: Handler) -> HWND {
    let _ = HANDLER.set(handler);
    unsafe {
        let hinst = GetModuleHandleW(std::ptr::null());
        let class = wide("DalappSnapOverlay");
        let wc = WNDCLASSEXW {
            cbSize: std::mem::size_of::<WNDCLASSEXW>() as u32,
            style: 0,
            lpfnWndProc: Some(wndproc),
            cbClsExtra: 0,
            cbWndExtra: 0,
            hInstance: hinst,
            hIcon: std::ptr::null_mut(),
            hCursor: LoadCursorW(std::ptr::null_mut(), IDC_ARROW),
            hbrBackground: GetStockObject(NULL_BRUSH) as HBRUSH,
            lpszMenuName: std::ptr::null(),
            lpszClassName: class.as_ptr(),
            hIconSm: std::ptr::null_mut(),
        };
        RegisterClassExW(&wc);
        CreateWindowExW(
            0,
            class.as_ptr(),
            std::ptr::null(),
            WS_CHILD | WS_VISIBLE | WS_CLIPSIBLINGS,
            0,
            0,
            0,
            0,
            parent,
            std::ptr::null_mut(),
            hinst,
            std::ptr::null(),
        )
    }
}

fn emit(ev: SnapEvent) {
    if let Some(h) = HANDLER.get() {
        h(ev);
    }
}

unsafe extern "system" fn wndproc(hwnd: HWND, msg: u32, wp: WPARAM, lp: LPARAM) -> LRESULT {
    match msg {
        WM_NCHITTEST => HTMAXBUTTON as LRESULT,
        WM_NCMOUSEMOVE => {
            if !HOVER.swap(true, Ordering::SeqCst) {
                let mut t = TRACKMOUSEEVENT {
                    cbSize: std::mem::size_of::<TRACKMOUSEEVENT>() as u32,
                    dwFlags: TME_LEAVE | TME_NONCLIENT,
                    hwndTrack: hwnd,
                    dwHoverTime: 0,
                };
                unsafe {
                    TrackMouseEvent(&mut t);
                }
                emit(SnapEvent::Hover(true));
            }
            unsafe { DefWindowProcW(hwnd, msg, wp, lp) }
        }
        WM_NCMOUSELEAVE => {
            HOVER.store(false, Ordering::SeqCst);
            PRESSED.store(false, Ordering::SeqCst);
            emit(SnapEvent::Hover(false));
            0
        }
        // Swallow: DefWindowProc would run caption-button tracking on this child.
        WM_NCLBUTTONDOWN | WM_NCLBUTTONDBLCLK => {
            PRESSED.store(true, Ordering::SeqCst);
            0
        }
        WM_NCLBUTTONUP => {
            if PRESSED.swap(false, Ordering::SeqCst) {
                emit(SnapEvent::Click);
            }
            0
        }
        _ => unsafe { DefWindowProcW(hwnd, msg, wp, lp) },
    }
}
