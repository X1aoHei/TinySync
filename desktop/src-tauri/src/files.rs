use std::collections::{HashMap, HashSet, VecDeque};
use std::io::SeekFrom;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::{Duration, Instant};

use axum::body::Body;
use axum::extract::{Path as AxumPath, State};
use axum::http::{header, HeaderMap, HeaderName, HeaderValue, StatusCode};
use axum::response::{IntoResponse, Response};
use base64::Engine as _;
use chrono::Utc;
use futures_util::StreamExt;
use image::imageops::FilterType;
use tauri::Emitter;
use tokio::fs::{self, File, OpenOptions};
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWriteExt};
use tokio_util::io::ReaderStream;
use tracing::{info, warn};
use uuid::Uuid;

use crate::protocol::{ChatMessageDto, FileProgressEvent};
use crate::server::ServerState;

const STREAM_CHUNK_SIZE: usize = 64 * 1024; // 64 KB
const PROGRESS_EMIT_INTERVAL: Duration = Duration::from_millis(150);
const MAX_PREVIEW_DIM: u32 = 512;
const PREVIEW_JPEG_QUALITY: u8 = 75;
const MAX_STAGED_IMAGES: usize = 50;
const MAX_TEMP_OFFERED_FILES: usize = 50;

#[derive(Debug, Clone)]
pub struct OfferedFile {
    pub file_id: String,
    pub path: PathBuf,
    pub name: String,
    pub mime: String,
    pub is_temp: bool,
}

#[derive(Debug, Clone)]
pub struct UploadMeta {
    pub file_id: String,
    pub name: String,
    pub size: u64,
    pub mime: String,
}

#[derive(Debug, Clone)]
pub struct StagedFile {
    pub file_id: String,
    pub temp_path: PathBuf,
    pub name: String,
    pub size: u64,
}

struct UploadGuard<'a> {
    active_uploads: &'a std::sync::Mutex<HashSet<String>>,
    file_id: String,
}

impl<'a> UploadGuard<'a> {
    fn try_acquire(
        active_uploads: &'a std::sync::Mutex<HashSet<String>>,
        file_id: String,
    ) -> Option<Self> {
        let mut guard = active_uploads
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        if guard.insert(file_id.clone()) {
            Some(Self {
                active_uploads,
                file_id,
            })
        } else {
            None
        }
    }
}

impl Drop for UploadGuard<'_> {
    fn drop(&mut self) {
        let mut guard = self
            .active_uploads
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        guard.remove(&self.file_id);
    }
}

#[derive(Default)]
pub struct FileRegistry {
    pub offered_files: HashMap<String, OfferedFile>,
    pub upload_meta: HashMap<String, UploadMeta>,
    pub staged_images: HashMap<String, StagedFile>,
    temp_offered_order: VecDeque<String>,
    staged_order: VecDeque<String>,
}

impl FileRegistry {
    /// Registers an offered file and returns any evicted temp file paths to delete outside the lock.
    pub fn register_offered(&mut self, file: OfferedFile) -> Vec<PathBuf> {
        let mut evicted = Vec::new();
        let file_id = file.file_id.clone();
        let is_temp = file.is_temp;
        let new_path = file.path.clone();

        if let Some(prev) = self.offered_files.insert(file_id.clone(), file) {
            if prev.is_temp && prev.path != new_path {
                evicted.push(prev.path);
            }
        }

        if is_temp {
            self.temp_offered_order.retain(|id| id != &file_id);
            self.temp_offered_order.push_back(file_id);
            while self.temp_offered_order.len() > MAX_TEMP_OFFERED_FILES {
                if let Some(old_id) = self.temp_offered_order.pop_front() {
                    if let Some(old) = self.offered_files.remove(&old_id) {
                        if old.is_temp {
                            evicted.push(old.path);
                        }
                    }
                }
            }
        }

        evicted
    }

    pub fn get_offered(&self, file_id: &str) -> Option<OfferedFile> {
        self.offered_files.get(file_id).cloned()
    }

    pub fn register_upload(&mut self, meta: UploadMeta) {
        self.upload_meta.insert(meta.file_id.clone(), meta);
    }

    pub fn get_upload(&self, file_id: &str) -> Option<UploadMeta> {
        self.upload_meta.get(file_id).cloned()
    }

