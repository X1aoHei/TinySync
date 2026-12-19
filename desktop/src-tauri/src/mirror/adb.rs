use std::path::{Path, PathBuf};
use std::process::Stdio;

use serde::{Deserialize, Serialize};
use tokio::process::{Child, Command};

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x08000000;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AdbDeviceInfo {
    pub serial: String,
    pub state: String,
    pub model: String,
    pub is_wireless: bool,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum QualityPreset {
    Original, // max_size=0, 60fps, 14Mbps
    Clear,    // max_size=1440, 60fps, 8Mbps (default)
    Hd1080,   // max_size=1080, 60fps, 6Mbps
    Eco,      // max_size=720, 30fps, 3Mbps
}

impl QualityPreset {
    pub fn params(self) -> (u32, u32, u32) {
        match self {
            QualityPreset::Original => (0, 60, 14_000_000),
            QualityPreset::Clear => (1440, 60, 8_000_000),
            QualityPreset::Hd1080 => (1080, 60, 6_000_000),
            QualityPreset::Eco => (720, 30, 3_000_000),
        }
    }
}

fn new_adb_cmd(adb_path: &Path) -> Command {
    let mut cmd = Command::new(adb_path);
    cmd.kill_on_drop(true);
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    cmd
}

/// Resolves `adb.exe` preferring existing local/D-drive SDK installations to avoid port 5037 conflicts.
pub fn find_adb_path() -> Result<PathBuf, String> {
    let mut candidates: Vec<PathBuf> = Vec::new();

    if let Ok(home) = std::env::var("ANDROID_HOME") {
        candidates.push(PathBuf::from(&home).join("platform-tools").join("adb.exe"));
    }
    if let Ok(root) = std::env::var("ANDROID_SDK_ROOT") {
        candidates.push(PathBuf::from(&root).join("platform-tools").join("adb.exe"));
    }
    candidates.push(PathBuf::from(r"D:\Android\Sdk\platform-tools\adb.exe"));

    if let Ok(path_env) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_env) {
            let p = dir.join("adb.exe");
            if p.is_file() {
                candidates.push(p);
            }
        }
    }

    for candidate in candidates {
        if candidate.is_file() {
            return Ok(candidate);
        }
    }

    Err("未找到 adb.exe，请确认已配置 ANDROID_HOME 或 D:\\Android\\Sdk\\platform-tools".to_string())
}

/// Resolves bundled `scrcpy-server` JAR from Tauri resource dir or dev `src-tauri/resources/`.
pub fn find_scrcpy_server_jar(app: &tauri::AppHandle) -> Result<PathBuf, String> {
    use tauri::Manager;
    let mut candidates: Vec<PathBuf> = Vec::new();

    if let Ok(res_dir) = app.path().resource_dir() {
        candidates.push(res_dir.join("resources").join("scrcpy-server"));
        candidates.push(res_dir.join("scrcpy-server"));
    }
    if let Ok(cwd) = std::env::current_dir() {
        candidates.push(cwd.join("resources").join("scrcpy-server"));
        candidates.push(cwd.join("src-tauri").join("resources").join("scrcpy-server"));
    }
    candidates.push(PathBuf::from(
        r"D:\IdeaWorkplace\TinySync\desktop\src-tauri\resources\scrcpy-server",
    ));

    for p in candidates {
        if p.is_file() {
            return Ok(p);
        }
    }
    Err("未找到内置 scrcpy-server 资源文件".to_string())
}

pub async fn run_adb_timeout(
    adb_path: &Path,
    args: &[&str],
    timeout_secs: u64,
) -> Result<String, String> {
    match tokio::time::timeout(
        std::time::Duration::from_secs(timeout_secs),
        run_adb(adb_path, args),
    )
    .await
    {
        Ok(res) => res,
        Err(_) => Err(format!("adb {} 超时（>{timeout_secs}s）", args.join(" "))),
    }
}

