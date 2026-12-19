<div align="center">

# TinySync

**轻量、隐私友好、低开销的 Windows + Android 局域网文件互传、剪贴板同步与无线投屏反控助手**

**简体中文** | [English](./README_EN.md)

[![Platform](https://img.shields.io/badge/Platform-Windows%20%7C%20Android-4f46e5?style=flat-square)](./docs/DESIGN.md)
[![Desktop](https://img.shields.io/badge/Desktop-Tauri%202%20%2B%20Rust%20%2B%20Vue%203-f97316?style=flat-square)](./desktop)
[![Android](https://img.shields.io/badge/Android-Kotlin%20%2B%20Jetpack%20Compose-10b981?style=flat-square)](./android)
[![License](https://img.shields.io/badge/License-Apache--2.0-blue?style=flat-square)](#开源协议与致谢)

</div>

---

## 项目简介

**TinySync** 是一款专注于 **Windows 与 Android** 跨端协同的局域网效率工具。它以「局域网版文件传输助手」为交互心智，**无需云端服务器、无需账号登录、消息流仅内存保留（断开即清空）**，同时内置了针对 Android 手机的 **Wi-Fi 过热硬熔断保护** 与基于 `scrcpy` 协议的 **零 FFmpeg 低延迟无线投屏反控**。

---

## 核心特性

### 1. 局域网文件与剪贴板互传
- **会话流交互**：文本、截图和文件按时间线混排，1 对 1 临时会话，断开即清空内存记录（已保存落盘的文件永久保留）。
- **双向剪贴板同步（纯文本 + 截图）**：
  - **PC → 手机**：Win32 `GetClipboardSequenceNumber()` 零拷贝门控监听（空闲 ~0% CPU），附带 `EchoGuard` 哈希防回环，支持截图自动同步。
  - **手机 → PC**：合规适配 Android 10+，通过**常驻通知栏快捷按钮 / 下拉快捷磁贴（Quick Settings Tile）/ 系统「分享」菜单**一键触发，无需 Root 或无障碍权限。
- **GB 级大文件流式传输 + 断点续传**：全程 64 KB 流式读写不爆内存，支持 HTTP `Range` / `Content-Range` 断点续传；小文件自动下载、大文件（>50 MB）按需点击拉取。
- **图片内联预览与按需保存**：双端均支持会话内缩略图预览与点击放大灯箱，用户点击消息上的「下载/保存到相册」后才正式写入本地（Android 10+ 通过 MediaStore 免权限写入 `Pictures/TinySync` 与 `Download/TinySync`）。

### 2. 安卓投屏与桌面直接反控（无需 Root）
- **独立可置顶悬浮小窗**：支持始终置顶、**鼠标移出自动隐藏顶底控制栏（纯屏沉浸模式）**、横竖屏零黑边自适应，以及**自动读取手机屏幕真实物理 R 角** 1:1 渲染。
- **零 FFmpeg 轻量 GPU 硬解**：Rust 层通过 `bytes::Bytes` 零拷贝转发 H.264 码流，前端利用 WebView2 原生 **WebCodecs (`VideoDecoder`)** 硬件解码 + `requestAnimationFrame` 合批渲染，CPU/显存占用极低。
- **免输无线配对与自动发现**：支持 **Android 11+ 原生「使用二维码配对设备」** 扫码零输入配对 + 按需 mDNS 自动发现无线端口（投屏开始或关窗即停，0 常驻开销），并支持 USB 直连与 USB 一键转无线。
- **完整反控与国产机适配**：支持鼠标点击滑动、滚轮、右键返回、底部物理键（返回/主页/多任务/音量±/电源）、一键「熄屏投屏」、无感透明中文 IME 输入以及拖文件到投屏画面直传；当小米/红米 HyperOS、OPPO、vivo 等系统拦截 `INJECT_EVENTS` 时，**自动无缝切换至内核级 UHID 虚拟触屏 + 虚拟键盘 + Consumer 功能键**。
- **四档画质预设**：原画（14 Mbps）/ 1440p（8 Mbps）/ 1080p（6 Mbps）/ 720p 省电（3 Mbps），且静止画面自动降至 0 fps。

### 3. 安全、隐私与硬件保护
- **端到端局域网加密**：桌面端每次启动在内存生成临时自签名 TLS 证书，Android 端严格校验 SHA-256 证书指纹 + **4 位安全短码（SAS）**人工确认，防公共 Wi-Fi 窃听与误连。
- **手机 Wi-Fi 过热硬熔断（`ThermalGuard`）**：双源监测（电池温度默认 `42°C`，38°C–45°C 可调 + Android 10+ 系统 `ThermalStatus` 兜底）；超温瞬间中断大文件传输与无线投屏并强告警，降温 2°C 后由用户手动断点续传恢复。
- **极致低开销设计**：桌面端紧凑 Tokio 运行时 + 系统托盘常驻；Android 端待机不占 Android 15 `dataSync` 前台服务配额、连接或退后台自动关闭 UDP 发现、移除冗余图标库瘦身 DEX。

---

## 系统架构

```mermaid
flowchart LR
    subgraph PC["Windows 桌面端 (Tauri 2 · Rust + Vue 3)"]
        PC_UI["Vue 3 + TS + Tailwind\n主会话窗 / 悬浮投屏小窗 (WebCodecs)"]
        PC_CORE["Rust Core\naxum (HTTPS/WSS) · UDP发现 · 剪贴板监听\nscrcpy-server 协议客户端 · 按需 mDNS"]
        PC_UI <-->|"Tauri IPC / 本地二进制 WS"| PC_CORE
    end

    subgraph PHONE["Android 移动端 (Kotlin + Jetpack Compose)"]
        PH_APP["TinySync App\nOkHttp (TLS指纹锁定) · 前台服务\nThermalGuard 过热硬熔断 · 快捷磁贴"]
        PH_ADB["Android adbd + scrcpy-server\nMediaCodec 硬编 · InputManager / UHID"]
    end

    PC_CORE <==>|"UDP 45888 发现 / 二维码直连"| PH_APP
    PC_CORE <==>|"HTTPS (Range断点) + WSS (TLS + SAS)"| PH_APP
    PC_CORE <==>|"USB / 无线 ADB (TCP H.264 + 控制流)"| PH_ADB
```

详细技术规格书请参阅：
- 局域网互传与温控设计：[docs/DESIGN.md](./docs/DESIGN.md)
- 投屏与反控协议设计：[docs/SCREEN_MIRROR_DESIGN.md](./docs/SCREEN_MIRROR_DESIGN.md)

---

## 快速上手（免 USB 局域网使用）

确保 Windows 电脑与 Android 手机处于**同一个 Wi-Fi 局域网**：

### 1. 文件与剪贴板互传
1. 启动 Windows 端 TinySync（首次启动若弹出 Windows 防火墙提示，请勾选「专用网络」并点击**允许**）。
2. 在 Android 手机安装并打开 TinySync App：
   - **自动发现**：等待 2–3 秒点击列表中出现的电脑名称 → 在电脑端核对 4 位安全短码点击「允许连接」。
   - **扫码直连**：若企业/校园网拦截 UDP 广播，点击电脑左侧栏「展开扫码直连码」，手机端点击「扫码连接」一扫即连。

### 2. 纯无线投屏与反控（Android 11+）
1. 手机开启「设置 → 开发者选项 → **无线调试**」。
2. 在桌面端点击左侧栏 **「手机投屏控制」** 打开独立小窗 → 点击右上角 **Wi-Fi 图标**。
3. 手机进入「无线调试 → **使用二维码配对设备**」，直接扫描小窗中的配对二维码，桌面端将自动完成配对与连接（若内网拦截 mDNS，可在下方手动输入 `IP:端口` 与配对码，或先插一次 USB 点「USB 一键转无线」）。
4. 选中设备点击 **「投屏」** 即可体验。

---

## 本地构建与开发

### 目录结构
```text
TinySync/
├── docs/                       # 产品与技术设计规格文档
├── desktop/                    # Windows 桌面端 (Tauri 2: Rust + Vue 3 + TypeScript + Tailwind)
│   ├── src/                    # Vue 3 主窗口与独立悬浮投屏小窗
│   └── src-tauri/              # Rust 核心服务、TLS、剪贴板监听、scrcpy 协议与 mDNS
└── android/                    # Android 移动端 (Kotlin + Jetpack Compose)
    └── app/src/main/java/com/tinysync/
        ├── network/            # UDP 发现、TLS 指纹锁定、WSS/HTTPS Range 断点续传
        ├── service/            # 前台服务、通知栏快捷发送、Quick Settings Tile
        ├── thermal/            # ThermalGuard Wi-Fi 过热硬熔断保护
        └── ui/                 # Compose 会话流、ZXing 扫码与内联图片预览
```

### 环境要求
- **Windows 桌面端**：Node.js 18+、Rust stable（`x86_64-pc-windows-msvc`）、Visual Studio C++ Build Tools、WebView2（Windows 10/11 默认自带）
- **Android 移动端**：JDK 17 / 21、Android SDK（API 35）
- **投屏依赖**：需本机已安装 Android `platform-tools`（`adb`），并配置 `ANDROID_HOME` 或加入 `PATH`

### 构建与运行命令

#### 1. Windows 桌面端
```powershell
cd desktop
npm install

# 开发模式运行
npm run tauri dev

# 打包正式安装包 (.msi / .exe)
npm run tauri build
```

#### 2. Android 移动端
```powershell
cd android

# 编译调试版 APK (产物位于 app/build/outputs/apk/debug/app-debug.apk)
.\gradlew.bat assembleDebug

# 编译 R8 混淆瘦身版 Release APK
.\gradlew.bat assembleRelease
```

---

## 常见问题（FAQ）

<details>
<summary><b>1. 为什么电脑搜不到手机或手机搜不到电脑？</b></summary>

- 请确认双端连在同一个路由器/子网下，且路由器未开启「AP 隔离」。
- 检查 Windows 防火墙是否放行了 `tinysync-desktop`（UDP `45888` 与 TCP `45889`）。
- 若处于企业/校园网拦截 UDP 广播的环境，直接点击桌面端「展开扫码直连码」用手机扫码即可绕过广播发现。
</details>

<details>
<summary><b>2. 小米 / 红米 / OPPO / vivo 真机无线投屏能看到画面但点不动？</b></summary>

- TinySync 已内置 **UHID 内核级虚拟触屏与功能键自动切换**：检测到系统拦截 `INJECT_EVENTS` 时会自动启用 `UHID` 模式（顶部显示 `· UHID`），通常无需手动折腾即可直接操控。
- 若希望使用原生软件注入通道，可在手机「开发者选项」中开启对应开关：小米/红米开启 **USB 调试** 与 **USB 调试（安全设置）**，OPPO/一加开启 **禁止权限监控**，vivo 开启 **USB 模拟点击**。
</details>

<details>
<summary><b>3. 为什么无线投屏会突然暂停并显示红色告警？</b></summary>

- 这是 TinySync 内置的 **Wi-Fi 过热硬熔断保护**。当手机端 TinySync App 监测到机身温度达到设定阈值（默认 `42°C`）或系统上报严重温控时，会自动停止无线传输与投屏编码以保护 Wi-Fi 硬件；待机身降温 2°C 后即可手动点击恢复（USB 有线投屏不受此限制）。
</details>

---

## 参与贡献

欢迎提交 Issue 反馈问题、提出功能建议，或直接发起 Pull Request！
1. Fork 本仓库并创建你的特性分支（`git checkout -b feat/your-feature`）
2. 提交前请确保桌面端通过 `npm run build` + `cargo check`（0 警告），Android 端通过 `.\gradlew.bat assembleDebug`
3. 发起 Pull Request 并简述改动内容与测试环境

---

## 开源协议与致谢

- 本项目采用 **[Apache License 2.0](./LICENSE)** 开源协议。
- 投屏与反控服务端组件复用了开源项目 **[Genymobile/scrcpy](https://github.com/Genymobile/scrcpy)**（Apache License 2.0），特此致谢！
- 移动端二维码扫描使用了 **[zxing-android-embedded](https://github.com/journeyapps/zxing-android-embedded)**（Apache License 2.0）。