    pub fn remove_upload(&mut self, file_id: &str) {
        self.upload_meta.remove(file_id);
    }

    /// Registers a staged incoming file and returns any evicted temp file paths to delete outside the lock.
    pub fn register_staged(&mut self, staged: StagedFile) -> Vec<PathBuf> {
        let mut evicted = Vec::new();
        let file_id = staged.file_id.clone();
        let new_path = staged.temp_path.clone();

        if let Some(prev) = self.staged_images.insert(file_id.clone(), staged) {
            if prev.temp_path != new_path {
                evicted.push(prev.temp_path);
            }
        }

        self.staged_order.retain(|id| id != &file_id);
        self.staged_order.push_back(file_id);
        while self.staged_images.len() > MAX_STAGED_IMAGES {
            let Some(old_id) = self.staged_order.pop_front() else {
                break;
            };
            if let Some(old) = self.staged_images.remove(&old_id) {
                evicted.push(old.temp_path);
            }
        }

        evicted
    }

    pub fn remove_staged(&mut self, file_id: &str) -> Option<StagedFile> {
        self.staged_order.retain(|id| id != file_id);
        self.staged_images.remove(file_id)
    }

    /// Drains all registry maps and returns temp file paths to be deleted outside the lock.
    pub fn clear(&mut self) -> Vec<PathBuf> {
        let mut temp_paths = Vec::new();
        for (_, offered) in self.offered_files.drain() {
            if offered.is_temp {
                temp_paths.push(offered.path);
            }
        }
        self.upload_meta.clear();
        for (_, staged) in self.staged_images.drain() {
            temp_paths.push(staged.temp_path);
        }
        self.temp_offered_order.clear();
        self.staged_order.clear();
        temp_paths
    }
}

/// Deletes temporary files asynchronously outside any registry mutex.
pub async fn remove_temp_paths(paths: Vec<PathBuf>) {
    for path in paths {
        let _ = fs::remove_file(path).await;
    }
}

/// Clears the file registry under lock, then deletes drained temporary files outside the lock.
pub async fn clear_registry_and_cleanup(registry: &tokio::sync::Mutex<FileRegistry>) {
    let temp_paths = {
        let mut guard = registry.lock().await;
        guard.clear()
    };
    remove_temp_paths(temp_paths).await;
}

/// Removes stale temporary clipboard and preview staging directories.
pub fn sweep_temp_dirs() {
    let temp = std::env::temp_dir();
    for dir_name in ["tinysync_clip", "tinysync_preview"] {
        let dir = temp.join(dir_name);
        if dir.exists() {
            let _ = std::fs::remove_dir_all(&dir);
        }
    }
}

/// Returns the default Downloads\TinySync directory for received files.
pub fn get_downloads_dir() -> PathBuf {
    let base = std::env::var_os("USERPROFILE")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(PathBuf::from))
        .unwrap_or_else(std::env::temp_dir);
    base.join("Downloads").join("TinySync")
}

/// Ensures Downloads\TinySync exists and returns its path.
pub fn ensure_downloads_dir() -> Result<PathBuf, String> {
    let dir = get_downloads_dir();
    std::fs::create_dir_all(&dir).map_err(|e| format!("无法创建下载目录: {e}"))?;
    Ok(dir)
}

/// Returns the session-scoped temporary preview staging directory for incoming images.
pub fn get_preview_staging_dir() -> PathBuf {
    std::env::temp_dir().join("tinysync_preview")
}

/// Ensures the temporary preview staging directory exists and returns its path.
pub fn ensure_preview_staging_dir() -> Result<PathBuf, String> {
    let dir = get_preview_staging_dir();
    std::fs::create_dir_all(&dir).map_err(|e| format!("无法创建图片预览缓存目录: {e}"))?;
    Ok(dir)
}

/// Returns true if the MIME type or filename extension identifies a previewable image.
pub fn is_image_file(mime: Option<&str>, filename: &str) -> bool {
    if let Some(m) = mime {
        if m.trim().to_ascii_lowercase().starts_with("image/") {
            return true;
        }
    }
    let ext = Path::new(filename)
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_default();
    matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "webp" | "gif")
}

