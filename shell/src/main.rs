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
    drop_bad_json: u64,
    drop_no_id: u64,
    drop_no_match: u64,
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
            drop_bad_json: 0,
            drop_no_id: 0,
            drop_no_match: 0,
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
        if let Some(ref mut child) = self.child {
            match child.try_wait().map_err(|e| e.to_string())? {
                Some(_) => {
                    self.child = None;
                }
                None => return Ok(()),
            }
        }
        let binary = self.resolve_bin();
        eprintln!("[yoruprism-shell] HostBridge::resolve_bin => {}", binary);
        let mut command = Command::new(&binary);
        command
            .arg(&self.area)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(target_os = "windows")]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x0800_0000);
        }
        let child = command
            .spawn()
            .map_err(|e| format!("无法启动 yoruprism-host：{e}"))?;
        self.child = Some(child);
        Ok(())
    }

    fn call_sync(&mut self, method: &str, params: &Value) -> Result<Value, String> {
        self.ensure_started()?;
        let mut child = self.child.take().ok_or("子进程不存在")?;

        let request_id = self.next_id;
        self.next_id += 1;

        let request_line = serde_json::to_string(&serde_json::json!({
            "request_id": request_id,
            "method": method,
            "params": params,
        }))
        .map_err(|e| format!("序列化失败：{e}"))?
            + "\n";

        {
            let stdin = child.stdin.as_mut().ok_or("stdin 丢失")?;
            stdin
                .write_all(request_line.as_bytes())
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
                    let response: Value = match serde_json::from_str(line) {
                        Ok(value) => value,
                        Err(_) => {
                            self.drop_bad_json += 1;
                            self.log_probe(&format!(
                                "drop#badjson total={} in={}",
                                self.drop_bad_json,
                                line.chars().take(80).collect::<String>()
                            ));
                            continue;
                        }
                    };
                    let response_request_id =
                        match response.get("request_id").and_then(|v| v.as_u64()) {
                            Some(id) => id,
                            None => {
                                self.drop_no_id += 1;
                                let message_type =
                                    response.get("type").and_then(|v| v.as_str()).unwrap_or("?");
                                self.log_probe(&format!(
                                    "drop#noid total={} type={} line={}",
                                    self.drop_no_id,
                                    message_type,
                                    line.chars().take(80).collect::<String>()
                                ));
                                continue;
                            }
                        };
                    if response_request_id == request_id {
                        break Ok(response);
                    }
                    self.drop_stray(response_request_id);
                }
                Err(e) => break Err(format!("读取响应失败：{e}")),
            }
        };
        self.child = Some(child);
        outcome
    }

    fn log_probe(&self, entry: &str) {
        let timestamp = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0);
        if let Some(file) = self.probe_log.get() {
            let mut file = match file.try_clone() {
                Ok(cloned) => cloned,
                Err(_) => return,
            };
            let _ = writeln!(file, "[{timestamp}] {entry}");
            let _ = file.flush();
            return;
        }
        let dir = std::path::Path::new(&self.area).join("logs");
        let _ = std::fs::create_dir_all(&dir);
        let path = dir.join("shell-probe.ndjson");
        let opened = std::fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&path);
        if let Ok(file) = opened {
            if self.probe_log.set(file).is_ok() {
                if let Some(file) = self.probe_log.get() {
                    let mut file = match file.try_clone() {
                        Ok(cloned) => cloned,
                        Err(_) => return,
                    };
                    let _ = writeln!(file, "[{timestamp}] {entry}");
                    let _ = file.flush();
                }
            }
        }
    }

    fn drop_stray(&mut self, request_id: u64) {
        self.drop_no_match += 1;
        self.log_probe(&format!(
            "drop#nomatch rid={request_id} total={}",
            self.drop_no_match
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
        if let Some(base) = dirs::data_local_dir().or_else(dirs::config_dir) {
            let data_dir = base.join("YoruPrism");
            if data_dir.exists() || std::fs::create_dir_all(&data_dir).is_ok() {
                return data_dir.join(DEFAULT_AREA).to_string_lossy().to_string();
            }
        }
        if let Ok(manifest) = std::env::var("CARGO_MANIFEST_DIR") {
            let manifest_dir = manifest.trim();
            if !manifest_dir.is_empty() && std::path::Path::new(manifest_dir).is_dir() {
                return std::path::PathBuf::from(manifest_dir)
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
            if let Ok(resource_dir) = app.path().resource_dir() {
                let bridge = app.state::<Arc<StdMutex<HostBridge>>>();
                let mut guard = bridge.lock().unwrap_or_else(|e| e.into_inner());
                guard.resource_dir = Some(resource_dir);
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
