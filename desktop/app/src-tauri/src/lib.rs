//! FabricLink desktop app (Tauri). The Rust side owns everything sensitive or
//! long-lived: the client API, the keychain, settings, the connection to the
//! background service and the tray. The UI calls the commands below and
//! listens to the "app://state" and "service://event" events.

mod api;
mod applog;
mod error;
mod keychain;
mod service;
mod store;
mod tray;
mod updater;

use std::sync::Arc;
use std::time::Duration;

use serde::Serialize;
use serde_json::{Value, json};
use tauri::{AppHandle, Emitter, Manager, State};
use tokio::sync::Mutex;

use error::{AppError, Result};
use service::{Notice, ServiceClient};
use store::Store;

/// Default client API address, set at build time (the product domain is not
/// in the repository).
pub const DEFAULT_SERVER: &str = match option_env!("FABRICLINK_DEFAULT_SERVER") {
    Some(s) if !s.is_empty() => s,
    _ => "https://api.example.com",
};

/// Node list refresh interval.
const REFRESH_EVERY: Duration = Duration::from_secs(30 * 60);

/// Launch argument used by the login item (autostart plugin).
const AUTOSTART_ARG: &str = "--autostart";

pub struct App {
    store: Mutex<Store>,
    http: reqwest::Client,
    service: Arc<ServiceClient>,
    /// Service availability and the reason it is unavailable.
    service_state: std::sync::Mutex<(bool, Option<AppError>)>,
    /// Last status pushed by the service.
    status: std::sync::Mutex<Value>,
    /// Enterprise code accepted in step 1 of onboarding, with its nodes.
    pending: Mutex<Option<(String, String, api::Profiles)>>,
    refresh_error: std::sync::Mutex<Option<AppError>>,
    /// Newer version found by the last update check.
    update: std::sync::Mutex<Option<updater::Available>>,
}

/// Node as shown to the UI (no config).
#[derive(Serialize, Clone)]
struct NodeView {
    id: String,
    name: String,
    offline: bool,
    updated_at: String,
}

#[derive(Serialize, Clone)]
struct AppView {
    onboarded: bool,
    enterprise: Option<String>,
    username: Option<String>,
    nodes: Vec<NodeView>,
    selected_node: Option<String>,
    auto_connect: bool,
    last_refresh: Option<u64>,
    refresh_error: Option<AppError>,
    service_up: bool,
    service_error: Option<AppError>,
    status: Value,
    version: &'static str,
    updates_enabled: bool,
    update: Option<updater::Available>,
}

impl App {
    async fn view(&self) -> AppView {
        let st = self.store.lock().await;
        let s = &st.settings;
        let (up, serr) = self.service_state.lock().unwrap().clone();
        AppView {
            onboarded: s.onboarded(),
            enterprise: s.enterprise.clone(),
            username: s.username.clone(),
            nodes: s
                .nodes
                .iter()
                .map(|n| NodeView { id: n.id.clone(), name: n.name.clone(), offline: n.offline, updated_at: n.updated_at.clone() })
                .collect(),
            selected_node: s.selected_node.clone(),
            auto_connect: s.auto_connect,
            last_refresh: s.last_refresh,
            refresh_error: self.refresh_error.lock().unwrap().clone(),
            service_up: up,
            service_error: serr,
            status: self.status.lock().unwrap().clone(),
            version: env!("CARGO_PKG_VERSION"),
            updates_enabled: updater::UPDATE_URL.is_some(),
            update: self.update.lock().unwrap().clone(),
        }
    }

    fn server_of(s: &store::Settings) -> String {
        s.server.clone().unwrap_or_else(|| DEFAULT_SERVER.into())
    }

    /// Fetches the enterprise's nodes, trying the pre-migration address when
    /// the current one cannot be reached, and saves the result.
    async fn refresh(&self) -> Result<()> {
        let (ent, server, previous) = {
            let st = self.store.lock().await;
            let s = &st.settings;
            let Some(ent) = s.enterprise.clone() else {
                return Err(AppError::new("not_onboarded", "no enterprise"));
            };
            (ent, Self::server_of(s), s.previous_server.clone())
        };
        let res = api::fetch_with_fallback(&self.http, &server, previous.as_deref(), &ent).await;
        let mut st = self.store.lock().await;
        match res {
            Ok(p) => {
                st.settings.apply_profiles(&p);
                if let Some(m) = &p.migration {
                    if st.settings.apply_migration(&m.base_url) {
                        log::info!("server address migrated to {}", m.base_url);
                    }
                }
                st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
                *self.refresh_error.lock().unwrap() = None;
                Ok(())
            }
            Err(e) => {
                *self.refresh_error.lock().unwrap() = Some(e.clone());
                Err(e)
            }
        }
    }

