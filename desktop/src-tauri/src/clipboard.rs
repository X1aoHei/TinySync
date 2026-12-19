use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::Utc;
use sha2::{Digest, Sha256};
use tauri::Emitter;
use tokio::sync::Mutex;
use tracing::warn;
use uuid::Uuid;

use crate::files::{build_rgba_preview_data_url, remove_temp_paths, OfferedFile};
use crate::protocol::{
    ChatMessageDto, ClipboardImagePayload, ClipboardTextPayload, WsEnvelope,
    AUTO_DOWNLOAD_LIMIT_BYTES,
};
use crate::server::ServerState;

const POLL_INTERVAL: Duration = Duration::from_millis(400);
const ECHO_SUPPRESS_WINDOW: Duration = Duration::from_millis(3000);
const INLINE_HASH_THRESHOLD: usize = 64 * 1024;

#[cfg(windows)]
#[link(name = "user32")]
extern "system" {
    fn GetClipboardSequenceNumber() -> u32;
}

#[cfg(windows)]
fn clipboard_sequence_number() -> Option<u32> {
    Some(unsafe { GetClipboardSequenceNumber() })
}

#[cfg(not(windows))]
fn clipboard_sequence_number() -> Option<u32> {
    None
}

enum ClipboardSnapshot {
    Text {
        text: String,
        hash: String,
    },
    Image {
        width: u32,
        height: u32,
        rgba: Vec<u8>,
        hash: String,
    },
}

enum ClipboardReadResult {
    Snapshot(ClipboardSnapshot),
    Empty,
    Unavailable,
}

/// Echo-suppression guard to prevent infinite clipboard loops when writing remote content locally.
#[derive(Default)]
pub struct EchoGuard {
    last_remote_hash: Option<String>,
    suppress_until: Option<Instant>,
}

impl EchoGuard {
    pub fn record_remote_hash(&mut self, hash: String) {
        self.last_remote_hash = Some(hash);
        self.suppress_until = Some(Instant::now() + ECHO_SUPPRESS_WINDOW);
    }

    pub fn should_suppress_hash(&self, hash: &str) -> bool {
        if let (Some(recorded), Some(until)) = (&self.last_remote_hash, self.suppress_until) {
            if Instant::now() <= until && recorded == hash {
                return true;
            }
        }
        false
    }
}

pub fn hash_text(text: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(text.as_bytes());
    hex::encode(hasher.finalize())
}

/// Hashes small texts inline and only offloads payloads larger than 64 KB to `spawn_blocking`.
pub async fn hash_text_async(text: &str) -> Result<String, String> {
    if text.len() > INLINE_HASH_THRESHOLD {
        let owned = text.to_string();
        tokio::task::spawn_blocking(move || hash_text(&owned))
            .await
            .map_err(|e| e.to_string())
    } else {
        Ok(hash_text(text))
    }
}

pub fn hash_image(width: u32, height: u32, rgba: &[u8]) -> String {
    let mut hasher = Sha256::new();
    hasher.update(width.to_le_bytes());
    hasher.update(height.to_le_bytes());
    hasher.update(rgba);
    hex::encode(hasher.finalize())
}

async fn read_local_clipboard() -> ClipboardReadResult {
    tokio::task::spawn_blocking(|| {
        let Ok(mut clipboard) = arboard::Clipboard::new() else {
            return ClipboardReadResult::Unavailable;
        };
        if let Ok(text) = clipboard.get_text() {
            if !text.is_empty() {
                let hash = hash_text(&text);
                return ClipboardReadResult::Snapshot(ClipboardSnapshot::Text { text, hash });
            }
        }
        if let Ok(img) = clipboard.get_image() {
            if img.width > 0 && img.height > 0 && !img.bytes.is_empty() {
                if let (Ok(width), Ok(height)) =
                    (u32::try_from(img.width), u32::try_from(img.height))
                {
                    let rgba = img.bytes.into_owned();
                    let hash = hash_image(width, height, &rgba);
                    return ClipboardReadResult::Snapshot(ClipboardSnapshot::Image {
                        width,
                        height,
                        rgba,
                        hash,
                    });
                }
            }
        }
        ClipboardReadResult::Empty
    })
    .await
    .unwrap_or(ClipboardReadResult::Unavailable)
}

