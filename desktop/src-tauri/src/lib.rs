mod clipboard;
mod discovery;
mod files;
mod mirror;
mod protocol;
mod server;
mod tls;

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

use chrono::Utc;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State, WindowEvent};
use tokio::sync::{Mutex, Notify};
use uuid::Uuid;

use crate::clipboard::{
    hash_text_async, spawn_clipboard_watcher, write_local_clipboard_text, EchoGuard,
};
use crate::discovery::spawn_udp_beacon;
use crate::mirror::{
    connect_wireless_adb, enable_usb_wireless_adb, get_mirror_state, list_adb_devices,
    mdns::AdbMdnsWatcher, open_mirror_window, pair_wireless_adb, session::MirrorManager,
    start_adb_wireless_discovery, start_mirror, stop_adb_wireless_discovery, stop_mirror,
    MirrorContext,
};
use crate::files::{
    build_image_preview_data_url, clear_registry_and_cleanup, ensure_downloads_dir, guess_mime,
    move_file, remove_temp_paths, resolve_unique_path, sweep_temp_dirs, FileRegistry, OfferedFile,
};
use crate::protocol::{
    ChatMessageDto, ClipboardTextPayload, ConnectedPeerEvent, FileOfferPayload, FileProgressEvent,
    LocalServerInfo, WsEnvelope, DEFAULT_HTTPS_PORT, DEFAULT_UDP_PORT,
};
use crate::server::{start_https_server, ServerState};
use crate::tls::generate_ephemeral_tls;

struct AppContext {
    server_info: LocalServerInfo,
    server_state: Arc<ServerState>,
}

#[tauri::command]
fn get_server_info(ctx: State<'_, AppContext>) -> LocalServerInfo {
    ctx.server_info.clone()
}

#[tauri::command]
async fn get_active_session(ctx: State<'_, AppContext>) -> Result<Option<ConnectedPeerEvent>, String> {
    let guard = ctx.server_state.active_session.lock().await;
    Ok(guard.as_ref().and_then(|s| {
        if s.tx.is_some() {
            Some(ConnectedPeerEvent {
                device_id: s.device_id.clone(),
                device_name: s.device_name.clone(),
                connected_at: s.connected_at,
                temperature_c: s.temperature_c,
                overheat_paused: s.overheat_paused,
                peer_ip: s.peer_ip.clone(),
            })
        } else {
            None
        }
    }))
}

#[tauri::command]
async fn pick_files() -> Vec<String> {
    tokio::task::spawn_blocking(|| {
        rfd::FileDialog::new()
            .set_title("选择要发送到手机的文件")
            .pick_files()
            .unwrap_or_default()
            .into_iter()
            .map(|p| p.to_string_lossy().to_string())
            .collect()
    })
    .await
    .unwrap_or_default()
}

#[tauri::command]
async fn respond_handshake(
    ctx: State<'_, AppContext>,
    request_id: String,
    accept: bool,
) -> Result<(), String> {
    if let Some(tx) = ctx
        .server_state
        .pending_handshakes
        .lock()
        .await
        .remove(&request_id)
    {
        let _ = tx.send(accept);
    }
    Ok(())
}

#[tauri::command]
async fn disconnect_session(ctx: State<'_, AppContext>) -> Result<(), String> {
    if let Some(session) = ctx.server_state.active_session.lock().await.take() {
        ctx.server_state.session_notify.notify_waiters();
        if let Some(tx) = session.tx {
            let close_env = WsEnvelope {
                id: Uuid::new_v4().to_string(),
                msg_type: "session.close".to_string(),
                timestamp: Utc::now().timestamp_millis(),
                payload: serde_json::json!({}),
            };
            if let Ok(raw) = serde_json::to_string(&close_env) {
                let _ = tx.send(raw);
            }
        }
    }
    clear_registry_and_cleanup(&ctx.server_state.file_registry).await;
    Ok(())
}

#[tauri::command]
async fn set_auto_clipboard_sync(ctx: State<'_, AppContext>, enabled: bool) -> Result<(), String> {
    ctx.server_state
        .auto_clipboard_sync
        .store(enabled, Ordering::Release);
    ctx.server_state.session_notify.notify_waiters();
    Ok(())
}

#[tauri::command]
async fn copy_text_local(ctx: State<'_, AppContext>, text: String) -> Result<(), String> {
    write_local_clipboard_text(&ctx.server_state.echo_guard, &text).await
}

