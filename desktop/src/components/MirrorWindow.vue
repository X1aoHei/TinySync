<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import { getCurrentWindow, LogicalSize } from "@tauri-apps/api/window";
import QRCode from "qrcode";
import {
  ArrowLeft,
  Camera,
  Circle,
  Flame,
  Loader2,
  Maximize2,
  MonitorOff,
  MonitorPlay,
  Pin,
  Power,
  RefreshCw,
  Smartphone,
  Square,
  Volume1,
  Volume2,
  Wifi,
} from "lucide-vue-next";
import type { AdbDeviceInfo, MirrorSessionInfo, QualityPreset } from "../types/mirror";
import type { ConnectedPeer } from "../types/protocol";

const textDecoder = new TextDecoder();

const devices = ref<AdbDeviceInfo[]>([]);
const selectedSerial = ref<string>("");
const preset = ref<QualityPreset>("clear");
const session = ref<MirrorSessionInfo | null>(null);
const loading = ref(false);
const errorMsg = ref<string | null>(null);
const isAlwaysOnTop = ref(true);
const screenPowerOff = ref(false);
const overheatBanner = ref<{ temperatureC: number; thresholdC: number } | null>(null);
const controlBlockedBanner = ref(false);
const uhidModeActive = ref(false);
const isDraggingFile = ref(false);
const isWindowHovered = ref(false);
const toastText = ref<string | null>(null);

const showChrome = computed(
  () =>
    !session.value ||
    isWindowHovered.value ||
    showWirelessPanel.value ||
    Boolean(overheatBanner.value) ||
    controlBlockedBanner.value
);
const touchRipple = ref<{ x: number; y: number; active: boolean } | null>(null);
let toastTimer: number | null = null;
let rippleTimer: number | null = null;

function showToast(msg: string, durationMs = 2400) {
  toastText.value = msg;
  if (toastTimer !== null) clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    toastText.value = null;
    toastTimer = null;
  }, durationMs);
}

function triggerTouchRipple(e: PointerEvent) {
  const container = canvasContainerRef.value;
  if (!container) return;
  const rect = container.getBoundingClientRect();
  touchRipple.value = {
    x: e.clientX - rect.left,
    y: e.clientY - rect.top,
    active: true,
  };
  if (rippleTimer !== null) clearTimeout(rippleTimer);
  rippleTimer = window.setTimeout(() => {
    touchRipple.value = null;
    rippleTimer = null;
  }, 280);
}

function formatDeviceLabel(d: AdbDeviceInfo): string {
  const name = d.model.toLowerCase().includes("sdk gphone") ? "Android 模拟器" : d.model;
  return `${name} (${d.isWireless ? "WiFi" : "USB"})`;
}

// Deduplicate same physical phone appearing as both `IP:Port` and `_adb-tls-connect._tcp`
const displayDevices = computed(() => {
  const seenWirelessModels = new Set<string>();
  const result: AdbDeviceInfo[] = [];
  // Prefer clean IP:Port entries over `_adb-tls-connect._tcp`
  const sorted = [...devices.value].sort((a, b) => {
    const aMdns = a.serial.includes("_adb-tls-connect") ? 1 : 0;
    const bMdns = b.serial.includes("_adb-tls-connect") ? 1 : 0;
    return aMdns - bMdns;
  });
  for (const d of sorted) {
    if (d.isWireless && !d.serial.startsWith("127.0.0.1:")) {
      const key = `${d.model}::${d.state}`;
      if (seenWirelessModels.has(key)) continue;
      seenWirelessModels.add(key);
    }
    result.push(d);
  }
  return result;
});

// Wireless ADB pairing drawer
const showWirelessPanel = ref(false);
const adbQrDataUrl = ref("");
const connectedPhoneIp = ref<string | null>(null);
const pairAddr = ref("");
const pairCode = ref("");
const connectAddr = ref("");
const wirelessMsg = ref<string | null>(null);

// Video & WebCodecs refs
const canvasContainerRef = ref<HTMLDivElement | null>(null);
const canvasRef = ref<HTMLCanvasElement | null>(null);
const imeInputRef = ref<HTMLInputElement | null>(null);
const videoWidth = ref(0);
const videoHeight = ref(0);
const containerWidth = ref(0);
const containerHeight = ref(0);
const fpsDisplay = ref(0);

const canvasStyle = computed(() => {
  const vw = videoWidth.value;
  const vh = videoHeight.value;
  const cw = containerWidth.value;
  const ch = containerHeight.value;
  if (vw <= 0 || vh <= 0 || cw <= 0 || ch <= 0) {
    return undefined;
  }
  const scale = Math.min(cw / vw, ch / vh);
  const drawW = Math.max(1, Math.floor(vw * scale));
  const drawH = Math.max(1, Math.floor(vh * scale));
  const ratio = session.value?.cornerRadiusRatio ?? 0;
  const radiusPx = ratio > 0 ? Math.round(Math.min(drawW, drawH) * ratio) : 0;
  return {
    width: `${drawW}px`,
    height: `${drawH}px`,
    borderRadius: radiusPx > 0 ? `${radiusPx}px` : "0px",
  };
});

let ws: WebSocket | null = null;
let decoder: VideoDecoder | null = null;
let canvasCtx: CanvasRenderingContext2D | null = null;
let cachedConfigBytes: Uint8Array | null = null;
let mergeScratch = new Uint8Array(0);
let pendingFrame: VideoFrame | null = null;
let renderRafId: number | null = null;
let cachedCanvasRect: DOMRect | null = null;
let pendingMove: { x: number; y: number; w: number; h: number } | null = null;
let pendingWheel: {
  x: number;
  y: number;
  w: number;
  h: number;
  hscroll: number;
  vscroll: number;
} | null = null;
let inputRafId: number | null = null;
let activeCodec = "h264";
let configuredWebCodec = "";
let needKeyframe = true;
let isPointerDown = false;
let isComposing = false;
let frameCounter = 0;
let fpsTimer: number | null = null;
let unmounted = false;
let resizeObserver: ResizeObserver | null = null;
const unlisteners: UnlistenFn[] = [];

