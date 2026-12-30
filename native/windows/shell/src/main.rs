#![windows_subsystem = "windows"]

mod host;
mod notices;
mod platform;
mod protocol;
mod snap;
mod update;
mod words;

use host::Host;
use std::{env, io};
use tauri::{
    AppHandle, Manager, WebviewUrl, WebviewWindowBuilder, WindowEvent,
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
};
use tauri_plugin_window_state::StateFlags;

const MAIN: &str = "main";
const LOGIN: &str = "--login";
const CLOSE: &str = "--close-window";

fn show(app: &AppHandle) {
    if let Some(w) = app.get_webview_window(MAIN) {
        let opened = w
            .show()
            .and_then(|_| w.unminimize())
            .and_then(|_| w.set_focus());
        if opened.is_err() {
            platform::alert(words::START_FAILED)
        } else {
            let _ = w.eval("window.dispatchEvent(new Event('dalapp-presented'))");
        }
    }
}
fn hide(window: &tauri::WebviewWindow) -> tauri::Result<()> {
    window.hide()?;
    window.eval("window.dispatchEvent(new Event('dalapp-hidden'))")
}
fn tray(app: &AppHandle) -> tauri::Result<()> {
    let item = |id: &'static str, label: &'static str| {
        MenuItem::with_id(app, id, label, true, None::<&str>)
    };
    let open = item("open", words::OPEN)?;
    let quit = item("quit", words::QUIT)?;
    let stop = item("stop", words::STOP)?;
    let menu = Menu::with_items(app, &[&open, &quit, &stop])?;
    TrayIconBuilder::with_id(MAIN)
        .icon(
            app.default_window_icon()
                .ok_or(io::ErrorKind::NotFound)
                .map_err(io::Error::from)?
                .clone(),
        )
        .tooltip(words::TITLE)
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open" => show(app),
            "quit" => app.exit(0),
            "stop" => {
                let app = app.clone();
                tauri::async_runtime::spawn_blocking(move || {
                    let Some(w) = app.get_webview_window(MAIN) else {
                        return;
                    };
                    if let Ok(hwnd) = w.hwnd()
                        && platform::confirm(hwnd, words::STOP_NOTE)
                    {
                        if app.state::<Host>().stop().is_ok() {
                            app.exit(0)
                        } else {
                            platform::alert(words::STOP_FAILED)
                        }
                    }
                });
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if matches!(
                event,
                TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                }
            ) {
                show(tray.app_handle())
            }
        })
        .build(app)?;
    Ok(())
}

fn run() -> Result<(), Box<dyn std::error::Error>> {
    let action = env::args_os().nth(1);
    let is = |flag: &str| action.as_ref().is_some_and(|v| v == flag);
    let background = is(LOGIN);
    if is("--ensure-webview") {
        if tauri::webview_version().is_err() {
            let bootstrap = env::current_exe()?.with_file_name("MicrosoftEdgeWebview2Setup.exe");
            let result = std::process::Command::new(bootstrap)
                .args(["/silent", "/install"])
                .status()?;
            if !result.success() || tauri::webview_version().is_err() {
                return Err(io::Error::from(io::ErrorKind::Unsupported).into());
            }
        }
        return Ok(());
    }
    if background && !platform::enabled(platform::START)? {
        return Ok(());
    }
    if is("--stop-existing") {
        return Ok(host::stop_existing()?);
    }
    let close = is(CLOSE);
    let context = tauri::generate_context!();
    platform::identity(&context.config().identifier)?;
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(
            |app, args, _| match args.get(1).map(String::as_str) {
                Some(LOGIN) => {}
                Some(CLOSE) => {
                    if let Some(host) = app.try_state::<Host>() {
                        host.retire()
                    }
                    app.exit(0)
                }
                _ => show(app),
            },
        ))
        .plugin(
            tauri_plugin_window_state::Builder::new()
                .with_state_flags(StateFlags::SIZE | StateFlags::POSITION | StateFlags::MAXIMIZED)
                .build(),
        )
        .register_asynchronous_uri_scheme_protocol(protocol::SCHEME, |ctx, request, reply| {
            let main = ctx.webview_label() == MAIN;
            let app = ctx.app_handle().clone();
            tauri::async_runtime::spawn_blocking(move || {
                reply.respond(protocol::serve(&app, main, request))
            });
        })
        .setup(move |app| {
            if close {
                app.handle().exit(0);
                return Ok(());
            }
            if update::in_progress()? {
                if !background {
                    platform::alert(words::UPDATING);
                }
                app.handle().exit(0);
                return Ok(());
            }
            let host = match Host::start() {
                Ok(host) => host,
                Err(e) if e.kind() == io::ErrorKind::Unsupported => {
                    platform::alert(words::VERSION);
                    app.handle().exit(1);
                    return Ok(());
                }
                Err(e) => return Err(e.into()),
            };
            app.manage(host);
            app.manage(update::Updates::new(app.package_info().version.clone()));
            app.manage(notices::Activation::default());
            let w = WebviewWindowBuilder::new(
                app,
                MAIN,
                WebviewUrl::CustomProtocol(protocol::PAGE.parse()?),
            )
            .title(words::TITLE)
            .inner_size(1100., 760.)
            .min_inner_size(360., 480.)
            .decorations(false)
            .visible(false)
            .zoom_hotkeys_enabled(true)
            .disable_drag_drop_handler()
            .use_https_scheme(true)
            .data_directory(host::base()?.join("WebView"))
            .on_navigation(protocol::navigation)
            .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny)
            .build()?;
            app.manage(snap::Caption::create(&w)?);
            let window = w.clone();
            w.on_window_event(move |event| {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    api.prevent_close();
                    if hide(&window).is_err() {
                        platform::alert(words::START_FAILED)
                    }
                }
            });
            tray(app.handle())?;
            notices::watch(app.handle().clone())?;
            update::watch(app.handle().clone())?;
            if !background {
                show(app.handle())
            }
            Ok(())
        })
        .run(context)?;
    Ok(())
}
fn main() {
    if run().is_err() {
        platform::alert(words::START_FAILED);
        std::process::exit(1)
    }
}
