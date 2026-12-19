# TinySync 安卓投屏与桌面反控技术设计方案（方案一：scrcpy 协议 + ADB）

> **目标**：在 TinySync 现有「局域网文件与剪贴板助手」基础上，新增**低延迟、低 CPU/内存、免 Root、支持 Wi-Fi 过热保护**的 Android 投屏与桌面端直接反控能力。
>
> **核心路线**：Windows 桌面端 Rust 层内置 `adb` 与 `scrcpy-server` 协议客户端，通过 USB 或 Android 11+ 无线调试（Wireless ADB）拉起手机端硬件编码推流；前端 Vue 3 使用 WebView2 原生 **WebCodecs (`VideoDecoder`) + `<canvas>`** 进行 GPU 硬件解码渲染，彻底免去 FFmpeg 依赖。

---

## 1. 总体架构与数据流

```mermaid
flowchart LR
    subgraph PHONE["Android 手机端（无需 Root）"]
        ADBD["adbd 守护进程\n(USB / Android 11+ 无线调试)"]
        SERVER["scrcpy-server (app_process)\nshell 权限\nMediaCodec H.264 硬编 + InputManager 注入"]
        APP["TinySync Android App\nThermalGuard 过热硬熔断监测"]
        ADBD -->|"启动 & 本地转发"| SERVER
    end

    subgraph PC["Windows 桌面端 (Tauri 2)"]
        subgraph RUST["Rust 后端 (src-tauri/src/mirror/)"]
            ADB_MGR["AdbManager\n设备枚举 / 无线配对 / adb forward"]
            SCRCPY_CLI["ScrcpyClient\n解析视频帧头(PTS/Size) + 编码控制指令"]
            WS_BRIDGE["本地二进制 WS/IPC 桥\n零拷贝推送 H.264 NAL 单元"]
        end

        subgraph VUE["Vue 3 前端 (MirrorPanel.vue)"]
            DECODER["WebCodecs VideoDecoder\nGPU 硬解 H.264 → VideoFrame"]
            CANVAS["HTML5 <canvas>\n渲染画面 + 鼠标/键盘/滚轮捕获"]
        end

        ADB_MGR -->|"1. push server + forward tcp:27183"| ADBD
        SERVER <==>|"2. TCP 视频流 (H.264) + 控制流 (二进制)"| SCRCPY_CLI
        SCRCPY_CLI -->|"3. 帧数据 (仅关键元数据 + NAL)"| WS_BRIDGE
        WS_BRIDGE -->|"4. ArrayBuffer"| DECODER
        DECODER -->|"5. drawImage + frame.close()"| CANVAS
        CANVAS -->|"6. 触摸/按键/滚轮指令"| SCRCPY_CLI
    end

    APP -.->|"现有 WSS: thermal.pause (≥42°C)"| RUST
```

### 为什么不直接调用 `scrcpy.exe` 黑盒进程，而用 Rust 对接 `scrcpy-server`？
| 对比项 | 外挂 `scrcpy.exe` 独立窗口 | **Rust 协议客户端 + WebCodecs 内嵌（本方案）** |
| :--- | :--- | :--- |
| **窗口体验** | 游离在 TinySync 之外的 SDL 独立窗口 | **原生内嵌在 TinySync 右侧/独立可停靠面板**，边看手机边拖文件 |
| **依赖体积** | 需打包 `scrcpy.exe` + SDL2 + FFmpeg（~25–40 MB） | 仅需极简 `adb.exe` + `scrcpy-server` JAR（**< 3 MB**），解码靠系统 WebView2 GPU |
| **与现有能力联动** | 难感知 `ThermalGuard`、难复用拖拽发文件 | **拖文件直接落到投屏画面即触发 TinySync 传文件**；手机过热瞬间自动停流 |

---

## 2. 手机接入与配对流程（无线优先 + USB 兜底）

为了兼顾「免插线」与「稳定易用」，支持三种接入方式：

### 2.1 Android 11+ 无线调试（免插线，推荐）
1. **首次配对（仅需一次）**：
   - 手机进入「开发者选项 → 无线调试 → 使用配对码配对设备」，获得 `IP:配对端口` 和 `6位配对码`。
   - TinySync 桌面端提供简洁引导弹窗（**自动预填已连接手机的局域网 IP**，用户只需填 5 位端口与 6 位配对码），Rust 执行：`adb pair <ip>:<pairPort> <code6>`。
2. **建立无线连接**：
   - 填入无线调试主界面显示的连接端口（IP 仍自动预填，MVP 阶段不引入 mDNS 监听以避免 Windows 防火墙/内网兼容坑）。
   - Rust 执行：`adb connect <ip>:<connectPort>`。

