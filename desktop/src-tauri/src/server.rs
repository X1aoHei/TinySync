use std::collections::{HashMap, HashSet};
use std::net::SocketAddr;
use std::sync::atomic::AtomicBool;
use std::sync::Arc;
use std::time::Duration;

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{ConnectInfo, DefaultBodyLimit, Query, State};
use axum::http::StatusCode;
use axum::response::IntoResponse;
use axum::routing::{get, head, post};
use axum::{Json, Router};
use axum_server::tls_rustls::RustlsConfig;
use chrono::Utc;
use futures_util::{SinkExt, StreamExt};
use serde::Deserialize;
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::{mpsc, oneshot, Mutex, Notify};
use tracing::{info, warn};
use uuid::Uuid;

use crate::clipboard::{write_local_clipboard_text, EchoGuard};
use crate::files::{
    clear_registry_and_cleanup, handle_download_file, handle_upload_head, handle_upload_put,
    is_image_file, FileRegistry, UploadMeta,
};
use crate::protocol::{
    compute_sas_code, ChatMessageDto, ClipboardTextPayload, ConnectedPeerEvent, FileOfferPayload,
    FileStatusPayload, HandshakeRequest, HandshakeResponse, PendingHandshakeEvent,
    ThermalPausePayload, WsEnvelope,
};
use crate::tls::EphemeralTls;

const HANDSHAKE_WATCHDOG_TIMEOUT: Duration = Duration::from_secs(15);
const WS_PING_INTERVAL: Duration = Duration::from_secs(30);
const WS_READ_TIMEOUT: Duration = Duration::from_secs(65);

pub struct ActiveSession {
    pub device_id: String,
    pub device_name: String,
    pub token: String,
    pub tx: Option<mpsc::UnboundedSender<String>>,
    pub connected_at: i64,
    pub temperature_c: Option<f32>,
    pub overheat_paused: bool,
    pub peer_ip: Option<String>,
}

pub struct ServerState {
    pub app: AppHandle,
    pub cert_fingerprint: String,
    pub qr_token: String,
    pub auto_clipboard_sync: AtomicBool,
    pub session_notify: Notify,
    pub echo_guard: Arc<Mutex<EchoGuard>>,
    pub pending_handshakes: Mutex<HashMap<String, oneshot::Sender<bool>>>,
    pub active_session: Mutex<Option<ActiveSession>>,
    pub active_uploads: std::sync::Mutex<HashSet<String>>,
    pub file_registry: Mutex<FileRegistry>,
}

#[derive(Deserialize)]
struct WsQuery {
    token: String,
}

pub async fn start_https_server(
    port: u16,
    tls: EphemeralTls,
    state: Arc<ServerState>,
) -> Result<(), String> {
    let rustls_config = RustlsConfig::from_pem(tls.cert_pem, tls.key_pem)
        .await
        .map_err(|e| format!("TLS config error: {e}"))?;

    let app = Router::new()
        .route("/api/v1/health", get(|| async { "ok" }))
        .route("/api/v1/session/request", post(handle_session_request))
        .route("/api/v1/ws", get(handle_ws_upgrade))
        .route("/api/v1/files/{file_id}", get(handle_download_file))
        .route(
            "/api/v1/uploads/{file_id}",
            head(handle_upload_head)
                .put(handle_upload_put)
                .layer(DefaultBodyLimit::disable()),
        )
        .with_state(state);

    let addr = SocketAddr::from(([0, 0, 0, 0], port));
    info!("TinySync HTTPS/WSS server listening on https://{addr}");

    axum_server::bind_rustls(addr, rustls_config)
        .serve(app.into_make_service_with_connect_info::<SocketAddr>())
        .await
        .map_err(|e| format!("Server error: {e}"))
}

