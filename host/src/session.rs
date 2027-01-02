//!   deactivate / dispose / snapshot / list_snapshots / restore / delete_snapshot /
//!   spawn_sidecar / terminate_sidecar / list_sidecars / shutdown。
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::process::Command;
use std::sync::{Arc, Mutex};

use crate::config::ConfigManager;
use crate::device::{invoke as device_invoke, DeviceSandbox};
use crate::filesystem::{invoke as fs_invoke, Sandbox as FsSandbox};
use crate::hardware::{invoke as hardware_invoke, HardwareSandbox};
use crate::home::{invoke as home_invoke, HomeSandbox};
use crate::json::{parse, to_string, Value};
use crate::log::LogManager;
use crate::network::{invoke as network_invoke, NetworkSandbox};
use crate::plugin_runtime::{AssemblyEngine, LogStore, UiTheme};
use crate::plugins::PluginRegistry;
use crate::screen::{invoke as screen_invoke, ScreenSandbox};
use crate::shell::{invoke as shell_invoke, ShellSandbox};
use crate::state::{Snapshot, Store};
use crate::tools::{invoke as tools_invoke, ToolSandbox};

static PC_DRIVER: std::sync::OnceLock<Mutex<Option<String>>> = std::sync::OnceLock::new();

#[derive(Debug, Clone, PartialEq)]
pub struct Out {
    pub line: String,
}

#[derive(Debug, Clone, PartialEq)]
pub enum In {
    Blank,
    BadLine(String),
    NotObject,
    Request {
        request_id: Option<u64>,
        method: String,
        params: Value,
    },
}

#[derive(Debug)]
pub struct SidecarEntry {
    pub name: String,
    pub running: bool,
    pub real: bool,
    proc: Option<std::process::Child>,
}

#[derive(Debug)]
pub struct Session {
    pub store: Store,
    next_req: u64,
    sidecars: HashMap<u64, SidecarEntry>,
    next_sidecar: u64,
    active: usize,
    pub plugins: Arc<Mutex<PluginRegistry>>,
    pub config: Arc<Mutex<ConfigManager>>,
    pub log_mgr: Arc<Mutex<LogManager>>,
    pub assembly: Arc<Mutex<AssemblyEngine>>,
    pub fs_sandbox: Arc<Mutex<FsSandbox>>,
    pub shell_sandbox: Arc<Mutex<ShellSandbox>>,
    pub screen_sandbox: Arc<Mutex<ScreenSandbox>>,
    pub device_sandbox: Arc<Mutex<DeviceSandbox>>,
    pub hardware_sandbox: Arc<Mutex<HardwareSandbox>>,
    pub home_sandbox: Arc<Mutex<HomeSandbox>>,
    pub tools_sandbox: Arc<Mutex<ToolSandbox>>,
    pub network_sandbox: Arc<Mutex<NetworkSandbox>>,
    pub chat: crate::chat::ChatEngine,
    pub reload_flag: Arc<std::sync::atomic::AtomicBool>,
}

impl Session {
    pub fn new(area: &str) -> Self {
        let log_mgr = Arc::new(Mutex::new(LogManager::new(area)));
        let plugins = Arc::new(Mutex::new(PluginRegistry::new_with_log(
            area,
            Some(log_mgr.clone()),
        )));
        let s = Self {
            store: Store::new(area),
            next_req: 0,
            sidecars: HashMap::new(),
            next_sidecar: 1,
            active: 0,
            plugins,
            config: Arc::new(Mutex::new(ConfigManager::new(area))),
            log_mgr,
            assembly: Arc::new(Mutex::new(AssemblyEngine::new())),
            fs_sandbox: Arc::new(Mutex::new(FsSandbox::new())),
            shell_sandbox: Arc::new(Mutex::new(ShellSandbox::new())),
            screen_sandbox: Arc::new(Mutex::new(ScreenSandbox::new())),
            device_sandbox: Arc::new(Mutex::new(DeviceSandbox::new())),
            hardware_sandbox: Arc::new(Mutex::new(HardwareSandbox::new())),
            home_sandbox: Arc::new(Mutex::new(HomeSandbox::new())),
            tools_sandbox: Arc::new(Mutex::new(ToolSandbox::new())),
            network_sandbox: Arc::new(Mutex::new(NetworkSandbox::new())),
            chat: crate::chat::ChatEngine::new(area),
            reload_flag: Arc::new(std::sync::atomic::AtomicBool::new(false)),
        };
        if let Ok(lm) = s.log_mgr.lock() {
            lm.append("INFO", "system", "YoruPrism backend starting");
            lm.append(
                "INFO",
                "system",
                &format!(
                    "yoruprism-host version: {} (probe)",
                    env!("CARGO_PKG_VERSION")
                ),
            );
            lm.append("INFO", "system", &format!("area: {}", area));
            lm.append("INFO", "system", &format!("log file: {}", lm.log_path()));
            if let Ok(p) = s.plugins.lock() {
                let total = p.list().len();
                let enabled = p.running_count();
                lm.append(
                    "INFO",
                    "system",
                    &format!("plugins dir: {}", p.install_dir_path()),
                );
                lm.append(
                    "INFO",
                    "system",
                    &format!("plugins loaded: {} (enabled {})", total, enabled),
                );
            }
        }
        s.assemble_plugins();
        s.spawn_hot_watcher();
        s
    }

    pub fn log_shutdown(&self, reason: &str) {
        if let Ok(lm) = self.log_mgr.lock() {
            lm.append(
                "INFO",
                "system",
                &format!("YoruPrism backend stopping: {reason}"),
            );
        }
    }

    pub fn terminate_plugins(&mut self) -> usize {
        let mut n = 0;
        if let Ok(mut a) = self.assembly.lock() {
            let ids: Vec<String> = a.sidecars.sidecars.keys().cloned().collect();
            for id in ids {
                if a.sidecars.terminate(&id).is_some() {
                    n += 1;
                }
            }
        }
        n
    }