#[tauri::command]
async fn send_clipboard_text(
    ctx: State<'_, AppContext>,
    text: String,
    source: String,
) -> Result<ChatMessageDto, String> {
    let now = Utc::now().timestamp_millis();
    let msg_id = Uuid::new_v4().to_string();

    // Prevent echo-resend if Android Emulator or a clipboard bridge mirrors the received text back to Windows.
    let hash = hash_text_async(&text).await?;
    ctx.server_state.echo_guard.lock().await.record_remote_hash(hash);

    let env = WsEnvelope {
        id: msg_id.clone(),
        msg_type: "clipboard.text".to_string(),
        timestamp: now,
        payload: serde_json::to_value(ClipboardTextPayload {
            text: text.clone(),
            source,
        })
        .map_err(|e| e.to_string())?,
    };

    let raw = serde_json::to_string(&env).map_err(|e| e.to_string())?;
    let guard = ctx.server_state.active_session.lock().await;
    let session = guard.as_ref().ok_or("当前没有活跃的手机连接")?;
    let tx = session.tx.as_ref().ok_or("WebSocket 通道尚未就绪")?;
    tx.send(raw).map_err(|e| e.to_string())?;

    Ok(ChatMessageDto {
        id: msg_id,
        direction: "outgoing".to_string(),
        kind: "text".to_string(),
        timestamp: now,
        text: Some(text),
        file_id: None,
        file_name: None,
        file_size: None,
        auto_download: None,
        transfer_state: None,
        transferred_bytes: None,
        saved_path: None,
        preview_data_url: None,
    })
}

#[tauri::command]
async fn send_files(
    ctx: State<'_, AppContext>,
    paths: Vec<String>,
) -> Result<Vec<ChatMessageDto>, String> {
    let tx = {
        let guard = ctx.server_state.active_session.lock().await;
        let session = guard.as_ref().ok_or("当前没有活跃的手机连接")?;
        session
            .tx
            .clone()
            .ok_or_else(|| "WebSocket 通道尚未就绪".to_string())?
    };

    let mut sent_messages = Vec::new();

    for raw_path in paths {
        let path = PathBuf::from(&raw_path);
        let meta = match tokio::fs::metadata(&path).await {
            Ok(m) if m.is_file() => m,
            _ => continue, // Skip directories or inaccessible paths (MVP does not transfer folders)
        };

        let size = meta.len();
        let name = path
            .file_name()
            .and_then(|s| s.to_str())
            .unwrap_or("unnamed_file")
            .to_string();
        let mime = guess_mime(&path);
        let is_image = mime.starts_with("image/");
        let file_id = Uuid::new_v4().to_string();
        let msg_id = Uuid::new_v4().to_string();
        let auto_download = false;
        let now = Utc::now().timestamp_millis();

        let preview_data_url = if is_image {
            let preview_path = path.clone();
            tokio::task::spawn_blocking(move || build_image_preview_data_url(&preview_path))
                .await
                .ok()
                .flatten()
        } else {
            None
        };

        let evicted = ctx
            .server_state
            .file_registry
            .lock()
            .await
            .register_offered(OfferedFile {
                file_id: file_id.clone(),
                path,
                name: name.clone(),
                mime: mime.clone(),
                is_temp: false,
            });
        remove_temp_paths(evicted).await;

        let env = WsEnvelope {
            id: msg_id.clone(),
            msg_type: "file.offer".to_string(),
            timestamp: now,
            payload: serde_json::to_value(FileOfferPayload {
                file_id: file_id.clone(),
                name: name.clone(),
                size,
                mime,
                sha256: None,
                auto_download,
            })
            .map_err(|e| e.to_string())?,
        };

        let raw_json = serde_json::to_string(&env).map_err(|e| e.to_string())?;
        tx.send(raw_json).map_err(|e| e.to_string())?;

        sent_messages.push(ChatMessageDto {
            id: msg_id,
            direction: "outgoing".to_string(),
            kind: if is_image {
                "image".to_string()
            } else {
                "file".to_string()
            },
            timestamp: now,
            text: None,
            file_id: Some(file_id),
            file_name: Some(name),
            file_size: Some(size),
            auto_download: Some(auto_download),
            transfer_state: Some("pending".to_string()),
            transferred_bytes: Some(0),
            saved_path: None,
            preview_data_url,
        });
    }

    Ok(sent_messages)
}

