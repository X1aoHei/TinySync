use std::sync::Arc;
use std::time::Duration;
use tokio::net::UdpSocket;
use tracing::{info, warn};

use crate::protocol::{BeaconPacket, PROTOCOL_VERSION};
use crate::server::ServerState;

/// Periodically broadcasts a LAN discovery beacon over UDP so Android devices can find this PC.
/// Pauses broadcasting while a session is active.
pub async fn spawn_udp_beacon(
    state: Arc<ServerState>,
    device_id: String,
    device_name: String,
    https_port: u16,
    udp_port: u16,
    cert_fingerprint: String,
) {
    let packet = BeaconPacket {
        protocol: PROTOCOL_VERSION.to_string(),
        kind: "beacon".to_string(),
        device_id,
        device_name,
        platform: "windows".to_string(),
        https_port,
        cert_fingerprint,
    };

    let payload = match serde_json::to_vec(&packet) {
        Ok(bytes) => bytes,
        Err(err) => {
            warn!("Failed to serialize UDP beacon: {err}");
            return;
        }
    };

    let socket = match UdpSocket::bind("0.0.0.0:0").await {
        Ok(s) => s,
        Err(err) => {
            warn!("Failed to bind UDP beacon socket: {err}");
            return;
        }
    };

    if let Err(err) = socket.set_broadcast(true) {
        warn!("Failed to enable UDP broadcast: {err}");
        return;
    }

    let target = format!("255.255.255.255:{udp_port}");
    info!("UDP discovery beacon broadcasting to {target}");

    loop {
        let notified = state.session_notify.notified();
        tokio::pin!(notified);
        notified.as_mut().enable();

        if state.active_session.lock().await.is_some() {
            notified.await;
            continue;
        }

        if let Err(err) = socket.send_to(&payload, &target).await {
            warn!("UDP beacon send error: {err}");
        }

        tokio::select! {
            _ = tokio::time::sleep(Duration::from_secs(3)) => {}
            _ = notified => {}
        }
    }
}