const selectedDevice = computed(() =>
  devices.value.find((d) => d.serial === selectedSerial.value) ?? null
);

function parseAvcCodecFromAnnexB(data: Uint8Array): string | null {
  // Scan Annex-B start codes (0x000001 or 0x00000001) for SPS NAL unit (type 7: (byte & 0x1F) === 7)
  for (let i = 0; i < data.length - 6; i++) {
    let nalStart = -1;
    if (data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 1) {
      nalStart = i + 3;
    } else if (data[i] === 0 && data[i + 1] === 0 && data[i + 2] === 0 && data[i + 3] === 1) {
      nalStart = i + 4;
    }
    if (nalStart >= 0 && nalStart + 3 < data.length && (data[nalStart] & 0x1f) === 7) {
      const profile = data[nalStart + 1].toString(16).padStart(2, "0");
      const constraints = data[nalStart + 2].toString(16).padStart(2, "0");
      const level = data[nalStart + 3].toString(16).padStart(2, "0");
      return `avc1.${profile}${constraints}${level}`;
    }
  }
  return null;
}

async function prefillConnectedPhoneIp() {
  try {
    const peer = await invoke<ConnectedPeer | null>("get_active_session");
    const ip = peer?.peerIp;
    if (ip && !ip.startsWith("127.") && ip !== "::1") {
      connectedPhoneIp.value = ip;
      if (!pairAddr.value) pairAddr.value = `${ip}:`;
      if (!connectAddr.value) connectAddr.value = `${ip}:`;
    }
  } catch {
    // ignore
  }
}

async function startWirelessDiscovery() {
  try {
    const info = await invoke<{ serviceName: string; qrPayload: string }>(
      "start_adb_wireless_discovery",
      { preferredIp: connectedPhoneIp.value }
    );
    adbQrDataUrl.value = await QRCode.toDataURL(info.qrPayload, {
      width: 176,
      margin: 1,
      color: { dark: "#0f172a", light: "#ffffff" },
    });
  } catch (err) {
    console.warn("ADB mDNS discovery unavailable:", err);
  }
}

async function refreshDevices() {
  errorMsg.value = null;
  try {
    const list = await invoke<AdbDeviceInfo[]>("list_adb_devices");
    devices.value = list;
    const visible = displayDevices.value;
    const online = visible.find((d) => d.state === "device");
    if (online && (!selectedSerial.value || !visible.some((d) => d.serial === selectedSerial.value))) {
      selectedSerial.value = online.serial;
    }
  } catch (err) {
    errorMsg.value = String(err);
  }
}

async function toggleAlwaysOnTop() {
  isAlwaysOnTop.value = !isAlwaysOnTop.value;
  await getCurrentWindow().setAlwaysOnTop(isAlwaysOnTop.value).catch(() => {});
}

async function fitWindowToAspect(w: number, h: number) {
  if (w <= 0 || h <= 0) return;
  try {
    const win = getCurrentWindow();
    const isLandscape = w > h;
    // In immersive mode, top/bottom toolbars float over the screen on hover, so zero chrome height is needed
    const maxAvailH = Math.max(360, Math.floor((window.screen?.availHeight || 900) * 0.85));
    const maxAvailW = Math.max(360, Math.floor((window.screen?.availWidth || 1280) * 0.85));
    const targetLong = isLandscape ? Math.min(780, maxAvailW) : Math.min(760, maxAvailH);
    const scale = Math.min(targetLong / Math.max(w, h), maxAvailW / w, maxAvailH / h);
    const targetW = Math.max(260, Math.round(w * scale));
    const targetH = Math.max(240, Math.round(h * scale));
    await win.setSize(new LogicalSize(targetW, targetH));
  } catch {
    // Ignore resize failures outside Tauri
  }
}

function sendControl(payload: Record<string, unknown>) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function handleWindowResize() {
  cachedCanvasRect = null;
}

function renderPendingFrame() {
  renderRafId = null;
  const frame = pendingFrame;
  pendingFrame = null;
  if (!frame) return;
  try {
    const canvas = canvasRef.value;
    if (canvas) {
      const fw = frame.displayWidth;
      const fh = frame.displayHeight;
      if (canvas.width !== fw || canvas.height !== fh) {
        canvas.width = fw;
        canvas.height = fh;
        canvasCtx = canvas.getContext("2d", { alpha: false });
        cachedCanvasRect = null;
      }
      if (videoWidth.value !== fw || videoHeight.value !== fh) {
        videoWidth.value = fw;
        videoHeight.value = fh;
        cachedCanvasRect = null;
        void fitWindowToAspect(fw, fh);
      }
      if (!canvasCtx) {
        canvasCtx = canvas.getContext("2d", { alpha: false });
      }
      canvasCtx?.drawImage(frame, 0, 0);
      frameCounter++;
    }
  } finally {
    frame.close();
  }
}

function flushPendingInput() {
  inputRafId = null;
  if (pendingMove) {
    const m = pendingMove;
    pendingMove = null;
    sendControl({ type: "touch", action: 2, x: m.x, y: m.y, width: m.w, height: m.h });
  }
  if (pendingWheel) {
    const w = pendingWheel;
    pendingWheel = null;
    const hscroll = Math.max(-1, Math.min(1, w.hscroll));
    const vscroll = Math.max(-1, Math.min(1, w.vscroll));
    sendControl({
      type: "scroll",
      x: w.x,
      y: w.y,
      width: w.w,
      height: w.h,
      hscroll,
      vscroll,
    });
  }
}