async fn handle_session_request(
    ConnectInfo(remote_addr): ConnectInfo<SocketAddr>,
    State(state): State<Arc<ServerState>>,
    Json(req): Json<HandshakeRequest>,
) -> impl IntoResponse {
    // 1v1 policy: reject if another session is currently active
    if state.active_session.lock().await.is_some() {
        return (
            StatusCode::CONFLICT,
            Json(HandshakeResponse {
                accepted: false,
                server_nonce: String::new(),
                sas_code: String::new(),
                session_token: None,
            }),
        );
    }

    let server_nonce = Uuid::new_v4().to_string();
    let sas_code = compute_sas_code(&state.cert_fingerprint, &req.client_nonce, &server_nonce);

    // If QR token matches, auto-approve; for discovery/manual requests wait for user approval
    let accepted = if req.qr_token.as_deref() == Some(state.qr_token.as_str()) {
        true
    } else {
        let request_id = Uuid::new_v4().to_string();
        let (tx, rx) = oneshot::channel::<bool>();
        state
            .pending_handshakes
            .lock()
            .await
            .insert(request_id.clone(), tx);

        let _ = state.app.emit(
            "handshake-request",
            PendingHandshakeEvent {
                request_id: request_id.clone(),
                device_id: req.device_id.clone(),
                device_name: req.device_name.clone(),
                sas_code: sas_code.clone(),
            },
        );

        let decision = tokio::time::timeout(std::time::Duration::from_secs(45), rx)
            .await
            .ok()
            .and_then(|r| r.ok())
            .unwrap_or(false);

        state.pending_handshakes.lock().await.remove(&request_id);
        decision
    };

    if accepted {
        let session_token = Uuid::new_v4().to_string();
        {
            let mut guard = state.active_session.lock().await;
            if guard.is_some() {
                return (
                    StatusCode::CONFLICT,
                    Json(HandshakeResponse {
                        accepted: false,
                        server_nonce: String::new(),
                        sas_code: String::new(),
                        session_token: None,
                    }),
                );
            }
            *guard = Some(ActiveSession {
                device_id: req.device_id,
                device_name: req.device_name,
                token: session_token.clone(),
                tx: None,
                connected_at: Utc::now().timestamp_millis(),
                temperature_c: None,
                overheat_paused: false,
                peer_ip: Some(remote_addr.ip().to_string()),
            });
        }
        state.session_notify.notify_waiters();

        let watchdog_state = Arc::clone(&state);
        let watchdog_token = session_token.clone();
        tokio::spawn(async move {
            tokio::time::sleep(HANDSHAKE_WATCHDOG_TIMEOUT).await;
            let cleared = {
                let mut guard = watchdog_state.active_session.lock().await;
                if guard
                    .as_ref()
                    .map(|s| s.token == watchdog_token && s.tx.is_none())
                    .unwrap_or(false)
                {
                    warn!("Clearing abandoned handshake session (WS not established within 15s)");
                    *guard = None;
                    true
                } else {
                    false
                }
            };
            if cleared {
                watchdog_state.session_notify.notify_waiters();
            }
        });

        (
            StatusCode::OK,
            Json(HandshakeResponse {
                accepted: true,
                server_nonce,
                sas_code,
                session_token: Some(session_token),
            }),
        )
    } else {
        (
            StatusCode::FORBIDDEN,
            Json(HandshakeResponse {
                accepted: false,
                server_nonce,
                sas_code,
                session_token: None,
            }),
        )
    }
}

async fn handle_ws_upgrade(
    ws: WebSocketUpgrade,
    Query(query): Query<WsQuery>,
    State(state): State<Arc<ServerState>>,
) -> impl IntoResponse {
    {
        let guard = state.active_session.lock().await;
        match guard.as_ref() {
            Some(s) if s.token == query.token => {
                if s.tx.is_some() {
                    return StatusCode::CONFLICT.into_response();
                }
            }
            _ => {
                return StatusCode::UNAUTHORIZED.into_response();
            }
        }
    }

    let token = query.token;
    ws.on_upgrade(move |socket| handle_ws_socket(socket, state, token))
}

async fn handle_ws_socket(socket: WebSocket, state: Arc<ServerState>, token: String) {
    let (mut ws_tx, mut ws_rx) = socket.split();
    let (out_tx, mut out_rx) = mpsc::unbounded_channel::<String>();

    let peer_event = {
        let mut guard = state.active_session.lock().await;
        if let Some(session) = guard.as_mut() {
            if session.token != token || session.tx.is_some() {
                return;
            }
            let now = Utc::now().timestamp_millis();
            session.tx = Some(out_tx);
            session.connected_at = now;
            Some(ConnectedPeerEvent {
                device_id: session.device_id.clone(),
                device_name: session.device_name.clone(),
                connected_at: now,
                temperature_c: session.temperature_c,
                overheat_paused: session.overheat_paused,
                peer_ip: session.peer_ip.clone(),
            })
        } else {
            return;
        }
    };

    if let Some(evt) = peer_event {
        state.session_notify.notify_waiters();
        let _ = state.app.emit("session-connected", evt);
    }

    let send_task = tokio::spawn(async move {
        let mut ping_ticker = tokio::time::interval_at(
            tokio::time::Instant::now() + WS_PING_INTERVAL,
            WS_PING_INTERVAL,
        );
        loop {
            tokio::select! {
                maybe_text = out_rx.recv() => {
                    let Some(text) = maybe_text else {
                        break;
                    };
                    if ws_tx.send(Message::Text(text.into())).await.is_err() {
                        break;
                    }
                }
                _ = ping_ticker.tick() => {
                    if ws_tx.send(Message::Ping(Default::default())).await.is_err() {
                        break;
                    }
                }
            }
        }
    });

    loop {
        match tokio::time::timeout(WS_READ_TIMEOUT, ws_rx.next()).await {
            Ok(Some(Ok(msg))) => {
                if let Message::Text(raw) = msg {
                    if !handle_incoming_envelope(&state, &raw).await {
                        break;
                    }
                } else if let Message::Close(_) = msg {
                    break;
                }
            }
            Ok(Some(Err(err))) => {
                warn!("WS read error: {err}");
                break;
            }
            Ok(None) => {
                break;
            }
            Err(_) => {
                warn!("WS read timeout (65s), closing unresponsive session");
                break;
            }
        }
    }

    send_task.abort();

    let should_cleanup = {
        let mut guard = state.active_session.lock().await;
        if guard.as_ref().map(|s| s.token == token) == Some(true) {
            *guard = None;
            true
        } else {
            false
        }
    };

    if should_cleanup {
        state.session_notify.notify_waiters();
        clear_registry_and_cleanup(&state.file_registry).await;
        let _ = state.app.emit("session-disconnected", ());
    }
}

