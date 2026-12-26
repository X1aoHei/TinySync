<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from "vue";
import { invoke } from "@tauri-apps/api/core";
import { listen, type UnlistenFn } from "@tauri-apps/api/event";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import QRCode from "qrcode";
import {
  CheckCircle2,
  Clipboard,
  Copy,
  Download,
  ExternalLink,
  FileText,
  Flame,
  FolderOpen,
  Image as ImageIcon,
  MonitorSmartphone,
  Paperclip,
  PauseCircle,
  QrCode,
  Send,
  ShieldCheck,
  Smartphone,
  Wifi,
  X,
} from "lucide-vue-next";
import type {
  ChatMessage,
  ConnectedPeer,
  FileProgressEvent,
  FileStatusUpdate,
  LocalServerInfo,
  PendingHandshake,
  TransferState,
} from "./types/protocol";

const serverInfo = ref<LocalServerInfo | null>(null);
const qrDataUrl = ref<string>("");
const showQrModal = ref(false);

const pendingHandshake = ref<PendingHandshake | null>(null);
const connectedPeer = ref<ConnectedPeer | null>(null);
const autoClipboardSync = ref(true);

const MAX_MESSAGES = 200;
const REPO_URL = "https://github.com/X1aoHei/TinySync";
const messages = ref<ChatMessage[]>([]);
const fileMessageMap = new Map<string, ChatMessage>();
const inputText = ref("");
const isDragging = ref(false);
const errorBanner = ref<string | null>(null);
const lightboxImage = ref<{ src: string; name?: string } | null>(null);
const savingImageIds = ref<Record<string, boolean>>({});

const unlisteners: UnlistenFn[] = [];
let unmounted = false;

const timeFormatter = new Intl.DateTimeFormat("zh-CN", {
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
});

function registerUnlisten(fn: UnlistenFn) {
  if (unmounted) {
    fn();
  } else {
    unlisteners.push(fn);
  }
}

const isConnected = computed(() => connectedPeer.value !== null);