    fn assemble_plugins(&self) {
        let plugins_lock = match self.plugins.lock() {
            Ok(p) => p,
            Err(e) => {
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("ERROR", "system", &format!("插件锁定失败: {e}"));
                }
                return;
            }
        };
        let assembly_lock = match self.assembly.lock() {
            Ok(a) => a,
            Err(e) => {
                drop(plugins_lock);
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("ERROR", "system", &format!("装配引擎锁定失败: {e}"));
                }
                return;
            }
        };
        let log_lock = match self.log_mgr.lock() {
            Ok(l) => l,
            Err(e) => {
                drop(plugins_lock);
                drop(assembly_lock);
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("ERROR", "system", &format!("日志锁定失败: {e}"));
                }
                return;
            }
        };

        let plugins = plugins_lock.list_descriptors();
        let data_dir = Path::new(&self.store.area()).to_path_buf();
        drop(plugins_lock);
        drop(log_lock);

        let mut assembly = assembly_lock;
        let log_guard = match self.log_mgr.lock() {
            Ok(g) => g,
            Err(e) => {
                drop(assembly);
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("ERROR", "system", &format!("日志锁定失败(装配时): {e}"));
                }
                return;
            }
        };
        let result = assembly.assemble(&plugins, &data_dir, &*log_guard);
        drop(log_guard);
        drop(assembly);
        if !result.failed.is_empty() {
            if let Ok(lm) = self.log_mgr.lock() {
                lm.append(
                    "WARN",
                    "system",
                    &format!(
                        "插件装配部分失败：启动 {} 个，失败 {} 个",
                        result.spawned.len(),
                        result.failed.len()
                    ),
                );
                for (pid, reason) in &result.failed {
                    lm.append(
                        "WARN",
                        "system",
                        &format!("插件装配失败: {} - {}", pid, reason),
                    );
                }
            }
        }
        self.refresh_chat_assembler();
    }

    fn refresh_chat_assembler(&self) {
        if let Ok(a) = self.assembly.lock() {
            self.chat.set_assembler_view(
                a.sidecars.channels.clone(),
                a.events.list().into_iter().cloned().collect::<Vec<_>>(),
                a.paused_plugins.clone(),
            );
        }
    }

    pub fn live_sidecars(&self) -> usize {
        self.sidecars.values().filter(|e| e.running).count()
    }

    pub fn hot_reload_now(&self) -> usize {
        let n = crate::hotreload::reload_from_arcs(
            &self.plugins,
            &self.assembly,
            &self.log_mgr,
            self.store.area(),
        );
        self.refresh_chat_assembler();
        n
    }

    pub fn spawn_hot_watcher(&self) {
        use std::sync::atomic::Ordering;
        let area = self.store.area().to_string();
        let flag = self.reload_flag.clone();
        std::thread::Builder::new()
            .name("yoruprism-hot-watcher".into())
            .spawn(move || {
                let interval = std::time::Duration::from_millis(2500);
                let mut last: Option<String> = None;
                loop {
                    std::thread::sleep(interval);
                    let fp = crate::hotreload::dir_fingerprint(&area);
                    if last.is_none() {
                        last = Some(fp);
                        continue;
                    }
                    if last.as_ref() != Some(&fp) {
                        flag.store(true, Ordering::Release);
                        last = Some(fp);
                    }
                }
            })
            .ok();
    }

    fn maybe_hot_reload(&self) {
        use std::sync::atomic::Ordering;
        if self.reload_flag.swap(false, Ordering::AcqRel) {
            let n = self.hot_reload_now();
            if let Ok(lm) = self.log_mgr.lock() {
                lm.append(
                    "INFO",
                    "hot",
                    &format!("检测到插件/提示词变化，已热重载（装配 {} 个）", n),
                );
            }
        }
    }

    fn terminate_all_sidecars(&mut self) -> usize {
        let mut n = 0;
        for (_, e) in self.sidecars.iter_mut() {
            if e.running {
                if let Some(mut c) = e.proc.take() {
                    let _ = c.kill();
                    let _ = c.wait();
                }
                e.running = false;
                n += 1;
            }
        }
        n
    }

    pub fn next_request_id(&mut self) -> u64 {
        let id = self.next_req;
        self.next_req += 1;
        id
    }

    pub fn dispatch(&mut self, msg: &In) -> Vec<Out> {
        match msg {
            In::Blank => vec![],
            In::BadLine(e) => {
                let obj = error_obj(None, "bad-line", &format!("JSON 解析失败：{e}"));
                vec![Out {
                    line: to_string(&obj).into(),
                }]
            }
            In::NotObject => {
                let obj = error_obj(None, "not-object", "消息必须是 JSON 对象");
                vec![Out {
                    line: to_string(&obj).into(),
                }]
            }
            In::Request {
                request_id,
                method,
                params,
            } => {
                let rid = *request_id;
                self.maybe_hot_reload();
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("INFO", "rpc", &format!("method={}", method));
                }
                let obj = self.route(rid, method, params);
                if let Value::Obj(fields) = &obj {
                    if !fields.iter().any(|(k, _)| k == "request_id") {
                        if let Ok(lm) = self.log_mgr.lock() {
                            let _ = lm.record(
                                "probe",
                                "WARN",
                                &format!(
                                    "#host.dispatch MISSING_REQUEST_ID msg={}",
                                    to_string(&obj).chars().take(120).collect::<String>()
                                ),
                            );
                        }
                    }
                }
                let out = vec![Out {
                    line: to_string(&obj).into(),
                }];
                self.drain_host_cmds();
                out
            }
        }
    }

    pub fn handle_line(&self, line: &str) -> In {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return In::Blank;
        }
        let v = match parse(trimmed) {
            Ok(v) => v,
            Err(e) => return In::BadLine(format!("JSON parse: {e}")),
        };
        let Value::Obj(fields) = v else {
            return In::NotObject;
        };
        let request_id = fields
            .iter()
            .find(|(k, _)| k == "request_id")
            .and_then(|(_, v)| v.as_u64());
        let method = fields
            .iter()
            .find(|(k, _)| k == "method")
            .and_then(|(_, v)| v.as_str())
            .unwrap_or_default()
            .to_string();
        let params = fields
            .iter()
            .find(|(k, _)| k == "params")
            .map(|(_, v)| v.clone())
            .unwrap_or(Value::Null);
        In::Request {
            request_id,
            method,
            params,
        }
    }

    fn drain_host_cmds(&mut self) {
        let assembly = match self.assembly.lock() {
            Ok(a) => a,
            Err(_) => return,
        };
        let mut pending: Vec<(String, String)> = Vec::new();
        for (pid, ch) in &assembly.sidecars.channels {
            loop {
                let cmd = match ch.host_cmds.lock() {
                    Ok(mut q) => q.pop_front(),
                    Err(_) => break,
                };
                match cmd {
                    Some(c) => pending.push((pid.clone(), c)),
                    None => break,
                }
            }
        }
        for (pid, line) in pending {
            let reply = self.exec_host_cmd(&pid, &line);
            if let Some(ch) = assembly.sidecars.channels.get(&pid) {
                if let Some(tx) = &ch.stdin_tx {
                    let _ = tx.send(reply.clone());
                    if let Ok(lm) = self.log_mgr.lock() {
                        lm.record(
                            "host",
                            "INFO",
                            &format!("[drain] replied plugin={} reply_len={}", pid, reply.len()),
                        );
                    }
                } else {
                    if let Ok(lm) = self.log_mgr.lock() {
                        lm.record(
                            "host",
                            "WARN",
                            &format!("[drain] plugin={} channel has no stdin_tx", pid),
                        );
                    }
                }
            } else {
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.record(
                        "host",
                        "WARN",
                        &format!("[drain] plugin={} channel missing, reply dropped", pid),
                    );
                }
            }
        }
    }

    fn exec_host_cmd(&self, plugin_id: &str, line: &str) -> String {
        let parsed = crate::json::parse(line).unwrap_or(Value::Null);
        let id: u64 = parsed.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
        let method = parsed
            .get("method")
            .and_then(|x| x.as_str())
            .unwrap_or_default()
            .to_string();
        let params = parsed.get("params").cloned().unwrap_or(Value::Null);
        let head = vec![
            ("jsonrpc".into(), Value::Str("2.0".into())),
            ("id".into(), Value::Num(id as f64)),
        ];
        match self.whitelist_run(plugin_id, &method, &params) {
            Ok(result) => to_string(&Value::Obj(
                head.into_iter()
                    .chain(vec![("result".into(), result)])
                    .collect(),
            ))
            .into(),
            Err(e) => to_string(&Value::Obj(
                head.into_iter()
                    .chain(vec![("error".into(), Value::Str(e))])
                    .collect(),
            ))
            .into(),
        }
    }

    fn rpc_to_sidecar(&mut self, plugin_id: &str, request_json: &str) -> Result<String, String> {
        let (stdin_tx, rx, pending_id, last_response) = {
            let a = self
                .assembly
                .lock()
                .map_err(|_| "装配引擎锁定失败".to_string())?;
            let ch = a
                .sidecars
                .channels
                .get(plugin_id)
                .ok_or_else(|| format!("插件 {} 未运行或无通道", plugin_id))?;
            let tx = ch
                .stdin_tx
                .clone()
                .ok_or_else(|| format!("插件 {} stdin 通道不可用", plugin_id))?;
            (
                tx,
                ch.receiver.clone(),
                ch.pending_id.clone(),
                ch.last_response.clone(),
            )
        };
        let req_id: Option<u64> = crate::json::parse(request_json)
            .ok()
            .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
            .and_then(|id| id.as_u64());
        {
            let mut p = pending_id.lock().unwrap();
            *p = req_id;
        }
        stdin_tx
            .send(request_json.to_string())
            .map_err(|e| format!("发送请求失败: {}", e))?;
        if let Ok(lm) = self.log_mgr.lock() {
            lm.record(
                "host",
                "INFO",
                &format!(
                    "[rpc2sc] sent plugin={} req={}",
                    plugin_id,
                    req_id.map_or(-1, |x| x as i64)
                ),
            );
        }
        let target = req_id;
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        loop {
            self.drain_host_cmds();
            let line = match rx.lock() {
                Ok(guard) => guard.try_recv(),
                Err(_) => return Err("插件响应通道锁定失败".into()),
            };
            match line {
                Ok(l) => {
                    let trimmed = l.trim().to_string();
                    if trimmed.is_empty() {
                        continue;
                    }
                    let line_id: Option<u64> = crate::json::parse(&trimmed)
                        .ok()
                        .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
                        .and_then(|id| id.as_u64());
                    if line_id == target {
                        let mut resp = last_response.lock().unwrap();
                        *resp = Some(trimmed.clone());
                        return Ok(trimmed);
                    }
                    if let Ok(lm) = self.log_mgr.lock() {
                        lm.record(
                            "host",
                            "INFO",
                            &format!(
                                "[rpc2sc] other-line plugin={} expected={:?} got={:?} line={}",
                                plugin_id,
                                target,
                                line_id,
                                &trimmed[..trimmed.len().min(90)]
                            ),
                        );
                    }
                }
                Err(_) => {}
            }
            if std::time::Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        let mut resp = last_response.lock().unwrap();
        resp.take().ok_or_else(|| {
            format!(
                "等待插件响应超时(5s): plugin={} req={:?}",
                plugin_id, target
            )
        })
    }

    fn whitelist_run(
        &self,
        plugin_id: &str,
        method: &str,
        params: &Value,
    ) -> Result<Value, String> {
        match method {
            "ping" => Ok(Value::Obj(vec![("pong".into(), Value::Bool(true))])),
            "core.time.now" => Ok(Value::Obj(vec![(
                "unix".into(),
                Value::Num(
                    std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_secs() as f64)
                        .unwrap_or(0.0),
                ),
            )])),
            "core.config.get" => {
                if plugin_id.is_empty() {
                    return Err("插件配置访问需声明调用方插件 id".into());
                }
                let key = params
                    .get("key")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if key.is_empty() {
                    return Err("core.config.get 需 key".into());
                }
                let cfg = match self.config.lock() {
                    Ok(c) => c.get_ns_key(plugin_id, key),
                    Err(_) => Value::Null,
                };
                Ok(Value::Obj(vec![
                    ("key".into(), Value::Str(key.into())),
                    ("value".into(), cfg),
                ]))
            }
            "core.config.all" => {
                if plugin_id.is_empty() {
                    return Err("插件配置访问需声明调用方插件 id".into());
                }
                let ns = match self.config.lock() {
                    Ok(c) => c.get_ns(plugin_id),
                    Err(_) => Value::Null,
                };
                let arr = match &ns {
                    Value::Obj(fields) => fields
                        .iter()
                        .map(|(k, v)| {
                            Value::Obj(vec![
                                ("key".into(), Value::Str(k.clone())),
                                ("value".into(), v.clone()),
                            ])
                        })
                        .collect(),
                    _ => vec![],
                };
                Ok(Value::Arr(arr))
            }
            "core.config.set" => {
                if plugin_id.is_empty() {
                    return Err("插件配置写入需声明调用方插件 id".into());
                }
                let updates = params.get("updates").cloned().unwrap_or(Value::Null);
                let mut cfg = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return Err("配置管理器锁定失败".into()),
                };
                cfg.set_ns(plugin_id, &updates)
                    .map(|_| Value::Obj(vec![("saved".into(), Value::Bool(true))]))
            }
            "core.plugin.list" => match self.plugins.lock() {
                Ok(p) => Ok(Value::Arr(p.list())),
                Err(_) => Err("插件列表锁定失败".into()),
            },
            "core.log.probe" => {
                let tag = params
                    .get("tag")
                    .and_then(|v| v.as_str())
                    .unwrap_or("probe");
                let stat = params.get("stat").and_then(|v| v.as_str()).unwrap_or("");
                let data = params.get("data").and_then(|v| v.as_str()).unwrap_or("");
                let line = if stat.is_empty() {
                    format!("#{tag} {data}")
                } else {
                    format!("#{tag} {stat} {data}")
                };
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.record("probe", "INFO", &line);
                }
                Ok(Value::Obj(vec![("ok".into(), Value::Bool(true))]))
            }
            "core.log.tail" => {
                let limit = params
                    .get("limit")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(20)
                    .min(200) as usize;
                let entries = match self.log_mgr.lock() {
                    Ok(l) => l.list(limit, 0, None, None),
                    Err(_) => vec![],
                };
                Ok(Value::Arr(entries))
            }
            "core.log.list" => {
                let limit = params
                    .get("limit")
                    .and_then(|v| v.as_u64())
                    .unwrap_or(100)
                    .min(10000) as usize;
                let offset = params.get("offset").and_then(|v| v.as_u64()).unwrap_or(0) as usize;
                let level = params
                    .get("level")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                let source = params
                    .get("source")
                    .and_then(|v| v.as_str())
                    .map(|s| s.to_string());
                let entries = match self.log_mgr.lock() {
                    Ok(l) => l.list(limit, offset, level.as_deref(), source.as_deref()),
                    Err(_) => vec![],
                };
                Ok(Value::Obj(vec![("entries".into(), Value::Arr(entries))]))
            }
            m if m.starts_with("core.host.") || m.starts_with("core.tools.") => {
                self.host_cap(m, params)
            }
            "core.event.dispatch" => {
                let topic = params
                    .get("topic")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if topic.is_empty() {
                    return Err("core.event.dispatch 需 topic".into());
                }
                let payload = params.get("payload").cloned().unwrap_or(Value::Null);
                self.dispatch_event(&topic, &payload)
            }
            "core.plugin.service.list" => {
                let assembly = self
                    .assembly
                    .lock()
                    .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                let arr: Vec<Value> = assembly
                    .services
                    .list_all()
                    .iter()
                    .map(|s| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(s.plugin_id.clone())),
                            ("name".into(), Value::Str(s.name.clone())),
                            ("version".into(), Value::Str(s.version.clone())),
                            ("enabled".into(), Value::Bool(s.enabled)),
                        ])
                    })
                    .collect();
                Ok(Value::Arr(arr))
            }
            "core.plugin.service.resolve" => {
                let name = params
                    .get("name")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if name.is_empty() {
                    return Err("core.plugin.service.resolve 需 name".into());
                }
                let found = {
                    let assembly = self
                        .assembly
                        .lock()
                        .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                    assembly.services.resolve(&name).cloned()
                };
                match found {
                    Some(s) => {
                        let paused = {
                            let assembly = self
                                .assembly
                                .lock()
                                .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                            assembly.is_paused(&s.plugin_id)
                        };
                        if paused {
                            return Err(format!("服务 {} 的提供者 {} 已暂停", name, s.plugin_id));
                        }
                        Ok(Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(s.plugin_id.clone())),
                            ("name".into(), Value::Str(s.name.clone())),
                            ("version".into(), Value::Str(s.version.clone())),
                            ("enabled".into(), Value::Bool(s.enabled)),
                        ]))
                    }
                    None => Err(format!("服务 {} 未找到", name)),
                }
            }
            "core.plugin.service.invoke" => {
                let svc = params
                    .get("service")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let method = params
                    .get("method")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if svc.is_empty() || method.is_empty() {
                    return Err("core.plugin.service.invoke 需 service+method".into());
                }
                let owner = {
                    let assembly = self
                        .assembly
                        .lock()
                        .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                    assembly.services.resolve(&svc).map(|s| s.plugin_id.clone())
                };
                let owner = owner.ok_or_else(|| format!("服务 {svc} 未注册"))?;
                if !self.plugin_may_call(plugin_id, &owner) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {owner}，禁止调用其服务"
                    ));
                }
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                self.call_plugin_method(&owner, &method, &payload)
            }
            "core.plugin.rpc" => {
                let target = params
                    .get("plugin_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let method = params
                    .get("method")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if target.is_empty() || method.is_empty() {
                    return Err("core.plugin.rpc 需 plugin_id+method".into());
                }
                if !self.plugin_may_call(plugin_id, &target) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {target}，禁止跨插件调用"
                    ));
                }
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                self.call_plugin_method(&target, &method, &payload)
            }
            "core.plugin.resource.read" => {
                let target = params
                    .get("plugin_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let path = params
                    .get("path")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if target.is_empty() || path.is_empty() {
                    return Err("core.plugin.resource.read 需 plugin_id+path".into());
                }
                if !self.plugin_may_call(plugin_id, &target) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {target}，禁止读取其资源"
                    ));
                }
                self.read_plugin_resource(&target, path)
            }
            _ => Err(format!("未知宿主命令: {method}")),
        }
    }

    fn host_cap(&self, method: &str, params: &Value) -> Result<Value, String> {
        if let Some(op) = method.strip_prefix("core.host.pc.") {
            return self.pc_dispatch(op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.filesystem.") {
            let sb = self
                .fs_sandbox
                .lock()
                .map_err(|e| format!("文件系统沙箱锁定失败:{e}"))?;
            return fs_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.shell.") {
            let sb = self
                .shell_sandbox
                .lock()
                .map_err(|e| format!("终端沙箱锁定失败:{e}"))?;
            return shell_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.screen.") {
            let sb = self
                .screen_sandbox
                .lock()
                .map_err(|e| format!("屏幕沙箱锁定失败:{e}"))?;
            return screen_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.device.") {
            let sb = self
                .device_sandbox
                .lock()
                .map_err(|e| format!("设备沙箱锁定失败:{e}"))?;
            return device_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.hardware.") {
            let sb = self
                .hardware_sandbox
                .lock()
                .map_err(|e| format!("硬件沙箱锁定失败:{e}"))?;
            return hardware_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.home.") {
            let sb = self
                .home_sandbox
                .lock()
                .map_err(|e| format!("家电沙箱锁定失败:{e}"))?;
            return home_invoke(&sb, op, params);
        }
        if let Some(op) = method.strip_prefix("core.host.network.") {
            let sb = self
                .network_sandbox
                .lock()
                .map_err(|e| format!("网络沙箱锁定失败:{e}"))?;
            return network_invoke(&sb, op, params);
        }
        if method == "core.tools.list" {
            let mut sb = self
                .tools_sandbox
                .lock()
                .map_err(|e| format!("工具沙箱锁定失败:{e}"))?;
            return tools_invoke(&mut *sb, "list", params);
        }
        if method == "core.tools.invoke" {
            let mut sb = self
                .tools_sandbox
                .lock()
                .map_err(|e| format!("工具沙箱锁定失败:{e}"))?;
            return tools_invoke(&mut *sb, "invoke", params);
        }
        Err(format!("未知宿主能力:{method}"))
    }

    fn pc_dispatch(&self, op: &str, params: &Value) -> Result<Value, String> {
        let reg = PC_DRIVER.get_or_init(|| Mutex::new(None));
        match op {
            "register" => {
                let plugin_id = params
                    .get("plugin_id")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if plugin_id.is_empty() {
                    return Err("core.host.pc.register 需 plugin_id".into());
                }
                if !self.plugin_exists_enabled(plugin_id) {
                    return Err(format!("驱动插件 {plugin_id} 不存在或未启用，拒绝登记"));
                }
                *reg.lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))? =
                    Some(plugin_id.to_string());
                Ok(Value::Obj(vec![
                    ("registered".into(), Value::Bool(true)),
                    ("driver".into(), Value::Str(plugin_id.to_string())),
                ]))
            }
            "status" => {
                let driver = reg
                    .lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))?
                    .clone();
                let alive = driver
                    .as_deref()
                    .map(|id| {
                        self.assembly
                            .lock()
                            .ok()
                            .map(|a| a.sidecars.has(id))
                            .unwrap_or(false)
                    })
                    .unwrap_or(false);
                Ok(Value::Obj(vec![
                    (
                        "driver".into(),
                        driver.map(Value::Str).unwrap_or(Value::Null),
                    ),
                    ("available".into(), Value::Bool(alive)),
                ]))
            }
            "invoke" => {
                let driver = match reg
                    .lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))?
                    .clone()
                {
                    Some(d) if !d.is_empty() => d,
                    _ => return Err("NO_PC_DRIVER：未安装 PC 控制驱动插件".into()),
                };
                let method = params
                    .get("method")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if method.is_empty() {
                    return Err("core.host.pc.invoke 需 method".into());
                }
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                self.call_plugin_method(&driver, &format!("pc.{method}"), &payload)
            }
            _ => Err(format!("未知 PC 钩子操作: core.host.pc.{op}")),
        }
    }

    fn dispatch_event(&self, topic: &str, payload: &Value) -> Result<Value, String> {
        let assembly = self
            .assembly
            .lock()
            .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
        let results =
            assembly
                .events
                .dispatch(topic, payload, &assembly.sidecars, &assembly.paused_plugins);
        Ok(Value::Obj(vec![("dispatched".into(), Value::Arr(results))]))
    }

    fn plugin_may_call(&self, caller: &str, target: &str) -> bool {
        if caller.is_empty() || target.is_empty() {
            return !target.is_empty();
        }
        if caller == target {
            return true;
        }
        let ok = self
            .plugins
            .lock()
            .ok()
            .map(|reg| {
                reg.list_descriptors().iter().any(|d| {
                    d.manifest.id == caller && d.manifest.depends.iter().any(|dep| dep.id == target)
                })
            })
            .unwrap_or(false);
        if ok {
            return true;
        }
        false
    }

    fn plugin_exists_enabled(&self, plugin_id: &str) -> bool {
        self.plugins
            .lock()
            .ok()
            .map(|reg| {
                reg.list_descriptors()
                    .iter()
                    .any(|d| d.manifest.id == plugin_id && d.enabled)
            })
            .unwrap_or(false)
    }

    fn call_plugin_method(
        &self,
        target: &str,
        method: &str,
        payload: &Value,
    ) -> Result<Value, String> {
        let assembly = self
            .assembly
            .lock()
            .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
        if assembly.is_paused(target) {
            return Err(format!("插件 {target} 已暂停，拒绝直调"));
        }
        if !assembly.sidecars.has(target) {
            return Err(format!("插件 {target} 无常驻 sidecar 或未装配"));
        }
        let req_id = self.next_req;
        let request = Value::Obj(vec![
            ("jsonrpc".into(), Value::Str("2.0".into())),
            ("method".into(), Value::Str(method.to_string())),
            ("params".into(), payload.clone()),
            ("id".into(), Value::Num(req_id as f64)),
        ]);
        let response = assembly
            .sidecars
            .send_request(target, &to_string(&request))?;
        Ok(parse(&response).unwrap_or(Value::Str(response)))
    }

    fn read_plugin_resource(&self, target: &str, rel_path: &str) -> Result<Value, String> {
        let dir = {
            let reg = self
                .plugins
                .lock()
                .map_err(|e| format!("插件管理器锁定失败:{e}"))?;
            reg.list_descriptors()
                .iter()
                .find(|d| d.manifest.id == target)
                .map(|d| d.dir.clone())
                .ok_or_else(|| format!("插件 {target} 不存在"))?
        };
        let safe = Path::new(&dir).join(rel_path);
        let base = std::fs::canonicalize(&dir).map_err(|e| format!("解析插件目录失败:{e}"))?;
        let target_path = match std::fs::canonicalize(&safe) {
            Ok(p) => p,
            Err(_) => safe,
        };
        if !target_path.starts_with(&base) {
            return Err("资源读取越界：路径不在插件目录内".into());
        }
        let content = match std::fs::read(&target_path) {
            Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
            Err(e) => return Err(format!("读取资源失败:{e}")),
        };
        Ok(Value::Obj(vec![
            ("plugin_id".into(), Value::Str(target.to_string())),
            ("path".into(), Value::Str(rel_path.to_string())),
            ("content".into(), Value::Str(content)),
        ]))
    }

    fn route(&mut self, rid: Option<u64>, method: &str, params: &Value) -> Value {
        macro_rules! err {
            ($m:expr) => {
                error_obj(rid, "method-error", $m)
            };
        }
        match method {
            "initialize" => ok(rid, &params, "interface", "yoruprism-rpc"),
            "ping" => ok(rid, &params, "pong", true),
            "core.log.probe" => {
                let tag = params
                    .get("tag")
                    .and_then(|v| v.as_str())
                    .unwrap_or("probe");
                let stat = params.get("stat").and_then(|v| v.as_str()).unwrap_or("");
                let data = params.get("data").and_then(|v| v.as_str()).unwrap_or("");
                let line = if stat.is_empty() {
                    format!("#{tag} {data}")
                } else {
                    format!("#{tag} {stat} {data}")
                };
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.record("probe", "INFO", &line);
                }
                ok(rid, &params, "ok", true)
            }
            "active" => ok(rid, &params, "count", self.active as u64),
            "activate" => {
                self.active += 1;
                ok(rid, &params, "active", self.active as u64)
            }
            "deactivate" => {
                let n = params_field_i64(params, "n").unwrap_or(1);
                let removed = (self.active as i64).saturating_add(-n).max(0) as usize;
                self.active = removed;
                ok(rid, &params, "active", self.active as u64)
            }
            "pause" | "resume" => {
                let pid = params_field_str(params, "plugin_id").unwrap_or_default();
                if pid.is_empty() {
                    return ok(rid, &params, "active", self.active as u64);
                }
                if !self.plugin_exists_enabled(&pid) {
                    return err!(&format!("插件 {pid} 不存在或未启用"));
                }
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let is_pause = method == "pause";
                if is_pause {
                    assembly.pause_plugin(&pid);
                } else {
                    assembly.resume_plugin(&pid);
                }
                let events_frozen = assembly
                    .events
                    .list()
                    .iter()
                    .filter(|s| s.plugin_id == pid)
                    .count();
                let services_hidden = assembly
                    .services
                    .list()
                    .iter()
                    .filter(|s| s.plugin_id == pid)
                    .count();
                let info = Value::Obj(vec![
                    ("plugin_id".into(), Value::Str(pid.clone())),
                    ("paused".into(), Value::Bool(is_pause)),
                    ("events_frozen".into(), Value::Num(events_frozen as f64)),
                    ("services_hidden".into(), Value::Num(services_hidden as f64)),
                ]);
                ok(rid, &params, "state", info)
            }
            "dispose" => {
                self.active = 0;
                self.terminate_all_sidecars();
                ok(rid, &params, "active", 0u64)
            }
            "register" => {
                err!("register 已废弃：服务请声明在 manifest provides，经 core.plugin.service.invoke 调用")
            }
            "invoke" => {
                let svc = params_field_str(params, "service").unwrap_or_default();
                let method =
                    params_field_str(params, "method").unwrap_or_else(|| "invoke".to_string());
                if svc.is_empty() {
                    return err!("invoke 需 service");
                }
                let owner = {
                    let assembly = match self.assembly.lock() {
                        Ok(a) => a,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    match assembly.services.resolve(&svc) {
                        Some(s) => s.plugin_id.clone(),
                        None => return err!(&format!("服务 {svc} 未注册")),
                    }
                };
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                match self.call_plugin_method(&owner, &method, &payload) {
                    Ok(result) => ok(rid, &params, "result", result),
                    Err(e) => err!(&e),
                }
            }
            "event" => {
                let topic = params_field_str(params, "topic").unwrap_or_default();
                if topic.is_empty() {
                    return err!("event 需 topic");
                }
                let payload = params.get("payload").cloned().unwrap_or(Value::Null);
                match self.dispatch_event(&topic, &payload) {
                    Ok(result) => ok(rid, &params, "event", result),
                    Err(e) => err!(&e),
                }
            }
            "spawn_sidecar" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                let exec = params_field_str(params, "exec");
                let args = params_field_vec_str(params, "args");
                let id = self.next_sidecar;
                self.next_sidecar += 1;
                let entry = match exec {
                    Some(exe) => {
                        match std::process::Command::new(&exe)
                            .args(&args)
                            .stdout(std::process::Stdio::null())
                            .stderr(std::process::Stdio::null())
                            .spawn()
                        {
                            Ok(child) => SidecarEntry {
                                name,
                                running: true,
                                real: true,
                                proc: Some(child),
                            },
                            Err(e) => {
                                self.next_sidecar -= 1;
                                return err!(&format!("spawn sidecar 失败:{e}"));
                            }
                        }
                    }
                    None => SidecarEntry {
                        name,
                        running: true,
                        real: false,
                        proc: None,
                    },
                };
                self.sidecars.insert(id, entry);
                ok(rid, &params, "sidecar_id", id as u64)
            }
            "terminate_sidecar" => {
                let Some(id) = params_field_u64(params, "sidecar_id") else {
                    return err!("terminate_sidecar 需 sidecar_id");
                };
                let Some(e) = self.sidecars.get_mut(&id) else {
                    return err!(&format!("未知 sidecar_id：{id}"));
                };
                let mut exit_code: Option<i64> = None;
                if let Some(mut c) = e.proc.take() {
                    let _ = c.kill();
                    exit_code = match c.wait() {
                        Ok(st) => st.code().map(|c| c as i64),
                        Err(_) => None,
                    };
                }
                e.running = false;
                let mut obj = Value::Obj(vec![
                    ("type".into(), Value::Str("response".into())),
                    (
                        "request_id".into(),
                        rid.map(|x| Value::Num(x as f64)).unwrap_or(Value::Null),
                    ),
                    ("status".into(), Value::Str("ok".into())),
                    ("terminated".into(), Value::Num(id as f64)),
                ]);
                if let Some(ec) = exit_code {
                    if let Value::Obj(fields) = &mut obj {
                        fields.push(("exit_code".into(), Value::Num(ec as f64)));
                    }
                }
                obj
            }
            "list_sidecars" => {
                let arr: Vec<Value> = self
                    .sidecars
                    .iter()
                    .map(|(id, e)| {
                        Value::Obj(vec![
                            ("id".into(), Value::Num(*id as f64)),
                            ("name".into(), Value::Str(e.name.clone())),
                            ("running".into(), Value::Bool(e.running)),
                            ("real".into(), Value::Bool(e.real)),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "sidecars", arr)
            }
            "snapshot_save" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                let kind = params_field_str(params, "kind").unwrap_or_default();
                let content = params_field_str(params, "content").unwrap_or_default();
                match self.store.save(&name, &kind, &content, params_tags(params)) {
                    Ok(id) => ok(rid, &params, "snapshot_id", id),
                    Err(e) => error_obj(rid, "persist", &e),
                }
            }
            "snapshot_list" => {
                let arr = self
                    .store
                    .list()
                    .iter()
                    .map(snapshot_to_value)
                    .collect::<Vec<_>>();
                ok_arr(rid, &params, "snapshots", arr)
            }
            "snapshot_get" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("snapshot_get 需 snapshot_id");
                };
                match self.store.get_by_id(id) {
                    Some(s) => ok(rid, &params, "snapshot", snapshot_to_value(s)),
                    None => err!("无此 snapshot_id：{id}"),
                }
            }
            "snapshot_delete" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("snapshot_delete 需 snapshot_id");
                };
                let ok_bool = self.store.delete(id);
                ok(rid, &params, "deleted", ok_bool)
            }
            "restore" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("restore 需 snapshot_id");
                };
                let Some(s) = self.store.get_by_id(id) else {
                    return err!("restore 无此 snapshot_id");
                };
                ok(rid, &params, "restored", s.content.clone())
            }
            "shutdown" => {
                self.terminate_all_sidecars();
                ok(rid, &params, "shutdown", true)
            }
            "reset" => {
                self.active = 0;
                self.terminate_all_sidecars();
                ok(rid, &params, "reset", true)
            }
            "health" => {
                let sc: Vec<Value> = self
                    .sidecars
                    .iter()
                    .map(|(id, e)| {
                        Value::Obj(vec![
                            ("id".into(), Value::Num(*id as f64)),
                            ("name".into(), Value::Str(e.name.clone())),
                            ("running".into(), Value::Bool(e.running)),
                            ("real".into(), Value::Bool(e.real)),
                        ])
                    })
                    .collect();
                let obj = Value::Obj(vec![
                    ("type".into(), Value::Str("response".into())),
                    (
                        "request_id".into(),
                        rid.map(|x| Value::Num(x as f64)).unwrap_or(Value::Null),
                    ),
                    ("status".into(), Value::Str("ok".into())),
                    ("active".into(), Value::Num(self.active as f64)),
                    ("sidecars".into(), Value::Arr(sc)),
                    (
                        "snapshot_count".into(),
                        Value::Num(self.store.list().len() as f64),
                    ),
                ]);
                obj
            }
            "core.plugins.list" => {
                let plugins = match self.plugins.lock() {
                    Ok(p) => p.list(),
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                ok_arr(rid, &params, "plugins", plugins)
            }
            "core.plugins.status" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("status 需 id");
                }
                let plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                match plugins.get_status(&id) {
                    Some(s) => ok(rid, &params, "status", s),
                    None => err!(&format!("未知插件 id：{id}")),
                }
            }
            "core.plugins.running" => {
                let plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let count = plugins.running_count();
                ok(rid, &params, "running", count as u64)
            }
            "core.plugins.install_dir" => {
                let dir = params_field_str(params, "dir").unwrap_or_default();
                let mut plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = plugins.install_dir(&dir);
                drop(plugins);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok(rid, &params, "installed", "ok")
                    }
                    Err(e) => error_obj(rid, "install", &e),
                }
            }
            "core.plugins.uninstall" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("uninstall 需 id");
                }
                let mut plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = plugins.uninstall(&id);
                drop(plugins);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok(rid, &params, "uninstalled", "ok")
                    }
                    Err(e) => error_obj(rid, "uninstall", &e),
                }
            }
            "core.plugins.set_enabled" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let enabled = match params.get("enabled") {
                    Some(Value::Bool(b)) => *b,
                    Some(v) => v.as_str().map(|s| s == "true" || s == "1").unwrap_or(false),
                    None => false,
                };
                if id.is_empty() {
                    return err!("set_enabled 需 id");
                }
                let mut plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = plugins.set_enabled(&id, enabled);
                let list = plugins.list();
                drop(plugins);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok_arr(rid, &params, "plugins", list)
                    }
                    Err(e) => error_obj(rid, "set_enabled", &e),
                }
            }
            "core.plugins.rescan" => {
                let list = {
                    let mut plugins = match self.plugins.lock() {
                        Ok(p) => p,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    plugins.rescan();
                    plugins.list()
                };
                self.assemble_plugins();
                ok_arr(rid, &params, "plugins", list)
            }
            "core.hot.reload" => {
                let spawned = self.hot_reload_now();
                ok(rid, &params, "spawned", Value::Num(spawned as f64))
            }
            "core.debug.clear_memory" => {
                let cleared = self.chat.clear_memory();
                ok(rid, &params, "cleared", Value::Num(cleared as f64))
            }
            "core.plugins.install_dir_path" => {
                let plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                ok(rid, &params, "path", plugins.install_dir_path())
            }
            "core.plugins.open_dir" => {
                let plugins = match self.plugins.lock() {
                    Ok(p) => p,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let path = plugins.install_dir_path();
                let mut cmd = if cfg!(target_os = "windows") {
                    let mut c = Command::new("explorer.exe");
                    c.arg(&path);
                    c
                } else if cfg!(target_os = "macos") {
                    let mut c = Command::new("open");
                    c.arg(&path);
                    c
                } else {
                    let mut c = Command::new("xdg-open");
                    c.arg(&path);
                    c
                };
                match cmd.status() {
                    Ok(_) => ok(rid, &params, "opened", path),
                    Err(e) => error_obj(rid, "open_dir", &format!("无法打开文件夹: {e}")),
                }
            }
            "core.runtime.sidecars" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let sidecars = assembly.sidecars.list();
                let arr: Vec<Value> = sidecars
                    .iter()
                    .map(|sc| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(sc.id.clone())),
                            ("plugin_id".into(), Value::Str(sc.plugin_id.clone())),
                            ("state".into(), Value::Str(format!("{:?}", sc.state))),
                            ("command".into(), Value::Str(sc.command.clone())),
                            (
                                "paused".into(),
                                Value::Bool(assembly.paused_plugins.contains(&sc.plugin_id)),
                            ),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "sidecars", arr)
            }
            "core.runtime.services" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let services: Vec<&crate::plugin_runtime::ServiceEntry> = assembly
                    .services
                    .list()
                    .into_iter()
                    .filter(|s| !paused.contains(&s.plugin_id))
                    .collect();
                let arr: Vec<Value> = services
                    .iter()
                    .map(|s| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(s.plugin_id.clone())),
                            ("name".into(), Value::Str(s.name.clone())),
                            ("version".into(), Value::Str(s.version.clone())),
                            ("enabled".into(), Value::Bool(s.enabled)),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "services", arr)
            }
            "core.runtime.prompts" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let prompts: Vec<&crate::plugin_runtime::PromptEntry> = assembly
                    .prompts
                    .list()
                    .into_iter()
                    .filter(|p| !paused.contains(&p.plugin_id))
                    .collect();
                let arr: Vec<Value> = prompts
                    .iter()
                    .map(|p| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(p.plugin_id.clone())),
                            ("id".into(), Value::Str(p.id.clone())),
                            ("name".into(), Value::Str(p.name.clone())),
                            ("kind".into(), Value::Str(format!("{:?}", p.kind))),
                            ("enabled".into(), Value::Bool(p.enabled)),
                            ("readonly".into(), Value::Bool(p.readonly)),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "prompts", arr)
            }
            "core.prompts.list_all" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let (entries, prompts, _backups) = assembly.prompts.list_all();
                let arr: Vec<Value> = entries
                    .iter()
                    .map(prompt_entry_to_value)
                    .chain(prompts.iter().map(prompt_entry_to_value))
                    .collect();
                ok(rid, &params, "prompts", Value::Arr(arr))
            }
            "core.prompts.list_backups" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let arr: Vec<Value> = assembly
                    .prompts
                    .list_backups()
                    .iter()
                    .map(prompt_backup_to_value)
                    .collect();
                ok_arr(rid, &params, "backups", arr)
            }
            "core.prompts.add" => {
                let name = params_field_str(&params, "name").unwrap_or_default();
                let content = params_field_str(&params, "content").unwrap_or_default();
                let kind_raw = params_field_str(&params, "kind").unwrap_or_else(|| "system".into());
                let kind = match kind_raw.as_str() {
                    "role" => crate::plugin_runtime::PromptKind::Role,
                    "user_template" => crate::plugin_runtime::PromptKind::UserTemplate,
                    _ => crate::plugin_runtime::PromptKind::System,
                };
                if name.trim().is_empty() || content.trim().is_empty() {
                    return err!("提示词名称与内容不能为空");
                }
                let tags = params_tags(&params);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.add(&name, &kind, &content, tags) {
                    Ok(id) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "id", Value::Str(id))
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.update" => {
                let id = params_field_str(&params, "id").unwrap_or_default();
                let name = params_field_str(&params, "name").unwrap_or_default();
                let content = params_field_str(&params, "content").unwrap_or_default();
                let tags = params_tags(&params);
                if content.trim().is_empty() {
                    return err!("提示词内容不能为空");
                }
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.update(&id, &name, &content, tags) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.remove" => {
                let id = params_field_str(&params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.remove(&id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.toggle" => {
                let id = params_field_str(&params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.toggle(&id) {
                    Ok(enabled) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "enabled", enabled)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.validate" => {
                let id = params_field_str(&params, "id").unwrap_or_default();
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.validate(&id) {
                    Ok(valid) => ok(rid, &params, "valid", valid),
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.restore_backup" => {
                let backup_id = params_field_u64(&params, "backup_id").unwrap_or(u64::MAX);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.restore_backup(backup_id) {
                    Ok(id) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "id", Value::Str(id))
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.delete_backup" => {
                let backup_id = params_field_u64(&params, "backup_id").unwrap_or(u64::MAX);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.delete_backup(backup_id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.reset_plugin_prompt" => {
                let id = params_field_str(&params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.reset_plugin_prompt(&id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(rid, &params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.runtime.parsers" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let parsers: Vec<&crate::plugin_runtime::ParserEntry> = assembly
                    .parsers
                    .list()
                    .into_iter()
                    .filter(|p| !paused.contains(&p.plugin_id))
                    .collect();
                let arr: Vec<Value> = parsers
                    .iter()
                    .map(|p| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(p.plugin_id.clone())),
                            ("id".into(), Value::Str(p.id.clone())),
                            ("name".into(), Value::Str(p.name.clone())),
                            ("pattern".into(), Value::Str(p.pattern.clone())),
                            ("description".into(), Value::Str(p.description.clone())),
                            ("kind".into(), Value::Str(p.kind.clone())),
                            ("open".into(), Value::Str(p.open.clone())),
                            ("close".into(), Value::Str(p.close.clone())),
                            ("field".into(), Value::Str(p.field.clone())),
                            (
                                "strip_prefixes".into(),
                                Value::Arr(
                                    p.strip_prefixes
                                        .iter()
                                        .map(|s| Value::Str(s.clone()))
                                        .collect(),
                                ),
                            ),
                            ("replacement".into(), Value::Str(p.replacement.clone())),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "parsers", arr)
            }
            "core.runtime.events" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let events = assembly.events.list();
                let arr: Vec<Value> = events
                    .iter()
                    .map(|e| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(e.plugin_id.clone())),
                            ("topic".into(), Value::Str(e.topic.clone())),
                            ("method".into(), Value::Str(e.method.clone())),
                            (
                                "paused".into(),
                                Value::Bool(assembly.paused_plugins.contains(&e.plugin_id)),
                            ),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "events", arr)
            }
            "core.runtime.ui" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let entries: Vec<&crate::plugin_runtime::UiEntry> = assembly
                    .ui
                    .entries
                    .iter()
                    .filter(|e| !paused.contains(&e.plugin_id))
                    .collect();
                let arr: Vec<Value> = entries
                    .iter()
                    .map(|e| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(e.plugin_id.clone())),
                            ("id".into(), Value::Str(e.id.clone())),
                            ("slot".into(), Value::Str(e.slot.clone())),
                            ("kind".into(), Value::Str(e.kind.clone())),
                            ("title".into(), Value::Str(e.title.clone())),
                            ("service".into(), Value::Str(e.service.clone())),
                            ("method".into(), Value::Str(e.method.clone())),
                            ("renderer".into(), Value::Str(e.renderer.clone())),
                        ])
                    })
                    .collect();
                let overlays: Vec<&crate::plugin_runtime::UiOverlay> = assembly
                    .ui
                    .overlays
                    .iter()
                    .filter(|o| !paused.contains(&o.plugin_id))
                    .collect();
                let overlay_arr: Vec<Value> = overlays
                    .iter()
                    .map(|o| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(o.plugin_id.clone())),
                            ("id".into(), Value::Str(o.id.clone())),
                            ("slot".into(), Value::Str(o.slot.clone())),
                            ("title".into(), Value::Str(o.title.clone())),
                            ("content".into(), Value::Str(o.content.clone())),
                        ])
                    })
                    .collect();
                ok(
                    rid,
                    &params,
                    "ui",
                    Value::Obj(vec![
                        ("entries".into(), Value::Arr(arr)),
                        ("overlays".into(), Value::Arr(overlay_arr)),
                    ]),
                )
            }
            "core.runtime.readiness" => {
                let provided: HashSet<String> = {
                    let assembly = match self.assembly.lock() {
                        Ok(a) => a,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    assembly
                        .services
                        .list()
                        .into_iter()
                        .filter(|s| !assembly.paused_plugins.contains(&s.plugin_id))
                        .map(|s| s.name.clone())
                        .collect()
                };
                let descriptors = {
                    let reg = match self.plugins.lock() {
                        Ok(r) => r,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    reg.list_descriptors()
                        .iter()
                        .filter(|d| d.enabled)
                        .cloned()
                        .collect::<Vec<_>>()
                };
                let mut out: Vec<Value> = Vec::new();
                for d in &descriptors {
                    let mut missing: Vec<String> = Vec::new();
                    for dep in &d.manifest.depends {
                        match descriptors.iter().find(|x| x.manifest.id == dep.id) {
                            None => missing.push(format!("{}（未安装或未启用）", dep.id)),
                            Some(provider) => {
                                let all_visible = provider
                                    .manifest
                                    .provides
                                    .iter()
                                    .all(|p| provided.contains(&p.name));
                                if !all_visible {
                                    missing.push(format!("{}（提供者未就绪或已暂停）", dep.id));
                                }
                            }
                        }
                    }
                    out.push(Value::Obj(vec![
                        ("plugin_id".into(), Value::Str(d.manifest.id.clone())),
                        ("ready".into(), Value::Bool(missing.is_empty())),
                        (
                            "missing".into(),
                            Value::Arr(missing.iter().map(|m| Value::Str(m.clone())).collect()),
                        ),
                    ]));
                }
                ok_arr(rid, &params, "readiness", out)
            }
            "core.ui.themes.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let mut themes_sorted: Vec<&UiTheme> = assembly
                    .ui
                    .themes
                    .iter()
                    .filter(|t| !paused.contains(&t.plugin_id))
                    .collect();
                themes_sorted.sort_by_key(|t| (t.order, t.plugin_id.clone()));
                let arr: Vec<Value> = themes_sorted
                    .iter()
                    .map(|t| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(t.id.clone())),
                            ("plugin_id".into(), Value::Str(t.plugin_id.clone())),
                            ("name".into(), Value::Str(t.name.clone())),
                            (
                                "description".into(),
                                t.description
                                    .clone()
                                    .map(|d| Value::Str(d))
                                    .unwrap_or(Value::Null),
                            ),
                            ("layer".into(), Value::Str(t.layer.clone())),
                            ("order".into(), Value::Num(t.order.into())),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "themes", arr)
            }
            "core.ui.themes.layers.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let mut layer_set: Vec<String> = Vec::new();
                let mut seen = HashSet::new();
                for t in assembly
                    .ui
                    .themes
                    .iter()
                    .filter(|t| !paused.contains(&t.plugin_id))
                {
                    if seen.insert(&t.layer) {
                        layer_set.push(t.layer.clone());
                    }
                }
                if !layer_set.contains(&"default".to_string()) {
                    layer_set.insert(0, "default".to_string());
                }
                let layers: Vec<Value> = layer_set.iter().map(|l| Value::Str(l.clone())).collect();
                ok_arr(rid, &params, "layers", layers)
            }
            "core.ui.themes.get" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("themes.get 需 id");
                }
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                if assembly.paused_plugins.contains(&id) {
                    return err!(&format!("主题 {id} 所属插件已暂停"));
                }
                let theme = assembly.ui.themes.iter().find(|t| t.id == id);
                match theme {
                    Some(t) => {
                        let light: Value = Value::Obj(
                            t.tokens
                                .light
                                .iter()
                                .map(|(k, v)| (k.clone(), Value::Str(v.clone())))
                                .collect(),
                        );
                        let dark: Value = Value::Obj(
                            t.tokens
                                .dark
                                .iter()
                                .map(|(k, v)| (k.clone(), Value::Str(v.clone())))
                                .collect(),
                        );
                        ok(
                            rid,
                            &params,
                            "theme",
                            Value::Obj(vec![
                                ("id".into(), Value::Str(t.id.clone())),
                                ("plugin_id".into(), Value::Str(t.plugin_id.clone())),
                                ("name".into(), Value::Str(t.name.clone())),
                                (
                                    "description".into(),
                                    t.description
                                        .clone()
                                        .map(|d| Value::Str(d))
                                        .unwrap_or(Value::Null),
                                ),
                                ("layer".into(), Value::Str(t.layer.clone())),
                                ("order".into(), Value::Num(t.order.into())),
                                (
                                    "tokens".into(),
                                    Value::Obj(vec![
                                        ("light".into(), light),
                                        ("dark".into(), dark),
                                    ]),
                                ),
                                ("css".into(), Value::Str(t.css.clone())),
                            ]),
                        )
                    }
                    None => err!(&format!("未知主题 id：{id}")),
                }
            }
            "core.ui.hook.register" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                let element_type = params_field_str(params, "element_type").unwrap_or_default();
                let parent_selector =
                    params_field_str(params, "parent_selector").unwrap_or_default();
                let content = params_field_str(params, "content").unwrap_or_default();
                if plugin_id.is_empty()
                    || element_type.is_empty()
                    || parent_selector.is_empty()
                    || content.is_empty()
                {
                    return err!(
                        "core.ui.hook.register 需 plugin_id/element_type/parent_selector/content"
                    );
                }
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let token = assembly.ui.hooks.register_element(
                    &plugin_id,
                    &element_type,
                    &parent_selector,
                    &content,
                );
                ok(rid, &params, "token", Value::Str(token))
            }
            "core.ui.hook.unregister" => {
                let token = params_field_str(params, "token").unwrap_or_default();
                if token.is_empty() {
                    return err!("core.ui.hook.unregister 需 token");
                }
                let mut assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let found = assembly.ui.hooks.unregister_token(&token);
                ok(rid, &params, "found", Value::Bool(found))
            }
            "core.ui.hook.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let arr: Vec<Value> = assembly
                    .ui
                    .hooks
                    .nodes
                    .iter()
                    .filter(|n| !paused.contains(&n.plugin_id))
                    .map(|n| {
                        Value::Obj(vec![
                            ("token".into(), Value::Str(n.token.clone())),
                            ("plugin_id".into(), Value::Str(n.plugin_id.clone())),
                            ("element_type".into(), Value::Str(n.element_type.clone())),
                            (
                                "parent_selector".into(),
                                Value::Str(n.parent_selector.clone()),
                            ),
                            ("content".into(), Value::Str(n.content.clone())),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "hooks", arr)
            }
            "core.ui.overlays" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let arr: Vec<Value> = assembly
                    .ui
                    .overlays
                    .iter()
                    .filter(|o| !paused.contains(&o.plugin_id))
                    .map(|o| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(o.plugin_id.clone())),
                            ("id".into(), Value::Str(o.id.clone())),
                            ("slot".into(), Value::Str(o.slot.clone())),
                            ("title".into(), Value::Str(o.title.clone())),
                            ("content".into(), Value::Str(o.content.clone())),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "overlays", arr)
            }
            "core.ui.slots.list" => {
                use crate::plugin_runtime::KNOWN_UI_SLOTS;
                let declared: Vec<(String, Vec<String>)> = {
                    let reg = match self.plugins.lock() {
                        Ok(r) => r,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    let mut map: HashMap<String, Vec<String>> = HashMap::new();
                    for d in reg.list_descriptors() {
                        if !d.enabled {
                            continue;
                        }
                        if let Some(ui) = &d.manifest.ui {
                            for s in &ui.slots {
                                map.entry(s.clone())
                                    .or_default()
                                    .push(d.manifest.id.clone());
                            }
                        }
                    }
                    let mut list: Vec<(String, Vec<String>)> = map.into_iter().collect();
                    list.sort_by(|a, b| a.0.cmp(&b.0));
                    list
                };
                let used: Vec<String> = {
                    let assembly = match self.assembly.lock() {
                        Ok(a) => a,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    let mut set: Vec<String> = Vec::new();
                    for e in &assembly.ui.entries {
                        if !set.contains(&e.slot) {
                            set.push(e.slot.clone());
                        }
                    }
                    for o in &assembly.ui.overlays {
                        if !set.contains(&o.slot) {
                            set.push(o.slot.clone());
                        }
                    }
                    set
                };
                let mut rows: Vec<Value> = Vec::new();
                for slot in KNOWN_UI_SLOTS {
                    let users = declared
                        .iter()
                        .find(|(s, _)| s == slot)
                        .map(|(_, p)| p.clone())
                        .unwrap_or_default();
                    rows.push(Value::Obj(vec![
                        ("name".into(), Value::Str(slot.to_string())),
                        ("kind".into(), Value::Str("known".into())),
                        (
                            "plugins".into(),
                            Value::Arr(users.iter().map(|p| Value::Str(p.clone())).collect()),
                        ),
                    ]));
                }
                let known_names: Vec<&str> = KNOWN_UI_SLOTS.to_vec();
                for (slot, plugins) in &declared {
                    if known_names.contains(&slot.as_str()) {
                        continue;
                    }
                    rows.push(Value::Obj(vec![
                        ("name".into(), Value::Str(slot.clone())),
                        ("kind".into(), Value::Str("custom".into())),
                        (
                            "plugins".into(),
                            Value::Arr(plugins.iter().map(|p| Value::Str(p.clone())).collect()),
                        ),
                    ]));
                }
                let declared_names: Vec<String> = declared.iter().map(|(s, _)| s.clone()).collect();
                for slot in &used {
                    if KNOWN_UI_SLOTS.contains(&slot.as_str()) || declared_names.contains(slot) {
                        continue;
                    }
                    rows.push(Value::Obj(vec![
                        ("name".into(), Value::Str(slot.clone())),
                        ("kind".into(), Value::Str("orphan".into())),
                        ("plugins".into(), Value::Arr(vec![])),
                    ]));
                }
                ok_arr(rid, &params, "slots", rows)
            }
            "core.ui.menus.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let mut entries: Vec<&crate::plugin_runtime::UiEntry> = assembly
                    .ui
                    .entries
                    .iter()
                    .filter(|e| !paused.contains(&e.plugin_id))
                    .collect();
                entries.sort_by(|a, b| a.order.cmp(&b.order).then_with(|| a.id.cmp(&b.id)));
                let arr: Vec<Value> = entries
                    .iter()
                    .map(|e| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(e.id.clone())),
                            ("title".into(), Value::Str(e.title.clone())),
                            ("renderer".into(), Value::Str(e.renderer.clone())),
                            (
                                "icon".into(),
                                Value::Str(e.icon.clone().unwrap_or_else(|| e.kind.clone())),
                            ),
                            ("service".into(), Value::Str(e.service.clone())),
                            ("plugin_id".into(), Value::Str(e.plugin_id.clone())),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "entries", arr)
            }
            "core.content.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused = &assembly.paused_plugins;
                let arr: Vec<Value> = assembly
                    .content
                    .list()
                    .into_iter()
                    .filter(|e| !paused.contains(&e.plugin_id))
                    .map(|e| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(e.plugin_id.clone())),
                            ("id".into(), Value::Str(e.id.clone())),
                            ("anchor".into(), Value::Str(e.anchor.clone())),
                            ("order".into(), Value::Num(e.order.into())),
                            ("title".into(), Value::Str(e.title.clone())),
                            ("html".into(), Value::Str(e.html.clone())),
                        ])
                    })
                    .collect();
                let known: Vec<Value> = crate::plugin_runtime::KNOWN_CONTENT_ANCHORS
                    .iter()
                    .map(|a| Value::Str(a.to_string()))
                    .collect();
                ok(
                    rid,
                    &params,
                    "content",
                    Value::Obj(vec![
                        ("known_anchors".into(), Value::Arr(known)),
                        ("entries".into(), Value::Arr(arr)),
                    ]),
                )
            }
            "core.plugin.rpc" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                let method = params_field_str(params, "method").unwrap_or_default();
                if plugin_id.is_empty() || method.is_empty() {
                    return err!("core.plugin.rpc 需 plugin_id 和 method");
                }
                let params_obj_native = params.get("params").cloned().unwrap_or(Value::Null);
                if let Some(native_result) =
                    self.try_native_chat(rid, params, &plugin_id, &method, &params_obj_native)
                {
                    if let Ok(lm) = self.log_mgr.lock() {
                        let _ = lm.record(
                            "probe",
                            "INFO",
                            &format!("#host.rpc.native plugin={} method={}", plugin_id, method),
                        );
                    }
                    return native_result;
                }
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                if assembly.sidecars.has(&plugin_id) {
                    drop(assembly);
                    let req_id = self.next_req;
                    self.next_req += 1;
                    let params_obj = params.get("params").cloned().unwrap_or(Value::Null);
                    let request = Value::Obj(vec![
                        ("jsonrpc".into(), Value::Str("2.0".into())),
                        ("method".into(), Value::Str(method.clone())),
                        ("params".into(), params_obj),
                        ("id".into(), Value::Num(req_id as f64)),
                    ]);
                    let request_json = to_string(&request);
                    match self.rpc_to_sidecar(&plugin_id, &request_json) {
                        Ok(response) => match parse(&response) {
                            Ok(v) => ok(rid, &params, "response", v),
                            Err(_) => ok(rid, &params, "response", Value::Str(response)),
                        },
                        Err(e) => err!(&format!("RPC 失败: {}", e)),
                    }
                } else {
                    drop(assembly);
                    let relay_param = params
                        .get("relay")
                        .and_then(|v| v.as_bool())
                        .unwrap_or(false);
                    if relay_param {
                        match self.whitelist_run(&plugin_id, &method, params) {
                            Ok(result) => ok(rid, &params, "response", result),
                            Err(e) => err!(&format!("宿主代理失败: {}", e)),
                        }
                    } else {
                        let descriptors = match self.plugins.lock() {
                            Ok(p) => p.list_descriptors(),
                            Err(_) => return err!("插件管理器锁定失败"),
                        };
                        let found = descriptors.iter().find(|d| d.manifest.id == plugin_id);
                        match found {
                            Some(d) => {
                                let kind_str = match d.manifest.kind {
                                    crate::plugin_runtime::PluginKind::Rust => "rust",
                                    crate::plugin_runtime::PluginKind::Python => "python",
                                    crate::plugin_runtime::PluginKind::Js => "js",
                                    crate::plugin_runtime::PluginKind::Wasm => "wasm",
                                    crate::plugin_runtime::PluginKind::Resource => "resource",
                                    crate::plugin_runtime::PluginKind::Lua => "lua",
                                };
                                ok(
                                    rid,
                                    &params,
                                    "info",
                                    Value::Obj(vec![
                                        ("plugin_id".into(), Value::Str(plugin_id.clone())),
                                        ("kind".into(), Value::Str(kind_str.to_string())),
                                        ("name".into(), Value::Str(d.manifest.name.clone())),
                                        ("version".into(), Value::Str(d.manifest.version.clone())),
                                        ("has_sidecar".into(), Value::Bool(false)),
                                        ("rpc_available".into(), Value::Bool(true)),
                                        ("relay".into(), Value::Bool(true)),
                                        (
                                            "note".into(),
                                            Value::Str(format!(
                                                "插件 {} 是 {} 类型，通过 relay 代理调用宿主能力",
                                                plugin_id, kind_str
                                            )),
                                        ),
                                    ]),
                                )
                            }
                            None => ok(
                                rid,
                                &params,
                                "info",
                                Value::Obj(vec![
                                    ("plugin_id".into(), Value::Str(plugin_id.clone())),
                                    ("kind".into(), Value::Str("host".to_string())),
                                    ("name".into(), Value::Str("host".to_string())),
                                    ("version".into(), Value::Str("0.0.0".to_string())),
                                    ("has_sidecar".into(), Value::Bool(false)),
                                    ("rpc_available".into(), Value::Bool(true)),
                                    ("relay".into(), Value::Bool(true)),
                                    (
                                        "note".into(),
                                        Value::Str(
                                            "宿主代理目标，通过 relay 调用宿主白名单方法"
                                                .to_string(),
                                        ),
                                    ),
                                ]),
                            ),
                        }
                    }
                }
            }
            "core.ui.renderer.invoke" => {
                let entry_id = params_field_str(params, "entry_id").unwrap_or_default();
                if entry_id.is_empty() {
                    return err!("core.ui.renderer.invoke 需 entry_id");
                }
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let entry = assembly.ui.entries.iter().find(|e| e.id == entry_id);
                match entry {
                    Some(e) => {
                        let source = e
                            .source_file
                            .as_ref()
                            .map(|rel| {
                                let path = e.plugin_dir.join(rel);
                                std::fs::read_to_string(&path).ok()
                            })
                            .flatten();
                        ok(
                            rid,
                            &params,
                            "renderer",
                            Value::Obj(vec![
                                ("id".into(), Value::Str(e.id.clone())),
                                ("slot".into(), Value::Str(e.slot.clone())),
                                ("order".into(), Value::Num(e.order as f64)),
                                ("kind".into(), Value::Str(e.kind.clone())),
                                ("title".into(), Value::Str(e.title.clone())),
                                ("service".into(), Value::Str(e.service.clone())),
                                ("method".into(), Value::Str(e.method.clone())),
                                ("renderer".into(), Value::Str(e.renderer.clone())),
                                (
                                    "source".into(),
                                    match source {
                                        Some(s) => Value::Str(s),
                                        None => Value::Null,
                                    },
                                ),
                            ]),
                        )
                    }
                    None => err!(&format!("renderer entry '{}' 不存在", entry_id)),
                }
            }
            "core.plugin.test" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                if plugin_id.is_empty() {
                    return err!("core.plugin.test 需 plugin_id");
                }
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let has_sidecar = assembly.sidecars.has(&plugin_id);
                let test_methods = vec![
                    ("test.file.access", "测试文件访问"),
                    ("test.file.modify", "测试文件写入"),
                    ("test.command.exec", "测试命令执行"),
                    ("test.image.render", "测试图片渲染"),
                    ("test.hot.reload", "测试热重载"),
                    ("test.stress", "测试压力"),
                    ("test.extension", "测试扩展"),
                ];
                let results: Vec<Value> = test_methods
                    .iter()
                    .map(|(method, desc)| {
                        let available = has_sidecar;
                        Value::Obj(vec![
                            ("method".into(), Value::Str(method.to_string())),
                            ("description".into(), Value::Str(desc.to_string())),
                            ("plugin_id".into(), Value::Str(plugin_id.clone())),
                            ("available".into(), Value::Bool(available)),
                            (
                                "status".into(),
                                Value::Str(
                                    if available { "ready" } else { "no_sidecar" }.to_string(),
                                ),
                            ),
                        ])
                    })
                    .collect();
                let summary = Value::Obj(vec![
                    ("plugin_id".into(), Value::Str(plugin_id.clone())),
                    ("has_sidecar".into(), Value::Bool(has_sidecar)),
                    ("ready".into(), Value::Bool(has_sidecar)),
                ]);
                ok(
                    rid,
                    &params,
                    "test",
                    Value::Obj(vec![
                        ("summary".into(), summary),
                        ("methods".into(), Value::Arr(results)),
                    ]),
                )
            }
            "core.config.get" => {
                let config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                ok(rid, &params, "config", config.get())
            }
            "core.config.set" => {
                let updates = params.clone();
                let mut config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.set(&updates) {
                    Ok(_) => ok(rid, &params, "saved", "ok"),
                    Err(e) => error_obj(rid, "config_set", &e),
                }
            }
            "core.config.reset" => {
                let mut config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.reset() {
                    Ok(_) => ok(rid, &params, "reset", true),
                    Err(e) => error_obj(rid, "config_reset", &e),
                }
            }
            "core.theme.colors.get" => {
                let config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let colors = config
                    .get()
                    .get("themeColors")
                    .cloned()
                    .unwrap_or(Value::Null);
                ok(rid, &params, "colors", colors)
            }
            "core.theme.colors.set" => {
                let light = params.get("light").cloned().unwrap_or(Value::Null);
                let dark = params.get("dark").cloned().unwrap_or(Value::Null);
                let mut config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let new_colors = Value::Obj(vec![("light".into(), light), ("dark".into(), dark)]);
                match config.set(&Value::Obj(vec![("themeColors".into(), new_colors)])) {
                    Ok(_) => ok(rid, &params, "saved", "ok"),
                    Err(e) => error_obj(rid, "theme_colors_set", &e),
                }
            }
            "core.config.ns.list" => {
                let config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let arr: Vec<Value> = config
                    .all_ns()
                    .iter()
                    .map(|(plugin_id, v)| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(plugin_id.clone())),
                            ("config".into(), v.clone()),
                        ])
                    })
                    .collect();
                ok_arr(rid, &params, "namespaces", arr)
            }
            "core.config.ns.get" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                if plugin_id.is_empty() {
                    return err!("core.config.ns.get 需 plugin_id");
                }
                let config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                ok(
                    rid,
                    &params,
                    "namespace",
                    Value::Obj(vec![
                        ("plugin_id".into(), Value::Str(plugin_id.clone())),
                        ("config".into(), config.get_ns(&plugin_id)),
                    ]),
                )
            }
            "core.config.ns.set" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                if plugin_id.is_empty() {
                    return err!("core.config.ns.set 需 plugin_id");
                }
                let updates = params.clone();
                let updates = match &updates {
                    Value::Obj(fields) => Value::Obj(
                        fields
                            .iter()
                            .filter(|(k, _)| *k != "plugin_id")
                            .map(|(k, v)| (k.clone(), v.clone()))
                            .collect(),
                    ),
                    other => other.clone(),
                };
                let mut config = match self.config.lock() {
                    Ok(c) => c,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.set_ns(&plugin_id, &updates) {
                    Ok(_) => ok(rid, &params, "saved", true),
                    Err(e) => error_obj(rid, "config_ns_set", &e),
                }
            }
            "core.log.list" => {
                let limit = params_field_u64(params, "limit").unwrap_or(100) as usize;
                let offset = params_field_u64(params, "offset").unwrap_or(0) as usize;
                let level = params_field_str(params, "level");
                let source = params_field_str(params, "source");
                let log_mgr = match self.log_mgr.lock() {
                    Ok(l) => l,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                let entries = log_mgr.list(limit, offset, level.as_deref(), source.as_deref());
                ok_arr(rid, &params, "entries", entries)
            }
            "core.log.export" => {
                let limit = params_field_u64(params, "limit").unwrap_or(1000) as usize;
                let log_mgr = match self.log_mgr.lock() {
                    Ok(l) => l,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                match log_mgr.export(limit) {
                    Ok(content) => ok(rid, &params, "content", content),
                    Err(e) => error_obj(rid, "log_export", &e),
                }
            }
            "core.log.clear" => {
                let log_mgr = match self.log_mgr.lock() {
                    Ok(l) => l,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                match log_mgr.clear() {
                    Ok(_) => ok(rid, &params, "cleared", true),
                    Err(e) => error_obj(rid, "log_clear", &e),
                }
            }
            "core.event.dispatch" => {
                let topic = params_field_str(params, "topic").unwrap_or_default();
                let payload = params.get("payload").cloned().unwrap_or(Value::Null);
                if topic.is_empty() {
                    return err!("core.event.dispatch 需 topic 字段");
                }
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let results = assembly.events.dispatch(
                    &topic,
                    &payload,
                    &assembly.sidecars,
                    &assembly.paused_plugins,
                );
                drop(assembly);
                ok(rid, &params, "dispatched", Value::Arr(results))
            }
            "core.plugin.service.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let services: Vec<Value> = assembly
                    .services
                    .list_all()
                    .iter()
                    .map(|s| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(s.plugin_id.clone())),
                            ("name".into(), Value::Str(s.name.clone())),
                            ("version".into(), Value::Str(s.version.clone())),
                            ("enabled".into(), Value::Bool(s.enabled)),
                        ])
                    })
                    .collect();
                drop(assembly);
                ok(rid, &params, "services", Value::Arr(services))
            }
            "core.plugin.service.resolve" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                if name.is_empty() {
                    return err!("core.plugin.service.resolve 需 name 字段");
                }
                let found = {
                    let assembly = match self.assembly.lock() {
                        Ok(a) => a,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    assembly.services.resolve(&name).cloned()
                };
                match found {
                    Some(s) => {
                        let paused = {
                            let assembly = match self.assembly.lock() {
                                Ok(a) => a,
                                Err(_) => return err!("装配引擎锁定失败"),
                            };
                            assembly.is_paused(&s.plugin_id)
                        };
                        if paused {
                            return err!(&format!("服务 {} 的提供者 {} 已暂停", name, s.plugin_id));
                        }
                        ok(
                            rid,
                            &params,
                            "service",
                            Value::Obj(vec![
                                ("plugin_id".into(), Value::Str(s.plugin_id.clone())),
                                ("name".into(), Value::Str(s.name.clone())),
                                ("version".into(), Value::Str(s.version.clone())),
                                ("enabled".into(), Value::Bool(s.enabled)),
                            ]),
                        )
                    }
                    None => err!(&format!("服务 {} 未找到", name)),
                }
            }
            "app_exit" => ok(rid, &params, "exit", true),
            "core.host.filesystem.read_text" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "read_text", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.read_bytes" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "read_bytes", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.write_text" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "write_text", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.write_bytes" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "write_bytes", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.delete" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "delete", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.list" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "list", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.metadata" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "metadata", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.compress" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "compress", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decompress" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decompress", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.compress_tar_gz" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "compress_tar_gz", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decompress_tar_gz" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decompress_tar_gz", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.encrypt" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "encrypt", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decrypt" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decrypt", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.shell.run" => {
                let sandbox = match self.shell_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("终端沙箱锁定失败"),
                };
                match shell_invoke(&sandbox, "run", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.screen.capture" => {
                let sandbox = match self.screen_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("屏幕沙箱锁定失败"),
                };
                match screen_invoke(&sandbox, "capture", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.screen.info" => {
                let sandbox = match self.screen_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("屏幕沙箱锁定失败"),
                };
                match screen_invoke(&sandbox, "info", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.device.list_audio_inputs" => {
                let sandbox = match self.device_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("设备沙箱锁定失败"),
                };
                match device_invoke(&sandbox, "list_audio_inputs", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.device.list_cameras" => {
                let sandbox = match self.device_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("设备沙箱锁定失败"),
                };
                match device_invoke(&sandbox, "list_cameras", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.hardware.summary" => {
                let sandbox = match self.hardware_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("硬件沙箱锁定失败"),
                };
                match hardware_invoke(&sandbox, "summary", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.list" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "list", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.get" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "get", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.control" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "control", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.control_batch" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "control_batch", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.tools.list" => {
                let mut sandbox = match self.tools_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("工具沙箱锁定失败"),
                };
                match tools_invoke(&mut *sandbox, "list", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            "core.tools.invoke" => {
                let mut sandbox = match self.tools_sandbox.lock() {
                    Ok(s) => s,
                    Err(_) => return err!("工具沙箱锁定失败"),
                };
                match tools_invoke(&mut *sandbox, "invoke", params) {
                    Ok(v) => v,
                    Err(e) => err!(&e),
                }
            }
            _ => {
                if let Ok(lm) = self.log_mgr.lock() {
                    lm.append("WARN", "rpc", &format!("unknown method: {}", method));
                }
                err!("未知方法：{method}")
            }
        }
    }
}