async fn save_rgba_and_build_preview(
    file_id: String,
    width: u32,
    height: u32,
    rgba: Vec<u8>,
) -> Result<(PathBuf, u64, Option<String>), String> {
    tokio::task::spawn_blocking(move || {
        let clip_dir = std::env::temp_dir().join("tinysync_clip");
        std::fs::create_dir_all(&clip_dir).map_err(|e| e.to_string())?;
        let file_path = clip_dir.join(format!("{file_id}.png"));
        {
            let file = std::fs::File::create(&file_path).map_err(|e| e.to_string())?;
            let writer = std::io::BufWriter::new(file);
            let encoder = image::codecs::png::PngEncoder::new_with_quality(
                writer,
                image::codecs::png::CompressionType::Fast,
                image::codecs::png::FilterType::Sub,
            );
            image::ImageEncoder::write_image(
                encoder,
                &rgba,
                width,
                height,
                image::ExtendedColorType::Rgba8,
            )
            .map_err(|e| e.to_string())?;
        }
        let size = std::fs::metadata(&file_path)
            .map_err(|e| e.to_string())?
            .len();
        let preview_data_url = build_rgba_preview_data_url(width, height, rgba);
        Ok((file_path, size, preview_data_url))
    })
    .await
    .map_err(|e| e.to_string())?
}

pub async fn write_local_clipboard_text(
    guard: &Arc<Mutex<EchoGuard>>,
    text: &str,
) -> Result<(), String> {
    let hash = hash_text_async(text).await?;
    {
        let mut g = guard.lock().await;
        g.record_remote_hash(hash);
    }
    let text_owned = text.to_string();
    tokio::task::spawn_blocking(move || {
        let mut clipboard = arboard::Clipboard::new().map_err(|e| e.to_string())?;
        clipboard
            .set_text(text_owned)
            .map_err(|e| e.to_string())
    })
    .await
    .map_err(|e| e.to_string())?
}