#[tauri::command]
async fn save_received_image(
    ctx: State<'_, AppContext>,
    file_id: String,
) -> Result<String, String> {
    let downloads_dir = ensure_downloads_dir()?;

    let staged = ctx
        .server_state
        .file_registry
        .lock()
        .await
        .remove_staged(&file_id)
        .ok_or_else(|| "未找到待保存的文件缓存，可能已保存或会话已断开".to_string())?;

    let final_path = resolve_unique_path(&downloads_dir, &staged.name);

    if let Err(err) = move_file(&staged.temp_path, &final_path).await {
        let evicted = ctx
            .server_state
            .file_registry
            .lock()
            .await
            .register_staged(staged);
        remove_temp_paths(evicted).await;
        return Err(format!("保存文件失败: {err}"));
    }

    let saved_path_str = final_path.to_string_lossy().to_string();

    let _ = ctx.server_state.app.emit(
        "file-progress",
        FileProgressEvent {
            file_id,
            state: "completed".to_string(),
            transferred_bytes: staged.size,
            total_bytes: staged.size,
            saved_path: Some(saved_path_str.clone()),
            preview_data_url: None,
        },
    );

    Ok(saved_path_str)
}

#[tauri::command]
fn open_downloads_dir() -> Result<(), String> {
    let dir = ensure_downloads_dir()?;

    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(&dir)
            .spawn()
            .map_err(|e| format!("无法打开下载目录: {e}"))?;
    }

    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(&dir)
            .spawn()
            .map_err(|e| format!("无法打开下载目录: {e}"))?;
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        std::process::Command::new("xdg-open")
            .arg(&dir)
            .spawn()
            .map_err(|e| format!("无法打开下载目录: {e}"))?;
    }

    Ok(())
}

const REPO_URL: &str = "https://github.com/X1aoHei/TinySync";

#[tauri::command]
fn open_repo_url() -> Result<(), String> {
    #[cfg(target_os = "windows")]
    {
        std::process::Command::new("explorer")
            .arg(REPO_URL)
            .spawn()
            .map_err(|e| format!("无法打开仓库地址: {e}"))?;
    }

    #[cfg(target_os = "macos")]
    {
        std::process::Command::new("open")
            .arg(REPO_URL)
            .spawn()
            .map_err(|e| format!("无法打开仓库地址: {e}"))?;
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        std::process::Command::new("xdg-open")
            .arg(REPO_URL)
            .spawn()
            .map_err(|e| format!("无法打开仓库地址: {e}"))?;
    }

    Ok(())
}