    /// Connects a node. Unless `force`, first asks (through the service)
    /// whether another device of the account is on the node: nodes allow one
    /// client per account, so connecting would disconnect it.
    async fn connect(&self, node_id: Option<String>, force: bool) -> Result<Value> {
        let (node, ent, user, telemetry) = {
            let mut st = self.store.lock().await;
            let s = &mut st.settings;
            let (Some(ent), Some(user)) = (s.enterprise.clone(), s.username.clone()) else {
                return Err(AppError::new("not_onboarded", "sign in first"));
            };
            let id = node_id.or_else(|| s.selected_node.clone()).ok_or_else(|| AppError::new("no_node", "no node selected"))?;
            let node = s.nodes.iter().find(|n| n.id == id).cloned().ok_or_else(|| AppError::new("no_node", "unknown node"))?;
            if node.offline {
                return Err(AppError::new("node_offline", "this node has been removed by the administrator"));
            }
            // Usage reports go to the address the app itself uses.
            let telemetry = s.telemetry.then(|| json!({"server": Self::server_of(s), "enterprise": ent, "username": user}));
            if s.selected_node.as_deref() != Some(&id) {
                s.selected_node = Some(id);
                let _ = st.save();
            }
            (node, ent, user, telemetry)
        };
        if let (false, Some(t)) = (force, telemetry.as_ref()) {
            let res = self.service.call("usage.conflicts", json!({"telemetry": t, "node": node.id})).await;
            if let Some(first) = res.ok().and_then(|v| v.get("devices").and_then(Value::as_array).and_then(|a| a.first().cloned())) {
                let mut e = AppError::new("in_use_elsewhere", "the account is connected to this node on another device");
                e.details = Some(json!({"device": first.get("name"), "platform": first.get("platform"), "node": node.id}));
                return Err(e);
            }
        }
        let password = keychain::load(&ent, &user)?;
        let mut req = json!({"profile": node.config, "username": user, "password": password,
                             "node": {"id": node.id, "name": node.name}});
        if let Some(t) = telemetry {
            req["telemetry"] = t;
        }
        self.service.call("connect", req).await
    }
}

impl App {
    pub async fn disconnect(handle: &AppHandle) -> Result<Value> {
        handle.state::<App>().service.call("disconnect", Value::Null).await
    }
}

async fn emit_state(app: &AppHandle) {
    let a = app.state::<App>();
    let v = a.view().await;
    if v.service_up {
        tray::update(app, &v.status);
    } else {
        tray::update(app, &json!({"state": "unavailable"}));
    }
    let _ = app.emit("app://state", v);
}

// ---- commands -------------------------------------------------------------

/// Records a failed command (code and technical detail) in the app log; the
/// UI shows the localised message and can reveal the detail.
fn logged<T>(command: &str, r: Result<T>) -> Result<T> {
    if let Err(e) = &r {
        applog::error(command, e);
    }
    r
}

#[tauri::command]
async fn get_state(app: State<'_, App>) -> Result<AppView> {
    Ok(app.view().await)
}

/// Onboarding step 1: check the enterprise code against the server.
#[tauri::command]
async fn onboard_enterprise(app: State<'_, App>, code: String) -> Result<usize> {
    logged("onboard_enterprise", async move {
        let code = code.trim().to_string();
        if code.is_empty() {
            return Err(AppError::new("invalid_enterprise", "enter an enterprise code"));
        }
        let server = App::server_of(&app.store.lock().await.settings);
        let p = api::fetch_profiles(&app.http, &server, &code).await?;
        let n = p.nodes.len();
        *app.pending.lock().await = Some((code, server, p));
        Ok(n)
    }
    .await)
}

/// Onboarding step 2: store the VPN credentials and finish.
#[tauri::command]
async fn onboard_credentials(handle: AppHandle, app: State<'_, App>, username: String, password: String) -> Result<()> {
    logged("onboard_credentials", async move {
        let username = username.trim().to_string();
        if username.is_empty() || password.is_empty() {
            return Err(AppError::new("invalid_credentials", "enter the username and password"));
        }
        let Some((code, server, profiles)) = app.pending.lock().await.take() else {
            return Err(AppError::new("not_onboarded", "enter the enterprise code first"));
        };
        keychain::save(&code, &username, &password)?;
        {
            let mut st = app.store.lock().await;
            let auto = st.settings.auto_connect;
            st.settings = store::Settings {
                server: Some(server),
                enterprise: Some(code),
                username: Some(username),
                auto_connect: auto,
                ..Default::default()
            };
            st.settings.apply_profiles(&profiles);
            if let Some(m) = &profiles.migration {
                st.settings.apply_migration(&m.base_url);
            }
            st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
        }
        emit_state(&handle).await;
        Ok(())
    }
    .await)
}