### 2.2 USB 一键转无线（适配 Android 10 及更早机型）
- 插上 USB 线后，`AdbManager` 自动识别设备；支持一键点击「切换为无线投屏」：
  1. `adb -s <serial> tcpip 5555`
  2. 获取手机局域网 IP（优先复用已连接的 TinySync WSS 会话 IP，或 `adb shell ip route`）
  3. `adb connect <phoneIp>:5555`，随后可拔掉数据线。

### 2.3 纯 USB 有线直连（零 Wi-Fi 发热，最低延迟）
- 直接走 `adb forward tcp:<localPort> localabstract:scrcpy_<scid>`，画面与控制全程走 USB 通道，**完全不消耗 Wi-Fi 射频功耗**，适合长时间重度操控。

---

## 3. `scrcpy-server` 启动与通信协议设计（兼容 scrcpy 3.x）

### 3.1 启动参数与三档画质预设
Rust 后端通过 `adb push scrcpy-server /data/local/tmp/tinysync-scrcpy.jar` 推送服务端，随后以 `adb shell CLASSPATH=/data/local/tmp/tinysync-scrcpy.jar app_process / com.genymobile.scrcpy.Server <version> ...` 启动：

| 参数 | 原画高清（USB / 5GHz 优选） | 清晰办公（推荐默认） | 防热省电（长时间无线） | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `scid` | 随机 31-bit 十六进制 | 同左 | 同左 | 隔离抽象命名空间 `localabstract:scrcpy_<scid>`，防止与用户本机其他 scrcpy 冲突 |
| `video_codec` | `h265`（自动回退 `h264`） | `h265`（自动回退 `h264`） | `h265`（自动回退 `h264`） | 优先 H.265（同码率画质提升 30%–40%），前端探测不支持则自动降级 H.264 |
| `max_size` | `0`（原生分辨率）或 `1920` | `1440`（长边） | `960`（长边） | 1440 长边即可保证小号中文文字边缘锐利 |
| `max_fps` | `60` | `60` | `30` | 静态画面不编码，动态上限可控 |
| `video_bit_rate` | `12000000`–`16000000` (12–16 Mbps) | `8000000` (8 Mbps) | `4000000` (4 Mbps) | 兼顾清晰度与局域网 Wi-Fi 温控 |
| `video_codec_options` | `i-frame-interval=2,repeat-previous-frame-after=100000` | 同左（H.264 时追加 `profile=8`） | 同左 | 缩短关键帧间隔、High Profile 与滑停补帧，防止静态文字糊屏 |
| `audio` | `false` | `false` | `false` | **明确不做音频转发**，彻底省去音频编码与蓝牙/Wi-Fi 共存开销 |
| `control` | `true` | `true` | `true` | 开启独立控制 Socket |
| `send_frame_meta` | `true` | `true` | `true` | 发送 12 字节帧头（PTS + flags + size），便于 WebCodecs 精确切分 Config/Key/Delta 帧 |
| `power_off_on_close` | `false` | `false` | `false` | 结束投屏不误锁手机 |
| `stay_awake` | `true` | `true` | `false` | 充电/有线时保持唤醒 |
| `clipboard_autosync` | `false` | `false` | `false` | **关键**：关闭 scrcpy 自带剪贴板同步，避免与 TinySync 现有 `EchoGuard` 剪贴板系统冲突 |

### 3.2 双 Socket 建连握手（`tunnel_forward=true`）
1. Rust 建立端口转发：`adb forward tcp:<localPort> localabstract:scrcpy_<scid>`。
2. Rust 按顺序向 `127.0.0.1:<localPort>` 建立两条 TCP 连接：
   - **Socket 1（视频流）**：读取 1 字节 dummy byte（`0x00`）确认连通 → 读取 64 字节设备名 → 读取 12 字节视频编解码元数据（4B codec_id `h264` + 4B width + 4B height）。
   - **Socket 2（控制流）**：纯双向二进制指令通道，用于向手机下发触摸、按键、滚轮、熄屏等指令。

### 3.3 视频帧解析与 WebCodecs 零拷贝桥接
- **帧格式**：每帧由 `12 字节包头 + N 字节 H.264 负载` 组成：
  - `8 bytes`：`pts_and_flags`（最高位 bit63 = `config` 标志表示 SPS/PPS；bit62 = `keyframe` 标志；低 62 位为微秒级 PTS）
  - `4 bytes`：`packet_size`（大端 `u32`）
