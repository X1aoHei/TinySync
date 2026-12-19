export type TransferState =
  | "pending"
  | "downloading"
  | "paused_user"
  | "paused_overheat"
  | "preview_ready"
  | "completed"
  | "cancelled"
  | "error";

export interface LocalServerInfo {
  deviceId: string;
  deviceName: string;
  localIp: string;
  httpsPort: number;
  udpPort: number;
  certFingerprint: string;
  qrPayload: string;
}

export interface PendingHandshake {
  requestId: string;
  deviceId: string;
  deviceName: string;
  sasCode: string;
}

export interface ConnectedPeer {
  deviceId: string;
  deviceName: string;
  connectedAt: number;
  temperatureC?: number;
  overheatPaused: boolean;
  peerIp?: string;
}

export interface ChatMessage {
  id: string;
  direction: "outgoing" | "incoming";
  kind: "text" | "image" | "file" | "system";
  timestamp: number;
  text?: string;
  fileId?: string;
  fileName?: string;
  fileSize?: number;
  autoDownload?: boolean;
  transferState?: TransferState;
  transferredBytes?: number;
  savedPath?: string;
  previewDataUrl?: string;
}

export interface FileStatusUpdate {
  fileId: string;
  state: TransferState;
  transferredBytes: number;
  temperatureC?: number;
}

export interface FileProgressEvent {
  fileId: string;
  state: TransferState;
  transferredBytes: number;
  totalBytes: number;
  savedPath?: string;
  previewDataUrl?: string;
}
