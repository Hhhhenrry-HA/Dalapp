//! Per-user Windows and Linux service. The process, not the window, owns the writer.

fn hex_digest(bytes: &[u8]) -> String {
    use std::fmt::Write;
    let mut text = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        write!(&mut text, "{byte:02x}").expect("writing to a string");
    }
    text
}

pub fn error_code(error: dalapp_kernel::Error) -> dalapp_resident::Code {
    match error {
        #[cfg(target_os = "linux")]
        dalapp_kernel::Error::Io(e) if e.kind() == std::io::ErrorKind::Unsupported => {
            dalapp_resident::Code::Unsupported
        }
        other => other.into(),
    }
}

#[cfg(any(windows, target_os = "linux"))]
pub mod commands;
#[cfg(any(windows, target_os = "linux"))]
pub mod connections;
#[cfg(any(windows, target_os = "linux"))]
pub mod http;
#[cfg(target_os = "linux")]
pub mod linux;
#[cfg(target_os = "linux")]
pub mod management;
#[cfg(target_os = "linux")]
pub mod ssh;
#[cfg(any(windows, target_os = "linux"))]
pub mod local;
#[cfg(any(windows, target_os = "linux"))]
pub mod process;
#[cfg(any(windows, target_os = "linux"))]
pub mod resources;
#[cfg(any(windows, target_os = "linux"))]
mod vault;
pub mod webui;
#[cfg(any(windows, target_os = "linux"))]
pub mod workspace;
#[cfg(windows)]
pub mod zones;

#[cfg(any(windows, target_os = "linux"))]
mod service;
#[cfg(any(windows, target_os = "linux"))]
pub use service::{
    HostReceipt, configure, configure_resource, create, discover_models, identify, open, remove,
    remove_resource, restore_copy, serve, serve_local_model, shutdown,
};