- **为什么不走 Tauri JSON Event 推视频帧？**
  - Tauri `app.emit()` 会把 `Vec<u8>` 序列化成 JSON 数字数组，4 Mbps 视频流会把 CPU 和 IPC 打爆！
  - **正确方案**：在 Rust 本地回环 `127.0.0.1:<ephemeralPort>` 复用现有 Axum 挂一条**仅限本机访问的二进制 WebSocket**（带一次性随机 token），直接发送原始二进制帧（`1 字节类型标志 + H.264 Annex-B 负载`），前端收到 `ArrayBuffer` 直接喂给 `new EncodedVideoChunk(...)` → `VideoDecoder.decode()`！
- **前端解码与防内存泄漏铁律**：
  - 收到 `config` 包（SPS/PPS/VPS）时保存并在后续 `keyframe` 前拼接，或用于初始化/重配 `VideoDecoder.configure({ codec, hardwareAcceleration: 'prefer-hardware', optimizeForLatency: true })`。
  - 每渲染完一帧，**必须立刻调用 `frame.close()`**，防止 GPU 显存堆积 OOM。
  - 若 `decoder.decodeQueueSize > 3`（画面积压），自动丢弃非关键帧直到下一个 Keyframe，保证永远低延迟不越拖越慢。

### 3.4 画质保障专项设计（编码 + 传输 + HiDPI 渲染全链路）
1. **H.265 (HEVC) 自动探测与回退**：
   - 启动投屏前，前端先调用 `VideoDecoder.isConfigSupported({ codec: 'hev1.1.6.L93.B0', hardwareAcceleration: 'prefer-hardware' })` 检测本机 WebView2 + GPU 硬解能力；
   - 支持则告知 Rust 以 `video_codec=h265` 启动 `scrcpy-server`，同等码率下画质提升 30%–40%、文字更清晰且带宽更省；不支持则自动回退 `h264`（搭配 `profile=8` High Profile）。
2. **静态文字锐利度调优（`MediaCodec` 参数）**：
   - 透传 `i-frame-interval=2` 与 `repeat-previous-frame-after=100000`（100ms），避免快速滑动停下后画面停留在低质量的过渡 P 帧上，保证聊天记录、文档和代码小字迅速收敛清晰。
3. **零二次压缩与可靠传输**：
   - Rust 层纯二进制透传原始编码 NAL 单元，绝不转码；底层走 `adb forward` TCP 通道，杜绝 UDP 丢包引起的花屏、绿屏与马赛克。
4. **桌面端 HiDPI / WebGL2 渲染防糊屏**：
   - Windows 常见 `125% / 150% / 200%` 系统缩放下，`<canvas>` 的物理缓冲尺寸必须严格等于视频源像素（`canvas.width = frame.displayWidth`，`canvas.height = frame.displayHeight`），仅用 CSS 做容器等比展示，杜绝 CSS 像素拉伸导致的发糊；
   - 优先使用 **WebGL2** 直接上传 `VideoFrame` 纹理渲染（或 2D Context 开启 `imageSmoothingQuality = 'high'`），保留 `VideoFrame.colorSpace`（Full/Limited Range 与 BT.709），防止画面发灰发白且几乎零 CPU 开销。

---

## 4. 桌面端反控交互设计（鼠标、键盘、快捷键、拖放）

### 4.1 独立可置顶小窗、坐标映射与零黑边横竖屏自适应
- **窗口形态（Tauri 多窗口）**：投屏采用独立的悬浮小窗（`mirror` 窗口），支持一键 **「置顶（Always-on-Top）」**，像一台悬浮手机摆在桌面角落，不挤压主聊天窗口，同时独立支持文件拖放直传。
- **零黑边宽高比自适应**：视频流宽高 `(videoW, videoH)` 在手机横竖屏切换时会动态变化（`scrcpy` 会推送新尺寸的 SPS/PPS）。前端监听 `VideoFrame.displayWidth / displayHeight` 变化后，通过 Tauri Window API 自动按手机真实宽高比调整独立小窗尺寸（竖屏修长手机框 ↔ 横屏宽屏框），拖拽缩放时也保持比例锁，做到**零黑边**。
- **透明 IME 中文输入代理**：在投屏画布上叠加一个 1×1 不可见 `<input>`，点击画布即保持聚焦；英文/回车/退格直接走 `TYPE_INJECT_KEYCODE` / `TYPE_INJECT_TEXT`，中文输入法选词触发 `compositionend` 时自动经 `TYPE_SET_CLIPBOARD(paste=true)` 无感上屏到手机当前输入框。
- 鼠标在 `<canvas>` 内的点击坐标 `(clientX, clientY)` 换算为手机真实像素坐标：
  $$x_{phone} = \text{clamp}\left(\left\lfloor \frac{clientX - rect.left}{rect.width} \times videoW \right\rfloor,\ 0,\ videoW - 1\right)$$
  $$y_{phone} = \text{clamp}\left(\left\lfloor \frac{clientY - rect.top}{rect.height} \times videoH \right\rfloor,\ 0,\ videoH - 1\right)$$