pub async fn run_adb(adb_path: &Path, args: &[&str]) -> Result<String, String> {
    let output = new_adb_cmd(adb_path)
        .args(args)
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .output()
        .await
        .map_err(|e| format!("执行 adb 失败: {e}"))?;

    let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
    let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();

    if output.status.success() {
        Ok(stdout)
    } else {
        let msg = if !stderr.is_empty() { stderr } else { stdout };
        Err(format!("adb {} 失败: {}", args.join(" "), msg))
    }
}

pub async fn list_devices(adb_path: &Path) -> Result<Vec<AdbDeviceInfo>, String> {
    let out = run_adb(adb_path, &["devices", "-l"]).await?;
    let mut devices = Vec::new();

    for line in out.lines().skip(1) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(serial) = parts.next() else { continue };
        let Some(state) = parts.next() else { continue };

        let mut model = serial.to_string();
        for token in parts {
            if let Some(m) = token.strip_prefix("model:") {
                model = m.replace('_', " ");
            }
        }

        let is_wireless = serial.contains(':') && !serial.starts_with("emulator-");
        devices.push(AdbDeviceInfo {
            serial: serial.to_string(),
            state: state.to_string(),
            model,
            is_wireless,
        });
    }

    Ok(devices)
}

pub async fn pair_wireless(adb_path: &Path, addr: &str, code: &str) -> Result<String, String> {
    run_adb_timeout(adb_path, &["pair", addr, code], 8).await
}

pub async fn connect_wireless(adb_path: &Path, addr: &str) -> Result<String, String> {
    let out = run_adb_timeout(adb_path, &["connect", addr], 5).await?;
    if out.to_lowercase().contains("cannot") || out.to_lowercase().contains("failed") {
        return Err(out);
    }
    Ok(out)
}

pub async fn enable_usb_wireless(
    adb_path: &Path,
    serial: &str,
    preferred_ip: Option<&str>,
) -> Result<String, String> {
    run_adb(adb_path, &["-s", serial, "tcpip", "5555"]).await?;
    tokio::time::sleep(std::time::Duration::from_millis(800)).await;

    let ip = if let Some(p) = preferred_ip.filter(|s| !s.is_empty()) {
        p.to_string()
    } else {
        let route = run_adb(adb_path, &["-s", serial, "shell", "ip", "route"]).await?;
        extract_wlan_ip(&route).ok_or_else(|| "无法自动获取手机局域网 IP，请手动输入连接".to_string())?
    };

    let target = format!("{ip}:5555");
    connect_wireless(adb_path, &target).await?;
    Ok(target)
}

fn extract_wlan_ip(route_output: &str) -> Option<String> {
    for line in route_output.lines() {
        let tokens: Vec<&str> = line.split_whitespace().collect();
        for i in 0..tokens.len().saturating_sub(1) {
            if tokens[i] == "src" {
                let ip = tokens[i + 1];
                if !ip.starts_with("127.") && !ip.starts_with("10.0.2.") {
                    return Some(ip.to_string());
                }
            }
        }
    }
    None
}

pub async fn push_scrcpy_server(
    adb_path: &Path,
    serial: &str,
    jar_path: &Path,
) -> Result<(), String> {
    let jar_str = jar_path.to_string_lossy().to_string();
    run_adb(
        adb_path,
        &["-s", serial, "push", &jar_str, "/data/local/tmp/tinysync-scrcpy.jar"],
    )
    .await?;
    Ok(())
}

pub async fn forward_socket(
    adb_path: &Path,
    serial: &str,
    local_port: u16,
    scid_hex: &str,
) -> Result<(), String> {
    let local = format!("tcp:{local_port}");
    let remote = format!("localabstract:scrcpy_{scid_hex}");
    run_adb(adb_path, &["-s", serial, "forward", &local, &remote]).await?;
    Ok(())
}

pub async fn remove_forward(adb_path: &Path, serial: &str, local_port: u16) {
    let local = format!("tcp:{local_port}");
    let _ = run_adb(adb_path, &["-s", serial, "forward", "--remove", &local]).await;
}

