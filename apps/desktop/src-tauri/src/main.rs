#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use front_console_core::{Note, PROTOCOL_VERSION, SyncRequest};
use front_console_sync::Store;
use serde::{Deserialize, Serialize};
use std::{fs, path::PathBuf, sync::{Arc, Mutex}};
use tauri::{Manager, State, menu::{Menu, MenuItem}, tray::TrayIconBuilder};
use uuid::Uuid;
mod portal;
mod display;
mod installer;
mod update;

fn default_name() -> String {
    if cfg!(target_os = "macos") { "Mac".into() } else { "Windows".into() }
}

fn default_media() -> bool { true }

#[derive(Clone, Serialize, Deserialize)]
struct ConnectionConfig {
    address: String,
    fingerprint: String,
    device_id: String,
    #[serde(default = "default_name")]
    name: String,
    #[serde(default = "default_media")]
    media_enabled: bool,
    // Opt-in is specific to this PC and pairing, including after an upgrade.
    #[serde(default)]
    clipboard_sync: bool,
    #[serde(default)]
    display_enabled: bool,
    // Local preference, never included in a sync request.
    #[serde(default)]
    right_display: Option<String>,
    #[serde(skip)]
    generation: u64,
}

impl Default for ConnectionConfig {
    fn default() -> Self {
        Self {
            address: String::new(), fingerprint: String::new(), device_id: String::new(),
            name: default_name(), media_enabled: default_media(), clipboard_sync: false,
            display_enabled: false, right_display: None, generation: 0,
        }
    }
}

impl ConnectionConfig {
    fn token(&self) -> Result<String, String> {
        keyring::Entry::new("front-console", &self.device_id).map_err(|e| e.to_string())?
            .get_password().map_err(|_| "저장된 연결 정보가 없습니다. 프론트2에서 새 코드를 발급해 다시 페어링하세요.".into())
    }
}

struct AppState {
    store: Mutex<Store>,
    config: Arc<Mutex<ConnectionConfig>>,
    config_path: PathBuf,
    clipboard_dir: PathBuf,
    portal: Mutex<portal::Session>,
    operation: tokio::sync::Mutex<()>,
    wake: tokio::sync::Notify,
    clipboard_wake: tokio::sync::Notify,
}

impl AppState {
    fn connection(&self) -> Result<ConnectionConfig, String> {
        Ok(self.config.lock().map_err(|e| e.to_string())?.clone())
    }

    fn begin_operation(&self) -> Result<tokio::sync::MutexGuard<'_, ()>, String> {
        self.operation.try_lock().map_err(|_| "진행 중인 작업을 마친 뒤 다시 시도해 주세요.".into())
    }

    fn update(&self, mut next: ConnectionConfig) -> Result<(), String> {
        let mut current = self.config.lock().map_err(|e| e.to_string())?;
        let mut portal = self.portal.lock().map_err(|e| e.to_string())?;
        next.generation = current.generation.wrapping_add(1);
        fs::write(&self.config_path, serde_json::to_vec_pretty(&next).map_err(|e| e.to_string())?)
            .map_err(|e| e.to_string())?;
        *current = next;
        *portal = portal::Session::default();
        self.wake.notify_one();
        Ok(())
    }
}

#[derive(Serialize)]
struct Status { connected: bool, pending: usize, cursor: u64, address: String }

#[tauri::command]
fn list_notes(state: State<'_, AppState>) -> Result<Vec<Note>, String> {
    state.store.lock().map_err(|e| e.to_string())?.notes().map_err(|e| e.to_string())
}

#[tauri::command]
fn save_note(state: State<'_, AppState>, id: Option<String>, body: String, pinned: bool, checklist: bool) -> Result<String, String> {
    if body.trim().is_empty() { return Err("내용을 입력하세요".into()); }
    state.store.lock().map_err(|e| e.to_string())?.save(id.as_deref(), body.trim(), pinned, checklist).map_err(|e| e.to_string())
}

#[tauri::command]
fn delete_note(state: State<'_, AppState>, id: String) -> Result<(), String> {
    state.store.lock().map_err(|e| e.to_string())?.delete(&id).map_err(|e| e.to_string())
}

#[tauri::command]
fn status(state: State<'_, AppState>) -> Result<Status, String> {
    let config = state.connection()?;
    let store = state.store.lock().map_err(|e| e.to_string())?;
    let connected = !config.address.is_empty();
    Ok(Status { connected, pending: store.pending().map_err(|e| e.to_string())?.len(),
        cursor: store.cursor().map_err(|e| e.to_string())?, address: config.address })
}

#[tauri::command]
async fn pair_device(state: State<'_, AppState>, address: String, fingerprint: String, code: String) -> Result<(), String> {
    let _guard = state.begin_operation()?;
    let config = state.connection()?;
    let id = if config.device_id.is_empty() { Uuid::new_v4().to_string() } else { config.device_id.clone() };
    let token = front_console_sync::pair(address.trim(), fingerprint.trim(), &id, code.trim())
        .await.map_err(|e| e.to_string())?;
    keyring::Entry::new("front-console", &id).map_err(|e| e.to_string())?
        .set_password(&token).map_err(|e| e.to_string())?;
    let verified = keyring::Entry::new("front-console", &id).map_err(|e| e.to_string())?
        .get_password().map_err(|e| e.to_string())?;
    if verified != token { return Err("저장된 페어링 자격 증명을 다시 읽을 수 없습니다".into()); }
    state.update(ConnectionConfig {
        address: address.trim().into(), fingerprint: fingerprint.trim().into(), device_id: id,
        clipboard_sync: false, display_enabled: false, ..config
    })
}