fn encode_preview_jpeg(img: image::DynamicImage) -> Option<String> {
    let preview = if img.width() > MAX_PREVIEW_DIM || img.height() > MAX_PREVIEW_DIM {
        img.resize(MAX_PREVIEW_DIM, MAX_PREVIEW_DIM, FilterType::Triangle)
    } else {
        img
    };

    let rgb = preview.to_rgb8();
    let mut jpeg_bytes = Vec::new();
    let mut encoder =
        image::codecs::jpeg::JpegEncoder::new_with_quality(&mut jpeg_bytes, PREVIEW_JPEG_QUALITY);
    encoder.encode_image(&rgb).ok()?;

    let encoded = base64::engine::general_purpose::STANDARD.encode(&jpeg_bytes);
    Some(format!("data:image/jpeg;base64,{encoded}"))
}

/// Reads an image file, scales it down to fit within 512px if larger, encodes as JPEG (q=75),
/// and returns a `data:image/jpeg;base64,...` data URL.
pub fn build_image_preview_data_url(path: &Path) -> Option<String> {
    let img = image::open(path).ok()?;
    encode_preview_jpeg(img)
}

/// Generates a 512px JPEG (q=75) preview data URL directly from an in-memory RGBA8 buffer.
pub fn build_rgba_preview_data_url(width: u32, height: u32, rgba: Vec<u8>) -> Option<String> {
    let img = image::RgbaImage::from_raw(width, height, rgba)?;
    encode_preview_jpeg(image::DynamicImage::ImageRgba8(img))
}

/// Moves a file across directories, falling back to copy + remove if `rename` crosses volumes.
pub async fn move_file(src: &Path, dst: &Path) -> std::io::Result<()> {
    match fs::rename(src, dst).await {
        Ok(()) => Ok(()),
        Err(_) => {
            fs::copy(src, dst).await?;
            let _ = fs::remove_file(src).await;
            Ok(())
        }
    }
}

fn sanitize_file_id(file_id: &str) -> Result<&str, StatusCode> {
    if file_id.is_empty()
        || file_id.len() > 128
        || !file_id
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_')
    {
        return Err(StatusCode::BAD_REQUEST);
    }
    Ok(file_id)
}

fn part_file_path(downloads_dir: &Path, file_id: &str) -> Result<PathBuf, StatusCode> {
    let safe_id = sanitize_file_id(file_id)?;
    Ok(downloads_dir.join(format!("{safe_id}.part")))
}

/// Strips path traversal components and Windows-forbidden filename characters.
pub fn sanitize_filename(raw: &str) -> String {
    let base_name = Path::new(raw)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or(raw);

    let cleaned: String = base_name
        .chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' => '_',
            c if c.is_control() => '_',
            _ => c,
        })
        .collect();

    let trimmed = cleaned.trim().trim_end_matches('.');
    if trimmed.is_empty() || trimmed == "." || trimmed == ".." {
        "received_file".to_string()
    } else {
        trimmed.to_string()
    }
}

/// Resolves a non-colliding file path inside `dir`, appending ` (1)`, ` (2)`, etc. when needed.
pub fn resolve_unique_path(dir: &Path, filename: &str) -> PathBuf {
    let candidate = dir.join(filename);
    if !candidate.exists() {
        return candidate;
    }

    let path = Path::new(filename);
    let stem = path
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("file");
    let ext = path.extension().and_then(|s| s.to_str());

    for idx in 1..=10_000u32 {
        let next_name = match ext {
            Some(e) if !e.is_empty() => format!("{stem} ({idx}).{e}"),
            _ => format!("{stem} ({idx})"),
        };
        let next_path = dir.join(next_name);
        if !next_path.exists() {
            return next_path;
        }
    }

    let fallback = match ext {
        Some(e) if !e.is_empty() => format!("{stem}_{}.{e}", Uuid::new_v4()),
        _ => format!("{stem}_{}", Uuid::new_v4()),
    };
    dir.join(fallback)
}

