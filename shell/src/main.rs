//! Y30 Tauri 桌面外壳。
//!
//! 设计原则（膜）：
//! - y30-host 本体不可修改，shell 只通过 NDJSON-RPC over stdio 与其通信。
//! - 前端所有调用统一走 `core_call` 命令，不再依赖 Vite 插件的 `/rpc` 桥接。
//! - 数据目录 `.y30-data` 与当前 host 工作区保持一致。
//!
//! 架构说明：
//! - 使用同步 Tauri command，避免 async Send 约束。
//! - y30-host 子进程由 shell 管理，I/O 通过线程包装完成。

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use serde_json::Value;
use std::cell::OnceCell;
use std::io::{BufRead, Write as _};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex as StdMutex};
use tauri::Manager;

/// 数据目录
const DEFAULT_AREA: &str = ".y30-data";

// ─────────────────────────────────────────────────────────────────────────────
// HostBridge：持有 y30-host 子进程，每次调用读/写其 stdin/stdout
// ─────────────────────────────────────────────────────────────────────────────

struct HostBridge {
    child: Option<Child>,
    area: String,
    next_id: u64,
    /// 关键转交处探针计数：被我们判为「静默丢弃 / 无法匹配」的宿主回行数。
    /// 这些行正是「某请求未在预期内得到回应」的第一现场，计数便于离线诊断。
    drop_badjson: u64,
    drop_noid: u64,
    drop_nomatch: u64,
    /// 探针日志句柄；OnceCell 保证只 open 一次，之后追加写盘（防单次丢失）。
    probe_log: OnceCell<std::fs::File>,
    /// Tauri 运行时注入的资源目录；打包布局下为 <安装目录>/resources。
    resource_dir: Option<PathBuf>,
}

const SHELL_MANIFEST_DIR: &str = env!("CARGO_MANIFEST_DIR");

impl HostBridge {
    fn new(area: &str) -> Self {
        Self {
            child: None,
            area: area.to_string(),
            next_id: 1,
            drop_badjson: 0,
            drop_noid: 0,
            drop_nomatch: 0,
            probe_log: OnceCell::new(),
            resource_dir: None,
        }
    }