function teardownDecoderAndWs() {
  if (fpsTimer !== null) {
    clearInterval(fpsTimer);
    fpsTimer = null;
  }
  frameCounter = 0;
  fpsDisplay.value = 0;

  if (renderRafId !== null) {
    cancelAnimationFrame(renderRafId);
    renderRafId = null;
  }
  if (pendingFrame) {
    pendingFrame.close();
    pendingFrame = null;
  }
  if (inputRafId !== null) {
    cancelAnimationFrame(inputRafId);
    inputRafId = null;
  }
  pendingMove = null;
  pendingWheel = null;
  isPointerDown = false;
  cachedCanvasRect = null;

  if (ws) {
    ws.onclose = null;
    ws.onmessage = null;
    ws.close();
    ws = null;
  }
  if (decoder) {
    try {
      decoder.close();
    } catch {
      // ignore
    }
    decoder = null;
  }
  if (canvasRef.value) {
    if (canvasCtx) {
      canvasCtx.clearRect(0, 0, canvasRef.value.width, canvasRef.value.height);
    }
    canvasRef.value.width = 0;
    canvasRef.value.height = 0;
  }
  cachedConfigBytes = null;
  configuredWebCodec = "";
  canvasCtx = null;
  videoWidth.value = 0;
  videoHeight.value = 0;
  needKeyframe = true;
}

function initDecoder(codecName: string, webCodecOverride?: string) {
  const webCodecStr =
    webCodecOverride ?? (codecName === "h265" ? "hev1.1.6.L150.B0" : "avc1.640032");

  if (decoder && decoder.state !== "closed" && configuredWebCodec === webCodecStr) {
    return;
  }

  if (decoder) {
    try {
      decoder.close();
    } catch {
      // ignore
    }
    decoder = null;
  }

  activeCodec = codecName;
  configuredWebCodec = webCodecStr;

  decoder = new VideoDecoder({
    output(frame: VideoFrame) {
      if (pendingFrame) {
        pendingFrame.close();
      }
      pendingFrame = frame;
      if (renderRafId === null) {
        renderRafId = requestAnimationFrame(renderPendingFrame);
      }
    },
    error(err) {
      console.error("WebCodecs decode error:", err);
      if (decoder) {
        try {
          decoder.close();
        } catch {
          // ignore
        }
        decoder = null;
      }
      configuredWebCodec = "";
      needKeyframe = true;
    },
  });

  decoder.configure({
    codec: webCodecStr,
    hardwareAcceleration: "prefer-hardware",
    optimizeForLatency: true,
  });
  needKeyframe = true;
}

function connectBridgeWs(wsUrl: string, codecHint: string) {
  teardownDecoderAndWs();
  initDecoder(codecHint);

  fpsTimer = window.setInterval(() => {
    fpsDisplay.value = frameCounter;
    frameCounter = 0;
  }, 1000);

  const socket = new WebSocket(wsUrl);
  socket.binaryType = "arraybuffer";
  ws = socket;

  socket.onmessage = (evt) => {
    if (!(evt.data instanceof ArrayBuffer)) return;
    const view = new DataView(evt.data);
    if (view.byteLength < 2) return;

    const frameType = view.getUint8(0);
    if (frameType === 0x02) {
      // Metadata JSON
      const text = textDecoder.decode(new Uint8Array(evt.data, 1));
      try {
        const meta = JSON.parse(text) as {
          codec: string;
          width: number;
          height: number;
        };
        if (meta.codec && meta.codec !== activeCodec) {
          initDecoder(meta.codec);
        }
        if (meta.width > 0 && meta.height > 0) {
          videoWidth.value = meta.width;
          videoHeight.value = meta.height;
          cachedCanvasRect = null;
          void fitWindowToAspect(meta.width, meta.height);
        }
      } catch {
        // ignore
      }
      return;
    }

    if (frameType === 0x01 && view.byteLength > 13) {
      const ptsAndFlags = view.getBigUint64(1, false);
      const isConfig = (ptsAndFlags & (1n << 63n)) !== 0n;
      const isKey = (ptsAndFlags & (1n << 62n)) !== 0n;
      const ptsUs = Number(ptsAndFlags & ((1n << 62n) - 1n));
      const payload = new Uint8Array(evt.data, 13);

      if (isConfig) {
        cachedConfigBytes = new Uint8Array(payload);
        if (activeCodec === "h264") {
          const parsed = parseAvcCodecFromAnnexB(cachedConfigBytes);
          if (parsed && parsed !== configuredWebCodec) {
            initDecoder("h264", parsed);
          }
        }
        return;
      }

      if (!decoder || decoder.state === "closed") {
        if (!isKey) return;
        const parsedCodec =
          activeCodec === "h264" && cachedConfigBytes
            ? parseAvcCodecFromAnnexB(cachedConfigBytes) ?? undefined
            : undefined;
        initDecoder(activeCodec, parsedCodec);
      }

      if (!decoder || decoder.state === "closed") return;

      if (decoder.decodeQueueSize > 8 && !isKey) {
        needKeyframe = true;
        return;
      }
      if (needKeyframe && !isKey) {
        return;
      }

      let chunkData: Uint8Array = payload;
      if (isKey && cachedConfigBytes) {
        const needed = cachedConfigBytes.length + payload.length;
        if (mergeScratch.length < needed) {
          mergeScratch = new Uint8Array(Math.max(needed, mergeScratch.length * 2));
        }
        mergeScratch.set(cachedConfigBytes, 0);
        mergeScratch.set(payload, cachedConfigBytes.length);
        chunkData = mergeScratch.subarray(0, needed);
      }

      try {
        decoder.decode(
          new EncodedVideoChunk({
            type: isKey ? "key" : "delta",
            timestamp: ptsUs,
            data: chunkData,
          })
        );
        if (isKey) needKeyframe = false;
      } catch (err) {
        console.warn("Decode chunk failed:", err);
        needKeyframe = true;
      }
    }
  };

  socket.onclose = () => {
    if (ws === socket) {
      ws = null;
    }
  };
}