fn params_field_str(p: &Value, key: &str) -> Option<String> {
    p.get(key).and_then(|v| v.as_str().map(|s| s.to_string()))
}

fn params_field_u64(p: &Value, key: &str) -> Option<u64> {
    p.get(key).and_then(|v| v.as_u64())
}

fn params_field_vec_str(p: &Value, key: &str) -> Vec<String> {
    match p.get(key) {
        Some(Value::Arr(items)) => items
            .iter()
            .filter_map(|i| i.as_str().map(|s| s.to_string()))
            .collect(),
        _ => vec![],
    }
}

fn params_field_i64(p: &Value, key: &str) -> Option<i64> {
    p.get(key).and_then(|v| match v {
        Value::Num(n) if n.fract() == 0.0 => Some(*n as i64),
        _ => None,
    })
}

fn params_tags(p: &Value) -> Vec<String> {
    match p.get("tags") {
        Some(Value::Arr(items)) => items
            .iter()
            .filter_map(|i| i.as_str().map(|s| s.to_string()))
            .collect(),
        _ => vec![],
    }
}

fn prompt_kind_str(k: &crate::plugin_runtime::PromptKind) -> &'static str {
    use crate::plugin_runtime::PromptKind;
    match k {
        PromptKind::System => "system",
        PromptKind::Role => "role",
        PromptKind::UserTemplate => "user_template",
    }
}

