# TinySync

轻量、隐私友好的 Windows + Android 局域网文件与剪贴板互传助手（会话流模式，仅内存保留，断开即清空）。

## 文档
- 完整产品与技术规格书：[docs/DESIGN.md](./docs/DESIGN.md)

## 目录结构
- `desktop/` — Windows 桌面端（Tauri 2: Rust + Vue 3 + TypeScript + Tailwind CSS）
- `android/` — Android 移动端（Kotlin + Jetpack Compose + Wi-Fi 过热硬熔断保护）

## 本地开发准备（均优先安装至 D 盘独立目录）
1. **Windows 桌面端**：
   - 安装 Rust 工具链到 `D:\Rust\`（设置 `RUSTUP_HOME=D:\Rust\rustup`、`CARGO_HOME=D:\Rust\cargo`）
   - 在 `desktop/` 执行 `npm install` 后运行 `npm run tauri dev`
2. **Android 移动端**：
   - 使用 Android Studio 打开 `android/` 目录（SDK 与 Gradle 缓存建议配置在 `D:\Android\Sdk` 与 `D:\Android\Gradle`）