async function startMirror() {
  const dev = selectedDevice.value;
  if (!dev || dev.state !== "device") {
    errorMsg.value = "请先选择一个在线（device）的 Android 设备";
    return;
  }
  loading.value = true;
  errorMsg.value = null;
  overheatBanner.value = null;
  controlBlockedBanner.value = false;
  uhidModeActive.value = false;
  screenPowerOff.value = false;
  showWirelessPanel.value = false;

  try {
    // Default to H.264 for 100% MediaCodec compatibility across all phones and emulators
    const info = await invoke<MirrorSessionInfo>("start_mirror", {
      serial: dev.serial,
      isWireless: dev.isWireless,
      preset: preset.value,
      preferH265: false,
    });
    session.value = info;
    connectBridgeWs(info.wsUrl, info.codec);
    if (info.width > 0 && info.height > 0) {
      videoWidth.value = info.width;
      videoHeight.value = info.height;
      void fitWindowToAspect(info.width, info.height);
    }
    imeInputRef.value?.focus();
  } catch (err) {
    errorMsg.value = String(err);
    void startWirelessDiscovery();
  } finally {
    loading.value = false;
  }
}

async function stopMirror() {
  teardownDecoderAndWs();
  session.value = null;
  screenPowerOff.value = false;
  controlBlockedBanner.value = false;
  uhidModeActive.value = false;
  await invoke("stop_mirror").catch(() => {});
  void startWirelessDiscovery();
}

async function toggleScreenPower() {
  screenPowerOff.value = !screenPowerOff.value;
  sendControl({ type: "display_power", on: !screenPowerOff.value });
  showToast(screenPowerOff.value ? "已关闭手机屏幕背光（省电降温）" : "已点亮手机屏幕");
}

async function copyMirrorScreenshot() {
  const canvas = canvasRef.value;
  if (!canvas || canvas.width <= 0 || canvas.height <= 0) return;
  try {
    const blob = await new Promise<Blob | null>((resolve) =>
      canvas.toBlob((b) => resolve(b), "image/png")
    );
    if (!blob) {
      showToast("截屏失败");
      return;
    }
    await navigator.clipboard.write([new ClipboardItem({ "image/png": blob })]);
    showToast("投屏画面已截图并复制到剪贴板");
  } catch {
    showToast("截屏复制失败（请先点击一下窗口）");
  }
}

function refitWindow() {
  if (videoWidth.value > 0 && videoHeight.value > 0) {
    void fitWindowToAspect(videoWidth.value, videoHeight.value);
    showToast("已恢复零黑边手机比例");
  }
}

// Wireless ADB helpers
async function doWirelessPair() {
  if (!pairAddr.value.trim() || !pairCode.value.trim()) return;
  wirelessMsg.value = "正在配对...";
  try {
    const res = await invoke<string>("pair_wireless_adb", {
      addr: pairAddr.value.trim(),
      code: pairCode.value.trim(),
    });
    wirelessMsg.value = `配对成功：${res}`;
  } catch (err) {
    wirelessMsg.value = String(err);
  }
}

async function doWirelessConnect() {
  if (!connectAddr.value.trim()) return;
  wirelessMsg.value = "正在连接无线 ADB...";
  try {
    const res = await invoke<string>("connect_wireless_adb", {
      addr: connectAddr.value.trim(),
    });
    wirelessMsg.value = `已连接：${res}`;
    await refreshDevices();
  } catch (err) {
    wirelessMsg.value = String(err);
  }
}

async function doUsbToWireless() {
  const dev = selectedDevice.value;
  if (!dev || dev.isWireless) return;
  wirelessMsg.value = "正在切换为无线 ADB...";
  try {
    const target = await invoke<string>("enable_usb_wireless_adb", {
      serial: dev.serial,
      preferredIp: null,
    });
    wirelessMsg.value = `已切换无线连接：${target}（可拔掉数据线）`;
    await refreshDevices();
  } catch (err) {
    wirelessMsg.value = String(err);
  }
}

// Coordinate mapping & pointer/scroll/keyboard control
function mapPointer(
  e: PointerEvent | WheelEvent,
  refreshRect = false
): { x: number; y: number; w: number; h: number } | null {
  const canvas = canvasRef.value;
  if (!canvas || videoWidth.value <= 0 || videoHeight.value <= 0) return null;
  if (refreshRect || !cachedCanvasRect || cachedCanvasRect.width <= 0 || cachedCanvasRect.height <= 0) {
    cachedCanvasRect = canvas.getBoundingClientRect();
  }
  const rect = cachedCanvasRect;
  if (rect.width <= 0 || rect.height <= 0) return null;

  const rx = (e.clientX - rect.left) / rect.width;
  const ry = (e.clientY - rect.top) / rect.height;
  const x = Math.max(0, Math.min(videoWidth.value - 1, Math.floor(rx * videoWidth.value)));
  const y = Math.max(0, Math.min(videoHeight.value - 1, Math.floor(ry * videoHeight.value)));
  return { x, y, w: videoWidth.value, h: videoHeight.value };
}

function onPointerDown(e: PointerEvent) {
  if (!session.value) return;
  if (e.button === 2) {
    sendControl({ type: "back_or_screen_on" });
    return;
  }
  if (e.button === 1) {
    sendControl({ type: "key_tap", keycode: 3 }); // HOME
    return;
  }
  if (e.button !== 0) return;

  const pos = mapPointer(e, true);
  if (!pos) return;
  triggerTouchRipple(e);
  isPointerDown = true;
  try {
    (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId);
  } catch {
    // ignore
  }
  sendControl({ type: "touch", action: 0, x: pos.x, y: pos.y, width: pos.w, height: pos.h });
}