### 4.2 控制协议二进制消息映射（scrcpy Control Protocol）
| 桌面端操作 | scrcpy 控制消息类型 | 手机端效果 |
| :--- | :--- | :--- |
| 鼠标左键按下 / 拖拽 / 抬起 | `TYPE_INJECT_TOUCH_EVENT (2)` (`DOWN / MOVE / UP`, `pointerId = -1`) | 单指点击、长按、滑动 |
| 鼠标滚轮上下滚动 | `TYPE_INJECT_SCROLL_EVENT (3)` | 页面平滑滚动 |
| 鼠标右键点击 | `TYPE_BACK_OR_SCREEN_ON (4)` | 返回上一页（锁屏时自动点亮屏幕） |
| 鼠标中键 / 底部工具栏「主页」 | `TYPE_INJECT_KEYCODE (0)` (`KEYCODE_HOME = 3`) | 回到桌面 |
| 工具栏「多任务 / 锁屏 / 音量±」 | `TYPE_INJECT_KEYCODE (0)` (`187 / 26 / 24 / 25`) | 系统导航与物理按键 |
| 工具栏「熄屏投屏」开关 | `TYPE_SET_DISPLAY_POWER (10)` (`mode = 0/2`) | **关闭手机物理屏幕背光但继续投屏操控**（大幅省电降温！） |
| 英文/符号直接打字 | `TYPE_INJECT_TEXT (1)` 或 `TYPE_INJECT_KEYCODE (0)` | 直接输入字符 |
| **中文输入（IME 协同）** | **复用 scrcpy `TYPE_SET_CLIPBOARD (9)` (`paste = true`)** | 桌面端监听 `compositionend` 事件，将中文词组一键写入并直接粘贴到手机当前输入框，绕开 Android 物理键盘无法直输中文的痛点 |
| **拖拽本地文件到投屏画面** | **直接复用 TinySync 现有 `send_files`** | 拖文件到手机画面上，直接通过 TinySync 局域网 HTTPS 通道发送到手机 |

---

## 5. 与 TinySync 现有体系的协同与保护机制

### 5.1 联动 `ThermalGuard` Wi-Fi 过热硬熔断（核心差异化）
长时间高码率 Wi-Fi 投屏是手机 Wi-Fi 芯片发热大户，必须与现有 `ThermalGuard` 深度联动：
1. **无线投屏默认启用保护**：若当前为 **无线 ADB 投屏**（非 USB 有线），一旦手机端 `ThermalGuard` 触发过热硬熔断（默认 `≥ 42°C`）并通过现有 WSS 发来 `thermal.pause`：
   - Windows 桌面端**立即优雅停止 `scrcpy-server` 推流并断开视频 Socket**，释放手机 `MediaCodec` 与 Wi-Fi 射频负载；
   - 投屏区域显示醒目的过热保护遮罩：「手机温度已达 42.x°C，为保护 Wi-Fi 硬件已自动暂停投屏，待降温后可点击恢复」。
2. **「熄屏投屏」一键降温**：在投屏工具栏显著位置提供「关闭手机屏幕」按钮（`TYPE_SET_DISPLAY_POWER = 0`），关闭 OLED 屏幕背光可立降 1–3°C 机身温度。
3. **USB 有线投屏豁免提示**：若检测到是通过 USB 有线连接，Wi-Fi 射频无负载，仅展示温度提示而不强制断开（或允许用户配置）。

### 5.2 状态机与生命周期管理
```mermaid
stateDiagram-v2
    [*] --> Idle: 未投屏
    Idle --> Pairing: 无线配对码配对
    Pairing --> Idle: 配对成功/失败
    Idle --> Connecting: 点击「开始投屏」\n(push server + forward + TCP建连)
    Connecting --> Streaming: 收到编解码元数据\nWebCodecs 初始化完成
    Connecting --> Error: ADB 断开 / 权限未授权 / 超时
    Streaming --> PausedOverheat: 收到手机 thermal.pause\n(无线模式自动停流)
    PausedOverheat --> Connecting: 降温后用户手动点「恢复投屏」
    Streaming --> Idle: 用户停止 / 关闭投屏面板\n(kill server + remove forward)
    Error --> Idle: 返回
```
- **零残留清理**：停止投屏、断开会话或退出 TinySync 托盘时，Rust 必须执行：
  1. 关闭视频/控制 TCP Socket（`scrcpy-server` 检测到断开会自动退出进程）；
  2. 移除 `adb forward --remove tcp:<localPort>`；
  3. 仅在应用退出且为自建无线连接时可选清理连接，不干扰用户其他 ADB 调试会话。

