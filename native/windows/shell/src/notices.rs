//! System surfaces contain no conversation, model request, or file name.
//! The original notice is acknowledged only after the shell presented it.
use crate::{MAIN, host::Host, platform, words};
use dalapp_host::local::desktop::Call;
use serde_json::{Value, json};
use std::{io, sync::Mutex, thread, time::Duration};
use tauri::{AppHandle, Manager};
use tauri_winrt_notification::Toast;

#[derive(Default)]
pub struct Activation(Mutex<Option<Value>>);
impl Activation {
    pub fn take(&self) -> io::Result<Value> {
        Ok(self
            .0
            .lock()
            .map_err(|_| io::ErrorKind::Other)?
            .take()
            .unwrap_or_default())
    }
}

fn route(notice: &Value) -> Value {
    let kind = &notice["kind"];
    if let Some(assistant) = kind["Answer"]["target"]["assistant"].as_str() {
        json!({"assistant":assistant})
    } else if let Some(room) = kind["Group"]["room"].as_i64() {
        json!({"room":room})
    } else {
        json!({"run":notice["run"],"review":kind["Tool"].is_object() || kind["Approval"].is_object()})
    }
}
fn project(app: &AppHandle, host: &Host) -> io::Result<()> {
    let foreground = app
        .get_webview_window(MAIN)
        .is_some_and(|w| w.is_focused().unwrap_or(false));
    let batch = host.call(Call::Notices { foreground })?;
    let notices = batch["ok"].as_array().ok_or(io::ErrorKind::InvalidData)?;
    if notices.is_empty() {
        return Ok(());
    }
    let enabled = platform::enabled(platform::NOTIFY)?;
    let mut shown = Vec::new();
    for item in notices {
        if enabled && item["system"] == true {
            let destination = route(item);
            let app = app.clone();
            let toast = Toast::new(&app.config().identifier)
                .title(words::TITLE)
                .text1(if destination["review"] == true {
                    words::APPROVAL
                } else {
                    words::NOTICE
                })
                .on_activated(move |_| {
                    if let Ok(mut pending) = app.state::<Activation>().inner().0.lock() {
                        *pending = Some(destination.clone());
                    }
                    crate::show(&app);
                    if let Some(w) = app.get_webview_window(MAIN) {
                        let _ = w.eval("window.dispatchEvent(new Event('dalapp-activated'))");
                    }
                    Ok(())
                });
            if toast.show().is_err() {
                break;
            }
        }
        shown.push(item);
    }
    if !shown.is_empty() {
        let reply = host.call(Call::Shown {
            foreground,
            batch: json!(shown),
        })?;
        if reply.get("ok").is_none() {
            return Err(io::ErrorKind::InvalidData.into());
        }
    }
    if shown.len() != notices.len() {
        return Err(io::ErrorKind::Other.into());
    }
    Ok(())
}

pub fn watch(app: AppHandle) -> io::Result<()> {
    thread::Builder::new()
        .name("desktop-notices".into())
        .spawn(move || {
            let mut previous = "";
            let mut delay = 2u64;
            loop {
                let text = match project(&app, &app.state::<Host>()) {
                    Ok(()) => {
                        delay = 2;
                        words::TITLE
                    }
                    Err(e) if e.kind() == io::ErrorKind::Other => {
                        delay = 30;
                        words::NOTICE_FAILED
                    }
                    Err(_) => {
                        delay = (delay * 2).min(30);
                        words::OFFLINE
                    }
                };
                if previous != text
                    && let Some(tray) = app.tray_by_id(MAIN)
                    && tray.set_tooltip(Some(text)).is_ok()
                {
                    previous = text
                }
                thread::sleep(Duration::from_secs(delay));
            }
        })?;
    Ok(())
}