fn prompt_entry_to_value(p: &crate::plugin_runtime::PromptEntry) -> Value {
    Value::Obj(vec![
        ("plugin_id".into(), Value::Str(p.plugin_id.clone())),
        ("id".into(), Value::Str(p.id.clone())),
        ("name".into(), Value::Str(p.name.clone())),
        (
            "kind".into(),
            Value::Str(prompt_kind_str(&p.kind).to_string()),
        ),
        ("content".into(), Value::Str(p.content.clone())),
        (
            "tags".into(),
            Value::Arr(p.tags.iter().map(|t| Value::Str(t.clone())).collect()),
        ),
        ("enabled".into(), Value::Bool(p.enabled)),
        ("readonly".into(), Value::Bool(p.readonly)),
        ("created_at".into(), Value::Num(p.created_at as f64)),
    ])
}

fn prompt_backup_to_value(b: &crate::plugin_runtime::PromptBackup) -> Value {
    Value::Obj(vec![
        ("backup_id".into(), Value::Num(b.backup_id as f64)),
        ("entry".into(), prompt_entry_to_value(&b.entry)),
        ("created_at".into(), Value::Num(b.created_at as f64)),
    ])
}

fn snapshot_to_value(s: &Snapshot) -> Value {
    Value::Obj(vec![
        ("snapshot_id".into(), Value::Num(s.snapshot_id as f64)),
        ("name".into(), Value::Str(s.name.clone())),
        ("kind".into(), Value::Str(s.kind.clone())),
        ("content".into(), Value::Str(s.content.clone())),
        (
            "tags".into(),
            Value::Arr(s.tags.iter().map(|t| Value::Str(t.clone())).collect()),
        ),
        ("enabled".into(), Value::Bool(s.enabled)),
        ("readonly".into(), Value::Bool(s.readonly)),
        ("created_at".into(), Value::Num(s.created_at as f64)),
    ])
}