/// Lightweight MIME type detection from file extension.
pub fn guess_mime(path: &Path) -> String {
    let ext = path
        .extension()
        .and_then(|e| e.to_str())
        .map(|e| e.to_ascii_lowercase())
        .unwrap_or_default();

    match ext.as_str() {
        "png" => "image/png",
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "bmp" => "image/bmp",
        "svg" => "image/svg+xml",
        "mp4" => "video/mp4",
        "mkv" => "video/x-matroska",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "avi" => "video/x-msvideo",
        "mp3" => "audio/mpeg",
        "wav" => "audio/wav",
        "flac" => "audio/flac",
        "ogg" => "audio/ogg",
        "m4a" => "audio/mp4",
        "pdf" => "application/pdf",
        "txt" | "log" => "text/plain",
        "md" => "text/markdown",
        "json" => "application/json",
        "xml" => "application/xml",
        "csv" => "text/csv",
        "html" | "htm" => "text/html",
        "zip" => "application/zip",
        "7z" => "application/x-7z-compressed",
        "rar" => "application/vnd.rar",
        "tar" => "application/x-tar",
        "gz" => "application/gzip",
        "apk" => "application/vnd.android.package-archive",
        "doc" => "application/msword",
        "docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" => "application/vnd.ms-excel",
        "xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" => "application/vnd.ms-powerpoint",
        "pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        _ => "application/octet-stream",
    }
    .to_string()
}

fn ascii_content_disposition(filename: &str) -> String {
    let ascii_safe: String = filename
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || matches!(c, '.' | '-' | '_' | ' ') {
                c
            } else {
                '_'
            }
        })
        .collect();
    let trimmed = ascii_safe.trim();
    let fallback = if trimmed.is_empty() { "file" } else { trimmed };
    format!("attachment; filename=\"{fallback}\"")
}

async fn verify_bearer_token(state: &ServerState, headers: &HeaderMap) -> bool {
    let Some(auth) = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    else {
        return false;
    };
    let Some(token) = auth.strip_prefix("Bearer ") else {
        return false;
    };
    let guard = state.active_session.lock().await;
    guard.as_ref().map(|s| s.token == token).unwrap_or(false)
}

/// Parses an HTTP `Range` header (`bytes=<start>-`, `bytes=<start>-<end>`, `bytes=-<suffix>`).
fn parse_range_header(range_val: &str, file_size: u64) -> Result<(u64, u64), ()> {
    if file_size == 0 {
        return Err(());
    }
    let spec = range_val.trim().strip_prefix("bytes=").ok_or(())?;
    // Only single-range requests are supported for resumable downloads
    let first_range = spec.split(',').next().ok_or(())?.trim();
    let (start_str, end_str) = first_range.split_once('-').ok_or(())?;

    if start_str.is_empty() {
        // Suffix range: bytes=-<suffix_len>
        let suffix: u64 = end_str.trim().parse().map_err(|_| ())?;
        if suffix == 0 {
            return Err(());
        }
        let start = file_size.saturating_sub(suffix);
        Ok((start, file_size - 1))
    } else {
        let start: u64 = start_str.trim().parse().map_err(|_| ())?;
        if start >= file_size {
            return Err(());
        }
        let end = if end_str.trim().is_empty() {
            file_size - 1
        } else {
            let parsed_end: u64 = end_str.trim().parse().map_err(|_| ())?;
            parsed_end.min(file_size - 1)
        };
        if start > end {
            return Err(());
        }
        Ok((start, end))
    }
}

/// Parses an HTTP `Content-Range` header (`bytes <start>-<end>/<total>` or `bytes <start>-<end>/*`).
fn parse_content_range_header(val: &str) -> Result<(u64, u64, Option<u64>), ()> {
    let rest = val.trim().strip_prefix("bytes ").ok_or(())?;
    let (range_part, total_part) = rest.split_once('/').ok_or(())?;
    let (start_str, end_str) = range_part.split_once('-').ok_or(())?;
    let start: u64 = start_str.trim().parse().map_err(|_| ())?;
    let end: u64 = end_str.trim().parse().map_err(|_| ())?;
    if start > end {
        return Err(());
    }
    let total = if total_part.trim() == "*" {
        None
    } else {
        Some(total_part.trim().parse::<u64>().map_err(|_| ())?)
    };
    Ok((start, end, total))
}