function onPointerMove(e: PointerEvent) {
  if (!isPointerDown || !session.value) return;
  const pos = mapPointer(e);
  if (!pos) return;
  pendingMove = pos;
  if (inputRafId === null) {
    inputRafId = requestAnimationFrame(flushPendingInput);
  }
}

function onPointerUp(e: PointerEvent) {
  if (!isPointerDown || !session.value) return;
  isPointerDown = false;
  if (pendingMove) {
    const m = pendingMove;
    pendingMove = null;
    sendControl({ type: "touch", action: 2, x: m.x, y: m.y, width: m.w, height: m.h });
  }
  const pos = mapPointer(e);
  if (pos) {
    sendControl({ type: "touch", action: 1, x: pos.x, y: pos.y, width: pos.w, height: pos.h });
  }
  try {
    (e.currentTarget as HTMLElement).releasePointerCapture(e.pointerId);
  } catch {
    // ignore
  }
  imeInputRef.value?.focus({ preventScroll: true });
}

function onWheel(e: WheelEvent) {
  if (!session.value) return;
  const pos = mapPointer(e);
  if (!pos) return;
  // scrcpy 3.x scroll fixed-point [-1.0, 1.0] maps to [-16, +16] ticks; scale by /16 for smooth scrolling
  const dh = (-e.deltaX / 120) / 16;
  const dv = (-e.deltaY / 120) / 16;
  if (pendingWheel) {
    pendingWheel.x = pos.x;
    pendingWheel.y = pos.y;
    pendingWheel.w = pos.w;
    pendingWheel.h = pos.h;
    pendingWheel.hscroll += dh;
    pendingWheel.vscroll += dv;
  } else {
    pendingWheel = {
      x: pos.x,
      y: pos.y,
      w: pos.w,
      h: pos.h,
      hscroll: dh,
      vscroll: dv,
    };
  }
  if (inputRafId === null) {
    inputRafId = requestAnimationFrame(flushPendingInput);
  }
}

// Transparent IME + Keyboard handler
function onImeCompositionStart() {
  isComposing = true;
}

function onImeCompositionEnd(e: CompositionEvent) {
  isComposing = false;
  const text = e.data;
  if (imeInputRef.value) imeInputRef.value.value = "";
  if (text) {
    sendControl({ type: "paste_text", text });
  }
}

function onImeInput(e: Event) {
  if (isComposing) return;
  const el = e.target as HTMLInputElement;
  const text = el.value;
  el.value = "";
  if (!text) return;
  // Non-ASCII goes through clipboard paste; pure ASCII goes directly via inject_text
  if (/^[\x20-\x7E]+$/.test(text)) {
    sendControl({ type: "text", text });
  } else {
    sendControl({ type: "paste_text", text });
  }
}

const KEY_MAP: Record<string, number> = {
  Backspace: 67,
  Enter: 66,
  Tab: 61,
  Escape: 4,
  Delete: 112,
  ArrowUp: 19,
  ArrowDown: 20,
  ArrowLeft: 21,
  ArrowRight: 22,
  Home: 122,
  End: 123,
};

function onImeKeyDown(e: KeyboardEvent) {
  if (isComposing || !session.value) return;
  const kc = KEY_MAP[e.key];
  if (kc !== undefined) {
    e.preventDefault();
    sendControl({ type: "key_tap", keycode: kc });
  }
}

function handleWindowBlur() {
  isWindowHovered.value = false;
}

onMounted(async () => {
  window.addEventListener("resize", handleWindowResize);
  window.addEventListener("blur", handleWindowBlur);
  if (canvasContainerRef.value) {
    resizeObserver = new ResizeObserver((entries) => {
      const entry = entries[0];
      if (!entry) return;
      containerWidth.value = entry.contentRect.width;
      containerHeight.value = entry.contentRect.height;
      cachedCanvasRect = null;
    });
    resizeObserver.observe(canvasContainerRef.value);
  }

  await refreshDevices();
  if (unmounted) return;
  await prefillConnectedPhoneIp();
  if (unmounted) return;

  // Restore active mirror session if already running
  try {
    const existing = await invoke<MirrorSessionInfo | null>("get_mirror_state");
    if (unmounted) return;
    if (existing && existing.active) {
      session.value = existing;
      selectedSerial.value = existing.serial;
      connectBridgeWs(existing.wsUrl, existing.codec);
    } else {
      void startWirelessDiscovery();
    }
  } catch {
    // ignore
  }
  if (unmounted) return;

  const register = async (p: Promise<UnlistenFn>) => {
    const fn = await p;
    if (unmounted) fn();
    else unlisteners.push(fn);
  };

  await register(
    listen<{ kind: string; addr?: string; message: string }>(
      "adb-wireless-event",
      async (e) => {
        wirelessMsg.value = e.payload.message;
        if (e.payload.kind === "connected") {
          await refreshDevices();
          if (!session.value && e.payload.addr) {
            const matched = devices.value.find((d) => d.serial === e.payload.addr);
            if (matched) {
              selectedSerial.value = matched.serial;
            }
          }
        }
      }
    )
  );

  await register(
    listen<{ temperatureC: number; thresholdC: number }>("mirror-overheat-paused", (e) => {
      teardownDecoderAndWs();
      session.value = null;
      overheatBanner.value = e.payload;
    })
  );
  if (unmounted) return;

  await register(
    listen("mirror-uhid-enabled", () => {
      controlBlockedBanner.value = false;
      uhidModeActive.value = true;
      showToast("已启用 UHID 硬件触控与功能键");
    })
  );

  await register(
    listen("mirror-control-blocked", () => {
      controlBlockedBanner.value = true;
    })
  );

  await register(
    listen("mirror-stopped", () => {
      teardownDecoderAndWs();
      session.value = null;
      screenPowerOff.value = false;
      uhidModeActive.value = false;
      controlBlockedBanner.value = false;
      void startWirelessDiscovery();
    })
  );
  if (unmounted) return;

  await register(
    getCurrentWebview().onDragDropEvent((event) => {
      const kind = event.payload.type;
      if (kind === "enter" || kind === "over") {
        isDraggingFile.value = true;
      } else if (kind === "leave") {
        isDraggingFile.value = false;
      } else if (kind === "drop") {
        isDraggingFile.value = false;
        if (event.payload.paths.length > 0) {
          void invoke("send_files", { paths: event.payload.paths }).catch((err) => {
            errorMsg.value = `拖放发文件失败：${String(err)}`;
          });
        }
      }
    })
  );
});

