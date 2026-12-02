//! Tray icon: connection state, connect/disconnect, show the window, quit.
//! Labels follow the system language (the UI does the same).

use serde_json::Value;
use tauri::Emitter;
use tauri::image::Image;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Manager, Wry};

const TRAY_ID: &str = "main";
/// The glyph alone, black on transparent (branding/render.mjs): 44 px, drawn at 22 pt.
const MACOS_TEMPLATE: &[u8] = include_bytes!("../icons/tray-template.png");

struct Items {
    status: MenuItem<Wry>,
    connect: MenuItem<Wry>,
    disconnect: MenuItem<Wry>,
}

fn zh() -> bool {
    sys_locale::get_locale().map(|l| l.to_lowercase().starts_with("zh")).unwrap_or(false)
}

fn label(key: &str) -> &'static str {
    let zh = zh();
    match key {
        "idle" => if zh { "未连接" } else { "Not connected" },
        "connecting" => if zh { "正在连接…" } else { "Connecting…" },
        "connected" => if zh { "已连接" } else { "Connected" },
        "reconnecting" => if zh { "正在重新连接…" } else { "Reconnecting…" },
        "disconnecting" => if zh { "正在断开…" } else { "Disconnecting…" },
        "failed" => if zh { "连接失败" } else { "Connection failed" },
        "in_use" => if zh { "其他用户正在使用" } else { "In use by another user" },
        "unavailable" => if zh { "后台服务不可用" } else { "Service unavailable" },
        "connect" => if zh { "连接" } else { "Connect" },
        "disconnect" => if zh { "断开" } else { "Disconnect" },
        "show" => if zh { "打开 FabricLink" } else { "Open FabricLink" },
        "quit" => if zh { "退出" } else { "Quit" },
        _ => "",
    }
}

pub fn create(app: &AppHandle) -> tauri::Result<()> {
    let status = MenuItem::with_id(app, "status", label("idle"), false, None::<&str>)?;
    let connect = MenuItem::with_id(app, "connect", label("connect"), true, None::<&str>)?;
    let disconnect = MenuItem::with_id(app, "disconnect", label("disconnect"), false, None::<&str>)?;
    let show = MenuItem::with_id(app, "show", label("show"), true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", label("quit"), true, None::<&str>)?;
    let sep = PredefinedMenuItem::separator(app)?;
    let sep2 = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&status, &sep, &connect, &disconnect, &sep2, &show, &quit])?;
    app.manage(Items { status, connect, disconnect });
    let tray = TrayIconBuilder::with_id(TRAY_ID);
    // macOS: a template image the system recolours for the menu bar; elsewhere the app icon.
    let tray = if cfg!(target_os = "macos") {
        tray.icon_templated(Image::from_bytes(MACOS_TEMPLATE)?)
    } else {
        tray.icon(app.default_window_icon().cloned().expect("app icon"))
    };
    tray
        .tooltip("FabricLink")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, ev| match ev.id().as_ref() {
            "show" => crate::show_main(app),
            "quit" => app.exit(0),
            "connect" => {
                let app = app.clone();
                tauri::async_runtime::spawn(async move {
                    if let Err(e) = app.state::<crate::App>().connect(None, false).await {
                        log::warn!("tray connect: {e}");
                        crate::show_main(&app);
                        if e.code == "in_use_elsewhere" {
                            // The window asks whether to connect anyway.
                            let _ = app.emit("app://connect-conflict", &e);
                        }
                    }
                });
            }
            "disconnect" => {
                let app = app.clone();
                tauri::async_runtime::spawn(async move {
                    let _ = crate::App::disconnect(&app).await;
                });
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, ev| {
            if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = ev {
                crate::show_main(tray.app_handle());
            }
        })
        .build(app)?;
    Ok(())
}

/// Reflects a service status in the menu.
pub fn update(app: &AppHandle, status: &Value) {
    let Some(items) = app.try_state::<Items>() else { return };
    let state = status.get("state").and_then(Value::as_str).unwrap_or("idle");
    let owner = status.get("owner").is_some_and(|o| !o.is_null());
    let mine = status.get("is_owner").and_then(Value::as_bool).unwrap_or(false);
    let text = if owner && !mine && state != "idle" && state != "failed" { label("in_use") } else { label(state) };
    let _ = items.status.set_text(text);
    let active = matches!(state, "connecting" | "connected" | "reconnecting");
    let _ = items.connect.set_enabled(!active && !matches!(state, "disconnecting" | "unavailable"));
    let _ = items.disconnect.set_enabled(active && mine);
    if let Some(t) = app.tray_by_id(TRAY_ID) {
        let _ = t.set_tooltip(Some(format!("FabricLink – {text}")));
    }
}