fn ok<V: Into<Value>>(rid: Option<u64>, _params: &Value, k: &str, v: V) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("response".into())),
        (
            "request_id".into(),
            rid.map(|x| Value::Num(x as f64)).unwrap_or(Value::Null),
        ),
        ("status".into(), Value::Str("ok".into())),
        (k.into(), v.into()),
    ])
}

fn ok_arr(rid: Option<u64>, _params: &Value, k: &str, arr: Vec<Value>) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("response".into())),
        (
            "request_id".into(),
            rid.map(|x| Value::Num(x as f64)).unwrap_or(Value::Null),
        ),
        ("status".into(), Value::Str("ok".into())),
        (k.into(), Value::Arr(arr)),
    ])
}

fn error_obj(rid: Option<u64>, code: &str, msg: &str) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("error".into())),
        (
            "request_id".into(),
            rid.map(|x| Value::Num(x as f64)).unwrap_or(Value::Null),
        ),
        ("code".into(), Value::Str(code.to_string())),
        ("message".into(), Value::Str(msg.to_string())),
    ])
}

pub fn err_line(msg: &str) -> String {
    to_string(&error_obj(None, "stdio-error", msg))
}

impl Session {
    #[allow(dead_code)]
    fn collect_topic_memory(&mut self, topic: &str, payload: &Value) -> Vec<Value> {
        let subs = {
            let a = match self.assembly.lock() {
                Ok(a) => a,
                Err(_) => return vec![],
            };
            a.events
                .match_topic(topic)
                .into_iter()
                .map(|sub| (sub.plugin_id.clone(), sub.method.clone()))
                .collect::<Vec<_>>()
        };
        if subs.is_empty() {
            return vec![];
        }
        for (sub_id, _) in &subs {
            if let Ok(a) = self.assembly.lock() {
                if a.sidecars.channels.contains_key(sub_id) {
                    let ready = a.sidecars.wait_ready(sub_id, 5000);
                    if !ready {
                        if let Ok(lm) = self.log_mgr.lock() {
                            let _ = lm.record(
                                "chat",
                                "WARN",
                                &format!("collect 等待 sidecar {sub_id} 就绪超时，本轮跳过"),
                            );
                        }
                    }
                }
            }
        }
        let soft_deadline = std::time::Instant::now() + std::time::Duration::from_secs(1);
        let mut out: Vec<Value> = vec![];
        for (sub_id, method) in subs {
            let paused = {
                let a = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => continue,
                };
                a.is_paused(&sub_id)
            };
            if paused {
                continue;
            }
            let req_id = self.next_req;
            self.next_req += 1;
            let req = Value::Obj(vec![
                ("jsonrpc".into(), Value::Str("2.0".into())),
                ("method".into(), Value::Str(method.clone())),
                ("params".into(), payload.clone()),
                ("id".into(), Value::Num(req_id as f64)),
            ]);
            let req_json = to_string(&req);
            let (tx, _receiver, pending_id, last_response) = {
                let a = match self.assembly.lock() {
                    Ok(a) => a,
                    Err(_) => continue,
                };
                let ch = match a.sidecars.channels.get(&sub_id) {
                    Some(c) => c,
                    None => continue,
                };
                let tx = match ch.stdin_tx.clone() {
                    Some(t) => t,
                    None => continue,
                };
                (
                    tx,
                    ch.receiver.clone(),
                    ch.pending_id.clone(),
                    ch.last_response.clone(),
                )
            };
            {
                let mut p = match pending_id.lock() {
                    Ok(p) => p,
                    Err(_) => continue,
                };
                *p = Some(req_id);
            }
            if tx.send(req_json).is_err() {
                continue;
            }
            let mut found = false;
            for _ in 0..20 {
                if std::time::Instant::now() > soft_deadline {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
                if let Ok(lr) = last_response.lock() {
                    if let Some(ref resp) = *lr {
                        if let Ok(v) = parse(resp) {
                            if v.get("id").and_then(|x| x.as_u64()) == Some(req_id) {
                                if let Some(result) = v.get("result") {
                                    out.push(result.clone());
                                    found = true;
                                }
                                break;
                            }
                        }
                    }
                }
            }
            if !found {
                if let Ok(lm) = self.log_mgr.lock() {
                    let _ = lm.record(
                        "chat",
                        "WARN",
                        &format!("timeout sub={sub_id} topic={topic}"),
                    );
                }
            }
        }
        out
    }
    fn assemble_system_prompt(&mut self, _query: &str) -> String {
        let mut parts: Vec<String> = vec![];
        let role = {
            let cfg = match self.config.lock() {
                Ok(c) => c,
                Err(_) => return String::new(),
            };
            cfg.get()
                .get("role")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string()
        };
        if !role.is_empty() {
            parts.push(format!("你是以下角色：\n{role}"));
        }
        let extra = {
            let cfg = match self.config.lock() {
                Ok(c) => c,
                Err(_) => return parts.join("\n\n"),
            };
            cfg.get()
                .get("system_prompt")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string()
        };
        if !extra.is_empty() {
            parts.push(extra);
        }
        if let Ok(assembly) = self.assembly.lock() {
            let paused = &assembly.paused_plugins;
            for p in assembly.prompts.list() {
                if paused.contains(&p.plugin_id) {
                    continue;
                }
                if p.content.trim().is_empty() {
                    continue;
                }
                let sec = match p.kind {
                    crate::plugin_runtime::PromptKind::System => {
                        if p.plugin_id == crate::plugin_runtime::HOST_BUILTIN_NS {
                            format!("【系统提示词·宿主】\n{}", p.content)
                        } else if p.readonly {
                            format!("【系统提示词·插件 {}】\n{}", p.plugin_id, p.content)
                        } else {
                            format!("【用户系统提示词】\n{}", p.content)
                        }
                    }
                    crate::plugin_runtime::PromptKind::Role => {
                        format!("【角色提示词】\n{}", p.content)
                    }
                    crate::plugin_runtime::PromptKind::UserTemplate => {
                        format!("【用户提示词模板】\n{}", p.content)
                    }
                };
                parts.push(sec);
            }
        }
        parts.join("\n\n")
    }
    fn try_native_chat(
        &mut self,
        rid: Option<u64>,
        params_full: &Value,
        plugin_id: &str,
        method: &str,
        params_obj: &Value,
    ) -> Option<Value> {
        if plugin_id != "ai-chat" && plugin_id != "api-config" {
            return None;
        }
        if plugin_id == "ai-chat" && method == "chat.send" {
            let messages = params_obj.get("messages").cloned().unwrap_or(Value::Null);
            let cid = params_obj
                .get("conversation_id")
                .and_then(|v| v.as_str())
                .unwrap_or("default")
                .to_string();
            let text = params_obj
                .get("text")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            let recall_query = if !text.is_empty() {
                text.clone()
            } else {
                messages
                    .as_arr_ref()
                    .and_then(|items| {
                        items
                            .iter()
                            .rev()
                            .find(|m| m.get("role").and_then(|v| v.as_str()) == Some("user"))
                    })
                    .and_then(|m| {
                        m.get("content")
                            .and_then(|v| v.as_str())
                            .map(|s| s.to_string())
                    })
                    .unwrap_or_default()
            };
            let sp = self.assemble_system_prompt(&recall_query);
            let parse_rules = {
                let a = self.assembly.lock().unwrap_or_else(|p| p.into_inner());
                let paused = &a.paused_plugins;
                let mut arr: Vec<Value> = Vec::new();
                for e in a.parsers.list() {
                    if paused.contains(&e.plugin_id) {
                        continue;
                    }
                    if e.kind.is_empty() {
                        continue;
                    }
                    arr.push(Value::Obj(vec![
                        ("kind".into(), Value::Str(e.kind.clone())),
                        ("open".into(), Value::Str(e.open.clone())),
                        ("close".into(), Value::Str(e.close.clone())),
                        ("field".into(), Value::Str(e.field.clone())),
                        ("pattern".into(), Value::Str(e.pattern.clone())),
                        (
                            "strip_prefixes".into(),
                            Value::Arr(
                                e.strip_prefixes
                                    .iter()
                                    .map(|s| Value::Str(s.clone()))
                                    .collect(),
                            ),
                        ),
                        ("replacement".into(), Value::Str(e.replacement.clone())),
                    ]));
                }
                Value::Arr(arr)
            };
            let p = Value::Obj(vec![
                ("messages".into(), messages),
                ("conversation_id".into(), Value::Str(cid)),
                ("text".into(), Value::Str(text)),
                ("system_prompt".into(), Value::Str(sp)),
                ("parse_rules".into(), parse_rules),
            ]);
            match self.chat.send(&p) {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.result" {
            let r = match self.chat.result_get(params_obj) {
                Ok(v) => v,
                Err(e) => return Some(error_obj(rid, "chat-native-error", e.as_str())),
            };
            if let Some(bc) = r.get("broadcast") {
                if !matches!(bc, Value::Null) {
                    if let Ok(a) = self.assembly.lock() {
                        let paused = a.paused_plugins.clone();
                        let delivered =
                            a.events
                                .dispatch("chat.responded", bc, &a.sidecars, &paused);
                        if let Ok(lm) = self.log_mgr.lock() {
                            let _ = lm.record(
                                "chat",
                                "INFO",
                                &format!(
                                    "chat.responded dispatched {} subscriber(s)",
                                    delivered.len()
                                ),
                            );
                        }
                    }
                }
            }
            Some(ok(rid, params_full, "response", r))
        } else if plugin_id == "ai-chat" && method == "chat.history" {
            match self.chat.history(params_obj) {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.conversation_list" {
            match self.chat.conversation_list() {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.conversation_delete" {
            match self.chat.conversation_delete(params_obj) {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.config.get" {
            Some(ok(rid, params_full, "response", self.chat.config_get()))
        } else if plugin_id == "ai-chat" && method == "chat.config.set" {
            match self.chat.config_set(params_obj) {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "api-config" && method == "config.get" {
            Some(ok(rid, params_full, "response", self.chat.config_get()))
        } else if plugin_id == "api-config" && method == "config.set" {
            match self.chat.config_set(params_obj) {
                Ok(v) => Some(ok(rid, params_full, "response", v)),
                Err(e) => Some(error_obj(rid, "chat-native-error", e.as_str())),
            }
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(tmp: &str) -> Session {
        Session::new(tmp)
    }

    #[test]
    fn legal_json_roundtrip_ping() {
        let mut s = session("");
        let msg = s.handle_line(r#"{"request_id":7,"method":"ping"}"#);
        let out = s.dispatch(&msg);
        assert_eq!(out.len(), 1);
        let v: Value = parse(&out[0].line).unwrap();
        assert_eq!(v.get("status").unwrap().as_str(), Some("ok"));
        assert_eq!(v.get("request_id").unwrap().as_u64(), Some(7));
    }

    #[test]
    fn fold_or_missing_handled_no_panic() {
        let mut s = session("");
        let out = s.dispatch(&s.handle_line(r#"{"request_id":1}"#));
        assert_eq!(out[0].line.contains("\"error\""), true);
        let msg = s.handle_line(r#"{"method":"register"}"#);
        let out2 = s.dispatch(&msg);
        assert_eq!(out2[0].line.contains("\"error\""), true);
    }

    #[test]
    fn host_cmd_whitelist_drains_and_replies() {
        let tmp = format!("host_cmd_{}", std::process::id());
        let mut s = session(&tmp);
        s.config
            .lock()
            .unwrap()
            .set_ns("plug-a", &parse(r#"{"appName":"YoruPrism"}"#).unwrap())
            .unwrap();

        let (_tx, rx): (
            std::sync::mpsc::Sender<String>,
            std::sync::mpsc::Receiver<String>,
        ) = std::sync::mpsc::channel();
        let (stdin_tx, stdin_rx): (
            std::sync::mpsc::Sender<String>,
            std::sync::mpsc::Receiver<String>,
        ) = std::sync::mpsc::channel();
        let host_q: Arc<std::sync::Mutex<std::collections::VecDeque<String>>> =
            Arc::new(std::sync::Mutex::new(std::collections::VecDeque::new()));
        {
            let mut q = host_q.lock().unwrap();
            q.push_back(r#"{"host":true,"id":5,"method":"ping","params":{}}"#.into());
            q.push_back(
                r#"{"host":true,"id":6,"method":"core.config.get","params":{"key":"appName"}}"#
                    .into(),
            );
            q.push_back(r#"{"host":true,"id":7,"method":"nope.x","params":{}}"#.into());
        }
        let ch = crate::plugin_runtime::SidecarChannel {
            stdin_tx: Some(stdin_tx),
            receiver: Arc::new(std::sync::Mutex::new(rx)),
            host_cmds: host_q,
            pending_id: Arc::new(std::sync::Mutex::new(None)),
            last_response: Arc::new(std::sync::Mutex::new(None)),
            exit_code: Arc::new(std::sync::Mutex::new(None)),
            ready: Arc::new(std::sync::Mutex::new(true)),
            consecutive_timeouts: Arc::new(std::sync::Mutex::new(0)),
        };
        s.assembly
            .lock()
            .unwrap()
            .sidecars
            .channels
            .insert("plug-a".into(), ch);

        s.drain_host_cmds();

        let r1 = stdin_rx.try_recv().expect("响应1");
        assert!(r1.contains("\"pong\":true"), "ping 响应: {r1}");
        let r2 = stdin_rx.try_recv().expect("响应2");
        assert!(r2.contains("\"appName\""), "config.get 响应含值: {r2}");
        assert!(r2.contains("YoruPrism"), "config.get 值: {r2}");
        let r3 = stdin_rx.try_recv().expect("响应3");
        assert!(r3.contains("\"error\""), "未知宿主命令回 error: {r3}");
        assert!(stdin_rx.try_recv().is_err(), "不应有多余响应");

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn unknown_fields_ignored() {
        let mut s = session("");
        let out = s.dispatch(
            &s.handle_line(r#"{"request_id":9,"method":"ping","extra":{"a":1},"also":"x"}"#),
        );
        let v: Value = parse(&out[0].line).unwrap();
        assert_eq!(
            v.get("status").unwrap().as_str(),
            Some("ok"),
            "未知字段忽略，请求照常处理"
        );
    }

    #[test]
    fn unknown_method_does_not_hang() {
        let mut s = session("");
        let out = s.dispatch(&s.handle_line(r#"{"request_id":2,"method":"no_such"}"#));
        assert_eq!(out.len(), 1);
        assert!(out[0].line.contains("\"error\""));
        let out2 = s.dispatch(&s.handle_line(r#"{"request_id":3,"method":"ping"}"#));
        assert!(out2[0].line.contains("\"ok\""));
    }

    #[test]
    fn bad_line_does_not_kill_session() {
        let mut s = session("");
        let out = s.dispatch(&s.handle_line("{ not json"));
        assert!(out[0].line.contains("\"error\""));
        let out2 = s.dispatch(&s.handle_line(r#"{"request_id":5,"method":"ping"}"#));
        assert!(out2[0].line.contains("\"ok\""));
    }

    #[test]
    fn blank_line_ignored() {
        let mut s = session("");
        assert_eq!(s.dispatch(&s.handle_line("   \n")).len(), 0);
    }

    #[test]
    fn not_object_rejected() {
        let mut s = session("");
        let out = s.dispatch(&s.handle_line("[1,2,3]"));
        assert!(out[0].line.contains("not-object"));
    }

    #[test]
    fn activate_deactivate_dispose_counts() {
        let mut s = session("");
        let a = s.dispatch(&s.handle_line(r#"{"method":"activate"}"#));
        assert!(a[0].line.contains("\"active\":1"));
        let p = s.dispatch(&s.handle_line(r#"{"method":"pause"}"#));
        assert!(p[0].line.contains("\"active\":1"));
        let r = s.dispatch(&s.handle_line(r#"{"method":"resume"}"#));
        assert!(r[0].line.contains("\"active\":1"));
        let d = s.dispatch(&s.handle_line(r#"{"method":"deactivate","params":{"n":1}}"#));
        assert!(d[0].line.contains("\"active\":0"));
        let dispose = s.dispatch(&s.handle_line(r#"{"method":"dispose"}"#));
        assert!(dispose[0].line.contains("\"active\":0"));
    }

    #[test]
    fn activation_id_unique_via_initialize_active() {
        let mut s = session("");
        let a = s.dispatch(&s.handle_line(r#"{"method":"activate"}"#));
        let b = s.dispatch(&s.handle_line(r#"{"method":"activate"}"#));
        assert!(a[0].line.contains("\"active\":1"));
        assert!(
            b[0].line.contains("\"active\":2"),
            "每次 activate 计数递增（宿主分配唯一）"
        );
    }

    #[test]
    fn sidecar_spawn_terminate() {
        let mut s = session("");
        let sp =
            s.dispatch(&s.handle_line(r#"{"method":"spawn_sidecar","params":{"name":"ocr"}}"#));
        let v: Value = parse(&sp[0].line).unwrap();
        let id = v.get("sidecar_id").unwrap().as_u64().unwrap();
        assert!(id >= 1);
        let list = s.dispatch(&s.handle_line(r#"{"method":"list_sidecars"}"#));
        assert!(list[0].line.contains(&format!("\"id\":{id}")));
        let term = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"terminate_sidecar","params":{{"sidecar_id":{id}}}}}"#
        )));
        assert!(term[0].line.contains("\"ok\""));
        let list2 = s.dispatch(&s.handle_line(r#"{"method":"list_sidecars"}"#));
        assert!(
            list2[0].line.contains("\"running\":false"),
            "终止后回收句柄标记"
        );
    }

    #[test]
    fn snapshot_save_get_restore_delete() {
        let dir = std::env::temp_dir()
            .join("yoruprism_session_snap")
            .to_string_lossy()
            .into_owned();
        let _ = std::fs::create_dir_all(&dir);
        let mut s = session(&dir);
        let sv = s.dispatch(&s.handle_line(r#"{"method":"snapshot_save","params":{"name":"n1","kind":"note","content":"hello","tags":["a","b"]}}"#));
        let v: Value = parse(&sv[0].line).unwrap();
        let id = v.get("snapshot_id").unwrap().as_u64().unwrap();
        assert!(id >= 1);
        // snapshot_get by id。
        let g = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"snapshot_get","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(g[0].line.contains("\"hello\""));
        // restore by id。
        let r = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"restore","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(r[0].line.contains("\"hello\""));
        // delete。
        let dl = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"snapshot_delete","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(dl[0].line.contains("\"deleted\":true"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn restore_by_id_not_latest() {
        let dir = std::env::temp_dir()
            .join("yoruprism_session_restore")
            .to_string_lossy()
            .into_owned();
        let _ = std::fs::create_dir_all(&dir);
        let mut s = session(&dir);
        let o = s
            .dispatch(&s.handle_line(r#"{"method":"snapshot_save","params":{"content":"first"}}"#));
        let fid = parse(&o[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        let t = s.dispatch(
            &s.handle_line(r#"{"method":"snapshot_save","params":{"content":"second"}}"#),
        );
        let sid = parse(&t[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        assert!(sid > fid, "多次覆盖生成多个可区分快照");
        let r = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"restore","params":{{"snapshot_id":{fid}}}}}"#
        )));
        assert!(
            r[0].line.contains("\"first\""),
            "按 snapshot_id 恢复，而非 latest"
        );
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn reset_rebuilds_runtime_keeps_store() {
        let dir = std::env::temp_dir()
            .join("yoruprism_session_reset")
            .to_string_lossy()
            .into_owned();
        let _ = std::fs::create_dir_all(&dir);
        let mut s = session(&dir);
        s.dispatch(&s.handle_line(r#"{"method":"activate"}"#));
        s.dispatch(&s.handle_line(&format!(r#"{{"method":"activate"}}"#)));
        s.dispatch(&s.handle_line(r#"{"method":"spawn_sidecar","params":{"name":"w"}}"#));
        let snap =
            s.dispatch(&s.handle_line(r#"{"method":"snapshot_save","params":{"content":"kept"}}"#));
        let sid = parse(&snap[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        let r = s.dispatch(&s.handle_line(r#"{"method":"reset"}"#));
        assert!(r[0].line.contains("\"reset\":true"));
        let h = s.dispatch(&s.handle_line(r#"{"method":"health"}"#));
        assert!(h[0].line.contains("\"active\":0"), "reset 后激活清空");
        assert!(h[0].line.contains("\"snapshot_count\":1"), "持久化快照保留");
        let g = s.dispatch(&s.handle_line(&format!(
            r#"{{"method":"snapshot_get","params":{{"snapshot_id":{sid}}}}}"#
        )));
        assert!(g[0].line.contains("\"kept\""));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn session_survives_burst_of_garbage() {
        let mut s = session("");
        for line in [
            "{ not json",
            "[1,2,3]",
            "42",
            r#"{"method":"no_such"}"#,
            "{",
            "{\"request_id\":1}",
        ] {
            let out = s.dispatch(&s.handle_line(line));
            assert!(out.len() >= 1);
            assert!(
                out[0].line.contains("\"error\""),
                "坏输入应回 error: {line}"
            );
        }
        let p = s.dispatch(&s.handle_line(r#"{"method":"ping"}"#));
        assert!(p[0].line.contains("\"ok\""));
    }
}
