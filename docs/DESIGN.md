# TinySync 产品与技术设计规格书（MVP）

> **定位**：面向 Windows + Android 的轻量、隐私友好型「局域网文件传输助手」。支持 1 对 1 临时会话、双向剪贴板同步、多文件与 GB 级大文件断点流式传输，以及手机端 Wi-Fi 过热硬熔断保护。

---

## 1. 核心设计原则与功能边界

| 维度 | MVP 规格 |
| :--- | :--- |
| **目标平台** | Windows（Tauri 2: Rust + Vue 3 + TypeScript + Tailwind CSS）<br>Android（Kotlin + Jetpack Compose） |
| **产品形态** | 双端客户端，采用「会话流（类文件传输助手）」交互心智 |
| **连接拓扑** | 1 对 1 临时会话；消息流**仅内存保留**，断开连接即清空（已下载落盘的文件永久保存在本地下载目录） |
| **发现与配对** | UDP 局域网广播 / mDNS 自动发现 + 二维码 / 手动输入 `IP:Port` 兜底；每次建立会话需接收方**手动确认**并核对 **4 位安全短码（SAS）**，不做长期配对管理 |
| **传输安全** | 临时自签名 TLS 证书；控制面走 **WSS**，数据面走 **HTTPS** |
| **剪贴板同步** | 支持 **纯文本 + 图片（截图）**<br>• **PC → 手机**：自动监听并同步写入手机剪贴板 + 插入会话流<br>• **手机 → PC**：通知栏按钮 / 下拉快捷磁贴（Quick Settings Tile）/ 系统「分享」菜单一键发送 |
| **文件传输** | 支持多文件 + GB 级流式直传（单文件 HTTP `Range` 断点续传）；MVP 暂不做文件夹传输<br>• `≤ 50 MB` 的小文件与图片：自动下载到默认目录<br>• `> 50 MB` 的大文件：会话流展示文件卡片，用户点击后开始拉取 |
| **手机 Wi-Fi 过热保护** | **单一阈值硬熔断**（默认 `42°C`，支持 `38°C–45°C` 可调）+ Android 系统 `ThermalStatus` 兜底；超温瞬间中断大文件传输并强告警，降温后需用户手动点击继续 |

---

## 2. 系统总体架构

```mermaid
flowchart LR
    subgraph PC["Windows 桌面端 (Tauri 2)"]
        PC_UI["Vue 3 + TS + Tailwind\n会话流 / 设备列表 / 二维码"]
        PC_CORE["Rust Core\naxum (HTTPS/WSS) + UDP 发现\nWin32 剪贴板监听 + 文件流 I/O"]
        PC_UI <-->|Tauri IPC| PC_CORE
    end

    subgraph PHONE["Android 移动端 (Kotlin + Compose)"]
        PH_UI["Jetpack Compose\n会话流 / 扫码 / 温度状态条"]
        PH_SVC["Foreground Service\nOkHttp (WSS/HTTPS) + 温控熔断器\n通知栏快捷发送 / 快捷磁贴 / 分享入口"]
        PH_UI <-->|StateFlow / ViewModel| PH_SVC
    end

    PC_CORE <==>|"1. UDP/mDNS 发现 (或扫码直连)"| PH_SVC
    PC_CORE <==>|"2. 控制面: WSS (TLS 自签证书 + SAS)"| PH_SVC
    PC_CORE <==>|"3. 数据面: HTTPS 流式传输 (支持 Range)"| PH_SVC
```

### 角色约定（Server / Client）
为简化 NAT、防火墙与移动网络行为，**MVP 统一由 Windows 桌面端作为本地 HTTPS/WSS 服务端，Android 手机端作为客户端主动连接**（双向均可发起连接邀请：若 PC 在列表点击某台手机，PC 通过 UDP 单播通知手机来连，或手机直接点击列表中的 PC / 扫 PC 二维码发起连接）。

---

## 3. 设备发现与安全握手协议

### 3.1 自动发现（UDP 广播）
- 默认发现端口：`UDP 45888`（可配置）。
- PC 端启动后每 `2s` 向局域网广播（`255.255.255.255:45888` 与各活跃网卡子网广播地址）发送在线宣告包：
```json
{
  "protocol": "tinysync/1",
  "type": "beacon",
  "deviceId": "pc-uuid-v4",
  "deviceName": "DESKTOP-WIN11",
  "platform": "windows",
  "httpsPort": 45889,
  "certFingerprint": "SHA256:AB12CD34..."
}
```
- **兜底直连（扫码 / 手动 IP）**：PC 端随时可生成二维码，内容为 JSON 或自定义 URI：
  `tinysync://connect?ip=192.168.1.10&port=45889&fp=SHA256:...&token=one-time-token`

