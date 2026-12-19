export type QualityPreset = "original" | "clear" | "hd1080" | "eco";

export interface AdbDeviceInfo {
  serial: string;
  state: string;
  model: string;
  isWireless: boolean;
}

export interface MirrorSessionInfo {
  active: boolean;
  serial: string;
  deviceName: string;
  isWireless: boolean;
  codec: string;
  width: number;
  height: number;
  preset: QualityPreset;
  wsUrl: string;
  overheatPaused: boolean;
  cornerRadiusRatio: number;
}
