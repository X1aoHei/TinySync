<div align="center">

# TinySync

**Lightweight, privacy-friendly LAN file sharing, clipboard sync, and wireless screen mirroring & remote control for Windows + Android**

[简体中文](./README.md) | **English**

[![Platform](https://img.shields.io/badge/Platform-Windows%20%7C%20Android-4f46e5?style=flat-square)](./docs/DESIGN.md)
[![Desktop](https://img.shields.io/badge/Desktop-Tauri%202%20%2B%20Rust%20%2B%20Vue%203-f97316?style=flat-square)](./desktop)
[![Android](https://img.shields.io/badge/Android-Kotlin%20%2B%20Jetpack%20Compose-10b981?style=flat-square)](./android)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue?style=flat-square)](#license--acknowledgements)

</div>

---

## Overview

**TinySync** is a local-network productivity tool built specifically for **Windows and Android** synergy. Designed around a clean chat-stream ("File Transfer Assistant") experience, it requires **no cloud server, no account login, and keeps session messages in memory only (cleared upon disconnect)**. It also features a **Wi-Fi overheat hard-breaker (`ThermalGuard`)** to protect mobile hardware, plus **zero-FFmpeg, low-latency wireless screen mirroring and desktop remote control** powered by the `scrcpy` protocol and WebCodecs GPU decoding.

---

## Key Features

### 1. LAN File Transfer & Clipboard Sync
- **Chat-Stream UX**: Text, screenshots, and files appear in one unified timeline; 1-on-1 ephemeral sessions clear in-memory history upon disconnect while saved files stay safely on disk.
- **Bi-Directional Clipboard Sync (Text + Screenshots)**:
  - **PC → Phone**: Zero-copy Win32 `GetClipboardSequenceNumber()` polling gate (~0% idle CPU) with `EchoGuard` loop suppression and automatic screenshot sync.
  - **Phone → PC**: Compliant with Android 10+ background clipboard restrictions via **persistent notification action / Quick Settings Tile / system Share Sheet**—no Root or Accessibility permissions required.
- **GB-Scale Streaming & Resumable Transfers**: 64 KB chunked streaming I/O with zero memory bloat and HTTP `Range` / `Content-Range` resume support. Small files auto-download; large files (>50 MB) download on demand.
- **Inline Image Preview & On-Demand Save**: Both ends display inline thumbnails with a click-to-zoom lightbox; images are only exported to local storage (`Pictures/TinySync` or `Downloads/TinySync`) when you explicitly tap Save.

### 2. Android Screen Mirroring & Desktop Remote Control (No Root)
- **Floating Always-on-Top Window**: Features **auto-hiding hover controls** (pure borderless phone screen when cursor leaves), zero-black-bar portrait/landscape aspect fitting, and **automatic physical R-corner matching** read from Android `dumpsys display`.
- **Zero-FFmpeg Hardware Decoding**: Rust forwards H.264 NAL streams with `bytes::Bytes` zero-copy over a local loopback binary WebSocket; Vue 3 decodes directly on GPU via Chromium WebView2 **WebCodecs (`VideoDecoder`)** + `requestAnimationFrame` coalescing.
- **Zero-Typing Wireless Pairing & Auto-Discovery**: Generates standard Android 11+ ADB QR pairing codes (`WIFI:T:ADB;...`) with on-demand mDNS auto-discovery (`_adb-tls-pairing` & `_adb-tls-connect`, automatically stopped when mirroring starts or window closes), plus USB direct and one-click USB-to-WiFi switching.
- **Full Control & OEM Compatibility**: Mouse tap/drag/scroll, right-click Back, hardware navigation buttons (Back, Home, Recents, Vol±, Power), one-click **Screen-Off Mirroring**, transparent Chinese/English IME input, and drag-and-drop file transfer onto the mirrored screen. Automatically falls back to **kernel-level UHID virtual touchscreen + keyboard + Consumer Control keys** when OEM ROMs (Xiaomi HyperOS, OPPO, vivo) block `INJECT_EVENTS`.
- **4 Quality Presets**: Original (14 Mbps) / 1440p (8 Mbps) / 1080p (6 Mbps) / 720p Eco (3 Mbps), with true 0 fps idle on static screens.

### 3. Security, Privacy & Hardware Safety
- **End-to-End LAN Encryption**: Ephemeral in-memory self-signed TLS certificates generated per desktop launch, strictly verified by Android via SHA-256 certificate fingerprint pinning + **4-digit SAS confirmation code**.
- **Mobile Wi-Fi Overheat Hard-Breaker (`ThermalGuard`)**: Dual-source monitoring (battery temperature default `42°C`, configurable `38°C–45°C`, plus Android 10+ `PowerManager.ThermalStatus` fallback). Immediately halts active transfers and wireless mirroring on overheat, unlocking manual resumable continuation after a `2°C` cooldown.
- **Low Resource Footprint**: Compact Tokio runtime + system tray residency on Windows; Android 15 `dataSync` FGS quota-compliant lifecycle, discovery disabled when connected/backgrounded, and slimmed DEX without bloated icon packs.

---

## Architecture

```mermaid
flowchart LR
    subgraph PC["Windows Desktop (Tauri 2 · Rust + Vue 3)"]
        PC_UI["Vue 3 + TS + Tailwind\nMain Chat Window / Floating Mirror Window (WebCodecs)"]
        PC_CORE["Rust Core\naxum (HTTPS/WSS) · UDP Beacon · Clipboard Watcher\nscrcpy-server Client · On-Demand mDNS"]
        PC_UI <-->|"Tauri IPC / Loopback Binary WS"| PC_CORE
    end

    subgraph PHONE["Android Mobile (Kotlin + Jetpack Compose)"]
        PH_APP["TinySync App\nOkHttp (Pinned TLS) · Foreground Service\nThermalGuard Hard-Breaker · Quick Tile"]
        PH_ADB["Android adbd + scrcpy-server\nMediaCodec HW Encode · InputManager / UHID"]
    end

    PC_CORE <==>|"UDP 45888 Discovery / QR Direct Connect"| PH_APP
    PC_CORE <==>|"HTTPS (Range Resume) + WSS (TLS + SAS)"| PH_APP
    PC_CORE <==>|"USB / Wireless ADB (TCP H.264 + Control)"| PH_ADB
```

Technical specifications (Chinese):
- LAN Transfer & Thermal Guard Spec: [docs/DESIGN.md](./docs/DESIGN.md)
- Screen Mirroring & Control Spec: [docs/SCREEN_MIRROR_DESIGN.md](./docs/SCREEN_MIRROR_DESIGN.md)

---

## Quick Start (Wireless LAN)

Connect both Windows PC and Android phone to the **same Wi-Fi network**:

### 1. File & Clipboard Sync
1. Launch TinySync on Windows (allow Private Network access if prompted by Windows Firewall).
2. Open TinySync on Android:
   - **Auto-Discovery**: Tap your PC in the discovered list → verify the 4-digit SAS code on PC and click Allow.
   - **QR Direct Connect**: Click "展开扫码直连码" on PC and scan with the Android app (bypasses UDP-blocked enterprise/campus Wi-Fi).

### 2. Wireless Screen Mirroring (Android 11+)
1. Enable **Settings → Developer Options → Wireless debugging** on Android.
2. Open **Phone Screen Mirroring** on TinySync Desktop → click the **Wi-Fi icon** in the top bar.
3. On Android, tap **Pair device with QR code** and scan the QR code shown in the mirror window—TinySync will automatically pair and connect over mDNS.
4. Select your device and click **Mirror**.

---

## Building from Source

### Prerequisites
- **Windows Desktop**: Node.js 18+, Rust stable (`x86_64-pc-windows-msvc`), Visual Studio C++ Build Tools, WebView2
- **Android Mobile**: JDK 17 / 21, Android SDK (API 35)
- **Mirroring**: Android `platform-tools` (`adb`) configured in `ANDROID_HOME` or `PATH`

### Commands
```powershell
# Windows Desktop
cd desktop
npm install
npm run tauri dev      # Development
npm run tauri build    # Production installer (.msi / .exe)

# Android Mobile
cd android
.\gradlew.bat assembleDebug    # Debug APK
.\gradlew.bat assembleRelease  # R8-minified Release APK
```

---

## Contributing

Issues and Pull Requests are welcome!
1. Fork the repository and create a feature branch (`git checkout -b feat/your-feature`).
2. Before submitting, verify `npm run build` & `cargo check` (0 warnings) in `desktop/`, and `.\gradlew.bat assembleDebug` in `android/`.
3. Open a Pull Request describing your changes and test setup.

---

## License & Acknowledgements

- Licensed under the **[Apache License 2.0](./LICENSE)**.
- Screen mirroring & remote control server protocol powered by **[Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)** (Apache License 2.0).
- Android QR code scanning powered by **[zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded)** (Apache License 2.0).
