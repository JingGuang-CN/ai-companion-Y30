#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use serde_json::Value;
use std::cell::OnceCell;
use std::io::{BufRead, Write as _};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::{Arc, Mutex as StdMutex};
use tauri::Manager;

const DEFAULT_AREA: &str = ".yoruprism-data";

// ─────────────────────────────────────────────────────────────────────────────
// ─────────────────────────────────────────────────────────────────────────────

struct HostBridge {
    child: Option<Child>,
    area: String,
    next_id: u64,
    drop_badjson: u64,
    drop_noid: u64,
    drop_nomatch: u64,
    probe_log: OnceCell<std::fs::File>,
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

    fn resolve_bin(&self) -> String {
        if let Ok(p) = std::env::var("YORUPRISM_HOST_BIN") {
            return p;
        }
        if let Some(dir) = &self.resource_dir {
            let candidate = dir.join("yoruprism-host.exe");
            if candidate.exists() {
                return candidate.to_string_lossy().to_string();
            }
        }
        if let Ok(exe) = std::env::current_exe() {
            if let Some(bin_dir) = exe.parent() {
                let candidate = bin_dir.join("resources").join("yoruprism-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        let shell_dir = std::path::PathBuf::from(SHELL_MANIFEST_DIR);
        if let Some(project_dir) = shell_dir.parent() {
            for target in &["debug", "release"] {
                let candidate = project_dir
                    .join("host")
                    .join("target")
                    .join(target)
                    .join("yoruprism-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        if let Ok(exe) = std::env::current_exe() {
            if let Some(bin_dir) = exe.parent() {
                let candidate = std::path::PathBuf::from(bin_dir).join("yoruprism-host.exe");
                if candidate.exists() {
                    return candidate.to_string_lossy().to_string();
                }
            }
        }
        "yoruprism-host.exe".to_string()
    }

    fn ensure_started(&mut self) -> Result<(), String> {
        if let Some(ref mut c) = self.child {
            match c.try_wait().map_err(|e| e.to_string())? {
                Some(_) => {
                    self.child = None;
                }
                None => return Ok(()),
            }
        }
        let bin = self.resolve_bin();
        eprintln!("[yoruprism-shell] HostBridge::resolve_bin => {}", bin);
        let mut cmd = Command::new(&bin);
        cmd.arg(&self.area)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(0x0800_0000);
        }
        let child = cmd
            .spawn()
            .map_err(|e| format!("无法启动 yoruprism-host：{e}"))?;
        self.child = Some(child);
        Ok(())
    }

    fn call_sync(&mut self, method: &str, params: &Value) -> Result<Value, String> {
        self.ensure_started()?;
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

        {
            let stdin = child.stdin.as_mut().ok_or("stdin 丢失")?;
            stdin
                .write_all(line.as_bytes())
                .map_err(|e| format!("写入请求失败：{e}"))?;
            stdin.flush().map_err(|e| format!("刷新请求失败：{e}"))?;
        }

        let stdout = child.stdout.as_mut().ok_or("stdout 丢失")?;
        let mut reader = std::io::BufReader::new(stdout);
        let mut buf = String::new();
        let outcome: Result<Value, String> = loop {
            buf.clear();
            match reader.read_line(&mut buf) {
                Ok(0) => break Err("yoruprism-host 退出（EOF）".to_string()),
                Ok(_) => {
                    let line = buf.trim();
                    if line.is_empty() {
                        continue;
                    }
                    let msg: Value = match serde_json::from_str(line) {
                        Ok(v) => v,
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
                    self.drop_stray(msg_rid);
                }
                Err(e) => break Err(format!("读取响应失败：{e}")),
            }
        };
        self.child = Some(child);
        outcome
    }

    fn log_probe(&self, entry: &str) {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        if let Some(f) = self.probe_log.get() {
            let mut f = match f.try_clone() {
                Ok(x) => x,
                Err(_) => return,
            };
            let _ = writeln!(f, "[{now}] {entry}");
            let _ = f.flush();
            return;
        }
        let dir = std::path::Path::new(&self.area).join("logs");
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join("shell-probe.ndjson");
        let ok = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path);
        if let Ok(f) = ok {
            if self.probe_log.set(f).is_ok() {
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

    fn drop_stray(&mut self, rid: u64) {
        self.drop_nomatch += 1;
        self.log_probe(&format!(
            "drop#nomatch rid={rid} total={}",
            self.drop_nomatch
        ));
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Tauri Commands
// ─────────────────────────────────────────────────────────────────────────────

#[tauri::command]
fn core_call(
    state: tauri::State<'_, Arc<StdMutex<HostBridge>>>,
    method: String,
    params: Value,
) -> Result<Value, String> {
    let mut bridge = state.inner().lock().map_err(|e| e.to_string())?;
    bridge.call_sync(&method, &params)
}

#[tauri::command]
fn app_exit(app: tauri::AppHandle) {
    app.exit(0);
}

// ─────────────────────────────────────────────────────────────────────────────
// Main
// ─────────────────────────────────────────────────────────────────────────────

pub fn run() {
    let area = std::env::var("YORUPRISM_DATA_DIR").unwrap_or_else(|_| {
        //    Windows: %LOCALAPPDATA%/YoruPrism/.yoruprism-data
        //    macOS:   ~/Library/Application Support/com.yoruprism.ai-companion/.yoruprism-data
        //    Linux:   ~/.config/YoruPrism/.yoruprism-data
        if let Some(base) = dirs::data_local_dir().or_else(|| dirs::config_dir()) {
            let data_dir = base.join("YoruPrism");
            if data_dir.exists() || std::fs::create_dir_all(&data_dir).is_ok() {
                return data_dir.join(DEFAULT_AREA).to_string_lossy().to_string();
            }
        }
        if let Ok(manifest) = std::env::var("CARGO_MANIFEST_DIR") {
            let m = manifest.trim();
            if !m.is_empty() && std::path::Path::new(m).is_dir() {
                return std::path::PathBuf::from(m)
                    .join(DEFAULT_AREA)
                    .to_string_lossy()
                    .to_string();
            }
        }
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
            if let Ok(rd) = app.path().resource_dir() {
                let bridge = app.state::<Arc<StdMutex<HostBridge>>>();
                let mut guard = bridge.lock().unwrap_or_else(|e| e.into_inner());
                guard.resource_dir = Some(rd);
            }
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![core_call, app_exit])
        .build(tauri::generate_context!())
        .expect("YoruPrism 桌面外壳启动失败")
        .run(|app_handle, event| {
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