onUnmounted(() => {
  unmounted = true;
  window.removeEventListener("resize", handleWindowResize);
  window.removeEventListener("blur", handleWindowBlur);
  if (resizeObserver) {
    resizeObserver.disconnect();
    resizeObserver = null;
  }
  if (toastTimer !== null) clearTimeout(toastTimer);
  if (rippleTimer !== null) clearTimeout(rippleTimer);
  unlisteners.forEach((fn) => fn());
  teardownDecoderAndWs();
  void invoke("stop_adb_wireless_discovery").catch(() => {});
});
</script>

<template>
  <div
    class="relative flex h-screen w-screen flex-col overflow-hidden bg-black text-slate-100 select-none"
    @mouseenter="isWindowHovered = true"
    @mouseleave="isWindowHovered = false"
  >
    <!-- Top Compact Toolbar (auto-hides to floating glass overlay when mirroring & mouse leaves) -->
    <header
      class="z-20 flex h-10 shrink-0 items-center justify-between gap-1.5 border-b border-slate-800/80 bg-slate-900/85 px-2.5 text-xs backdrop-blur-md transition-opacity duration-200"
      :class="[
        session ? 'absolute inset-x-0 top-0' : '',
        showChrome ? 'opacity-100' : 'pointer-events-none opacity-0',
      ]"
    >
      <div class="flex min-w-0 items-center gap-1.5">
        <template v-if="!session">
          <Smartphone class="h-3.5 w-3.5 shrink-0 text-indigo-400" />
          <select
            v-model="selectedSerial"
            class="max-w-[140px] truncate rounded-md bg-slate-800 px-2 py-1 text-[11px] text-slate-200 focus:outline-none focus:ring-1 focus:ring-indigo-500"
          >
            <option v-if="displayDevices.length === 0" value="">无 ADB 设备</option>
            <option v-for="d in displayDevices" :key="d.serial" :value="d.serial">
              {{ formatDeviceLabel(d) }}
            </option>
          </select>

          <button
            type="button"
            class="rounded-md p-1 text-slate-400 transition hover:bg-slate-800 hover:text-white active:scale-95"
            title="刷新 ADB 设备"
            @click="refreshDevices"
          >
            <RefreshCw class="h-3.5 w-3.5" />
          </button>

          <select
            v-model="preset"
            class="rounded-md bg-slate-800 px-1.5 py-1 text-[11px] text-slate-300 focus:outline-none"
            title="画质预设"
          >
            <option value="original">原画</option>
            <option value="clear">1440p</option>
            <option value="hd1080">1080p</option>
            <option value="eco">720p</option>
          </select>
        </template>

        <template v-else>
          <span class="h-2 w-2 shrink-0 rounded-full bg-emerald-400 shadow-[0_0_6px_rgba(52,211,153,0.8)]"></span>
          <span class="max-w-[110px] truncate text-[11px] font-medium text-slate-100">
            {{ selectedDevice ? formatDeviceLabel(selectedDevice) : session.deviceName }}
          </span>
          <span class="rounded bg-slate-800 px-1.5 py-0.5 font-mono text-[10px] text-emerald-400">
            {{ fpsDisplay }}fps{{ uhidModeActive ? " · UHID" : "" }}
          </span>
        </template>
      </div>

      <div class="flex items-center gap-1">
        <button
          v-if="!session"
          type="button"
          class="inline-flex items-center gap-1 rounded-md bg-indigo-600 px-2.5 py-1 text-[11px] font-medium text-white transition hover:bg-indigo-500 active:scale-95 disabled:opacity-40"
          :disabled="loading || !selectedDevice"
          @click="startMirror"
        >
          <Loader2 v-if="loading" class="h-3 w-3 animate-spin" />
          {{ loading ? "连接中" : "投屏" }}
        </button>
        <button
          v-else
          type="button"
          class="rounded-md bg-rose-600/85 px-2 py-1 text-[11px] font-medium text-white transition hover:bg-rose-500 active:scale-95"
          @click="stopMirror"
        >
          停止
        </button>

        <button
          v-if="session"
          type="button"
          class="rounded-md p-1 text-slate-400 transition hover:bg-slate-800 hover:text-white active:scale-95"
          title="截屏并复制到剪贴板"
          @click="copyMirrorScreenshot"
        >
          <Camera class="h-3.5 w-3.5" />
        </button>

        <button
          v-if="session"
          type="button"
          class="rounded-md p-1 text-slate-400 transition hover:bg-slate-800 hover:text-white active:scale-95"
          title="一键恢复零黑边比例"
          @click="refitWindow"
        >
          <Maximize2 class="h-3.5 w-3.5" />
        </button>

        <button
          v-if="session"
          type="button"
          class="rounded-md p-1 transition hover:bg-slate-800 active:scale-95"
          :class="screenPowerOff ? 'text-amber-400' : 'text-slate-400 hover:text-white'"
          :title="screenPowerOff ? '点亮手机屏幕' : '熄屏投屏（省电降温）'"
          @click="toggleScreenPower"
        >
          <MonitorOff v-if="screenPowerOff" class="h-3.5 w-3.5" />
          <MonitorPlay v-else class="h-3.5 w-3.5" />
        </button>

        <button
          type="button"
          class="rounded-md p-1 transition hover:bg-slate-800 active:scale-95"
          :class="showWirelessPanel ? 'bg-indigo-500/20 text-indigo-300' : 'text-slate-400 hover:text-white'"
          title="无线扫码配对 / USB 转无线"
          @click="showWirelessPanel = !showWirelessPanel"
        >
          <Wifi class="h-3.5 w-3.5" />
        </button>

        <button
          type="button"
          class="rounded-md p-1 transition hover:bg-slate-800 active:scale-95"
          :class="isAlwaysOnTop ? 'bg-indigo-500/20 text-indigo-300' : 'text-slate-400 hover:text-white'"
          :title="isAlwaysOnTop ? '取消窗口置顶' : '窗口置顶'"
          @click="toggleAlwaysOnTop"
        >
          <Pin class="h-3.5 w-3.5" />
        </button>
      </div>
    </header>

    <!-- Collapsible Wireless ADB Drawer -->
    <div
      v-if="showWirelessPanel"
      class="z-20 space-y-2.5 border-b border-slate-800 bg-slate-900/95 p-3 text-xs backdrop-blur-md"
      :class="session ? 'absolute inset-x-0 top-10 shadow-xl' : ''"
    >
      <div class="flex items-center justify-between">
        <span class="font-medium text-slate-200">无线投屏（自动发现 + 扫码免输配对）</span>
        <button
          v-if="selectedDevice && !selectedDevice.isWireless"
          type="button"
          class="rounded bg-indigo-600/80 px-2 py-0.5 text-[11px] text-white hover:bg-indigo-500"
          @click="doUsbToWireless"
        >
          USB 一键转无线
        </button>
      </div>

      <!-- Standard Android 11+ ADB QR Code Pairing -->
      <div v-if="adbQrDataUrl" class="flex items-center gap-3 rounded-lg border border-slate-800 bg-slate-950/80 p-2">
        <div class="shrink-0 rounded bg-white p-1">
          <img :src="adbQrDataUrl" alt="ADB Pairing QR" class="h-24 w-24" />
        </div>
        <div class="min-w-0 flex-1 space-y-1 text-[11px] text-slate-300">
          <p class="font-medium text-indigo-300">首次免输扫码配对</p>
          <p class="leading-relaxed text-slate-400">
            手机「无线调试 → 使用二维码配对设备」扫码，将自动完成配对并发现端口连接。
          </p>
          <p class="text-[10px] text-emerald-400">● 已开启 mDNS 局域网自动发现（投屏后自动关闭）</p>
        </div>
      </div>

      <!-- Manual fallback -->
      <div class="space-y-1.5 pt-0.5">
        <p class="text-[10px] text-slate-500">手动兜底（内网拦截 mDNS 时使用）：</p>
        <div class="flex gap-1.5">
          <input
            v-model="pairAddr"
            placeholder="配对 IP:端口 (如 192.168.1.5:37123)"
            class="min-w-0 flex-1 rounded border border-slate-700 bg-slate-950 px-2 py-1 text-[11px] text-slate-100 focus:border-indigo-500 focus:outline-none"
          />
          <input
            v-model="pairCode"
            placeholder="6位码"
            class="w-16 rounded border border-slate-700 bg-slate-950 px-2 py-1 text-[11px] text-slate-100 focus:border-indigo-500 focus:outline-none"
          />
          <button
            type="button"
            class="rounded bg-slate-800 px-2 py-1 text-[11px] text-slate-200 hover:bg-slate-700"
            @click="doWirelessPair"
          >
            配对
          </button>
        </div>
        <div class="flex gap-1.5">
          <input
            v-model="connectAddr"
            placeholder="连接 IP:端口 (如 192.168.1.5:41234)"
            class="min-w-0 flex-1 rounded border border-slate-700 bg-slate-950 px-2 py-1 text-[11px] text-slate-100 focus:border-indigo-500 focus:outline-none"
          />
          <button
            type="button"
            class="rounded bg-emerald-600 px-2.5 py-1 text-[11px] text-white hover:bg-emerald-500"
            @click="doWirelessConnect"
          >
            连接
          </button>
        </div>
      </div>
      <p v-if="wirelessMsg" class="text-[11px] text-emerald-300">{{ wirelessMsg }}</p>
    </div>

    <!-- Permission Hint Banner when Phone Blocks INJECT_EVENTS -->
    <div
      v-if="controlBlockedBanner"
      class="z-20 flex items-start justify-between gap-2 border-b border-amber-500/30 bg-amber-950/90 px-3 py-2 text-[11px] text-amber-200 backdrop-blur-md"
      :class="session ? 'absolute inset-x-0 top-10' : ''"
    >
      <p class="leading-relaxed">
        手机拦截了模拟点击：小米/红米请在「开发者选项」开启 <b>USB 调试（安全设置）</b>，OPPO/一加开启 <b>禁止权限监控</b>，vivo 开启 <b>USB 模拟点击</b>，开启后重连投屏即可操控。
      </p>
      <button
        type="button"
        class="shrink-0 rounded px-1 text-amber-300 hover:bg-amber-500/20 hover:text-white"
        @click="controlBlockedBanner = false"
      >
        ×
      </button>
    </div>

    <!-- Main Video Canvas Area -->
    <div
      ref="canvasContainerRef"
      class="relative flex flex-1 items-center justify-center overflow-hidden bg-black"
    >
      <!-- Hidden Transparent IME Proxy Input -->
      <input
        ref="imeInputRef"
        type="text"
        autocomplete="off"
        class="pointer-events-none absolute left-0 top-0 h-px w-px opacity-0"
        @compositionstart="onImeCompositionStart"
        @compositionend="onImeCompositionEnd"
        @input="onImeInput"
        @keydown="onImeKeyDown"
      />

      <canvas
        v-show="session"
        ref="canvasRef"
        class="block cursor-pointer overflow-hidden"
        :class="(session?.cornerRadiusRatio ?? 0) > 0 ? 'ring-1 ring-white/10 shadow-2xl' : ''"
        :style="canvasStyle"
        @pointerdown="onPointerDown"
        @pointermove="onPointerMove"
        @pointerup="onPointerUp"
        @pointercancel="onPointerUp"
        @wheel.prevent="onWheel"
        @contextmenu.prevent
      ></canvas>

      <!-- Touch Feedback Ripple -->
      <div
        v-if="touchRipple"
        class="pointer-events-none absolute -ml-3.5 -mt-3.5 h-7 w-7 rounded-full border border-white/70 bg-white/25 transition-opacity duration-200"
        :style="{ left: `${touchRipple.x}px`, top: `${touchRipple.y}px` }"
      ></div>

      <!-- Loading Overlay -->
      <div
        v-if="loading && !session"
        class="flex flex-col items-center justify-center gap-2.5 px-6 text-center text-xs text-slate-300"
      >
        <Loader2 class="h-8 w-8 animate-spin text-indigo-400" />
        <p class="font-medium">正在启动手机投屏画面...</p>
      </div>

      <!-- Idle / Error Placeholder -->
      <div v-else-if="!session && !overheatBanner" class="px-6 text-center text-xs text-slate-400">
        <Smartphone class="mx-auto mb-2.5 h-9 w-9 opacity-40" />
        <p class="font-medium text-slate-300">选择 ADB 设备并点击「投屏」</p>
        <p class="mt-1 text-[11px] leading-relaxed text-slate-500">
          支持鼠标点击滑动、右键返回、中英文输入，以及直接拖入文件发送至手机
        </p>
        <p v-if="errorMsg" class="mt-3 rounded-lg bg-rose-500/15 px-3 py-2 text-[11px] text-rose-300">
          {{ errorMsg }}
        </p>
      </div>

      <!-- Floating Status Toast -->
      <div
        v-if="toastText"
        class="pointer-events-none absolute bottom-3 left-1/2 -translate-x-1/2 rounded-full border border-slate-700/80 bg-slate-900/90 px-3 py-1 text-[11px] text-slate-100 shadow-lg backdrop-blur-sm"
      >
        {{ toastText }}
      </div>

      <!-- Overheat Hard-Breaker Overlay -->
      <div
        v-if="overheatBanner"
        class="absolute inset-0 flex flex-col items-center justify-center bg-rose-950/90 px-6 text-center backdrop-blur-sm"
      >
        <Flame class="mb-2 h-10 w-10 text-rose-400" />
        <p class="text-sm font-semibold text-rose-200">Wi-Fi 过热硬熔断已暂停投屏</p>
        <p class="mt-1.5 text-xs text-rose-300">
          手机温度达到 {{ overheatBanner.temperatureC.toFixed(1) }}°C（阈值 {{ overheatBanner.thresholdC.toFixed(0) }}°C），已自动停止无线编码推流保护硬件。
        </p>
        <button
          type="button"
          class="mt-4 rounded-lg bg-rose-600 px-4 py-1.5 text-xs font-medium text-white hover:bg-rose-500"
          @click="startMirror"
        >
          降温后恢复投屏
        </button>
      </div>

      <!-- Drag-and-Drop File Transfer Overlay -->
      <div
        v-if="isDraggingFile"
        class="pointer-events-none absolute inset-0 flex items-center justify-center bg-indigo-950/80 backdrop-blur-sm"
      >
        <div class="rounded-xl border-2 border-dashed border-indigo-400 px-6 py-4 text-center">
          <p class="text-sm font-semibold text-indigo-200">松开直接发送文件到手机</p>
        </div>
      </div>
    </div>

    <!-- Bottom Android Navigation Bar (auto-hides to floating glass overlay when mirroring & mouse leaves) -->
    <footer
      class="z-20 flex h-9 shrink-0 items-center justify-around border-t border-slate-800/80 bg-slate-900/85 px-2 text-slate-300 backdrop-blur-md transition-opacity duration-200"
      :class="[
        session ? 'absolute inset-x-0 bottom-0' : '',
        showChrome ? 'opacity-100' : 'pointer-events-none opacity-0',
      ]"
    >
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="返回"
        @click="sendControl({ type: 'back_or_screen_on' })"
      >
        <ArrowLeft class="h-4 w-4" />
      </button>
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="主页"
        @click="sendControl({ type: 'key_tap', keycode: 3 })"
      >
        <Circle class="h-3.5 w-3.5" />
      </button>
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="多任务"
        @click="sendControl({ type: 'key_tap', keycode: 187 })"
      >
        <Square class="h-3.5 w-3.5" />
      </button>
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="音量 -"
        @click="sendControl({ type: 'key_tap', keycode: 25 })"
      >
        <Volume1 class="h-4 w-4" />
      </button>
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="音量 +"
        @click="sendControl({ type: 'key_tap', keycode: 24 })"
      >
        <Volume2 class="h-4 w-4" />
      </button>
      <button
        type="button"
        class="rounded-md p-1.5 transition hover:bg-slate-800 hover:text-white active:scale-90 disabled:opacity-30"
        :disabled="!session"
        title="电源 / 锁屏"
        @click="sendControl({ type: 'key_tap', keycode: 26 })"
      >
        <Power class="h-3.5 w-3.5" />
      </button>
    </footer>
  </div>
</template>