/// Background task that polls Windows clipboard text and images every 400ms while a session is
/// connected and `auto_clipboard_sync` is enabled, enforcing EchoGuard suppression.
/// Parks on `session_notify` with zero wakeups while idle.
pub async fn spawn_clipboard_watcher(state: Arc<ServerState>) {
    let mut was_active = false;
    let mut last_seq_num: Option<u32> = None;
    let mut last_seen_text_hash: Option<String> = None;
    let mut last_seen_image_hash: Option<String> = None;

    loop {
        let notified = state.session_notify.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();

        let auto_enabled = state.auto_clipboard_sync.load(Ordering::Acquire);
        let ws_tx = {
            let guard = state.active_session.lock().await;
            guard.as_ref().and_then(|s| s.tx.clone())
        };

        let is_active = auto_enabled && ws_tx.is_some();
        if !is_active {
            was_active = false;
            last_seq_num = None;
            last_seen_text_hash = None;
            last_seen_image_hash = None;
            notified.await;
            continue;
        }

        if was_active {
            tokio::select! {
                _ = tokio::time::sleep(POLL_INTERVAL) => {}
                _ = notified => continue,
            }
        }

        // Snapshot current clipboard state on activation so pre-existing content is not auto-sent.
        if !was_active {
            was_active = true;
            if let Some(seq) = clipboard_sequence_number() {
                last_seq_num = Some(seq);
            } else {
                match read_local_clipboard().await {
                    ClipboardReadResult::Snapshot(ClipboardSnapshot::Text { hash, .. }) => {
                        last_seen_text_hash = Some(hash);
                    }
                    ClipboardReadResult::Snapshot(ClipboardSnapshot::Image { hash, .. }) => {
                        last_seen_image_hash = Some(hash);
                    }
                    ClipboardReadResult::Empty | ClipboardReadResult::Unavailable => {}
                }
            }
            continue;
        }

        // Zero-copy Windows clipboard gate: skip tick if sequence number has not changed.
        let current_seq = clipboard_sequence_number();
        if let Some(seq) = current_seq {
            if last_seq_num == Some(seq) {
                continue;
            }
        }

        let snapshot = match read_local_clipboard().await {
            ClipboardReadResult::Snapshot(s) => {
                if let Some(seq) = current_seq {
                    last_seq_num = Some(seq);
                }
                s
            }
            ClipboardReadResult::Empty => {
                if let Some(seq) = current_seq {
                    last_seq_num = Some(seq);
                }
                continue;
            }
            ClipboardReadResult::Unavailable => {
                // Clipboard temporarily locked by another app; retry on next tick.
                continue;
            }
        };

        match snapshot {
            ClipboardSnapshot::Text { text, hash } => {
                if last_seen_text_hash.as_deref() == Some(hash.as_str()) {
                    continue;
                }
                last_seen_text_hash = Some(hash.clone());

                if state.echo_guard.lock().await.should_suppress_hash(&hash) {
                    continue;
                }

                let now = Utc::now().timestamp_millis();
                let msg_id = Uuid::new_v4().to_string();
                let env = WsEnvelope {
                    id: msg_id.clone(),
                    msg_type: "clipboard.text".to_string(),
                    timestamp: now,
                    payload: match serde_json::to_value(ClipboardTextPayload {
                        text: text.clone(),
                        source: "auto".to_string(),
                    }) {
                        Ok(v) => v,
                        Err(_) => continue,
                    },
                };

                if let (Some(tx), Ok(raw)) = (ws_tx, serde_json::to_string(&env)) {
                    if tx.send(raw).is_ok() {
                        let _ = state.app.emit(
                            "chat-message",
                            ChatMessageDto {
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
                            },
                        );
                    }
                }
            }
            ClipboardSnapshot::Image {
                width,
                height,
                rgba,
                hash,
            } => {
                if last_seen_image_hash.as_deref() == Some(hash.as_str()) {
                    continue;
                }
                last_seen_image_hash = Some(hash);

                let file_id = Uuid::new_v4().to_string();
                let (file_path, size, preview_data_url) =
                    match save_rgba_and_build_preview(file_id.clone(), width, height, rgba).await {
                        Ok(res) => res,
                        Err(err) => {
                            warn!("Failed to encode clipboard image to PNG: {err}");
                            continue;
                        }
                    };

                let now = Utc::now();
                let timestamp = now.timestamp_millis();
                let file_name = format!("screenshot_{}.png", now.format("%Y%m%d_%H%M%S"));
                let msg_id = Uuid::new_v4().to_string();
                let auto_download = size <= AUTO_DOWNLOAD_LIMIT_BYTES;

                let evicted = state
                    .file_registry
                    .lock()
                    .await
                    .register_offered(OfferedFile {
                        file_id: file_id.clone(),
                        path: file_path,
                        name: file_name.clone(),
                        mime: "image/png".to_string(),
                        is_temp: true,
                    });
                remove_temp_paths(evicted).await;

                let env = WsEnvelope {
                    id: msg_id.clone(),
                    msg_type: "clipboard.image".to_string(),
                    timestamp,
                    payload: match serde_json::to_value(ClipboardImagePayload {
                        file_id: file_id.clone(),
                        mime: "image/png".to_string(),
                        size,
                        width,
                        height,
                    }) {
                        Ok(v) => v,
                        Err(_) => continue,
                    },
                };

                if let (Some(tx), Ok(raw)) = (ws_tx, serde_json::to_string(&env)) {
                    if tx.send(raw).is_ok() {
                        let _ = state.app.emit(
                            "chat-message",
                            ChatMessageDto {
                                id: msg_id,
                                direction: "outgoing".to_string(),
                                kind: "image".to_string(),
                                timestamp,
                                text: None,
                                file_id: Some(file_id),
                                file_name: Some(file_name),
                                file_size: Some(size),
                                auto_download: Some(auto_download),
                                transfer_state: Some("pending".to_string()),
                                transferred_bytes: Some(0),
                                saved_path: None,
                                preview_data_url,
                            },
                        );
                    }
                }
            }
        }
    }
}