### 3.2 临时 TLS 证书与 4 位安全短码（SAS）
1. PC 端每次启动在内存中生成一对临时自签名 ECDSA P-256 证书（`rcgen`），并计算其 SHA-256 指纹 `certFingerprint`。
2. 手机端通过自定义 `X509TrustManager` 校验服务端证书指纹必须严格匹配发现包或二维码中的 `certFingerprint`（防止局域网劫持）。
3. 手机端发起握手请求 `POST /api/v1/session/request`，携带自身 `deviceId`、`deviceName` 与随机 `clientNonce`。
4. 双方基于 `SHA256(certFingerprint + clientNonce + serverNonce)` 取前 16 bit 模 10000，独立计算出 **4 位数字安全短码（如 `4829`）**。
5. PC 端弹出连接确认框并展示 `4829`（若是手机扫 PC 二维码且携带一次性 `token`，可免二次确认或仅展示短码快速确认）。PC 点击「允许」后下发一次性 `sessionToken`。
6. 手机端携 `sessionToken` 建立 `WSS /api/v1/ws` 长连接，会话进入 `CONNECTED` 状态。

---

## 4. 控制面（WSS）与数据面（HTTPS）协议

### 4.1 WSS 消息信封格式
所有控制面消息均采用统一 JSON 信封：
```json
{
  "id": "msg-uuid",
  "type": "clipboard.text | clipboard.image | file.offer | file.status | thermal.pause | ping | pong | session.close",
  "timestamp": 1734600000000,
  "payload": {}
}
```

#### 核心消息类型
1. **`clipboard.text`**：同步纯文本
   ```json
   { "text": "https://example.com", "source": "auto | manual" }
   ```
2. **`clipboard.image`**：同步截图/图片（元数据走 WSS，二进制体走 HTTPS）
   ```json
   { "fileId": "f-uuid", "mime": "image/png", "size": 245120, "width": 1920, "height": 1080 }
   ```
3. **`file.offer`**：发送单个或多个文件邀约
   ```json
   {
     "fileId": "f-uuid",
     "name": "demo.mp4",
     "size": 1073741824,
     "mime": "video/mp4",
     "sha256": "optional-or-post-calc",
     "autoDownload": false
   }
   ```
   > 规则：`size <= 52428800`（50 MB）时 `autoDownload: true`，否则 `false`。
4. **`file.status`**：同步传输状态与进度（`downloading` / `paused_user` / `paused_overheat` / `completed` / `cancelled` / `error`）
   ```json
   { "fileId": "f-uuid", "state": "paused_overheat", "transferredBytes": 314572800, "temperatureC": 42.3 }
   ```
5. **`thermal.pause`**：手机触发 Wi-Fi 过热硬熔断时的全局通知
   ```json
   { "temperatureC": 42.5, "thresholdC": 42.0, "reason": "battery_threshold | system_thermal_severe" }
   ```

### 4.2 数据面（HTTPS 流式传输 + 断点续传）
所有请求均需携带 `Authorization: Bearer <sessionToken>`。

- **手机下载 PC 文件**：`GET /api/v1/files/{fileId}`
  - 支持标准 HTTP `Range: bytes=<offset>-` 请求头，返回 `206 Partial Content` 与 `Content-Range`，实现熔断暂停后的零重传续传。
- **手机上传文件到 PC**：
  - 查询已接收偏移量：`HEAD /api/v1/uploads/{fileId}` -> 返回响应头 `X-Upload-Offset: <bytes>`
  - 分块/流式续传：`PUT /api/v1/uploads/{fileId}`，携带 `Content-Range: bytes <offset>-<end>/<total>`，PC 端以 `OpenOptions` seek 写入临时 `.part` 文件，完成后原子重命名。

---

## 5. 关键端侧机制设计

### 5.1 Windows 剪贴板监听与防回环（Echo Suppression）
- 使用 Win32 `AddClipboardFormatListener` 监听 `WM_CLIPBOARDUPDATE`（低 CPU 占用，无轮询）。
- 支持读取 `CF_UNICODETEXT` 与 `CF_DIB` / PNG 图片。
- **防回环**：当 PC 收到手机发来的文本/图片并写入 Windows 剪贴板前，先记录 `lastRemoteHash` 与 `suppressUntil = now + 1500ms`。监听回调若在抑制窗口内且内容哈希等于 `lastRemoteHash`，直接忽略，避免死循环。

