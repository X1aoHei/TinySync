use std::collections::HashSet;
use std::net::IpAddr;
use std::sync::Arc;

use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use serde::Serialize;
use tauri::{AppHandle, Emitter};
use tokio::sync::{Mutex, Semaphore};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

use crate::mirror::adb::{connect_wireless, find_adb_path, pair_wireless};

const ADB_PAIRING_SERVICE: &str = "_adb-tls-pairing._tcp.local.";
const ADB_CONNECT_SERVICE: &str = "_adb-tls-connect._tcp.local.";

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AdbQrPairingInfo {
    pub service_name: String,
    pub qr_payload: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct AdbWirelessEvent {
    kind: String, // "paired" | "connected" | "error"
    addr: Option<String>,
    message: String,
}

struct ActiveDiscovery {
    daemon: ServiceDaemon,
    tasks: Vec<JoinHandle<()>>,
    qr_info: AdbQrPairingInfo,
}

/// On-demand mDNS watcher for Android 11+ Wireless Debugging (`_adb-tls-pairing` & `_adb-tls-connect`).
/// Runs ONLY while the Mirror window is open and idle; shuts down completely when mirroring starts or window closes.
pub struct AdbMdnsWatcher {
    app: AppHandle,
    active: Mutex<Option<ActiveDiscovery>>,
}

impl AdbMdnsWatcher {
    pub fn new(app: AppHandle) -> Self {
        Self {
            app,
            active: Mutex::new(None),
        }
    }

    pub async fn start(&self, preferred_ip: Option<String>) -> Result<AdbQrPairingInfo, String> {
        let mut guard = self.active.lock().await;
        if let Some(existing) = guard.as_ref() {
            return Ok(existing.qr_info.clone());
        }

        let adb_path = find_adb_path()?;
        let daemon = ServiceDaemon::new().map_err(|e| format!("启动 mDNS 发现失败: {e}"))?;

        let suffix = &Uuid::new_v4().simple().to_string()[..8];
        let service_name = format!("TinySync-{suffix}");
        let password = Uuid::new_v4().simple().to_string()[..12].to_string();
        let qr_payload = format!("WIFI:T:ADB;S:{service_name};P:{password};;");
        let qr_info = AdbQrPairingInfo {
            service_name: service_name.clone(),
            qr_payload,
        };

        let pairing_rx = match daemon.browse(ADB_PAIRING_SERVICE) {
            Ok(rx) => rx,
            Err(e) => {
                let _ = daemon.shutdown();
                return Err(format!("监听 ADB 配对广播失败: {e}"));
            }
        };
        let connect_rx = match daemon.browse(ADB_CONNECT_SERVICE) {
            Ok(rx) => rx,
            Err(e) => {
                let _ = daemon.stop_browse(ADB_PAIRING_SERVICE);
                let _ = daemon.shutdown();
                return Err(format!("监听 ADB 连接广播失败: {e}"));
            }
        };

        let known_connect_addrs: Arc<Mutex<HashSet<String>>> = Arc::new(Mutex::new(HashSet::new()));

        // Task 1: Watch for Android scanning our QR code (`_adb-tls-pairing._tcp.local.`)
        let app_pair = self.app.clone();
        let adb_pair = adb_path.clone();
        let expected_name = service_name.clone();
        let pair_pwd = password.clone();
        let known_for_pair = Arc::clone(&known_connect_addrs);
        let pairing_task = tokio::spawn(async move {
            let mut paired_addrs = HashSet::new();
            while let Ok(event) = pairing_rx.recv_async().await {
                if let ServiceEvent::ServiceResolved(info) = event {
                    let fullname = info.get_fullname();
                    if !fullname.starts_with(&expected_name) && !fullname.contains(&expected_name) {
                        continue;
                    }
                    let Some(addr) = pick_best_ipv4_addr(&info, None) else {
                        continue;
                    };
                    if !paired_addrs.insert(addr.clone()) {
                        continue;
                    }
                    info!("mDNS resolved ADB QR pairing endpoint: {addr}");
                    match pair_wireless(&adb_pair, &addr, &pair_pwd).await {
                        Ok(out) => {
                            let _ = app_pair.emit(
                                "adb-wireless-event",
                                AdbWirelessEvent {
                                    kind: "paired".to_string(),
                                    addr: Some(addr.clone()),
                                    message: format!("扫码配对成功：{out}，正在自动连接..."),
                                },
                            );
                            // Immediately retry connecting any already-discovered connect port on the same phone IP
                            let paired_ip = addr.split(':').next().unwrap_or("");
                            let candidates: Vec<String> = known_for_pair
                                .lock()
                                .await
                                .iter()
                                .filter(|a| a.starts_with(&format!("{paired_ip}:")))
                                .cloned()
                                .collect();
                            for conn_addr in candidates {
                                if connect_wireless(&adb_pair, &conn_addr).await.is_ok() {
                                    info!("Auto-connected after QR pairing: {conn_addr}");
                                    let _ = app_pair.emit(
                                        "adb-wireless-event",
                                        AdbWirelessEvent {
                                            kind: "connected".to_string(),
                                            addr: Some(conn_addr.clone()),
                                            message: format!("扫码配对并已自动连接：{conn_addr}"),
                                        },
                                    );
                                    break;
                                }
                            }
                        }
                        Err(err) => {
                            warn!("Auto adb pair failed for {addr}: {err}");
                            let _ = app_pair.emit(
                                "adb-wireless-event",
                                AdbWirelessEvent {
                                    kind: "error".to_string(),
                                    addr: Some(addr),
                                    message: format!("自动配对失败：{err}"),
                                },
                            );
                        }
                    }
                }
            }
        });

        // Task 2: Watch for already-paired phones advertising wireless ADB (`_adb-tls-connect._tcp.local.`)
        let app_conn = self.app.clone();
        let adb_conn = adb_path;
        let known_for_conn = Arc::clone(&known_connect_addrs);
        let connect_sem = Arc::new(Semaphore::new(4));
        let connect_task = tokio::spawn(async move {
            let mut attempted_addrs = HashSet::new();
            while let Ok(event) = connect_rx.recv_async().await {
                if let ServiceEvent::ServiceResolved(info) = event {
                    let Some(addr) = pick_best_ipv4_addr(&info, preferred_ip.as_deref()) else {
                        continue;
                    };
                    known_for_conn.lock().await.insert(addr.clone());
                    if !attempted_addrs.insert(addr.clone()) {
                        continue;
                    }
                    // Spawn bounded concurrent connect task so a slow/stale IP never blocks other devices
                    let sem = Arc::clone(&connect_sem);
                    let adb_clone = adb_conn.clone();
                    let app_clone = app_conn.clone();
                    tokio::spawn(async move {
                        let Ok(_permit) = sem.acquire_owned().await else {
                            return;
                        };
                        debug!("mDNS resolved ADB wireless connect endpoint: {addr}");
                        match connect_wireless(&adb_clone, &addr).await {
                            Ok(_) => {
                                info!("Auto-connected wireless ADB device: {addr}");
                                let _ = app_clone.emit(
                                    "adb-wireless-event",
                                    AdbWirelessEvent {
                                        kind: "connected".to_string(),
                                        addr: Some(addr.clone()),
                                        message: format!("已自动发现并连接无线设备：{addr}"),
                                    },
                                );
                            }
                            Err(err) => {
                                debug!("mDNS auto-connect skipped for {addr}: {err}");
                            }
                        }
                    });
                }
            }
        });

        *guard = Some(ActiveDiscovery {
            daemon,
            tasks: vec![pairing_task, connect_task],
            qr_info: qr_info.clone(),
        });

        info!("On-demand ADB mDNS wireless discovery started ({service_name})");
        Ok(qr_info)
    }

    pub async fn stop(&self) {
        let old = self.active.lock().await.take();
        if let Some(active) = old {
            for t in active.tasks {
                t.abort();
            }
            let _ = active.daemon.stop_browse(ADB_PAIRING_SERVICE);
            let _ = active.daemon.stop_browse(ADB_CONNECT_SERVICE);
            let _ = active.daemon.shutdown();
            info!("On-demand ADB mDNS wireless discovery stopped");
        }
    }
}

fn pick_best_ipv4_addr(info: &ServiceInfo, preferred_ip: Option<&str>) -> Option<String> {
    let port = info.get_port();
    if port == 0 {
        return None;
    }

    let mut fallback: Option<String> = None;
    for ip in info.get_addresses() {
        if let IpAddr::V4(v4) = ip {
            if v4.is_loopback() || v4.is_link_local() {
                continue;
            }
            let ip_str = v4.to_string();
            if preferred_ip == Some(ip_str.as_str()) {
                return Some(format!("{ip_str}:{port}"));
            }
            if fallback.is_none() {
                fallback = Some(format!("{ip_str}:{port}"));
            }
        }
    }
    fallback
}