pub fn run() {
    tracing_subscriber::fmt::init();

    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .max_blocking_threads(4)
        .enable_all()
        .build()
        .expect("failed to build compact Tokio runtime");
    tauri::async_runtime::set(rt.handle().clone());

    tauri::Builder::default()
        .setup(|app| {
            sweep_temp_dirs();

            let local_ip = local_ip_address::local_ip()
                .map(|ip| ip.to_string())
                .unwrap_or_else(|_| "127.0.0.1".to_string());
            let device_id = Uuid::new_v4().to_string();
            let device_name = hostname::get()
                .ok()
                .and_then(|s| s.into_string().ok())
                .unwrap_or_else(|| "Windows-PC".to_string());
            let qr_token = Uuid::new_v4().to_string();

            let tls = generate_ephemeral_tls(&local_ip)?;
            let fingerprint = tls.fingerprint.clone();

            let qr_payload = format!(
                "tinysync://connect?ip={local_ip}&port={DEFAULT_HTTPS_PORT}&fp={fingerprint}&token={qr_token}"
            );

            let server_info = LocalServerInfo {
                device_id: device_id.clone(),
                device_name: device_name.clone(),
                local_ip,
                https_port: DEFAULT_HTTPS_PORT,
                udp_port: DEFAULT_UDP_PORT,
                cert_fingerprint: fingerprint.clone(),
                qr_payload,
            };

            let server_state = Arc::new(ServerState {
                app: app.handle().clone(),
                cert_fingerprint: fingerprint.clone(),
                qr_token,
                auto_clipboard_sync: AtomicBool::new(true),
                session_notify: Notify::new(),
                echo_guard: Arc::new(Mutex::new(EchoGuard::default())),
                pending_handshakes: Mutex::new(HashMap::new()),
                active_session: Mutex::new(None),
                active_uploads: std::sync::Mutex::new(HashSet::new()),
                file_registry: Mutex::new(FileRegistry::default()),
            });

            let state_for_server = Arc::clone(&server_state);
            tauri::async_runtime::spawn(async move {
                if let Err(err) = start_https_server(DEFAULT_HTTPS_PORT, tls, state_for_server).await
                {
                    tracing::error!("HTTPS server exited: {err}");
                }
            });

            let state_for_clipboard = Arc::clone(&server_state);
            tauri::async_runtime::spawn(async move {
                spawn_clipboard_watcher(state_for_clipboard).await;
            });

            let state_for_beacon = Arc::clone(&server_state);
            tauri::async_runtime::spawn(spawn_udp_beacon(
                state_for_beacon,
                device_id,
                device_name,
                DEFAULT_HTTPS_PORT,
                DEFAULT_UDP_PORT,
                fingerprint,
            ));

            let state_for_quit = Arc::clone(&server_state);
            let mirror_manager = Arc::new(MirrorManager::new(app.handle().clone()));
            let mirror_mdns = Arc::new(AdbMdnsWatcher::new(app.handle().clone()));
            let mirror_for_quit = Arc::clone(&mirror_manager);
            let mdns_for_quit = Arc::clone(&mirror_mdns);

            app.manage(AppContext {
                server_info,
                server_state,
            });
            app.manage(MirrorContext {
                manager: mirror_manager,
                mdns: mirror_mdns,
            });

            let show_item = MenuItem::with_id(app, "show", "显示主窗口", true, None::<&str>)?;
            let downloads_item =
                MenuItem::with_id(app, "downloads", "打开下载目录", true, None::<&str>)?;
            let quit_item = MenuItem::with_id(app, "quit", "退出 TinySync", true, None::<&str>)?;
            let tray_menu = Menu::with_items(app, &[&show_item, &downloads_item, &quit_item])?;

            let mut tray_builder = TrayIconBuilder::new()
                .menu(&tray_menu)
                .tooltip("TinySync - 局域网文件与剪贴板助手")
                .show_menu_on_left_click(false)
                .on_menu_event(move |app, event| match event.id.as_ref() {
                    "show" => {
                        if let Some(window) = app.get_webview_window("main") {
                            let _ = window.show();
                            let _ = window.unminimize();
                            let _ = window.set_focus();
                        }
                    }
                    "downloads" => {
                        let _ = open_downloads_dir();
                    }
                    "quit" => {
                        let app_handle = app.clone();
                            let state = Arc::clone(&state_for_quit);
                            let mirror_mgr = Arc::clone(&mirror_for_quit);
                            let mdns_mgr = Arc::clone(&mdns_for_quit);
                            tauri::async_runtime::spawn(async move {
                                mdns_mgr.stop().await;
                                mirror_mgr.stop().await;
                            if let Some(session) = state.active_session.lock().await.take() {
                                state.session_notify.notify_waiters();
                                if let Some(tx) = session.tx {
                                    let close_env = WsEnvelope {
                                        id: Uuid::new_v4().to_string(),
                                        msg_type: "session.close".to_string(),
                                        timestamp: Utc::now().timestamp_millis(),
                                        payload: serde_json::json!({}),
                                    };
                                    if let Ok(raw) = serde_json::to_string(&close_env) {
                                        let _ = tx.send(raw);
                                    }
                                    tokio::time::sleep(std::time::Duration::from_millis(50)).await;
                                }
                            }
                            clear_registry_and_cleanup(&state.file_registry).await;
                            sweep_temp_dirs();
                            app_handle.exit(0);
                        });
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        let app = tray.app_handle();
                        if let Some(window) = app.get_webview_window("main") {
                            let _ = window.show();
                            let _ = window.unminimize();
                            let _ = window.set_focus();
                        }
                    }
                });

            if let Some(icon) = app.default_window_icon().cloned() {
                tray_builder = tray_builder.icon(icon);
            }
            tray_builder.build(app)?;

            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                if window.label() == "main" {
                    api.prevent_close();
                    let _ = window.hide();
                } else if window.label() == "mirror" {
                    if let Some(ctx) = window.app_handle().try_state::<MirrorContext>() {
                        let mgr = Arc::clone(&ctx.manager);
                        let mdns = Arc::clone(&ctx.mdns);
                        tauri::async_runtime::spawn(async move {
                            mdns.stop().await;
                            mgr.stop().await;
                        });
                    }
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_server_info,
            get_active_session,
            pick_files,
            respond_handshake,
            disconnect_session,
            set_auto_clipboard_sync,
            copy_text_local,
            send_clipboard_text,
            send_files,
            save_received_image,
            open_downloads_dir,
            open_repo_url,
            list_adb_devices,
            pair_wireless_adb,
            connect_wireless_adb,
            enable_usb_wireless_adb,
            open_mirror_window,
            start_adb_wireless_discovery,
            stop_adb_wireless_discovery,
            start_mirror,
            stop_mirror,
            get_mirror_state
        ])
        .run(tauri::generate_context!())
        .expect("error while running TinySync desktop application");
}