### 5.2 Android 剪贴板快捷触发（合规绕过 Android 10+ 限制）
- 会话连接时启动 `ForegroundService`（类型 `connectedDevice` / `dataSync`），常驻通知栏显示：
  - 连接状态 + 当前机身温度（如 `已连接 DESKTOP-WIN11 · 35.2°C`）
  - 快捷按钮：**「发送剪贴板」**、**「断开」**
- 点击通知栏「发送剪贴板」或下拉 **Quick Settings Tile** 时，拉起一个透明无动画的 `ClipboardProxyActivity`（`Theme.Translucent.NoTitleBar`），在 `onWindowFocusChanged(true)` 瞬间读取 `ClipboardManager` 文本/图片，投递给 Service 发送后立即 `finish()`，全程耗时 <150ms，无需 Root 或无障碍权限。
- 注册 `ACTION_SEND` / `ACTION_SEND_MULTIPLE` Intent Filter，支持从相册、微信、文件管理器直接系统分享到 TinySync。

### 5.3 Android 手机端 Wi-Fi 过热硬熔断保护
1. **双源温度监测器（`ThermalGuard`）**：
   - 注册 `BroadcastReceiver(ACTION_BATTERY_CHANGED)`，实时获取 `EXTRA_TEMPERATURE / 10.0f`（°C）。
   - 在 Android 10+ 注册 `PowerManager.OnThermalStatusChangedListener`，监测 `THERMAL_STATUS_SEVERE` 及以上状态。
2. **硬熔断逻辑**：
   - 用户可在设置中调整阈值 `thresholdC`（默认 `42.0°C`，范围 `38.0°C ~ 45.0°C`）。
   - 一旦 `currentTemp >= thresholdC` 或系统进入 `SEVERE/CRITICAL`：
     1. 立即 `cancel()` 当前所有正在进行的大文件 OkHttp Call（保留 `.part` 临时文件与偏移量）。
     2. 释放任何持有的高功耗网络锁（且默认不申请 `WIFI_MODE_FULL_HIGH_PERF`）。
     3. 通过 WSS 发送 `thermal.pause` 与各文件的 `paused_overheat` 状态给 PC。
     4. 手机端弹出高优先级过热告警 Dialog + 通知提醒：「设备温度达到 42.x°C，为保护 Wi-Fi 硬件已自动暂停文件传输，请待降温后手动继续」。
3. **滞回防抖与手动恢复**：
   - 仅当温度回落至 `thresholdC - 2.0°C` 以下且系统 ThermalStatus 恢复正常时，「继续传输」按钮才解除锁定（或提示仍在高温区），由用户**手动点击**后按 `Range` / `X-Upload-Offset` 断点续传。

---

## 6. 建议仓库目录结构（Monorepo）

```text
TinySync/
├── docs/
│   └── DESIGN.md               # 本设计规格书
├── desktop/                    # Windows 桌面端 (Tauri 2)
│   ├── src/                    # Vue 3 + TypeScript + Tailwind CSS
│   └── src-tauri/              # Rust 核心 (axum, rustls, rcgen, win32 clipboard)
└── android/                    # Android 移动端 (Kotlin + Jetpack Compose)
    ├── app/
    │   └── src/main/java/com/tinysync/
    │       ├── network/        # UDP 发现、TLS 校验、WSS/HTTPS + Range 续传
    │       ├── service/        # 前台服务、通知栏、Quick Settings Tile
    │       ├── thermal/        # ThermalGuard Wi-Fi 过热硬熔断器
    │       └── ui/             # Compose 会话流、扫码、设置页
    └── build.gradle.kts
```

---

## 7. MVP 迭代里程碑

- **M1：基础联通闭环** — 双端工程骨架、UDP 广播发现 + 扫码直连、临时自签 TLS + 4 位短码确认、WSS 会话流文本互发。
- **M2：剪贴板与文件传输** — Windows 自动剪贴板监听（防回环）、Android 通知栏/快捷磁贴/系统分享触发、截图与 ≤50MB 自动下载、>50MB 手动拉取与 HTTP `Range` 断点续传。
- **M3：Wi-Fi 过热硬熔断与打磨** — `ThermalGuard` 双源测温、硬熔断暂停与降温手动恢复、Windows 系统托盘、拖拽发文件与打包分发。