    /// 解析 y30-host 可执行文件路径。
    ///
    /// 查找顺序：
    /// 1. 环境变量 `Y30_HOST_BIN`（部署/测试覆盖）；
    /// 2. **打包布局**：Tauri 资源目录（<安装目录>/resources）下的 y30-host.exe
    ///    ——对应 tauri.conf.json 的 bundle.resources 落位；
    /// 3. 与主程序同级目录（自定义部署布局）；
    /// 4. 开发环境：编译期 shell/ 目录的同级 host/target（release 优先）；
    /// 5. 兜底字面量，让 spawn 报出清晰错误。
    fn resolve_bin(&self) -> String {
        // 1. 显式环境变量（部署/测试时可覆盖）
        if let Ok(p) = std::env::var("Y30_HOST_BIN") {
            return p;
        }
        // 2. 打包后：bundle.resources 落位于资源目录
        if let Some(dir) = &self.resource_dir {
            let candidate = dir.join("y30-host.exe");
            if candidate.exists() {
                return candidate.to_string_lossy().to_string();
            }
        }
        // 2b. 打包后（事实路径）：Tauri 在 Windows 上把资源放到主程序同级
        //     resources/ 子目录。这条不依赖运行时 resource_dir()，更稳，
        //     覆盖前面 2 的官方接口返回为空导致 program not found 的情况。
        if let Ok(exe) = std::env::current_exe() {
            if let Some(bin_dir) = exe.parent() {
                let candidate = bin_dir.join("resources").join("y30-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        // 3. 【加固】开发路径优先于"与主程序同级"的陈旧副本。
        //    开发时 BAT 用 cargo build 产出 host/target/{debug,release}，此处必须
        //    优先命中刚 build 的最新 debug 版；否则 shell/target/debug 里残留的
        //    旧 y30-host.exe 会永远遮蔽它 —— 导致改源码/重启都不生效（例如 Lua
        //    版 host 被旧版遮蔽后主题插件读成 Python、探针端点丢失）。放到第 4 档
        //    之前，仅影响开发树；打包环境无 host/target，仍走下面的资源/同级路径。
        let shell_dir = std::path::PathBuf::from(SHELL_MANIFEST_DIR);
        if let Some(project_dir) = shell_dir.parent() {
            for target in &["debug", "release"] {
                let candidate = project_dir
                    .join("host")
                    .join("target")
                    .join(target)
                    .join("y30-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        // 4. 自定义部署：y30-host.exe 与主程序同级（打包资源未落位/手动部署时）
        if let Ok(exe) = std::env::current_exe() {
            if let Some(bin_dir) = exe.parent() {
                let candidate = std::path::PathBuf::from(bin_dir).join("y30-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        // 5. 兜底：返回字面量，让 spawn 报出清晰错误
        "y30-host.exe".to_string()
    }

    /// 确保子进程正在运行；若已退出则清理。
    fn ensure_started(&mut self) -> Result<(), String> {
        if let Some(ref mut c) = self.child {
            match c.try_wait().map_err(|e| e.to_string())? {
                Some(_) => {
                    // 已退出，清理后重新拉起
                    self.child = None;
                }
                None => return Ok(()), // 仍在运行
            }
        }
        let bin = self.resolve_bin();
        // 诊断：打印实际加载的 host 真实路径（cargo 窗口 stderr 可见），
        // 用于确认 resolve_bin 的查找优先级是否生效。
        eprintln!("[y30-shell] HostBridge::resolve_bin => {}", bin);
        let mut cmd = Command::new(&bin);
        cmd.arg(&self.area)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        // host 是控制台子系统程序；GUI 父进程 spawn 它时若不设该标志，
        // Windows 会为它新建一个 CMD 窗口。CREATE_NO_WINDOW(0x08000000) 阻止之。
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let child = cmd
            .spawn()
            .map_err(|e| format!("无法启动 y30-host：{e}"))?;
        self.child = Some(child);
        Ok(())
    }

    /// 发送 RPC 请求并阻塞等待对应响应。
    fn call_sync(&mut self, method: &str, params: &Value) -> Result<Value, String> {
        self.ensure_started()?;
        // 关键：用 take 把 child 从 self.child 中取出为独立局部变量，从而在下方读取循环中
        // 可以自由访问 self（探针计数/日志），避免「child 借用 self + 循环内再借 self」冲突。
        let mut child = self.child.take().ok_or("子进程不存在")?;

        let rid = self.next_id;
        self.next_id += 1;

        let line = serde_json::to_string(&serde_json::json!({
            "request_id": rid,
            "method": method,
            "params": params,
        }))
        .map_err(|e| format!("序列化失败：{e}"))?
            + "\n";

        // 同步写入请求行（块内完成，随后释放对 child.stdin 的借用）。
        {
            let stdin = child.stdin.as_mut().ok_or("stdin 丢失")?;
            stdin
                .write_all(line.as_bytes())
                .map_err(|e| format!("写入请求失败：{e}"))?;
            stdin
                .flush()
                .map_err(|e| format!("刷新请求失败：{e}"))?;
        }

        // 阻塞读取，直到拿到匹配 rid 的响应。
        // 注意：read_line 为阻塞调用，无法被下方超时打断；真正的卡死根源（某行被 continue
        // 吞掉、导致永远等不到匹配 rid）已由本循环内的 drop#badjson / drop#noid 探针记录。
        let stdout = child.stdout.as_mut().ok_or("stdout 丢失")?;
        let mut reader = std::io::BufReader::new(stdout);
        let mut buf = String::new();
        let outcome: Result<Value, String> = loop {
            buf.clear();
            match reader.read_line(&mut buf) {
                Ok(0) => break Err("y30-host 退出（EOF）".to_string()),
                Ok(_) => {
                    let line = buf.trim();
                    if line.is_empty() {
                        continue;
                    }
                    let msg: Value = match serde_json::from_str(line) {
                        Ok(v) => v,
                        // 探针：非法 JSON 行本应被拒收。若频繁出现，说明上游 unwrap 错误地
                        // 直接打印原始流。记录但不中断（这是被静默丢弃的一类）。
                        Err(_) => {
                            self.drop_badjson += 1;
                            self.log_probe(&format!(
                                "drop#badjson total={} in={}",
                                self.drop_badjson,
                                line.chars().take(80).collect::<String>()
                            ));
                            continue;
                        }
                    };
                    let msg_rid = match msg.get("request_id").and_then(|v| v.as_u64()) {
                        Some(id) => id,
                        None => {
                            self.drop_noid += 1;
                            let mt = match msg.get("type").and_then(|v| v.as_str()) {
                                Some(t) => t,
                                None => "?",
                            };
                            self.log_probe(&format!(
                                "drop#noid total={} type={} line={}",
                                self.drop_noid,
                                mt,
                                line.chars().take(80).collect::<String>()
                            ));
                            continue;
                        }
                    };
                    if msg_rid == rid {
                        break Ok(msg);
                    }
                    // 探针：拿到的是别的 rid（预期——host 会广播事件行非本请求的响应），
                    // 我们只需继续等。次数过多可能是请求堆积导致的响应错位。
                    self.drop_stray(msg_rid);
                }
                Err(e) => break Err(format!("读取响应失败：{e}")),
            }
        };
        // 读取循环结束（无论成功/失败），把 child 放回 self，供后续调用复用。
        self.child = Some(child);
        outcome
    }

    /// 探针：把关键转交处的异常/静默丢弃事件追加到 `shell-probe.log`。
    /// 文件位于数据目录 `logs/shell-probe.ndjson`，仅追加、不覆盖。
    /// 这是「某请求未在预期内得到回应」的离线诊断第一手记录。
    fn log_probe(&self, entry: &str) {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        // 已初始化：直接复用句柄追加。
        if let Some(f) = self.probe_log.get() {
            let mut f = match f.try_clone() {
                Ok(x) => x,
                Err(_) => return,
            };
            let _ = writeln!(f, "[{now}] {entry}");
            let _ = f.flush();
            return;
        }
        // 首次：open 一次并缓存；open 失败则静默放弃（探针不该阻塞业务）。
        let dir = std::path::Path::new(&self.area).join("logs");
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join("shell-probe.ndjson");
        let ok = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path);
        if let Ok(f) = ok {
            if self.probe_log.set(f).is_ok() {
                // 用缓存句柄补写本条。
                if let Some(f) = self.probe_log.get() {
                    let mut f = match f.try_clone() {
                        Ok(x) => x,
                        Err(_) => return,
                    };
                    let _ = writeln!(f, "[{now}] {entry}");
                    let _ = f.flush();
                }
            }
        }
    }

    /// 探针：记录「收到非预期的 rid 响应行」。这是正常广播场景下常见的
    /// 杂音（宿主会推送事件行），故仅计数、不中断等待。
    fn drop_stray(&mut self, rid: u64) {
        self.drop_nomatch += 1;
        self.log_probe(&format!("drop#nomatch rid={rid} total={}", self.drop_nomatch));
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Tauri Commands
// ─────────────────────────────────────────────────────────────────────────────

/// 前端调用入口：`invoke("core_call", { method, params })`。
/// 同步实现，Tauri 支持 sync command。
#[tauri::command]
fn core_call(
    state: tauri::State<'_, Arc<StdMutex<HostBridge>>>,
    method: String,
    params: Value,
) -> Result<Value, String> {
    let mut bridge = state
        .inner()
        .lock()
        .map_err(|e| e.to_string())?;
    bridge.call_sync(&method, &params)
}

/// 退出应用（设置页「退出应用」）。
#[tauri::command]
fn app_exit(app: tauri::AppHandle) {
    app.exit(0);
}

// ─────────────────────────────────────────────────────────────────────────────
// Main
// ─────────────────────────────────────────────────────────────────────────────

pub fn run() {
    let area = std::env::var("Y30_DATA_DIR").unwrap_or_else(|_| {
        // 1. 打包后：使用平台标准应用数据目录
        //    Windows: %LOCALAPPDATA%/Y30/.y30-data
        //    macOS:   ~/Library/Application Support/com.y30.ai-companion/.y30-data
        //    Linux:   ~/.config/Y30/.y30-data
        // 首启时该目录尚不存在：主动创建（旧实现只检测不创建，导致首启
        // 整体跌入相对路径兜底、数据落点随工作目录漂移）。
        if let Some(base) = dirs::data_local_dir().or_else(|| dirs::config_dir()) {
            let data_dir = base.join("Y30");
            if data_dir.exists() || std::fs::create_dir_all(&data_dir).is_ok() {
                return data_dir
                    .join(DEFAULT_AREA)
                    .to_string_lossy()
                    .to_string();
            }
        }
        // 2. 开发环境：CARGO_MANIFEST_DIR 指向 shell/，同级创建 .y30-data。
        //    仅当目录真实存在才采信（`cargo run` 场景），避免从终端启动
        //    安装版时误吃残留环境变量。
        if let Ok(manifest) = std::env::var("CARGO_MANIFEST_DIR") {
            let m = manifest.trim();
            if !m.is_empty() && std::path::Path::new(m).is_dir() {
                return std::path::PathBuf::from(m)
                    .join(DEFAULT_AREA)
                    .to_string_lossy()
                    .to_string();
            }
        }
        // 3. 兜底：与主程序同级的 .y30-data（宿主侧会负责创建）。
        if let Ok(exe) = std::env::current_exe() {
            if let Some(bin_dir) = exe.parent() {
                return PathBuf::from(bin_dir)
                    .join(DEFAULT_AREA)
                    .to_string_lossy()
                    .to_string();
            }
        }
        DEFAULT_AREA.to_string()
    });

    let bridge = Arc::new(StdMutex::new(HostBridge::new(&area)));

    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .plugin(tauri_plugin_dialog::init())
        .manage(bridge)
        .setup(|app| {
            // 打包布局下 `bundle.resources` 会把 y30-host.exe 装到
            // <安装目录>/resources/。这里从 Tauri 官方路径接口取到该目录，
            // 填进 HostBridge，让 `resolve_bin` 的第 2 档（资源目录）能命中，
            // 否则安装版永远找不到后端进程（报 program not found）。
            if let Ok(rd) = app.path().resource_dir() {
                // 显式绑定 guard（非 if-let 临时），保证其先于 bridge 释放，避免生命周期冲突。
                let bridge = app.state::<Arc<StdMutex<HostBridge>>>();
                let mut guard = bridge
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                guard.resource_dir = Some(rd);
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![core_call, app_exit])
        .build(tauri::generate_context!())
        .expect("Y30 桌面外壳启动失败")
        .run(|app_handle, event| {
            // 进程退出时回收 y30-host 子进程，防止残留宿主占用数据目录/文件锁。
            // 否则多次启动会留下多个 y30-host 并发写同一 config.json（rename 在
            // Windows 上因旧文件被占用而失败），表面表现为"设置丢失/不生效"。
            if let tauri::RunEvent::Exit = event {
                let bridge = app_handle.state::<Arc<StdMutex<HostBridge>>>();
                let mut guard = bridge.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(mut child) = guard.child.take() {
                    let _ = child.kill();
                    let _ = child.wait();
                }
            }
        });
}

fn main() {
    run()
}