---

## 6. 目录结构与依赖规划

### 6.1 新增模块布局（不污染现有文件传输核心）
```text
TinySync/
├── docs/
│   ├── DESIGN.md
│   └── SCREEN_MIRROR_DESIGN.md     # 本设计文档
└── desktop/
    ├── src/
    │   ├── components/
    │   │   └── MirrorPanel.vue     # 投屏画布、WebCodecs 解码器、底部导航栏、中文输入桥
    │   └── types/
    │       └── mirror.ts           # 投屏状态、ADB 设备、控制指令类型
    └── src-tauri/
        ├── resources/              # 打包随附的精简外部资源（可选自动探测本机 D:\Android\Sdk\platform-tools\adb.exe）
        │   └── scrcpy-server       # 约 80 KB 的官方 scrcpy-server JAR
        └── src/
            └── mirror/
                ├── mod.rs          # Tauri 命令入口 (list_adb_devices, pair_wireless, start_mirror, stop_mirror, send_control)
                ├── adb.rs          # ADB 路径探测、命令执行、无线配对、forward 管理
                ├── protocol.rs     # scrcpy 视频帧头解析 + 二进制控制包序列化
                └── session.rs      # 投屏生命周期管理、本地二进制 WS 桥、ThermalGuard 熔断监听
```

### 6.2 `adb` 与 `scrcpy-server` 依赖策略（遵循 D 盘规范）
- **`scrcpy-server`**：官方 Apache-2.0 开源协议，单个 JAR 文件仅 ~80 KB，直接随仓库内嵌在 `desktop/src-tauri/resources/` 中，与协议版本号严格锁定（例如 `scrcpy-server v3.x`）。
- **`adb.exe`**：优先自动探测并复用本机/D 盘已有版本（依次检查 `ANDROID_HOME/platform-tools/adb.exe`、`D:\Android\Sdk\platform-tools\adb.exe`、`PATH`），避免多版本 `adb` 抢占 5037 端口导致 daemon 反复重启；仅在最终打独立 Release 安装包给无环境用户分发时，内置精简版 `adb.exe` + DLL（~2.5 MB）作为兜底。

---

## 7. 性能与安全边界

- **CPU / 内存预算**：
  - Rust 转发层：纯 `tokio::io::AsyncReadExt` 按 `packet_size` 复用单个 `Vec<u8>` 缓冲区读取转发，**零转码、零 JSON 序列化**，CPU 占用 `< 1%`，内存 `< 5 MB`。
  - WebView2 前端：WebCodecs GPU 硬解 + 立即 `frame.close()`，60fps 1080p 渲染 CPU 占用 `< 3%`，显存稳定无增长。
  - 手机端：`MediaCodec` 硬件编码 + 默认 4 Mbps 码率 + 静态画面零帧率，Wi-Fi 与 SoC 负载远低于软编或截图轮询方案。
- **安全边界**：
  - 本地视频二进制 WebSocket 仅监听 `127.0.0.1` 且校验一次性启动随机 Token，局域网其他设备无法偷窥投屏画面。
  - 隐私保护页面（Android `FLAG_SECURE`，如银行/密码输入）遵循系统安全规范自动黑屏。

---

## 8. 分阶段落地里程碑

- **Phase 1（跑通投屏画面）**：`adb.rs` 探测与设备列表 + `scrcpy-server` 拉起 + Rust 二进制帧解析与本地 WS 桥 + `MirrorPanel.vue` WebCodecs `<canvas>` 硬解渲染（支持横竖屏自适应）。
- **Phase 2（完整反控体验）**：鼠标点击/滑动/右键返回/滚轮 + 底部工具栏（主页/返回/多任务/音量/熄屏投屏）+ 键盘与中文 IME 粘贴输入。
- **Phase 3（无线配对与过热联动）**：桌面端 Android 11+ 无线调试配对向导 + USB 一键转无线 + 联动 `ThermalGuard` 无线过热硬熔断 + 拖文件到投屏画面直传。