/// `GET /api/v1/files/{file_id}` — streams an offered PC file to Android with full HTTP Range support.
pub async fn handle_download_file(
    AxumPath(file_id): AxumPath<String>,
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
) -> Response {
    if !verify_bearer_token(&state, &headers).await {
        return StatusCode::UNAUTHORIZED.into_response();
    }

    let Some(offered) = state.file_registry.lock().await.get_offered(&file_id) else {
        return StatusCode::NOT_FOUND.into_response();
    };

    let mut file = match File::open(&offered.path).await {
        Ok(f) => f,
        Err(err) => {
            warn!("Failed to open offered file {:?}: {err}", offered.path);
            return StatusCode::NOT_FOUND.into_response();
        }
    };

    let file_size = match file.metadata().await {
        Ok(meta) => meta.len(),
        Err(err) => {
            warn!("Failed to stat offered file {:?}: {err}", offered.path);
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };

    let disposition = ascii_content_disposition(&offered.name);

    if let Some(range_header) = headers.get(header::RANGE).and_then(|v| v.to_str().ok()) {
        match parse_range_header(range_header, file_size) {
            Ok((start, end)) => {
                if let Err(err) = file.seek(SeekFrom::Start(start)).await {
                    warn!("Seek error for {:?}: {err}", offered.path);
                    return StatusCode::INTERNAL_SERVER_ERROR.into_response();
                }

                let length = end - start + 1;
                let limited = file.take(length);
                let stream = ReaderStream::with_capacity(limited, STREAM_CHUNK_SIZE);

                Response::builder()
                    .status(StatusCode::PARTIAL_CONTENT)
                    .header(header::CONTENT_TYPE, offered.mime)
                    .header(header::ACCEPT_RANGES, "bytes")
                    .header(header::CONTENT_LENGTH, length.to_string())
                    .header(
                        header::CONTENT_RANGE,
                        format!("bytes {start}-{end}/{file_size}"),
                    )
                    .header(header::CONTENT_DISPOSITION, disposition)
                    .body(Body::from_stream(stream))
                    .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
            }
            Err(()) => Response::builder()
                .status(StatusCode::RANGE_NOT_SATISFIABLE)
                .header(header::ACCEPT_RANGES, "bytes")
                .header(header::CONTENT_RANGE, format!("bytes */{file_size}"))
                .body(Body::empty())
                .unwrap_or_else(|_| StatusCode::RANGE_NOT_SATISFIABLE.into_response()),
        }
    } else {
        let stream = ReaderStream::with_capacity(file, STREAM_CHUNK_SIZE);
        Response::builder()
            .status(StatusCode::OK)
            .header(header::CONTENT_TYPE, offered.mime)
            .header(header::ACCEPT_RANGES, "bytes")
            .header(header::CONTENT_LENGTH, file_size.to_string())
            .header(header::CONTENT_DISPOSITION, disposition)
            .body(Body::from_stream(stream))
            .unwrap_or_else(|_| StatusCode::INTERNAL_SERVER_ERROR.into_response())
    }
}

/// `HEAD /api/v1/uploads/{file_id}` — returns `X-Upload-Offset` for any existing `.part` file.
pub async fn handle_upload_head(
    AxumPath(file_id): AxumPath<String>,
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
) -> Response {
    if !verify_bearer_token(&state, &headers).await {
        return StatusCode::UNAUTHORIZED.into_response();
    }

    let staging_dir = get_preview_staging_dir();
    let part_path = match part_file_path(&staging_dir, &file_id) {
        Ok(p) => p,
        Err(status) => return status.into_response(),
    };

    let offset = fs::metadata(&part_path)
        .await
        .map(|m| m.len())
        .unwrap_or(0);

    let mut resp = StatusCode::OK.into_response();
    if let Ok(val) = HeaderValue::from_str(&offset.to_string()) {
        resp.headers_mut()
            .insert(HeaderName::from_static("x-upload-offset"), val);
    }
    resp
}

/// `PUT /api/v1/uploads/{file_id}` — streams incoming upload chunks into `.part` file and atomically renames on completion.
pub async fn handle_upload_put(
    AxumPath(file_id): AxumPath<String>,
    State(state): State<Arc<ServerState>>,
    headers: HeaderMap,
    body: Body,
) -> Response {
    if !verify_bearer_token(&state, &headers).await {
        return StatusCode::UNAUTHORIZED.into_response();
    }

    let staging_dir = match ensure_preview_staging_dir() {
        Ok(d) => d,
        Err(err) => {
            warn!("{err}");
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };

    let part_path = match part_file_path(&staging_dir, &file_id) {
        Ok(p) => p,
        Err(status) => return status.into_response(),
    };

    let Some(_upload_guard) = UploadGuard::try_acquire(&state.active_uploads, file_id.clone())
    else {
        return StatusCode::CONFLICT.into_response();
    };

    handle_upload_put_inner(&file_id, &state, headers, body, part_path).await
}

async fn handle_upload_put_inner(
    file_id: &str,
    state: &Arc<ServerState>,
    headers: HeaderMap,
    body: Body,
    part_path: PathBuf,
) -> Response {
    let upload_meta = state.file_registry.lock().await.get_upload(file_id);

    let content_range = match headers
        .get(header::CONTENT_RANGE)
        .and_then(|v| v.to_str().ok())
    {
        Some(raw) => match parse_content_range_header(raw) {
            Ok(parsed) => Some(parsed),
            Err(()) => return StatusCode::BAD_REQUEST.into_response(),
        },
        None => None,
    };

    let content_length = headers
        .get(header::CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.parse::<u64>().ok());

    let start_offset = content_range.map(|(s, _, _)| s).unwrap_or(0);
    let expected_total = content_range
        .and_then(|(_, _, total)| total)
        .or_else(|| upload_meta.as_ref().map(|m| m.size))
        .or(content_length);

    if content_range.is_some() {
        let current_len = fs::metadata(&part_path).await.map(|m| m.len()).unwrap_or(0);
        if start_offset > current_len {
            return StatusCode::RANGE_NOT_SATISFIABLE.into_response();
        }
    }

    let mut file = match OpenOptions::new()
        .create(true)
        .write(true)
        .open(&part_path)
        .await
    {
        Ok(f) => f,
        Err(err) => {
            warn!("Failed to open .part file {:?}: {err}", part_path);
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    };

    if content_range.is_none() {
        if let Err(err) = file.set_len(0).await {
            warn!("Failed to truncate .part file {:?}: {err}", part_path);
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }
    }

    if let Err(err) = file.seek(SeekFrom::Start(start_offset)).await {
        warn!("Failed to seek .part file {:?}: {err}", part_path);
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }

    let mut body_stream = body.into_data_stream();
    let mut written: u64 = 0;
    let mut last_emit: Option<Instant> = None;

    while let Some(chunk_res) = body_stream.next().await {
        match chunk_res {
            Ok(chunk) => {
                if let Err(err) = file.write_all(&chunk).await {
                    warn!("Failed writing chunk to {:?}: {err}", part_path);
                    let _ = file.flush().await;
                    return StatusCode::INTERNAL_SERVER_ERROR.into_response();
                }
                written += chunk.len() as u64;
                let current_offset = start_offset + written;

                let should_emit = last_emit
                    .map(|t| t.elapsed() >= PROGRESS_EMIT_INTERVAL)
                    .unwrap_or(true);
                if should_emit {
                    last_emit = Some(Instant::now());
                    let _ = state.app.emit(
                        "file-progress",
                        FileProgressEvent {
                            file_id: file_id.to_string(),
                            state: "downloading".to_string(),
                            transferred_bytes: current_offset,
                            total_bytes: expected_total.unwrap_or(current_offset),
                            saved_path: None,
                            preview_data_url: None,
                        },
                    );
                }
            }
            Err(err) => {
                // Client disconnected or aborted (e.g., thermal pause); keep .part file intact for resume
                warn!("Upload stream interrupted for {file_id}: {err}");
                let _ = file.flush().await;
                return StatusCode::BAD_REQUEST.into_response();
            }
        }
    }

    if let Err(err) = file.flush().await {
        warn!("Failed flushing .part file {:?}: {err}", part_path);
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    }
    // Drop handle before renaming on Windows
    drop(file);

    let current_offset = start_offset + written;
    let is_complete = match (content_range, expected_total) {
        (None, _) => true,
        (Some(_), Some(total)) => current_offset >= total,
        (Some(_), None) => false,
    };

    if is_complete {
        let raw_name = upload_meta
            .as_ref()
            .map(|m| m.name.as_str())
            .or_else(|| {
                headers
                    .get("x-file-name")
                    .and_then(|v| v.to_str().ok())
            })
            .unwrap_or(file_id);

        let mime_opt = upload_meta
            .as_ref()
            .map(|m| m.mime.as_str())
            .or_else(|| {
                headers
                    .get(header::CONTENT_TYPE)
                    .and_then(|v| v.to_str().ok())
            });

        let sanitized_name = sanitize_filename(raw_name);
        let is_image = is_image_file(mime_opt, &sanitized_name);

        let preview_dir = match ensure_preview_staging_dir() {
            Ok(d) => d,
            Err(err) => {
                warn!("{err}");
                return StatusCode::INTERNAL_SERVER_ERROR.into_response();
            }
        };
        let safe_id = match sanitize_file_id(file_id) {
            Ok(id) => id,
            Err(status) => return status.into_response(),
        };
        let staged_path = preview_dir.join(format!("{safe_id}_{sanitized_name}"));

        if let Err(err) = move_file(&part_path, &staged_path).await {
            warn!(
                "Failed to stage incoming file {:?} -> {:?}: {err}",
                part_path, staged_path
            );
            return StatusCode::INTERNAL_SERVER_ERROR.into_response();
        }

        let final_size = fs::metadata(&staged_path)
            .await
            .map(|m| m.len())
            .unwrap_or(current_offset);

        let preview_data_url = if is_image {
            let preview_path = staged_path.clone();
            tokio::task::spawn_blocking(move || build_image_preview_data_url(&preview_path))
                .await
                .ok()
                .flatten()
        } else {
            None
        };

        let evicted = {
            let mut registry = state.file_registry.lock().await;
            registry.remove_upload(file_id);
            registry.register_staged(StagedFile {
                file_id: file_id.to_string(),
                temp_path: staged_path.clone(),
                name: sanitized_name.clone(),
                size: final_size,
            })
        };
        remove_temp_paths(evicted).await;

        info!(
            "Incoming {} staged for manual save at {:?} ({final_size} bytes)",
            if is_image { "image" } else { "file" },
            staged_path
        );

        let _ = state.app.emit(
            "file-progress",
            FileProgressEvent {
                file_id: file_id.to_string(),
                state: "preview_ready".to_string(),
                transferred_bytes: final_size,
                total_bytes: final_size,
                saved_path: None,
                preview_data_url: preview_data_url.clone(),
            },
        );

        if upload_meta.is_none() {
            let _ = state.app.emit(
                "chat-message",
                ChatMessageDto {
                    id: Uuid::new_v4().to_string(),
                    direction: "incoming".to_string(),
                    kind: if is_image { "image" } else { "file" }.to_string(),
                    timestamp: Utc::now().timestamp_millis(),
                    text: None,
                    file_id: Some(file_id.to_string()),
                    file_name: Some(sanitized_name),
                    file_size: Some(final_size),
                    auto_download: Some(false),
                    transfer_state: Some("preview_ready".to_string()),
                    transferred_bytes: Some(final_size),
                    saved_path: None,
                    preview_data_url,
                },
            );
        }

        let payload = serde_json::json!({
            "fileId": file_id,
            "offset": final_size,
            "completed": true,
            "staged": true,
        });
        let mut resp = (StatusCode::OK, axum::Json(payload)).into_response();
        if let Ok(val) = HeaderValue::from_str(&final_size.to_string()) {
            resp.headers_mut()
                .insert(HeaderName::from_static("x-upload-offset"), val);
        }
        resp
    } else {
        let _ = state.app.emit(
            "file-progress",
            FileProgressEvent {
                file_id: file_id.to_string(),
                state: "downloading".to_string(),
                transferred_bytes: current_offset,
                total_bytes: expected_total.unwrap_or(current_offset),
                saved_path: None,
                preview_data_url: None,
            },
        );

        let payload = serde_json::json!({
            "fileId": file_id,
            "offset": current_offset,
            "completed": false,
        });
        let mut resp = (StatusCode::OK, axum::Json(payload)).into_response();
        if let Ok(val) = HeaderValue::from_str(&current_offset.to_string()) {
            resp.headers_mut()
                .insert(HeaderName::from_static("x-upload-offset"), val);
        }
        resp
    }
}