/// Queries Android 12+ `dumpsys display` once to compute the physical screen R-corner ratio
/// (`radius / physical_short_side`). Returns `0.0` for flat/square screens or older Android versions.
pub async fn query_corner_radius_ratio(adb_path: &Path, serial: &str) -> f32 {
    let out = match run_adb_timeout(
        adb_path,
        &[
            "-s",
            serial,
            "shell",
            "dumpsys display | grep -m 1 roundedCorners",
        ],
        3,
    )
    .await
    {
        Ok(s) if !s.is_empty() => s,
        _ => return 0.0,
    };

    // Extract first positive `radius=<N>` from RoundedCorner{...}
    let radius = out
        .split("radius=")
        .skip(1)
        .filter_map(|part| {
            let digits: String = part.chars().take_while(|c| c.is_ascii_digit()).collect();
            digits.parse::<f32>().ok()
        })
        .find(|&r| r > 0.0)
        .unwrap_or(0.0);

    if radius <= 0.0 {
        return 0.0;
    }

    // Extract physical display dimensions (e.g. `1080 x 2400` or `physicalDisplayWidth=1080`)
    let mut short_side: f32 = 0.0;
    if let Some(idx) = out.find("physicalDisplayWidth=") {
        let rest = &out[idx + "physicalDisplayWidth=".len()..];
        let w: f32 = rest
            .chars()
            .take_while(|c| c.is_ascii_digit())
            .collect::<String>()
            .parse()
            .unwrap_or(0.0);
        if let Some(h_idx) = rest.find("physicalDisplayHeight=") {
            let h_rest = &rest[h_idx + "physicalDisplayHeight=".len()..];
            let h: f32 = h_rest
                .chars()
                .take_while(|c| c.is_ascii_digit())
                .collect::<String>()
                .parse()
                .unwrap_or(0.0);
            if w > 0.0 && h > 0.0 {
                short_side = w.min(h);
            }
        }
    }

    if short_side <= 0.0 {
        // Fallback: parse `<W> x <H>` pattern in DisplayDeviceInfo
        let tokens: Vec<&str> = out.split_whitespace().collect();
        for win in tokens.windows(3) {
            if win[1] == "x" {
                let w_str: String = win[0].chars().filter(|c| c.is_ascii_digit()).collect();
                let h_str: String = win[2].chars().filter(|c| c.is_ascii_digit()).collect();
                if let (Ok(w), Ok(h)) = (w_str.parse::<f32>(), h_str.parse::<f32>()) {
                    if w >= 200.0 && h >= 200.0 {
                        short_side = w.min(h);
                        break;
                    }
                }
            }
        }
    }

    if short_side <= 0.0 {
        return 0.0;
    }

    (radius / short_side).clamp(0.0, 0.16)
}

pub fn spawn_scrcpy_server(
    adb_path: &Path,
    serial: &str,
    scid_hex: &str,
    codec: &str,
    preset: QualityPreset,
    stay_awake: bool,
) -> Result<Child, String> {
    let (max_size, max_fps, bit_rate) = preset.params();
    // Avoid repeat-previous-frame-after so static screens drop to true 0 fps (0% encoder/Wi-Fi heat)
    let codec_opts = "i-frame-interval:int=2";

    let cmd_str = format!(
        "CLASSPATH=/data/local/tmp/tinysync-scrcpy.jar app_process / com.genymobile.scrcpy.Server 3.1 \
         scid={scid_hex} log_level=info tunnel_forward=true audio=false control=true \
         send_frame_meta=true send_device_meta=true send_codec_meta=true send_dummy_byte=true \
         video_codec={codec} max_size={max_size} max_fps={max_fps} video_bit_rate={bit_rate} \
         video_codec_options={codec_opts} clipboard_autosync=false power_off_on_close=false stay_awake={stay_awake}"
    );

    new_adb_cmd(adb_path)
        .args(["-s", serial, "shell", &cmd_str])
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .kill_on_drop(true)
        .spawn()
        .map_err(|e| format!("启动 scrcpy-server 失败: {e}"))
}