#[tauri::command]
async fn unlink_device(state: State<'_, AppState>) -> Result<(), String> {
    let _guard = portal::stop_transfers(&state).await?;
    let mut config = state.connection()?;
    if !config.device_id.is_empty() {
        let _ = keyring::Entry::new("front-console", &config.device_id)
            .map_err(|e| e.to_string())?.delete_credential();
    }
    config.address.clear(); config.fingerprint.clear();
    config.clipboard_sync = false;
    config.display_enabled = false;
    state.update(config)
}

#[tauri::command]
async fn sync_now(state: State<'_, AppState>) -> Result<Status, String> {
    let config = state.connection()?;
    if config.address.is_empty() { return Err("프론트2와 페어링하세요".into()); }
    let token = config.token()?;
    let (pending, cursor) = {
        let store = state.store.lock().map_err(|e| e.to_string())?;
        (store.pending().map_err(|e| e.to_string())?, store.cursor().map_err(|e| e.to_string())?)
    };
    let request = SyncRequest { version: PROTOCOL_VERSION, device_id: config.device_id.clone(), token,
        since: cursor, changes: pending };
    let response = front_console_sync::exchange(&config.address, &config.fingerprint, &request)
        .await.map_err(|e| e.to_string())?;
    if config.generation != state.connection()?.generation {
        return Err("연결 설정이 바뀌었어요. 다시 동기화해 주세요.".into());
    }
    state.store.lock().map_err(|e| e.to_string())?.apply(&response).map_err(|e| e.to_string())?;
    status(state)
}

fn show_main(app: &tauri::AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.show();
        let _ = window.unminimize();
        let _ = window.set_focus();
    }
}

fn main() {
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _, _| show_main(app)))
        .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, None))
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                let enabled = window.try_state::<AppState>()
                    .and_then(|state| state.connection().ok())
                    .is_some_and(|config| config.clipboard_sync ||
                        (cfg!(target_os = "macos") && config.display_enabled));
                if enabled && window.hide().is_ok() {
                    api.prevent_close();
                }
            }
        })
        .setup(|app| {
            let dir = app.path().app_data_dir()?;
            fs::create_dir_all(&dir)?;
            let config_path = dir.join("connection.json");
            let config = fs::read(&config_path).ok().and_then(|bytes| serde_json::from_slice(&bytes).ok()).unwrap_or_default();
            let store = Store::open(dir.join("notes.sqlite"))?;
            app.manage(update::Updater::default());
            app.manage(AppState {
                store: Mutex::new(store), config: Arc::new(Mutex::new(config)), config_path,
                clipboard_dir: dir.join("Clipboard"), portal: Mutex::default(),
                operation: tokio::sync::Mutex::new(()), wake: tokio::sync::Notify::new(),
                clipboard_wake: tokio::sync::Notify::new(),
            });
            tauri::async_runtime::spawn(portal::run(app.handle().clone()));
            tauri::async_runtime::spawn(portal::run_clipboard(app.handle().clone()));
            let open = MenuItem::with_id(app, "open", "Front PORTAL 열기", true, None::<&str>)?;
            let quit = MenuItem::with_id(app, "quit", "종료", true, None::<&str>)?;
            let menu = Menu::with_items(app, &[&open, &quit])?;
            TrayIconBuilder::new().tooltip("Front PORTAL").icon(app.default_window_icon().ok_or("missing icon")?.clone())
                .menu(&menu).on_menu_event(|app, event| match event.id().as_ref() {
                    "open" => show_main(app),
                    "quit" => app.exit(0),
                    _ => {}
                }).build(app)?;
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            list_notes, save_note, delete_note, status, pair_device, unlink_device, sync_now,
            portal::portal_status, portal::set_controls, portal::retry_control, portal::set_clipboard_sync,
            portal::send_clipboard, portal::receive_clipboard, portal::clear_clipboard_share,
            display::switch_display, display::set_display_target, display::set_display_enabled,
            update::update_status, update::set_update_token, update::clear_update_token,
            update::check_update, update::install_update,
        ])
        .run(tauri::generate_context!())
        .expect("Front PORTAL failed to start");
}

#[cfg(test)]
mod tests {
    #[test]
    fn old_connections_keep_device_and_pin() {
        let config: super::ConnectionConfig = serde_json::from_str(
            r#"{"address":"192.168.1.2","fingerprint":"existing","device_id":"paired"}"#
        ).unwrap();
        assert_eq!(config.device_id, "paired");
        assert_eq!(config.fingerprint, "existing");
        assert!(config.media_enabled);
        assert!(!config.clipboard_sync);
        assert!(!config.display_enabled);
        assert!(config.right_display.is_none());
        assert!(!config.name.is_empty());
    }

    #[test]
    #[cfg(any(target_os = "windows", target_os = "macos"))]
    fn credential_backend_persists_between_entries() {
        assert!(matches!(
            keyring::default::default_credential_builder().persistence(),
            keyring::credential::CredentialPersistence::UntilDelete
        ));
    }
}
