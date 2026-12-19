use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

pub const PROTOCOL_VERSION: &str = "tinysync/1";
pub const DEFAULT_UDP_PORT: u16 = 45888;
pub const DEFAULT_HTTPS_PORT: u16 = 45889;
pub const AUTO_DOWNLOAD_LIMIT_BYTES: u64 = 50 * 1024 * 1024; // 50 MB

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BeaconPacket {
    pub protocol: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub device_id: String,
    pub device_name: String,
    pub platform: String,
    pub https_port: u16,
    pub cert_fingerprint: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HandshakeRequest {
    pub device_id: String,
    pub device_name: String,
    pub client_nonce: String,
    pub qr_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HandshakeResponse {
    pub accepted: bool,
    pub server_nonce: String,
    pub sas_code: String,
    pub session_token: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WsEnvelope {
    pub id: String,
    #[serde(rename = "type")]
    pub msg_type: String,
    pub timestamp: i64,
    pub payload: serde_json::Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardTextPayload {
    pub text: String,
    pub source: String, // "auto" | "manual"
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ClipboardImagePayload {
    pub file_id: String,
    pub mime: String,
    pub size: u64,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileOfferPayload {
    pub file_id: String,
    pub name: String,
    pub size: u64,
    pub mime: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub sha256: Option<String>,
    pub auto_download: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileStatusPayload {
    pub file_id: String,
    pub state: String, // "pending" | "downloading" | "paused_user" | "paused_overheat" | "completed" | "cancelled" | "error"
    pub transferred_bytes: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub temperature_c: Option<f32>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FileProgressEvent {
    pub file_id: String,
    pub state: String,
    pub transferred_bytes: u64,
    pub total_bytes: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub saved_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub preview_data_url: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ThermalPausePayload {
    pub temperature_c: f32,
    pub threshold_c: f32,
    pub reason: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalServerInfo {
    pub device_id: String,
    pub device_name: String,
    pub local_ip: String,
    pub https_port: u16,
    pub udp_port: u16,
    pub cert_fingerprint: String,
    pub qr_payload: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PendingHandshakeEvent {
    pub request_id: String,
    pub device_id: String,
    pub device_name: String,
    pub sas_code: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectedPeerEvent {
    pub device_id: String,
    pub device_name: String,
    pub connected_at: i64,
    pub temperature_c: Option<f32>,
    pub overheat_paused: bool,
    pub peer_ip: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ChatMessageDto {
    pub id: String,
    pub direction: String, // "outgoing" | "incoming"
    pub kind: String,      // "text" | "image" | "file" | "system"
    pub timestamp: i64,
    pub text: Option<String>,
    pub file_id: Option<String>,
    pub file_name: Option<String>,
    pub file_size: Option<u64>,
    pub auto_download: Option<bool>,
    pub transfer_state: Option<String>,
    pub transferred_bytes: Option<u64>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub saved_path: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub preview_data_url: Option<String>,
}

/// Computes a 4-digit SAS verification code shared by both PC and Android.
pub fn compute_sas_code(cert_fingerprint: &str, client_nonce: &str, server_nonce: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(cert_fingerprint.as_bytes());
    hasher.update(client_nonce.as_bytes());
    hasher.update(server_nonce.as_bytes());
    let digest = hasher.finalize();
    let num = u16::from_be_bytes([digest[0], digest[1]]) % 10000;
    format!("{:04}", num)
}
