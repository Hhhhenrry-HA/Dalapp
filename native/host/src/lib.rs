//! Per-user Windows and Linux service. The process, not the window, owns the writer.

#[cfg(any(windows, target_os = "linux"))]
pub mod commands;
#[cfg(any(windows, target_os = "linux"))]
pub mod connections;
#[cfg(any(windows, target_os = "linux"))]
pub mod http;
#[cfg(any(windows, target_os = "linux"))]
pub mod local;
#[cfg(any(windows, target_os = "linux"))]
pub mod process;
#[cfg(any(windows, target_os = "linux"))]
pub mod resources;
#[cfg(any(windows, target_os = "linux"))]
pub mod workspace;
#[cfg(windows)]
pub mod zones;

#[cfg(any(windows, target_os = "linux"))]
mod service;
#[cfg(any(windows, target_os = "linux"))]
pub use service::{
    configure, configure_resource, create, discover_models, identify, open, remove,
    remove_resource, serve, serve_local_model, shutdown,
};