/// Changes the saved password (e.g. after "wrong password").
#[tauri::command]
async fn update_password(app: State<'_, App>, password: String) -> Result<()> {
    logged("update_password", async move {
        let st = app.store.lock().await;
        let (Some(ent), Some(user)) = (st.settings.enterprise.as_deref(), st.settings.username.as_deref()) else {
            return Err(AppError::new("not_onboarded", "sign in first"));
        };
        keychain::save(ent, user, &password)
    }
    .await)
}

/// Switches the VPN account (username and password) and keeps the
/// enterprise and its nodes. A tunnel of ours is reconnected with the new
/// account.
#[tauri::command]
async fn switch_account(handle: AppHandle, app: State<'_, App>, username: String, password: String) -> Result<()> {
    logged("switch_account", async move {
        let username = username.trim().to_string();
        if username.is_empty() || password.is_empty() {
            return Err(AppError::new("invalid_credentials", "enter the username and password"));
        }
        let (ent, old) = {
            let st = app.store.lock().await;
            let (Some(ent), Some(old)) = (st.settings.enterprise.clone(), st.settings.username.clone()) else {
                return Err(AppError::new("not_onboarded", "sign in first"));
            };
            (ent, old)
        };
        let status = app.status.lock().unwrap().clone();
        let state = status.get("state").and_then(Value::as_str).unwrap_or("idle").to_string();
        let ours = status.get("is_owner").and_then(Value::as_bool).unwrap_or(false);
        let reconnect = ours && matches!(state.as_str(), "connecting" | "connected" | "reconnecting");
        if reconnect {
            // The running session still uses the old account.
            app.service.call("disconnect", Value::Null).await?;
            for _ in 0..100 {
                let st = app.status.lock().unwrap().get("state").and_then(Value::as_str).unwrap_or("idle").to_string();
                if st == "idle" || st == "failed" {
                    break;
                }
                tokio::time::sleep(Duration::from_millis(200)).await;
            }
        }
        keychain::save(&ent, &username, &password)?;
        if old != username {
            let _ = keychain::delete(&ent, &old);
        }
        {
            let mut st = app.store.lock().await;
            st.settings.username = Some(username.clone());
            st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
        }
        log::info!("VPN account switched to {username}");
        emit_state(&handle).await;
        if reconnect {
            app.connect(None, true).await?;
        }
        Ok(())
    }
    .await)
}

#[tauri::command]
async fn refresh_nodes(handle: AppHandle, app: State<'_, App>) -> Result<()> {
    logged("refresh_nodes", async move {
        let r = app.refresh().await;
        emit_state(&handle).await;
        r
    }
    .await)
}

#[tauri::command]
async fn select_node(handle: AppHandle, app: State<'_, App>, id: String) -> Result<()> {
    logged("select_node", async move {
        {
            let mut st = app.store.lock().await;
            if !st.settings.nodes.iter().any(|n| n.id == id) {
                return Err(AppError::new("no_node", "unknown node"));
            }
            st.settings.selected_node = Some(id);
            st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
        }
        emit_state(&handle).await;
        Ok(())
    }
    .await)
}

#[tauri::command]
async fn vpn_connect(app: State<'_, App>, node_id: Option<String>, force: Option<bool>) -> Result<Value> {
    logged("vpn_connect", async move {
        app.connect(node_id, force.unwrap_or(false)).await
    }
    .await)
}

#[tauri::command]
async fn vpn_disconnect(handle: AppHandle) -> Result<Value> {
    logged("vpn_disconnect", async move {
        App::disconnect(&handle).await
    }
    .await)
}

/// Read-only service calls and diagnostics; connecting goes through vpn_connect.
#[tauri::command]
async fn service_call(app: State<'_, App>, method: String, params: Option<Value>) -> Result<Value> {
    logged("service_call", async move {
        let allowed = matches!(method.as_str(), "hello" | "status" | "logs") || method.starts_with("diag.");
        if !allowed {
            return Err(AppError::new("forbidden", format!("{method} is not available here")));
        }
        app.service.call(&method, params.unwrap_or(Value::Null)).await
    }
    .await)
}