/// Processes a single incoming WSS JSON envelope. Returns `false` if the session should close.
async fn handle_incoming_envelope(state: &Arc<ServerState>, raw: &str) -> bool {
    let env: WsEnvelope = match serde_json::from_str(raw) {
        Ok(e) => e,
        Err(err) => {
            warn!("Invalid WS envelope: {err}");
            return true;
        }
    };

    match env.msg_type.as_str() {
        "clipboard.text" => {
            if let Ok(payload) = serde_json::from_value::<ClipboardTextPayload>(env.payload) {
                let _ = write_local_clipboard_text(&state.echo_guard, &payload.text).await;
                let _ = state.app.emit(
                    "chat-message",
                    ChatMessageDto {
                        id: env.id,
                        direction: "incoming".to_string(),
                        kind: "text".to_string(),
                        timestamp: env.timestamp,
                        text: Some(payload.text),
                        file_id: None,
                        file_name: None,
                        file_size: None,
                        auto_download: None,
                        transfer_state: None,
                        transferred_bytes: None,
                        saved_path: None,
                        preview_data_url: None,
                    },
                );
            }
        }
        "file.offer" => {
            if let Ok(payload) = serde_json::from_value::<FileOfferPayload>(env.payload) {
                let is_image = is_image_file(Some(&payload.mime), &payload.name);
                state.file_registry.lock().await.register_upload(UploadMeta {
                    file_id: payload.file_id.clone(),
                    name: payload.name.clone(),
                    size: payload.size,
                    mime: payload.mime.clone(),
                });

                let _ = state.app.emit(
                    "chat-message",
                    ChatMessageDto {
                        id: env.id,
                        direction: "incoming".to_string(),
                        kind: if is_image {
                            "image".to_string()
                        } else {
                            "file".to_string()
                        },
                        timestamp: env.timestamp,
                        text: None,
                        file_id: Some(payload.file_id),
                        file_name: Some(payload.name),
                        file_size: Some(payload.size),
                        auto_download: Some(payload.auto_download),
                        transfer_state: Some("pending".to_string()),
                        transferred_bytes: Some(0),
                        saved_path: None,
                        preview_data_url: None,
                    },
                );
            }
        }
        "file.status" => {
            if let Ok(payload) = serde_json::from_value::<FileStatusPayload>(env.payload) {
                let overheat_paused = payload.state == "paused_overheat";
                if let Some(temp) = payload.temperature_c {
                    if let Some(session) = state.active_session.lock().await.as_mut() {
                        session.temperature_c = Some(temp);
                        session.overheat_paused = overheat_paused;
                    }
                    let _ = state.app.emit(
                        "peer-thermal-update",
                        serde_json::json!({
                            "temperatureC": temp,
                            "overheatPaused": overheat_paused,
                        }),
                    );
                } else if overheat_paused {
                    if let Some(session) = state.active_session.lock().await.as_mut() {
                        session.overheat_paused = true;
                    }
                }
                let _ = state.app.emit("file-status-update", payload);
            }
        }
        "thermal.pause" => {
            if let Ok(payload) = serde_json::from_value::<ThermalPausePayload>(env.payload) {
                if let Some(session) = state.active_session.lock().await.as_mut() {
                    session.temperature_c = Some(payload.temperature_c);
                    session.overheat_paused = true;
                }
                let _ = state.app.emit(
                    "peer-thermal-update",
                    serde_json::json!({
                        "temperatureC": payload.temperature_c,
                        "overheatPaused": true,
                    }),
                );
                if let Some(mirror_ctx) = state.app.try_state::<crate::mirror::MirrorContext>() {
                    let mgr = Arc::clone(&mirror_ctx.manager);
                    let temp = payload.temperature_c;
                    let threshold = payload.threshold_c;
                    tokio::spawn(async move {
                        mgr.handle_phone_overheat(temp, threshold).await;
                    });
                }
            }
        }
        "ping" => {
            let pong = WsEnvelope {
                id: Uuid::new_v4().to_string(),
                msg_type: "pong".to_string(),
                timestamp: Utc::now().timestamp_millis(),
                payload: serde_json::json!({}),
            };
            if let Ok(raw_pong) = serde_json::to_string(&pong) {
                if let Some(session) = state.active_session.lock().await.as_ref() {
                    if let Some(tx) = &session.tx {
                        let _ = tx.send(raw_pong);
                    }
                }
            }
        }
        "session.close" => {
            return false;
        }
        _ => {}
    }

    true
}
