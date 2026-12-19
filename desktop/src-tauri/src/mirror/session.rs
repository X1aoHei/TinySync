use std::net::SocketAddr;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Weak};
use std::time::Duration;

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::routing::get;
use axum::Router;
use bytes::{BufMut, Bytes, BytesMut};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use tauri::{AppHandle, Emitter};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::process::Child;
use tokio::sync::{broadcast, mpsc, watch, Mutex};
use tokio::task::JoinHandle;
use tracing::{debug, info, warn};
use uuid::Uuid;

use crate::mirror::adb::{
    find_adb_path, find_scrcpy_server_jar, forward_socket, push_scrcpy_server,
    query_corner_radius_ratio, remove_forward, run_adb_timeout, spawn_scrcpy_server, QualityPreset,
};
use crate::mirror::protocol::{
    encode_control_commands, encode_uhid_create_consumer, encode_uhid_create_keyboard,
    encode_uhid_create_touch, MirrorControlCommand,
};

// Binary frame type tags sent over local loopback WS (127.0.0.1)
const FRAME_TYPE_VIDEO: u8 = 0x01;
const FRAME_TYPE_META: u8 = 0x02;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MirrorSessionInfo {
    pub active: bool,
    pub serial: String,
    pub device_name: String,
    pub is_wireless: bool,
    pub codec: String,
    pub width: u32,
    pub height: u32,
    pub preset: QualityPreset,
    pub ws_url: String,
    pub overheat_paused: bool,
    pub corner_radius_ratio: f32,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
struct MirrorMetaMessage {
    device_name: String,
    codec: String,
    width: u32,
    height: u32,
}

struct BridgeState {
    token: String,
    video_tx: broadcast::Sender<Bytes>,
    control_tx: mpsc::Sender<Vec<u8>>,
    cached_meta: Mutex<Option<Bytes>>,
    cached_config: Mutex<Option<Bytes>>,
    cached_keyframe: Mutex<Option<Bytes>>,
    clipboard_seq: AtomicU64,
    use_uhid: Arc<AtomicBool>,
    shutdown_rx: watch::Receiver<bool>,
}

struct ActiveMirror {
    session_id: u64,
    info: MirrorSessionInfo,
    adb_path: PathBuf,
    local_forward_port: u16,
    server_child: Option<Child>,
    shutdown_tx: watch::Sender<bool>,
    tasks: Vec<JoinHandle<()>>,
}

pub struct MirrorManager {
    app: AppHandle,
    next_session_id: AtomicU64,
    op_lock: Mutex<()>,
    active: Mutex<Option<ActiveMirror>>,
}

#[derive(Deserialize)]
struct BridgeQuery {
    token: String,
}

impl MirrorManager {
    pub fn new(app: AppHandle) -> Self {
        Self {
            app,
            next_session_id: AtomicU64::new(1),
            op_lock: Mutex::new(()),
            active: Mutex::new(None),
        }
    }

    pub async fn get_state(&self) -> Option<MirrorSessionInfo> {
        self.active.lock().await.as_ref().map(|m| m.info.clone())
    }

    pub async fn start(
        self: &Arc<Self>,
        serial: String,
        is_wireless: bool,
        preset: QualityPreset,
        prefer_h265: bool,
    ) -> Result<MirrorSessionInfo, String> {
        let _op = self.op_lock.lock().await;

        // Stop any previous mirror session cleanly first
        self.stop_internal(false, None).await;

        let adb_path = find_adb_path()?;
        let jar_path = find_scrcpy_server_jar(&self.app)?;

        push_scrcpy_server(&adb_path, &serial, &jar_path).await?;

        let local_forward_port = pick_free_local_port()?;
        let scid = (Uuid::new_v4().as_u128() as u32) & 0x7FFF_FFFF;
        let scid_hex = format!("{scid:08x}");

        forward_socket(&adb_path, &serial, local_forward_port, &scid_hex).await?;

        let codec = if prefer_h265 { "h265" } else { "h264" };
        let stay_awake = !is_wireless;

        let mut server_child =
            match spawn_scrcpy_server(&adb_path, &serial, &scid_hex, codec, preset, stay_awake) {
                Ok(child) => child,
                Err(e) => {
                    remove_forward(&adb_path, &serial, local_forward_port).await;
                    return Err(e);
                }
            };

        // Pre-create control channel and UHID flag so stderr watcher can auto-enable UHID on INJECT_EVENTS error
        let (control_tx, mut control_rx) = mpsc::channel::<Vec<u8>>(128);
        let use_uhid = Arc::new(AtomicBool::new(false));

        // Drain stdout and stderr immediately so Windows 4KB pipe buffers never deadlock!
        let last_err_line = Arc::new(Mutex::new(String::new()));
        let mut drain_tasks: Vec<JoinHandle<()>> = Vec::new();
        if let Some(stdout) = server_child.stdout.take() {
            drain_tasks.push(tokio::spawn(async move {
                let mut lines = BufReader::new(stdout).lines();
                while let Ok(Some(line)) = lines.next_line().await {
                    debug!("[scrcpy-server stdout] {line}");
                }
            }));
        }
        if let Some(stderr) = server_child.stderr.take() {
            let err_capture = Arc::clone(&last_err_line);
            let app_for_err = self.app.clone();
            let uhid_flag = Arc::clone(&use_uhid);
            let ctrl_for_uhid = control_tx.clone();
            drain_tasks.push(tokio::spawn(async move {
                let mut lines = BufReader::new(stderr).lines();
                let mut uhid_activated = false;
                while let Ok(Some(line)) = lines.next_line().await {
                    warn!("[scrcpy-server stderr] {line}");
                    if !uhid_activated
                        && (line.contains("INJECT_EVENTS")
                            || (line.contains("SecurityException") && line.contains("inject")))
                    {
                        uhid_activated = true;
                        if !uhid_flag.swap(true, Ordering::Relaxed) {
                            let _ = ctrl_for_uhid.send(encode_uhid_create_touch()).await;
                            let _ = ctrl_for_uhid.send(encode_uhid_create_keyboard()).await;
                            let _ = ctrl_for_uhid.send(encode_uhid_create_consumer()).await;
                            info!("INJECT_EVENTS blocked by phone; auto-enabled UHID touch, keyboard & consumer keys");
                            let _ = app_for_err.emit("mirror-uhid-enabled", ());
                        }
                    }
                    *err_capture.lock().await = line;
                }
            }));
        }

        // Connect TCP Socket 1 (video) + Socket 2 (control) with retry while server boots
        let connect_result =
            connect_scrcpy_sockets(local_forward_port, &mut server_child, &last_err_line).await;
        let (mut video_stream, control_stream, meta) = match connect_result {
            Ok(v) => v,
            Err(err) => {
                for t in drain_tasks {
                    t.abort();
                }
                let _ = server_child.kill().await;
                remove_forward(&adb_path, &serial, local_forward_port).await;
                return Err(err);
            }
        };

        let _ = video_stream.set_nodelay(true);
        let _ = control_stream.set_nodelay(true);

        let bridge_listener = TcpListener::bind("127.0.0.1:0")
            .await
            .map_err(|e| format!("无法绑定本地投屏桥端口: {e}"))?;
        let bridge_addr: SocketAddr = bridge_listener
            .local_addr()
            .map_err(|e| format!("获取本地桥端口失败: {e}"))?;

        let bridge_token = Uuid::new_v4().to_string();
        let (video_tx, _) = broadcast::channel::<Bytes>(16);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let meta_json = serde_json::to_vec(&meta).unwrap_or_default();
        let mut meta_buf = BytesMut::with_capacity(1 + meta_json.len());
        meta_buf.put_u8(FRAME_TYPE_META);
        meta_buf.put_slice(&meta_json);
        let meta_bytes = meta_buf.freeze();

        let bridge_state = Arc::new(BridgeState {
            token: bridge_token.clone(),
            video_tx: video_tx.clone(),
            control_tx,
            cached_meta: Mutex::new(Some(meta_bytes)),
            cached_config: Mutex::new(None),
            cached_keyframe: Mutex::new(None),
            clipboard_seq: AtomicU64::new(1),
            use_uhid,
            shutdown_rx: shutdown_rx.clone(),
        });

        let bridge_router = Router::new()
            .route("/ws", get(handle_bridge_ws))
            .with_state(Arc::clone(&bridge_state));

        let mut serve_shutdown_rx = shutdown_rx.clone();
        let bridge_task = tokio::spawn(async move {
            let _ = axum::serve(bridge_listener, bridge_router)
                .with_graceful_shutdown(async move {
                    let _ = serve_shutdown_rx.wait_for(|&v| v).await;
                })
                .await;
        });

        let (mut ctrl_read, mut ctrl_write) = control_stream.into_split();
        let ctrl_write_task = tokio::spawn(async move {
            while let Some(bytes) = control_rx.recv().await {
                if ctrl_write.write_all(&bytes).await.is_err() {
                    break;
                }
            }
        });

        // Proactively probe INJECT_EVENTS on real phones so UHID touchscreen is ready BEFORE click #1!
        let mut probe_task: Option<JoinHandle<()>> = None;
        if !serial.starts_with("emulator-") {
            let probe_adb = adb_path.clone();
            let probe_serial = serial.clone();
            let probe_uhid = Arc::clone(&bridge_state.use_uhid);
            let probe_ctrl = bridge_state.control_tx.clone();
            let probe_app = self.app.clone();
            let probe_shutdown = shutdown_rx.clone();
            probe_task = Some(tokio::spawn(async move {
                if let Err(err) = run_adb_timeout(
                    &probe_adb,
                    &["-s", &probe_serial, "shell", "input", "keyevent", "0"],
                    4,
                )
                .await
                {
                    if *probe_shutdown.borrow() {
                        return;
                    }
                    if err.contains("INJECT_EVENTS") || err.contains("SecurityException") {
                        if !probe_uhid.swap(true, Ordering::Relaxed) {
                            let _ = probe_ctrl.send(encode_uhid_create_touch()).await;
                            let _ = probe_ctrl.send(encode_uhid_create_keyboard()).await;
                            let _ = probe_ctrl.send(encode_uhid_create_consumer()).await;
                            info!("Proactive probe: INJECT_EVENTS restricted; pre-registered UHID devices");
                            let _ = probe_app.emit("mirror-uhid-enabled", ());
                        }
                    }
                }
            }));
        }
        let ctrl_drain_task = tokio::spawn(async move {
            let mut sink = [0u8; 1024];
            loop {
                match ctrl_read.read(&mut sink).await {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {}
                }
            }
        });

        let session_id = self.next_session_id.fetch_add(1, Ordering::Relaxed);
        let weak_mgr: Weak<MirrorManager> = Arc::downgrade(self);
        let bridge_for_video = Arc::clone(&bridge_state);
        let video_task = tokio::spawn(async move {
            let mut header = [0u8; 12];
            loop {
                if video_stream.read_exact(&mut header).await.is_err() {
                    break;
                }
                let pts_and_flags = u64::from_be_bytes([
                    header[0], header[1], header[2], header[3], header[4], header[5], header[6],
                    header[7],
                ]);
                let packet_size =
                    u32::from_be_bytes([header[8], header[9], header[10], header[11]]) as usize;

                if packet_size == 0 || packet_size > 16 * 1024 * 1024 {
                    warn!("Invalid scrcpy packet_size: {packet_size}");
                    break;
                }

                let mut frame_buf = BytesMut::zeroed(13 + packet_size);
                frame_buf[0] = FRAME_TYPE_VIDEO;
                frame_buf[1..13].copy_from_slice(&header);

                if video_stream.read_exact(&mut frame_buf[13..]).await.is_err() {
                    break;
                }

                let frame = frame_buf.freeze();
                let is_config = (pts_and_flags & (1u64 << 63)) != 0;
                let is_keyframe = (pts_and_flags & (1u64 << 62)) != 0;
                if is_config {
                    *bridge_for_video.cached_config.lock().await = Some(frame.clone());
                } else if is_keyframe {
                    *bridge_for_video.cached_keyframe.lock().await = Some(frame.clone());
                }
                let _ = bridge_for_video.video_tx.send(frame);
            }
            info!("scrcpy video stream ended (session_id={session_id})");
            // Spawn cleanup on a detached task so video_task never self-aborts mid-cleanup
            if let Some(mgr) = weak_mgr.upgrade() {
                tokio::spawn(async move {
                    mgr.stop_on_stream_end(session_id).await;
                });
            }
        });

        let corner_radius_ratio = query_corner_radius_ratio(&adb_path, &serial).await;
        let ws_url = format!("ws://{bridge_addr}/ws?token={bridge_token}");
        let info = MirrorSessionInfo {
            active: true,
            serial,
            device_name: meta.device_name,
            is_wireless,
            codec: meta.codec,
            width: meta.width,
            height: meta.height,
            preset,
            ws_url,
            overheat_paused: false,
            corner_radius_ratio,
        };

        let mut tasks = vec![bridge_task, ctrl_write_task, ctrl_drain_task, video_task];
        if let Some(pt) = probe_task {
            tasks.push(pt);
        }
        tasks.extend(drain_tasks);

        *self.active.lock().await = Some(ActiveMirror {
            session_id,
            info: info.clone(),
            adb_path,
            local_forward_port,
            server_child: Some(server_child),
            shutdown_tx,
            tasks,
        });

        let _ = self.app.emit("mirror-started", &info);
        Ok(info)
    }

    pub async fn stop(&self) {
        let _op = self.op_lock.lock().await;
        self.stop_internal(false, None).await;
    }

    async fn stop_on_stream_end(&self, session_id: u64) {
        let _op = self.op_lock.lock().await;
        self.stop_internal(false, Some(session_id)).await;
    }

    /// Called by `server.rs` when Android's `ThermalGuard` reports an overheat hard-trip (>= 42°C).
    /// Wireless mirror sessions immediately hard-stop to protect phone Wi-Fi hardware; USB is exempt.
    pub async fn handle_phone_overheat(&self, temperature_c: f32, threshold_c: f32) {
        let _op = self.op_lock.lock().await;
        let is_wireless = {
            let guard = self.active.lock().await;
            match guard.as_ref() {
                Some(m) => m.info.is_wireless,
                None => return,
            }
        };

        if is_wireless {
            warn!(
                "Phone overheat ({temperature_c:.1}°C >= {threshold_c:.1}°C): hard-stopping wireless mirror"
            );
            self.stop_internal(true, None).await;
            let _ = self.app.emit(
                "mirror-overheat-paused",
                serde_json::json!({
                    "temperatureC": temperature_c,
                    "thresholdC": threshold_c,
                }),
            );
        } else {
            let _ = self.app.emit(
                "mirror-thermal-warn",
                serde_json::json!({
                    "temperatureC": temperature_c,
                    "thresholdC": threshold_c,
                }),
            );
        }
    }

    async fn stop_internal(&self, due_to_overheat: bool, expected_session_id: Option<u64>) {
        let old = {
            let mut guard = self.active.lock().await;
            if let Some(expected) = expected_session_id {
                if guard.as_ref().map(|s| s.session_id) != Some(expected) {
                    return;
                }
            }
            guard.take()
        };

        if let Some(mut session) = old {
            // Signal axum bridge server and all upgraded WS connections to exit immediately
            let _ = session.shutdown_tx.send(true);

            for task in session.tasks {
                task.abort();
            }
            if let Some(mut child) = session.server_child.take() {
                let _ = child.kill().await;
            }
            remove_forward(
                &session.adb_path,
                &session.info.serial,
                session.local_forward_port,
            )
            .await;

            if !due_to_overheat {
                let reason = if expected_session_id.is_some() {
                    "stream_ended"
                } else {
                    "user_stopped"
                };
                let _ = self
                    .app
                    .emit("mirror-stopped", serde_json::json!({ "reason": reason }));
            }
        }
    }
}

fn pick_free_local_port() -> Result<u16, String> {
    let listener = std::net::TcpListener::bind("127.0.0.1:0")
        .map_err(|e| format!("无法分配本地转发端口: {e}"))?;
    let port = listener
        .local_addr()
        .map_err(|e| format!("无法读取端口: {e}"))?
        .port();
    drop(listener);
    Ok(port)
}

async fn connect_scrcpy_sockets(
    port: u16,
    child: &mut Child,
    last_err_line: &Arc<Mutex<String>>,
) -> Result<(TcpStream, TcpStream, MirrorMetaMessage), String> {
    let addr = format!("127.0.0.1:{port}");
    let deadline = tokio::time::Instant::now() + Duration::from_secs(6);

    loop {
        if let Ok(Some(status)) = child.try_wait() {
            let detail = last_err_line.lock().await.clone();
            let suffix = if detail.is_empty() {
                String::new()
            } else {
                format!("：{detail}")
            };
            return Err(format!("scrcpy-server 提前退出（{status}）{suffix}"));
        }

        if let Ok(mut video_stream) = TcpStream::connect(&addr).await {
            let mut dummy = [0u8; 1];
            match tokio::time::timeout(
                Duration::from_millis(800),
                video_stream.read_exact(&mut dummy),
            )
            .await
            {
                Ok(Ok(_)) => {
                    let control_stream =
                        tokio::time::timeout(Duration::from_secs(3), TcpStream::connect(&addr))
                            .await
                            .map_err(|_| "连接 scrcpy 控制通道超时".to_string())?
                            .map_err(|e| format!("连接 scrcpy 控制通道失败: {e}"))?;

                    let mut name_buf = [0u8; 64];
                    tokio::time::timeout(
                        Duration::from_secs(3),
                        video_stream.read_exact(&mut name_buf),
                    )
                    .await
                    .map_err(|_| "读取手机设备名超时".to_string())?
                    .map_err(|e| format!("读取手机设备名失败: {e}"))?;

                    let end = name_buf.iter().position(|&b| b == 0).unwrap_or(64);
                    let device_name = String::from_utf8_lossy(&name_buf[..end]).trim().to_string();

                    let mut codec_meta = [0u8; 12];
                    tokio::time::timeout(
                        Duration::from_secs(3),
                        video_stream.read_exact(&mut codec_meta),
                    )
                    .await
                    .map_err(|_| "读取视频编解码元数据超时".to_string())?
                    .map_err(|e| format!("读取视频编解码元数据失败: {e}"))?;

                    let codec_id = u32::from_be_bytes([
                        codec_meta[0],
                        codec_meta[1],
                        codec_meta[2],
                        codec_meta[3],
                    ]);
                    let width = u32::from_be_bytes([
                        codec_meta[4],
                        codec_meta[5],
                        codec_meta[6],
                        codec_meta[7],
                    ]);
                    let height = u32::from_be_bytes([
                        codec_meta[8],
                        codec_meta[9],
                        codec_meta[10],
                        codec_meta[11],
                    ]);

                    let codec = match codec_id {
                        0x6832_3634 => "h264".to_string(),
                        0x6832_3635 => "h265".to_string(),
                        other => format!("0x{other:08x}"),
                    };

                    info!("scrcpy connected: {device_name} ({codec} {width}x{height})");

                    return Ok((
                        video_stream,
                        control_stream,
                        MirrorMetaMessage {
                            device_name,
                            codec,
                            width,
                            height,
                        },
                    ));
                }
                _ => {
                    drop(video_stream);
                }
            }
        }

        if tokio::time::Instant::now() >= deadline {
            return Err("连接 scrcpy-server 超时（请确认手机已允许 USB/无线调试授权）".to_string());
        }
        tokio::time::sleep(Duration::from_millis(120)).await;
    }
}

async fn handle_bridge_ws(
    ws: WebSocketUpgrade,
    Query(query): Query<BridgeQuery>,
    State(state): State<Arc<BridgeState>>,
) -> impl IntoResponse {
    if query.token != state.token {
        return StatusCode::UNAUTHORIZED.into_response();
    }
    ws.on_upgrade(move |socket| run_bridge_socket(socket, state))
}

async fn wait_shutdown(rx: &mut watch::Receiver<bool>) {
    let _ = rx.wait_for(|&v| v).await;
}

async fn run_bridge_socket(socket: WebSocket, state: Arc<BridgeState>) {
    let mut send_shutdown = state.shutdown_rx.clone();
    let mut recv_shutdown = state.shutdown_rx.clone();
    if *recv_shutdown.borrow() {
        return;
    }

    let (mut ws_tx, mut ws_rx) = socket.split();

    // Replay cached metadata -> SPS/PPS/VPS config -> latest keyframe for instant <50ms first frame
    if let Some(meta) = state.cached_meta.lock().await.clone() {
        if ws_tx.send(Message::Binary(meta)).await.is_err() {
            return;
        }
    }
    if let Some(cfg) = state.cached_config.lock().await.clone() {
        if ws_tx.send(Message::Binary(cfg)).await.is_err() {
            return;
        }
    }
    if let Some(key) = state.cached_keyframe.lock().await.clone() {
        if ws_tx.send(Message::Binary(key)).await.is_err() {
            return;
        }
    }

    let mut video_rx = state.video_tx.subscribe();
    let send_task = tokio::spawn(async move {
        loop {
            tokio::select! {
                _ = wait_shutdown(&mut send_shutdown) => break,
                res = video_rx.recv() => {
                    match res {
                        Ok(frame) => {
                            if ws_tx.send(Message::Binary(frame)).await.is_err() {
                                break;
                            }
                        }
                        Err(broadcast::error::RecvError::Lagged(_)) => {
                            continue;
                        }
                        Err(broadcast::error::RecvError::Closed) => break,
                    }
                }
            }
        }
        let _ = ws_tx.close().await;
    });

    loop {
        tokio::select! {
            _ = wait_shutdown(&mut recv_shutdown) => break,
            msg_opt = ws_rx.next() => {
                match msg_opt {
                    Some(Ok(Message::Text(text))) => {
                        if let Ok(cmd) = serde_json::from_str::<MirrorControlCommand>(&text) {
                            let seq = state.clipboard_seq.fetch_add(1, Ordering::Relaxed);
                            let uhid = state.use_uhid.load(Ordering::Relaxed);
                            for packet in encode_control_commands(cmd, seq, uhid) {
                                tokio::select! {
                                    _ = wait_shutdown(&mut recv_shutdown) => return,
                                    res = state.control_tx.send(packet) => {
                                        if res.is_err() {
                                            return;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                    _ => {}
                }
            }
        }
    }

    send_task.abort();
}