#[tauri::command]
async fn set_auto_connect(handle: AppHandle, app: State<'_, App>, enabled: bool) -> Result<()> {
    logged("set_auto_connect", async move {
        use tauri_plugin_autostart::ManagerExt;
        let al = handle.autolaunch();
        let r = if enabled { al.enable() } else { al.disable() };
        r.map_err(|e| AppError::new("autostart", e.to_string()))?;
        {
            let mut st = app.store.lock().await;
            st.settings.auto_connect = enabled;
            st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
        }
        emit_state(&handle).await;
        Ok(())
    }
    .await)
}

/// Switch account / sign out: disconnect our tunnel, forget the password and
/// the enterprise.
#[tauri::command]
async fn logout(handle: AppHandle, app: State<'_, App>) -> Result<()> {
    logged("logout", async move {
        let is_owner = app.status.lock().unwrap().get("is_owner").and_then(Value::as_bool).unwrap_or(false);
        if is_owner {
            let _ = app.service.call("disconnect", Value::Null).await;
        }
        {
            let mut st = app.store.lock().await;
            if let (Some(ent), Some(user)) = (st.settings.enterprise.clone(), st.settings.username.clone()) {
                keychain::delete(&ent, &user)?;
            }
            let server = st.settings.server.take();
            if st.settings.auto_connect {
                use tauri_plugin_autostart::ManagerExt;
                let _ = handle.autolaunch().disable();
            }
            // Keep a migrated server address: it applies to every enterprise.
            st.settings = store::Settings { server, ..Default::default() };
            st.save().map_err(|e| AppError::new("storage", e.to_string()))?;
        }
        *app.pending.lock().await = None;
        *app.refresh_error.lock().unwrap() = None;
        emit_state(&handle).await;
        Ok(())
    }
    .await)
}

/// Checks the update manifest now.
#[tauri::command]
async fn check_update(handle: AppHandle, app: State<'_, App>) -> Result<Option<updater::Available>> {
    logged("check_update", async move {
        let Some(url) = updater::UPDATE_URL else {
            return Err(AppError::new("update_disabled", "this build has no update address"));
        };
        let found = updater::check(&app.http, url, env!("CARGO_PKG_VERSION")).await?;
        *app.update.lock().unwrap() = found.clone();
        emit_state(&handle).await;
        Ok(found)
    }
    .await)
}

/// Downloads and verifies the available update, starts its installer and
/// quits (the installer replaces the app and the service).
#[tauri::command]
async fn install_update(handle: AppHandle, app: State<'_, App>) -> Result<()> {
    logged("install_update", async move {
        let Some(a) = app.update.lock().unwrap().clone() else {
            return Err(AppError::new("update_none", "no update is available"));
        };
        let dir = handle.path().app_cache_dir().map_err(|e| AppError::new("storage", e.to_string()))?.join("updates");
        let h = handle.clone();
        let path = updater::download(&app.http, &a, &dir, move |received, total| {
            let _ = h.emit("app://update-progress", json!({"received": received, "total": total}));
        })
        .await?;
        updater::launch(&path)?;
        let h = handle.clone();
        tauri::async_runtime::spawn(async move {
            tokio::time::sleep(Duration::from_millis(1500)).await;
            h.exit(0);
        });
        Ok(())
    }
    .await)
}

// ---- setup ----------------------------------------------------------------

fn on_service_notice(handle: &AppHandle, n: Notice) {
    let Some(a) = handle.try_state::<App>() else { return };
    match n {
        Notice::Available(up, err) => {
            let changed = {
                let mut s = a.service_state.lock().unwrap();
                let changed = s.0 != up || s.1.as_ref().map(|e| &e.code) != err.as_ref().map(|e| &e.code);
                *s = (up, err.clone());
                changed
            };
            if changed {
                match &err {
                    Some(e) if !up => log::warn!("background service unavailable: {} — {}", e.code, e.message),
                    _ if up => log::info!("background service connected"),
                    _ => {}
                }
            }
            if !up {
                // The last status is no longer confirmed.
                tray::update(handle, &json!({"state": "unavailable"}));
            }
            if changed {
                let h = handle.clone();
                tauri::async_runtime::spawn(async move { emit_state(&h).await });
            }
        }
        Notice::Event(ev, data) => {
            if ev == "status" {
                let failed = |v: &Value| (v.get("state").and_then(Value::as_str) == Some("failed")).then(|| v.get("error").cloned());
                let prev = a.status.lock().unwrap().clone();
                if let Some(err) = failed(&data) {
                    if failed(&prev).is_none() {
                        log::warn!("connection failed: {}", err.unwrap_or(Value::Null));
                    }
                }
                *a.status.lock().unwrap() = data.clone();
                tray::update(handle, &data);
            }
            let _ = handle.emit("service://event", json!({"event": ev, "data": data}));
        }
    }
}