function formatBytes(bytes?: number): string {
  if (!bytes || bytes <= 0) return "0 B";
  const units = ["B", "KB", "MB", "GB"];
  let idx = 0;
  let value = bytes;
  while (value >= 1024 && idx < units.length - 1) {
    value /= 1024;
    idx++;
  }
  return `${value.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

function formatTime(ts: number): string {
  return timeFormatter.format(ts);
}

async function refreshServerInfo() {
  try {
    const info = await invoke<LocalServerInfo>("get_server_info");
    serverInfo.value = info;
    qrDataUrl.value = await QRCode.toDataURL(info.qrPayload, {
      width: 240,
      margin: 2,
      color: { dark: "#0f172a", light: "#ffffff" },
    });
  } catch (err) {
    console.warn("Tauri backend unavailable (browser preview mode):", err);
  }
}

async function approveHandshake(accept: boolean) {
  if (!pendingHandshake.value) return;
  const reqId = pendingHandshake.value.requestId;
  await invoke("respond_handshake", { requestId: reqId, accept });
  pendingHandshake.value = null;
}

function clearMessages() {
  messages.value = [];
  fileMessageMap.clear();
}

function appendMessages(...items: ChatMessage[]) {
  for (const item of items) {
    messages.value.push(item);
    if (item.fileId) {
      const reactiveItem = messages.value[messages.value.length - 1];
      fileMessageMap.set(item.fileId, reactiveItem);
    }
  }
  if (messages.value.length > MAX_MESSAGES) {
    const evicted = messages.value.splice(0, messages.value.length - MAX_MESSAGES);
    for (const old of evicted) {
      if (old.fileId && fileMessageMap.get(old.fileId) === old) {
        fileMessageMap.delete(old.fileId);
      }
    }
  }
}

async function disconnectSession() {
  await invoke("disconnect_session");
  connectedPeer.value = null;
  clearMessages(); // 会话仅内存保留，断开即清空
  lightboxImage.value = null;
  savingImageIds.value = {};
}

async function sendTextMessage() {
  const text = inputText.value.trim();
  if (!text || !isConnected.value) return;
  inputText.value = "";
  errorBanner.value = null;
  try {
    const msg = await invoke<ChatMessage>("send_clipboard_text", {
      text,
      source: "manual",
    });
    appendMessages(msg);
  } catch (err) {
    errorBanner.value = `发送文本失败：${String(err)}`;
  }
}

async function pickAndSendFiles() {
  if (!isConnected.value) return;
  errorBanner.value = null;
  try {
    const paths = await invoke<string[]>("pick_files");
    if (paths.length > 0) {
      await sendDroppedFiles(paths);
    }
  } catch (err) {
    errorBanner.value = `选择或发送文件失败：${String(err)}`;
  }
}

async function copyText(text?: string) {
  if (!text) return;
  try {
    await invoke("copy_text_local", { text });
  } catch {
    await navigator.clipboard.writeText(text);
  }
}

async function toggleClipboardSync() {
  autoClipboardSync.value = !autoClipboardSync.value;
  await invoke("set_auto_clipboard_sync", {
    enabled: autoClipboardSync.value,
  }).catch(() => {});
}

async function openDownloadsDir() {
  try {
    await invoke("open_downloads_dir");
  } catch (err) {
    console.warn("Failed to open downloads directory:", err);
  }
}

async function openMirrorWindow() {
  try {
    await invoke("open_mirror_window");
  } catch (err) {
    errorBanner.value = `打开投屏小窗失败：${String(err)}`;
  }
}

async function sendDroppedFiles(paths: string[]) {
  if (!isConnected.value || paths.length === 0) return;
  errorBanner.value = null;
  try {
    const sent = await invoke<ChatMessage[]>("send_files", { paths });
    if (sent.length > 0) {
      appendMessages(...sent);
    }
  } catch (err) {
    errorBanner.value = `发送文件失败：${String(err)}`;
    console.warn("Failed to send dropped files:", err);
  }
}

function updateFileMessage(
  fileId: string,
  state: TransferState,
  transferredBytes: number,
  totalBytes?: number,
  savedPath?: string,
  previewDataUrl?: string
) {
  const target = fileMessageMap.get(fileId);
  if (!target) return;
  if (
    target.direction === "incoming" &&
    (target.kind === "image" || target.kind === "file") &&
    state === "completed" &&
    !savedPath &&
    !target.savedPath
  ) {
    target.transferState = "preview_ready";
  } else {
    target.transferState = state;
  }
  target.transferredBytes = transferredBytes;
  if (totalBytes && totalBytes > 0 && !target.fileSize) {
    target.fileSize = totalBytes;
  }
  if (savedPath) {
    target.savedPath = savedPath;
  }
  if (previewDataUrl) {
    target.previewDataUrl = previewDataUrl;
  }
}

function transferProgress(msg: ChatMessage): number {
  if (msg.transferState === "completed" || msg.transferState === "preview_ready") {
    return 100;
  }
  const total = msg.fileSize ?? 0;
  const done = msg.transferredBytes ?? 0;
  if (total <= 0) return 0;
  return Math.min(100, Math.round((done / total) * 100));
}

function openLightbox(src?: string, name?: string) {
  if (!src) return;
  lightboxImage.value = { src, name };
}

function closeLightbox() {
  lightboxImage.value = null;
}

async function saveReceivedImage(fileId?: string) {
  if (!fileId || savingImageIds.value[fileId]) return;
  errorBanner.value = null;
  savingImageIds.value = { ...savingImageIds.value, [fileId]: true };
  try {
    const savedPath = await invoke<string>("save_received_image", { fileId });
    const target = fileMessageMap.get(fileId);
    if (target) {
      target.transferState = "completed";
      target.savedPath = savedPath;
      if (target.fileSize) {
        target.transferredBytes = target.fileSize;
      }
    }
  } catch (err) {
    errorBanner.value = `保存文件失败：${String(err)}`;
  } finally {
    const next = { ...savingImageIds.value };
    delete next[fileId];
    savingImageIds.value = next;
  }
}

function toggleQrPanel() {
  showQrModal.value = !showQrModal.value;
}

function closeQrPanel() {
  showQrModal.value = false;
}

async function openRepoUrl() {
  errorBanner.value = null;
  try {
    await invoke("open_repo_url");
  } catch (err) {
    errorBanner.value = `打开仓库地址失败：${String(err)}`;
  }
}

function handleKeydown(e: KeyboardEvent) {
  if (e.key === "Escape") {
    if (lightboxImage.value) {
      closeLightbox();
    } else if (showQrModal.value) {
      closeQrPanel();
    }
  }
}

onMounted(async () => {
  window.addEventListener("keydown", handleKeydown);
  await refreshServerInfo();
  if (unmounted) return;

  try {
    const existing = await invoke<ConnectedPeer | null>("get_active_session");
    if (!unmounted && existing) {
      connectedPeer.value = existing;
    }
  } catch {
    // Running outside Tauri shell
  }
  if (unmounted) return;

  try {
    registerUnlisten(
      await listen<PendingHandshake>("handshake-request", (e) => {
        showQrModal.value = false;
        pendingHandshake.value = e.payload;
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen<ConnectedPeer>("session-connected", (e) => {
        showQrModal.value = false;
        connectedPeer.value = e.payload;
        clearMessages();
        appendMessages({
          id: crypto.randomUUID(),
          direction: "incoming",
          kind: "system",
          timestamp: Date.now(),
          text: `已与 ${e.payload.deviceName} 建立安全局域网会话（断开后自动清空记录）`,
        });
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen("session-disconnected", () => {
        connectedPeer.value = null;
        clearMessages();
        lightboxImage.value = null;
        savingImageIds.value = {};
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen<ChatMessage>("chat-message", (e) => {
        appendMessages(e.payload);
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen<FileStatusUpdate>("file-status-update", (e) => {
        updateFileMessage(
          e.payload.fileId,
          e.payload.state,
          e.payload.transferredBytes
        );
        if (connectedPeer.value && e.payload.temperatureC != null) {
          connectedPeer.value.temperatureC = e.payload.temperatureC;
          connectedPeer.value.overheatPaused =
            e.payload.state === "paused_overheat";
        }
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen<FileProgressEvent>("file-progress", (e) => {
        updateFileMessage(
          e.payload.fileId,
          e.payload.state,
          e.payload.transferredBytes,
          e.payload.totalBytes,
          e.payload.savedPath,
          e.payload.previewDataUrl
        );
      })
    );
    if (unmounted) return;

    registerUnlisten(
      await listen<{ temperatureC: number; overheatPaused: boolean }>(
        "peer-thermal-update",
        (e) => {
          if (connectedPeer.value) {
            connectedPeer.value.temperatureC = e.payload.temperatureC;
            connectedPeer.value.overheatPaused = e.payload.overheatPaused;
          }
        }
      )
    );
    if (unmounted) return;

    registerUnlisten(
      await getCurrentWebview().onDragDropEvent((event) => {
        const kind = event.payload.type;
        if (kind === "enter" || kind === "over") {
          isDragging.value = true;
        } else if (kind === "leave") {
          isDragging.value = false;
        } else if (kind === "drop") {
          isDragging.value = false;
          void sendDroppedFiles(event.payload.paths);
        }
      })
    );
  } catch {
    // Running outside Tauri shell
  }
});

onUnmounted(() => {
  unmounted = true;
  window.removeEventListener("keydown", handleKeydown);
  unlisteners.forEach((fn) => fn());
  unlisteners.length = 0;
});
</script>

<template>
  <div
    class="flex h-screen w-screen overflow-hidden bg-slate-950 text-slate-100"
    @dragover.prevent
    @drop.prevent
  >
    <!-- Left Sidebar -->
    <aside class="flex w-72 flex-col border-r border-slate-800 bg-slate-900/70">
      <div class="flex items-center justify-between border-b border-slate-800 px-4 py-3.5">
        <div class="flex items-center gap-2.5">
          <div class="flex h-8 w-8 items-center justify-center rounded-lg bg-indigo-500/20 text-indigo-400">
            <Wifi class="h-4 w-4" />
          </div>
          <div>
            <h1 class="text-sm font-semibold tracking-tight">TinySync</h1>
            <p class="text-[11px] text-slate-400">局域网文件与剪贴板助手</p>
          </div>
        </div>
        <button
          type="button"
          class="rounded-lg p-1.5 text-slate-400 hover:bg-slate-800 hover:text-slate-100"
          :title="showQrModal ? '收起二维码' : '展开扫码直连二维码'"
          @click="toggleQrPanel"
        >
          <X v-if="showQrModal" class="h-4 w-4" />
          <QrCode v-else class="h-4 w-4" />
        </button>
      </div>

      <!-- Local Device Info -->
      <div class="border-b border-slate-800/80 px-4 py-3 text-xs text-slate-400">
        <div class="flex items-center justify-between">
          <span>本机地址</span>
          <span class="font-mono text-slate-200">
            {{ serverInfo ? `${serverInfo.localIp}:${serverInfo.httpsPort}` : "启动中..." }}
          </span>
        </div>
        <div class="mt-1.5 flex items-center justify-between">
          <span>安全通道</span>
          <span class="flex items-center gap-1 text-emerald-400">
            <ShieldCheck class="h-3.5 w-3.5" /> TLS 自签证书
          </span>
        </div>
        <div v-if="serverInfo?.certFingerprint" class="mt-2 flex items-center justify-between gap-2">
          <span class="shrink-0">证书指纹</span>
          <button
            class="flex min-w-0 items-center gap-1 rounded bg-slate-800/90 px-1.5 py-0.5 font-mono text-[10px] text-slate-300 hover:bg-slate-700 hover:text-white"
            :title="serverInfo.certFingerprint"
            @click="copyText(serverInfo.certFingerprint)"
          >
            <span class="truncate">{{ serverInfo.certFingerprint }}</span>
            <Copy class="h-3 w-3 shrink-0" />
          </button>
        </div>
      </div>

      <!-- Connected Device / Waiting State -->
      <div class="flex-1 overflow-y-auto p-3">
        <p class="mb-2 px-1 text-[11px] font-medium uppercase tracking-wider text-slate-500">
          当前会话（1 对 1）
        </p>

        <div
          v-if="connectedPeer"
          class="rounded-xl border border-indigo-500/40 bg-indigo-500/10 p-3"
        >
          <div class="flex items-center justify-between">
            <div class="flex items-center gap-2">
              <Smartphone class="h-4 w-4 text-indigo-400" />
              <span class="text-sm font-medium">{{ connectedPeer.deviceName }}</span>
            </div>
            <span class="h-2 w-2 rounded-full bg-emerald-400"></span>
          </div>

          <div class="mt-2.5 flex items-center justify-between text-xs">
            <span class="text-slate-400">手机温度</span>
            <span
              :class="
                connectedPeer.overheatPaused
                  ? 'font-semibold text-rose-400'
                  : 'text-slate-200'
              "
            >
              {{
                connectedPeer.temperatureC != null
                  ? `${connectedPeer.temperatureC.toFixed(1)}°C`
                  : "-- °C"
              }}
            </span>
          </div>

          <div
            v-if="connectedPeer.overheatPaused"
            class="mt-2 flex items-center gap-1.5 rounded-lg bg-rose-500/20 px-2 py-1.5 text-[11px] text-rose-300"
          >
            <Flame class="h-3.5 w-3.5 shrink-0" />
            <span>手机过热硬熔断，传输已暂停</span>
          </div>

          <button
            class="mt-3 w-full rounded-lg border border-slate-700 bg-slate-800/80 py-1.5 text-xs text-slate-300 hover:bg-rose-500/20 hover:text-rose-200"
            @click="disconnectSession"
          >
            断开会话并清空记录
          </button>
        </div>

        <div
          v-else
          class="rounded-xl border border-dashed border-slate-800 p-4 text-center text-xs text-slate-400"
        >
          <p>正在局域网广播等待手机连接...</p>
          <button
            type="button"
            class="mt-3 inline-flex items-center gap-1.5 rounded-lg bg-indigo-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-indigo-500"
            @click="toggleQrPanel"
          >
            <QrCode class="h-3.5 w-3.5" /> {{ showQrModal ? "收起扫码直连码" : "展开扫码直连码" }}
          </button>
        </div>

        <!-- Inline Non-blocking QR Panel -->
        <div
          v-if="showQrModal"
          class="mt-3 rounded-xl border border-slate-700 bg-slate-900 p-3 text-center"
        >
          <div class="mb-2 flex items-center justify-between">
            <span class="text-xs font-semibold text-slate-200">Android 扫码直连</span>
            <button
              type="button"
              class="rounded px-1.5 py-0.5 text-[11px] text-slate-400 hover:bg-slate-800 hover:text-white"
              @click="closeQrPanel"
            >
              收起
            </button>
          </div>
          <div class="mx-auto inline-block rounded-lg bg-white p-1.5">
            <img v-if="qrDataUrl" :src="qrDataUrl" alt="QR Code" class="h-44 w-44" />
            <div v-else class="flex h-44 w-44 items-center justify-center text-xs text-slate-500">
              等待桌面后端生成...
            </div>
          </div>
          <p class="mt-2 font-mono text-[11px] text-slate-400">
            {{ serverInfo ? `${serverInfo.localIp}:${serverInfo.httpsPort}` : "" }}
          </p>
          <button
            v-if="serverInfo?.qrPayload"
            type="button"
            class="mt-2 inline-flex w-full items-center justify-center gap-1.5 rounded-lg border border-slate-700 bg-slate-800 px-3 py-1.5 text-xs text-slate-200 hover:bg-slate-700"
            @click="copyText(serverInfo.qrPayload)"
          >
            <Copy class="h-3.5 w-3.5" /> 复制直连 URI
          </button>
        </div>
      </div>

      <!-- Sidebar Bottom Actions -->
      <div class="space-y-1 border-t border-slate-800 px-4 py-3">
        <button
          class="flex w-full items-center justify-between rounded-lg bg-indigo-600/15 px-2 py-1.5 text-xs text-indigo-200 hover:bg-indigo-600/25"
          @click="openMirrorWindow"
        >
          <span class="flex items-center gap-2 font-medium">
            <MonitorSmartphone class="h-4 w-4 text-indigo-400" />
            手机投屏控制
          </span>
          <span class="rounded bg-indigo-500/25 px-1.5 py-0.5 text-[10px] text-indigo-300">
            独立小窗
          </span>
        </button>

        <button
          class="flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-xs text-slate-300 hover:bg-slate-800/70"
          @click="openDownloadsDir"
        >
          <span class="flex items-center gap-2">
            <FolderOpen class="h-4 w-4 text-amber-400" />
            打开下载目录
          </span>
          <span class="text-[10px] text-slate-500">TinySync</span>
        </button>

        <button
          class="flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-xs hover:bg-slate-800/70"
          @click="toggleClipboardSync"
        >
          <span class="flex items-center gap-2 text-slate-300">
            <Clipboard class="h-4 w-4 text-indigo-400" />
            PC 剪贴板自动同步
          </span>
          <span
            class="rounded-full px-2 py-0.5 text-[10px] font-medium"
            :class="
              autoClipboardSync
                ? 'bg-emerald-500/20 text-emerald-300'
                : 'bg-slate-700 text-slate-400'
            "
          >
            {{ autoClipboardSync ? "已开启" : "已暂停" }}
          </span>
        </button>

        <button
          type="button"
          class="flex w-full items-center justify-between rounded-lg px-2 py-1.5 text-xs text-slate-400 hover:bg-slate-800/70 hover:text-slate-200"
          :title="REPO_URL"
          @click="openRepoUrl"
        >
          <span class="flex items-center gap-2">
            <ExternalLink class="h-3.5 w-3.5 text-slate-400" />
            开源仓库
          </span>
          <span class="font-mono text-[10px] text-slate-500">X1aoHei/TinySync</span>
        </button>
      </div>
    </aside>

    <!-- Main Chat Stream -->
    <main class="relative flex flex-1 flex-col">
      <!-- Pending Handshake Confirmation Bar (4-digit SAS) -->
      <div
        v-if="pendingHandshake"
        class="flex items-center justify-between border-b border-amber-500/30 bg-amber-500/10 px-5 py-3"
      >
        <div class="text-sm">
          <span class="font-medium text-amber-200">
            {{ pendingHandshake.deviceName }}
          </span>
          <span class="text-slate-300"> 请求连接，请核对 4 位安全短码：</span>
          <span class="ml-1 rounded bg-amber-500/20 px-2 py-0.5 font-mono text-base font-bold tracking-widest text-amber-300">
            {{ pendingHandshake.sasCode }}
          </span>
        </div>
        <div class="flex items-center gap-2">
          <button
            class="rounded-lg bg-emerald-600 px-3 py-1.5 text-xs font-medium text-white hover:bg-emerald-500"
            @click="approveHandshake(true)"
          >
            允许连接
          </button>
          <button
            class="rounded-lg bg-slate-800 px-3 py-1.5 text-xs text-slate-300 hover:bg-slate-700"
            @click="approveHandshake(false)"
          >
            拒绝
          </button>
        </div>
      </div>

      <!-- Messages List -->
      <div class="flex-1 space-y-3 overflow-y-auto p-5">
        <div
          v-if="messages.length === 0"
          class="flex h-full flex-col items-center justify-center text-center text-slate-500"
        >
          <Smartphone class="mb-3 h-10 w-10 opacity-40" />
          <p class="text-sm font-medium text-slate-400">尚未建立局域网会话</p>
          <p class="mt-1 text-xs">
            在 Android 端打开 TinySync 点击本机设备，或扫码即可开始互传剪贴板与文件
          </p>
        </div>

        <div
          v-for="msg in messages"
          :key="msg.id"
          v-memo="[
            msg.id,
            msg.text,
            msg.transferState,
            msg.transferredBytes,
            msg.savedPath,
            msg.previewDataUrl,
            Boolean(msg.fileId && savingImageIds[msg.fileId]),
          ]"
        >
          <!-- System Notice -->
          <div v-if="msg.kind === 'system'" class="text-center">
            <span class="rounded-full bg-slate-900 px-3 py-1 text-[11px] text-slate-400">
              {{ msg.text }}
            </span>
          </div>

          <!-- Text / File Bubble -->
          <div
            v-else
            class="flex flex-col"
            :class="msg.direction === 'outgoing' ? 'items-end' : 'items-start'"
          >
            <div
              class="max-w-lg rounded-2xl px-4 py-2.5 text-sm shadow-sm"
              :class="
                msg.direction === 'outgoing'
                  ? 'bg-indigo-600 text-white'
                  : 'border border-slate-800 bg-slate-900 text-slate-100'
              "
            >
              <!-- Text Content -->
              <div v-if="msg.kind === 'text'" class="whitespace-pre-wrap break-words select-text">
                {{ msg.text }}
              </div>

              <!-- Image Card with Inline Preview -->
              <div v-else-if="msg.kind === 'image'" class="w-72 space-y-2.5">
                <div v-if="msg.previewDataUrl" class="overflow-hidden rounded-xl bg-black/20">
                  <img
                    :src="msg.previewDataUrl"
                    :alt="msg.fileName || '图片预览'"
                    loading="lazy"
                    decoding="async"
                    class="max-h-56 w-full rounded-xl object-contain cursor-pointer transition-opacity hover:opacity-95"
                    @click="openLightbox(msg.previewDataUrl, msg.fileName)"
                  />
                </div>
                <div
                  v-else
                  class="flex h-32 items-center justify-center rounded-xl bg-black/20 text-xs opacity-75"
                >
                  <div class="flex flex-col items-center gap-1.5">
                    <ImageIcon class="h-6 w-6 opacity-70" />
                    <span>{{ msg.transferState === "downloading" ? "正在接收图片..." : "图片预览准备中" }}</span>
                  </div>
                </div>

                <div class="flex items-center justify-between gap-2">
                  <div class="min-w-0 flex-1">
                    <p class="truncate text-xs font-medium">{{ msg.fileName }}</p>
                    <div class="mt-0.5 flex flex-wrap items-center gap-1.5 text-[11px] opacity-80">
                      <span>
                        <template
                          v-if="
                            msg.transferredBytes != null &&
                            msg.transferredBytes > 0 &&
                            msg.transferState !== 'completed' &&
                            msg.transferState !== 'preview_ready'
                          "
                        >
                          {{ formatBytes(msg.transferredBytes) }} /
                        </template>
                        {{ formatBytes(msg.fileSize) }}
                      </span>

                      <span
                        v-if="msg.direction === 'incoming' && Boolean(msg.savedPath)"
                        class="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/20 px-1.5 py-0.5 text-[10px] font-medium text-emerald-300"
                      >
                        <CheckCircle2 class="h-3 w-3" /> 已保存
                      </span>
                      <span
                        v-else-if="msg.direction === 'outgoing' && msg.transferState === 'completed'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/20 px-1.5 py-0.5 text-[10px] font-medium text-emerald-300"
                      >
                        <CheckCircle2 class="h-3 w-3" /> 已完成
                      </span>
                      <span
                        v-else-if="msg.transferState === 'paused_overheat'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-rose-500/25 px-1.5 py-0.5 text-[10px] font-medium text-rose-200"
                      >
                        <Flame class="h-3 w-3" /> 过热暂停
                      </span>
                      <span
                        v-else-if="msg.transferState === 'paused_user'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-amber-500/20 px-1.5 py-0.5 text-[10px] font-medium text-amber-200"
                      >
                        <PauseCircle class="h-3 w-3" /> 已暂停
                      </span>
                      <span
                        v-else-if="msg.transferState === 'downloading'"
                        class="rounded-full bg-white/15 px-1.5 py-0.5 text-[10px] font-medium"
                      >
                        传输中 {{ transferProgress(msg) }}%
                      </span>
                      <span
                        v-else-if="msg.transferState === 'cancelled'"
                        class="rounded-full bg-slate-700/80 px-1.5 py-0.5 text-[10px] text-slate-300"
                      >
                        已取消
                      </span>
                      <span
                        v-else-if="msg.transferState === 'error'"
                        class="rounded-full bg-rose-500/25 px-1.5 py-0.5 text-[10px] text-rose-200"
                      >
                        传输失败
                      </span>
                      <span
                        v-else-if="msg.transferState !== 'preview_ready'"
                        class="text-[11px] opacity-70"
                      >
                        · {{ msg.autoDownload ? "自动传输" : "等待拉取" }}
                      </span>
                    </div>
                  </div>

                  <button
                    v-if="
                      msg.direction === 'incoming' &&
                      !msg.savedPath &&
                      (msg.transferState === 'preview_ready' || msg.transferState === 'completed')
                    "
                    type="button"
                    class="inline-flex shrink-0 items-center gap-1 rounded-lg bg-indigo-600 px-2.5 py-1.5 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
                    :disabled="!msg.fileId || Boolean(msg.fileId && savingImageIds[msg.fileId])"
                    @click="saveReceivedImage(msg.fileId)"
                  >
                    <Download class="h-3.5 w-3.5" />
                    {{ msg.fileId && savingImageIds[msg.fileId] ? "保存中..." : "下载到本地" }}
                  </button>
                  <button
                    v-else-if="msg.direction === 'incoming' && Boolean(msg.savedPath)"
                    type="button"
                    class="inline-flex shrink-0 items-center gap-1 rounded-lg bg-white/15 px-2.5 py-1.5 text-xs text-slate-100 hover:bg-white/25"
                    title="打开下载目录"
                    @click="openDownloadsDir"
                  >
                    <FolderOpen class="h-3.5 w-3.5" /> 打开目录
                  </button>
                </div>

                <!-- Real-time Progress Bar -->
                <div
                  v-if="
                    msg.transferState === 'downloading' ||
                    msg.transferState === 'paused_overheat' ||
                    msg.transferState === 'paused_user'
                  "
                  class="h-1.5 w-full overflow-hidden rounded-full bg-black/25"
                >
                  <div
                    class="h-full rounded-full transition-all duration-150"
                    :class="
                      msg.transferState === 'paused_overheat'
                        ? 'bg-rose-400'
                        : msg.transferState === 'paused_user'
                          ? 'bg-amber-400'
                          : 'bg-sky-300'
                    "
                    :style="{ width: `${transferProgress(msg)}%` }"
                  ></div>
                </div>
              </div>

              <!-- Non-Image File Card -->
              <div
                v-else-if="msg.kind === 'file'"
                class="w-72 space-y-2"
              >
                <div class="flex items-center gap-3">
                  <div class="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl bg-black/20">
                    <FileText class="h-5 w-5" />
                  </div>
                  <div class="min-w-0 flex-1">
                    <p class="truncate font-medium">{{ msg.fileName }}</p>
                    <div class="mt-0.5 flex flex-wrap items-center gap-1.5 text-xs opacity-80">
                      <span>
                        <template
                          v-if="
                            msg.transferredBytes != null &&
                            msg.transferredBytes > 0 &&
                            msg.transferState !== 'completed' &&
                            msg.transferState !== 'preview_ready'
                          "
                        >
                          {{ formatBytes(msg.transferredBytes) }} /
                        </template>
                        {{ formatBytes(msg.fileSize) }}
                      </span>

                      <span
                        v-if="msg.direction === 'incoming' && Boolean(msg.savedPath)"
                        class="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/20 px-1.5 py-0.5 text-[10px] font-medium text-emerald-300"
                      >
                        <CheckCircle2 class="h-3 w-3" /> 已保存
                      </span>
                      <span
                        v-else-if="msg.direction === 'outgoing' && msg.transferState === 'completed'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-emerald-500/20 px-1.5 py-0.5 text-[10px] font-medium text-emerald-300"
                      >
                        <CheckCircle2 class="h-3 w-3" /> 已完成
                      </span>
                      <span
                        v-else-if="msg.transferState === 'paused_overheat'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-rose-500/25 px-1.5 py-0.5 text-[10px] font-medium text-rose-200"
                      >
                        <Flame class="h-3 w-3" /> 过热暂停
                      </span>
                      <span
                        v-else-if="msg.transferState === 'paused_user'"
                        class="inline-flex items-center gap-0.5 rounded-full bg-amber-500/20 px-1.5 py-0.5 text-[10px] font-medium text-amber-200"
                      >
                        <PauseCircle class="h-3 w-3" /> 已暂停
                      </span>
                      <span
                        v-else-if="msg.transferState === 'downloading'"
                        class="rounded-full bg-white/15 px-1.5 py-0.5 text-[10px] font-medium"
                      >
                        传输中 {{ transferProgress(msg) }}%
                      </span>
                      <span
                        v-else-if="msg.transferState === 'cancelled'"
                        class="rounded-full bg-slate-700/80 px-1.5 py-0.5 text-[10px] text-slate-300"
                      >
                        已取消
                      </span>
                      <span
                        v-else-if="msg.transferState === 'error'"
                        class="rounded-full bg-rose-500/25 px-1.5 py-0.5 text-[10px] text-rose-200"
                      >
                        传输失败
                      </span>
                      <span v-else-if="msg.transferState !== 'preview_ready'" class="text-[11px] opacity-70">
                        · 等待下载
                      </span>
                    </div>
                  </div>
                  <button
                    v-if="
                      msg.direction === 'incoming' &&
                      !msg.savedPath &&
                      (msg.transferState === 'preview_ready' || msg.transferState === 'completed')
                    "
                    type="button"
                    class="inline-flex shrink-0 items-center gap-1 rounded-lg bg-indigo-600 px-2.5 py-1.5 text-xs font-medium text-white hover:bg-indigo-500 disabled:opacity-50"
                    :disabled="!msg.fileId || Boolean(msg.fileId && savingImageIds[msg.fileId])"
                    @click="saveReceivedImage(msg.fileId)"
                  >
                    <Download class="h-3.5 w-3.5" />
                    {{ msg.fileId && savingImageIds[msg.fileId] ? "保存中..." : "下载到本地" }}
                  </button>
                  <button
                    v-else-if="msg.direction === 'incoming' && Boolean(msg.savedPath)"
                    type="button"
                    class="inline-flex shrink-0 items-center gap-1 rounded-lg bg-white/15 px-2.5 py-1.5 text-xs text-slate-100 hover:bg-white/25"
                    title="打开下载目录"
                    @click="openDownloadsDir"
                  >
                    <FolderOpen class="h-3.5 w-3.5" /> 打开目录
                  </button>
                </div>

                <!-- Real-time Progress Bar -->
                <div
                  v-if="
                    msg.transferState === 'downloading' ||
                    msg.transferState === 'paused_overheat' ||
                    msg.transferState === 'paused_user' ||
                    msg.transferState === 'completed'
                  "
                  class="h-1.5 w-full overflow-hidden rounded-full bg-black/25"
                >
                  <div
                    class="h-full rounded-full transition-all duration-150"
                    :class="
                      msg.transferState === 'completed'
                        ? 'bg-emerald-400'
                        : msg.transferState === 'paused_overheat'
                          ? 'bg-rose-400'
                          : msg.transferState === 'paused_user'
                            ? 'bg-amber-400'
                            : 'bg-sky-300'
                    "
                    :style="{ width: `${transferProgress(msg)}%` }"
                  ></div>
                </div>
              </div>
            </div>

            <div class="mt-1 flex items-center gap-2 px-1 text-[11px] text-slate-500">
              <span>{{ formatTime(msg.timestamp) }}</span>
              <button
                v-if="msg.kind === 'text'"
                class="inline-flex items-center gap-1 hover:text-slate-300"
                @click="copyText(msg.text)"
              >
                <Copy class="h-3 w-3" /> 复制
              </button>
            </div>
          </div>
        </div>
      </div>

      <!-- Bottom Input Bar -->
      <div class="border-t border-slate-800 bg-slate-900/50 p-3">
        <div
          v-if="errorBanner"
          class="mb-2 flex items-center justify-between rounded-lg bg-rose-500/15 px-3 py-1.5 text-xs text-rose-300"
        >
          <span>{{ errorBanner }}</span>
          <button class="text-rose-200 hover:text-white" @click="errorBanner = null">×</button>
        </div>
        <div class="flex items-end gap-2">
          <button
            class="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-slate-800 bg-slate-900 text-slate-400 hover:bg-slate-800 hover:text-slate-100 disabled:opacity-40"
            :disabled="!isConnected"
            title="选择文件发送"
            @click="pickAndSendFiles"
          >
            <Paperclip class="h-4 w-4" />
          </button>

          <textarea
            v-model="inputText"
            rows="1"
            :disabled="!isConnected"
            placeholder="输入文本发送到手机剪贴板，或直接拖入文件..."
            class="max-h-32 flex-1 resize-none rounded-xl border border-slate-800 bg-slate-900 px-3.5 py-2.5 text-sm text-slate-100 placeholder-slate-500 focus:border-indigo-500 focus:outline-none disabled:opacity-40"
            @keydown.enter.exact.prevent="(e) => { if (!e.isComposing) sendTextMessage(); }"
          ></textarea>

          <button
            class="flex h-10 items-center gap-1.5 rounded-xl bg-indigo-600 px-4 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-40"
            :disabled="!isConnected || !inputText.trim()"
            @click="sendTextMessage"
          >
            <Send class="h-4 w-4" /> 发送
          </button>
        </div>
      </div>

      <!-- Drag overlay -->
      <div
        v-if="isDragging"
        class="pointer-events-none absolute inset-0 flex items-center justify-center bg-indigo-950/80 backdrop-blur-sm"
      >
        <div class="rounded-2xl border-2 border-dashed border-indigo-400 px-10 py-8 text-center">
          <p class="text-lg font-semibold text-indigo-200">松开即可发送文件到手机</p>
          <p class="mt-1 text-xs text-indigo-300">≤50MB 自动下载，>50MB 手机端点击按需拉取</p>
        </div>
      </div>

      <!-- Image Lightbox Viewer -->
      <div
        v-if="lightboxImage"
        class="fixed inset-0 z-50 flex flex-col items-center justify-center bg-black/85 p-6 backdrop-blur-sm"
        @click.self="closeLightbox"
      >
        <button
          type="button"
          class="absolute right-5 top-5 flex h-10 w-10 items-center justify-center rounded-full bg-slate-900/90 text-slate-200 hover:bg-slate-800 hover:text-white"
          title="关闭预览 (Esc)"
          @click="closeLightbox"
        >
          <X class="h-5 w-5" />
        </button>
        <img
          :src="lightboxImage.src"
          :alt="lightboxImage.name || '图片大图预览'"
          class="max-h-[85vh] max-w-[90vw] rounded-xl object-contain shadow-2xl"
        />
        <p v-if="lightboxImage.name" class="mt-3 text-xs text-slate-300">
          {{ lightboxImage.name }}
        </p>
      </div>
    </main>
  </div>
</template>
