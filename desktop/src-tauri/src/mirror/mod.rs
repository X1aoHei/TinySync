pub mod adb;
pub mod mdns;
pub mod protocol;
pub mod session;

use std::sync::Arc;

use tauri::{AppHandle, Manager, State, WebviewUrl, WebviewWindowBuilder};

use crate::mirror::adb::{
    connect_wireless, enable_usb_wireless, find_adb_path, list_devices, pair_wireless,
    AdbDeviceInfo, QualityPreset,
};
use crate::mirror::mdns::{AdbMdnsWatcher, AdbQrPairingInfo};
use crate::mirror::session::{MirrorManager, MirrorSessionInfo};

pub struct MirrorContext {
    pub manager: Arc<MirrorManager>,
    pub mdns: Arc<AdbMdnsWatcher>,
}

#[tauri::command]
pub async fn list_adb_devices() -> Result<Vec<AdbDeviceInfo>, String> {
    let adb = find_adb_path()?;
    list_devices(&adb).await
}

#[tauri::command]
pub async fn pair_wireless_adb(addr: String, code: String) -> Result<String, String> {
    let adb = find_adb_path()?;
    pair_wireless(&adb, addr.trim(), code.trim()).await
}

#[tauri::command]
pub async fn connect_wireless_adb(addr: String) -> Result<String, String> {
    let adb = find_adb_path()?;
    connect_wireless(&adb, addr.trim()).await
}

#[tauri::command]
pub async fn enable_usb_wireless_adb(
    serial: String,
    preferred_ip: Option<String>,
) -> Result<String, String> {
    let adb = find_adb_path()?;
    enable_usb_wireless(&adb, serial.trim(), preferred_ip.as_deref()).await
}

#[tauri::command]
pub async fn start_adb_wireless_discovery(
    ctx: State<'_, MirrorContext>,
    preferred_ip: Option<String>,
) -> Result<AdbQrPairingInfo, String> {
    ctx.mdns.start(preferred_ip).await
}

#[tauri::command]
pub async fn stop_adb_wireless_discovery(ctx: State<'_, MirrorContext>) -> Result<(), String> {
    ctx.mdns.stop().await;
    Ok(())
}

#[tauri::command]
pub async fn start_mirror(
    ctx: State<'_, MirrorContext>,
    serial: String,
    is_wireless: bool,
    preset: QualityPreset,
    prefer_h265: bool,
) -> Result<MirrorSessionInfo, String> {
    // Stop on-demand mDNS discovery once mirroring starts (0 background overhead)
    ctx.mdns.stop().await;
    ctx.manager
        .start(serial, is_wireless, preset, prefer_h265)
        .await
}

#[tauri::command]
pub async fn stop_mirror(ctx: State<'_, MirrorContext>) -> Result<(), String> {
    ctx.manager.stop().await;
    Ok(())
}

#[tauri::command]
pub async fn get_mirror_state(
    ctx: State<'_, MirrorContext>,
) -> Result<Option<MirrorSessionInfo>, String> {
    Ok(ctx.manager.get_state().await)
}

/// Opens (or focuses) the dedicated floating always-on-top Mirror window.
#[tauri::command]
pub async fn open_mirror_window(app: AppHandle) -> Result<(), String> {
    if let Some(existing) = app.get_webview_window("mirror") {
        let _ = existing.show();
        let _ = existing.unminimize();
        let _ = existing.set_focus();
        return Ok(());
    }

    WebviewWindowBuilder::new(&app, "mirror", WebviewUrl::App("index.html?view=mirror".into()))
        .title("TinySync 投屏控制")
        .inner_size(390.0, 820.0)
        .min_inner_size(260.0, 260.0)
        .resizable(true)
        .always_on_top(true)
        .build()
        .map_err(|e| format!("创建投屏小窗失败: {e}"))?;

    Ok(())
}