/// Connects the selected node once the service is available (login item).
async fn auto_connect(handle: AppHandle) {
    let a = handle.state::<App>();
    if !a.store.lock().await.settings.auto_connect {
        return;
    }
    for _ in 0..60 {
        if a.service_state.lock().unwrap().0 {
            let status = a.status.lock().unwrap().get("state").and_then(Value::as_str).unwrap_or("idle").to_string();
            if status == "idle" || status == "failed" {
                if let Err(e) = a.connect(None, false).await {
                    log::warn!("auto-connect: {e}");
                }
            }
            return;
        }
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}

pub fn show_main(app: &AppHandle) {
    if let Some(w) = app.get_webview_window("main") {
        let _ = w.unminimize();
        let _ = w.show();
        let _ = w.set_focus();
    }
}

/// Appends panics to the app log before the process aborts.
fn install_panic_log() {
    let prev = std::panic::take_hook();
    std::panic::set_hook(Box::new(move |info| {
        applog::write("PANIC", &info.to_string());
        prev(info);
    }));
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    applog::init();
    install_panic_log();
    log::info!("FabricLink {} starting", env!("CARGO_PKG_VERSION"));
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| show_main(app)))
        .plugin(tauri_plugin_autostart::init(
            tauri_plugin_autostart::MacosLauncher::LaunchAgent,
            Some(vec![AUTOSTART_ARG]),
        ))
        .plugin(tauri_plugin_clipboard_manager::init())
        .setup(|app| {
            let handle = app.handle().clone();
            let dir = app.path().app_data_dir()?;
            let mut store = Store::open(&dir);
            if let Ok(s) = std::env::var("FABRICLINK_SERVER") {
                // Development/testing override of the server address.
                store.settings.server = Some(s);
            }
            let svc = ServiceClient::new();
            app.manage(App {
                store: Mutex::new(store),
                http: api::client(None),
                service: svc.clone(),
                service_state: std::sync::Mutex::new((false, None)),
                status: std::sync::Mutex::new(json!({"state": "idle"})),
                pending: Mutex::new(None),
                refresh_error: std::sync::Mutex::new(None),
                update: std::sync::Mutex::new(None),
            });
            tray::create(&handle)?;
            // Only now: notices use the managed App state and the tray.
            let h = handle.clone();
            svc.start(move |n| on_service_notice(&h, n));

            // Periodic refresh (also right away).
            let h = handle.clone();
            tauri::async_runtime::spawn(async move {
                loop {
                    let a = h.state::<App>();
                    if a.store.lock().await.settings.onboarded() {
                        if let Err(e) = a.refresh().await {
                            log::warn!("refresh: {e}");
                        }
                        emit_state(&h).await;
                    }
                    tokio::time::sleep(REFRESH_EVERY).await;
                }
            });

            // Update checks: shortly after start, then every six hours.
            if let Some(url) = updater::UPDATE_URL {
                let h = handle.clone();
                tauri::async_runtime::spawn(async move {
                    tokio::time::sleep(Duration::from_secs(30)).await;
                    loop {
                        let a = h.state::<App>();
                        match updater::check(&a.http, url, env!("CARGO_PKG_VERSION")).await {
                            Ok(found) => {
                                *a.update.lock().unwrap() = found;
                                emit_state(&h).await;
                            }
                            Err(e) => log::warn!("update check: {e}"),
                        }
                        tokio::time::sleep(Duration::from_secs(6 * 3600)).await;
                    }
                });
            }

            let autostarted = std::env::args().any(|a| a == AUTOSTART_ARG);
            if autostarted {
                tauri::async_runtime::spawn(auto_connect(handle.clone()));
            } else {
                show_main(&handle);
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing the window keeps FabricLink in the tray.
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_state,
            onboard_enterprise,
            onboard_credentials,
            update_password,
            switch_account,
            refresh_nodes,
            select_node,
            vpn_connect,
            vpn_disconnect,
            service_call,
            set_auto_connect,
            logout,
            check_update,
            install_update,
        ])
        .run(tauri::generate_context!())
        .expect("error while running FabricLink");
}
