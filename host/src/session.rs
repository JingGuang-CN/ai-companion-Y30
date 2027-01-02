//!   deactivate / dispose / snapshot / list_snapshots / restore / delete_snapshot /
//!   spawn_sidecar / terminate_sidecar / list_sidecars / shutdown。
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::process::Command;
use std::rc::Rc;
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
    pub assembly: Rc<Mutex<AssemblyEngine>>,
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
        let session = Self {
            store: Store::new(area),
            next_req: 0,
            sidecars: HashMap::new(),
            next_sidecar: 1,
            active: 0,
            plugins,
            config: Arc::new(Mutex::new(ConfigManager::new(area))),
            log_mgr,
            assembly: Rc::new(Mutex::new(AssemblyEngine::new())),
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
        if let Ok(logger) = session.log_mgr.lock() {
            logger.append("INFO", "system", "YoruPrism backend starting");
            logger.append(
                "INFO",
                "system",
                &format!(
                    "yoruprism-host version: {} (probe)",
                    env!("CARGO_PKG_VERSION")
                ),
            );
            logger.append("INFO", "system", &format!("area: {}", area));
            logger.append(
                "INFO",
                "system",
                &format!("log file: {}", logger.log_path()),
            );
            if let Ok(plugins) = session.plugins.lock() {
                let total = plugins.list().len();
                let enabled = plugins.running_count();
                logger.append(
                    "INFO",
                    "system",
                    &format!("plugins dir: {}", plugins.install_dir_path()),
                );
                logger.append(
                    "INFO",
                    "system",
                    &format!("plugins loaded: {} (enabled {})", total, enabled),
                );
            }
        }
        session.assemble_plugins();
        session.spawn_hot_watcher();
        session
    }

    pub fn log_shutdown(&self, reason: &str) {
        if let Ok(logger) = self.log_mgr.lock() {
            logger.append(
                "INFO",
                "system",
                &format!("YoruPrism backend stopping: {reason}"),
            );
        }
    }

    pub fn terminate_plugins(&mut self) -> usize {
        let mut count = 0;
        if let Ok(mut assembly_guard) = self.assembly.lock() {
            let plugin_ids: Vec<String> =
                assembly_guard.sidecars.sidecars.keys().cloned().collect();
            for plugin_id in plugin_ids {
                if assembly_guard.sidecars.terminate(&plugin_id).is_some() {
                    count += 1;
                }
            }
        }
        count
    }

    fn assemble_plugins(&self) {
        let plugins_lock = match self.plugins.lock() {
            Ok(guard) => guard,
            Err(error) => {
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("ERROR", "system", &format!("插件锁定失败: {error}"));
                }
                return;
            }
        };
        let assembly_lock = match self.assembly.lock() {
            Ok(guard) => guard,
            Err(error) => {
                drop(plugins_lock);
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("ERROR", "system", &format!("装配引擎锁定失败: {error}"));
                }
                return;
            }
        };
        let log_lock = match self.log_mgr.lock() {
            Ok(guard) => guard,
            Err(error) => {
                drop(plugins_lock);
                drop(assembly_lock);
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("ERROR", "system", &format!("日志锁定失败: {error}"));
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
            Ok(guard) => guard,
            Err(error) => {
                drop(assembly);
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("ERROR", "system", &format!("日志锁定失败(装配时): {error}"));
                }
                return;
            }
        };
        let result = assembly.assemble(&plugins, &data_dir, &*log_guard);
        drop(log_guard);
        drop(assembly);
        if !result.failed.is_empty() {
            if let Ok(logger) = self.log_mgr.lock() {
                logger.append(
                    "WARN",
                    "system",
                    &format!(
                        "插件装配部分失败：启动 {} 个，失败 {} 个",
                        result.spawned.len(),
                        result.failed.len()
                    ),
                );
                for (plugin_id, reason) in &result.failed {
                    logger.append(
                        "WARN",
                        "system",
                        &format!("插件装配失败: {} - {}", plugin_id, reason),
                    );
                }
            }
        }
        self.refresh_chat_collector();
    }

    fn refresh_chat_collector(&self) {
        if let Ok(assembly) = self.assembly.lock() {
            self.chat.set_collector_view(
                assembly.sidecars.channels.clone(),
                assembly
                    .events
                    .list()
                    .into_iter()
                    .cloned()
                    .collect::<Vec<_>>(),
                assembly.paused_plugins.clone(),
            );
        }
    }

    pub fn live_sidecars(&self) -> usize {
        self.sidecars.values().filter(|entry| entry.running).count()
    }

    pub fn hot_reload_now(&self) -> usize {
        let spawned = crate::hotreload::reload_plugins(
            &self.plugins,
            &self.assembly,
            &self.log_mgr,
            self.store.area(),
        );
        self.refresh_chat_collector();
        spawned
    }

    pub fn spawn_hot_watcher(&self) {
        use std::sync::atomic::Ordering;
        let area = self.store.area().to_string();
        let reload_flag = self.reload_flag.clone();
        std::thread::Builder::new()
            .name("yoruprism-hot-watcher".into())
            .spawn(move || {
                let interval = std::time::Duration::from_millis(2500);
                let mut last: Option<String> = None;
                loop {
                    std::thread::sleep(interval);
                    let fingerprint = crate::hotreload::dir_fingerprint(&area);
                    if last.is_none() {
                        last = Some(fingerprint);
                        continue;
                    }
                    if last.as_ref() != Some(&fingerprint) {
                        reload_flag.store(true, Ordering::Release);
                        last = Some(fingerprint);
                    }
                }
            })
            .ok();
    }

    fn maybe_hot_reload(&self) {
        use std::sync::atomic::Ordering;
        if self.reload_flag.swap(false, Ordering::AcqRel) {
            let spawned = self.hot_reload_now();
            if let Ok(logger) = self.log_mgr.lock() {
                logger.append(
                    "INFO",
                    "hot",
                    &format!("检测到插件/提示词变化，已热重载（装配 {} 个）", spawned),
                );
            }
        }
    }

    fn terminate_all_sidecars(&mut self) -> usize {
        let mut count = 0;
        for entry in self.sidecars.values_mut() {
            if entry.running {
                if let Some(mut child) = entry.proc.take() {
                    let _ = child.kill();
                    let _ = child.wait();
                }
                entry.running = false;
                count += 1;
            }
        }
        count
    }

    pub fn next_request_id(&mut self) -> u64 {
        let id = self.next_req;
        self.next_req += 1;
        id
    }

    pub fn dispatch(&mut self, msg: &In) -> Vec<Out> {
        match msg {
            In::Blank => vec![],
            In::BadLine(error) => {
                let response = error_obj(None, "bad-line", &format!("JSON 解析失败：{error}"));
                vec![Out {
                    line: to_string(&response),
                }]
            }
            In::NotObject => {
                let response = error_obj(None, "not-object", "消息必须是 JSON 对象");
                vec![Out {
                    line: to_string(&response),
                }]
            }
            In::Request {
                request_id,
                method,
                params,
            } => {
                let request_id = *request_id;
                self.maybe_hot_reload();
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("INFO", "rpc", &format!("method={}", method));
                }
                let response = self.route(request_id, method, params);
                if let Value::Obj(fields) = &response {
                    if !fields.iter().any(|(key, _)| key == "request_id") {
                        if let Ok(logger) = self.log_mgr.lock() {
                            logger.record(
                                "probe",
                                "WARN",
                                &format!(
                                    "#host.dispatch MISSING_REQUEST_ID msg={}",
                                    to_string(&response).chars().take(120).collect::<String>()
                                ),
                            );
                        }
                    }
                }
                let output = vec![Out {
                    line: to_string(&response),
                }];
                self.drain_host_cmds();
                output
            }
        }
    }

    pub fn handle_line(&self, line: &str) -> In {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return In::Blank;
        }
        let value = match parse(trimmed) {
            Ok(value) => value,
            Err(error) => return In::BadLine(format!("JSON parse: {error}")),
        };
        let Value::Obj(fields) = value else {
            return In::NotObject;
        };
        let request_id = fields
            .iter()
            .find(|(key, _)| key == "request_id")
            .and_then(|(_, value)| value.as_u64());
        let method = fields
            .iter()
            .find(|(key, _)| key == "method")
            .and_then(|(_, value)| value.as_str())
            .unwrap_or_default()
            .to_string();
        let params = fields
            .iter()
            .find(|(key, _)| key == "params")
            .map(|(_, value)| value.clone())
            .unwrap_or(Value::Null);
        In::Request {
            request_id,
            method,
            params,
        }
    }

    fn drain_host_cmds(&mut self) {
        let assembly = match self.assembly.lock() {
            Ok(assembly) => assembly,
            Err(_) => return,
        };
        let mut pending: Vec<(String, String)> = Vec::new();
        for (plugin_id, channel) in &assembly.sidecars.channels {
            loop {
                let command = match channel.host_cmds.lock() {
                    Ok(mut queue) => queue.pop_front(),
                    Err(_) => break,
                };
                match command {
                    Some(command) => pending.push((plugin_id.clone(), command)),
                    None => break,
                }
            }
        }
        for (plugin_id, line) in pending {
            let reply = self.exec_host_cmd(&plugin_id, &line);
            if let Some(channel) = assembly.sidecars.channels.get(&plugin_id) {
                if let Some(stdin_tx) = &channel.stdin_tx {
                    let _ = stdin_tx.send(reply.clone());
                    if let Ok(logger) = self.log_mgr.lock() {
                        logger.record(
                            "host",
                            "INFO",
                            &format!(
                                "[drain] replied plugin={} reply_len={}",
                                plugin_id,
                                reply.len()
                            ),
                        );
                    }
                } else {
                    if let Ok(logger) = self.log_mgr.lock() {
                        logger.record(
                            "host",
                            "WARN",
                            &format!("[drain] plugin={} channel has no stdin_tx", plugin_id),
                        );
                    }
                }
            } else {
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.record(
                        "host",
                        "WARN",
                        &format!(
                            "[drain] plugin={} channel missing, reply dropped",
                            plugin_id
                        ),
                    );
                }
            }
        }
    }

    fn exec_host_cmd(&self, plugin_id: &str, line: &str) -> String {
        let request = crate::json::parse(line).unwrap_or(Value::Null);
        let request_id: u64 = request.get("id").and_then(|x| x.as_u64()).unwrap_or(0);
        let method = request
            .get("method")
            .and_then(|x| x.as_str())
            .unwrap_or_default()
            .to_string();
        let params = request.get("params").cloned().unwrap_or(Value::Null);
        let head = vec![
            ("jsonrpc".into(), Value::Str("2.0".into())),
            ("id".into(), Value::Num(request_id as f64)),
        ];
        match self.whitelist_run(plugin_id, &method, &params) {
            Ok(result) => to_string(&Value::Obj(
                head.into_iter()
                    .chain(vec![("result".into(), result)])
                    .collect(),
            )),
            Err(error) => to_string(&Value::Obj(
                head.into_iter()
                    .chain(vec![("error".into(), Value::Str(error))])
                    .collect(),
            )),
        }
    }

    fn rpc_to_sidecar(&mut self, plugin_id: &str, request_json: &str) -> Result<String, String> {
        let (stdin_tx, response_rx, pending_id, last_response) = {
            let assembly = self
                .assembly
                .lock()
                .map_err(|_| "装配引擎锁定失败".to_string())?;
            let channel = assembly
                .sidecars
                .channels
                .get(plugin_id)
                .ok_or_else(|| format!("插件 {} 未运行或无通道", plugin_id))?;
            let stdin_tx = channel
                .stdin_tx
                .clone()
                .ok_or_else(|| format!("插件 {} stdin 通道不可用", plugin_id))?;
            (
                stdin_tx,
                channel.receiver.clone(),
                channel.pending_id.clone(),
                channel.last_response.clone(),
            )
        };
        let rpc_request_id: Option<u64> = crate::json::parse(request_json)
            .ok()
            .and_then(|value| {
                value
                    .get("id")
                    .cloned()
                    .or(value.get("request_id").cloned())
            })
            .and_then(|id| id.as_u64());
        {
            let mut pending = pending_id.lock().unwrap();
            *pending = rpc_request_id;
        }
        stdin_tx
            .send(request_json.to_string())
            .map_err(|e| format!("发送请求失败: {}", e))?;
        if let Ok(logger) = self.log_mgr.lock() {
            logger.record(
                "host",
                "INFO",
                &format!(
                    "[rpc2sc] sent plugin={} req={}",
                    plugin_id,
                    rpc_request_id.map_or(-1, |id| id as i64)
                ),
            );
        }
        let target_id = rpc_request_id;
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(5);
        loop {
            self.drain_host_cmds();
            let received = match response_rx.lock() {
                Ok(guard) => guard.try_recv(),
                Err(_) => return Err("插件响应通道锁定失败".into()),
            };
            if let Ok(line) = received {
                let trimmed = line.trim().to_string();
                if trimmed.is_empty() {
                    continue;
                }
                let line_id: Option<u64> = crate::json::parse(&trimmed)
                    .ok()
                    .and_then(|value| {
                        value
                            .get("id")
                            .cloned()
                            .or(value.get("request_id").cloned())
                    })
                    .and_then(|id| id.as_u64());
                if line_id == target_id {
                    let mut response = last_response.lock().unwrap();
                    *response = Some(trimmed.clone());
                    return Ok(trimmed);
                }
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.record(
                        "host",
                        "INFO",
                        &format!(
                            "[rpc2sc] other-line plugin={} expected={:?} got={:?} line={}",
                            plugin_id,
                            target_id,
                            line_id,
                            &trimmed[..trimmed.len().min(90)]
                        ),
                    );
                }
            }
            if std::time::Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }
        let mut response = last_response.lock().unwrap();
        response.take().ok_or_else(|| {
            format!(
                "等待插件响应超时(5s): plugin={} req={:?}",
                plugin_id, target_id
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
                        .map(|duration| duration.as_secs() as f64)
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
                let config_value = match self.config.lock() {
                    Ok(config) => config.get_ns_key(plugin_id, key),
                    Err(_) => Value::Null,
                };
                Ok(Value::Obj(vec![
                    ("key".into(), Value::Str(key.into())),
                    ("value".into(), config_value),
                ]))
            }
            "core.config.all" => {
                if plugin_id.is_empty() {
                    return Err("插件配置访问需声明调用方插件 id".into());
                }
                let namespace = match self.config.lock() {
                    Ok(config) => config.get_ns(plugin_id),
                    Err(_) => Value::Null,
                };
                let entries = match &namespace {
                    Value::Obj(fields) => fields
                        .iter()
                        .map(|(key, value)| {
                            Value::Obj(vec![
                                ("key".into(), Value::Str(key.clone())),
                                ("value".into(), value.clone()),
                            ])
                        })
                        .collect(),
                    _ => vec![],
                };
                Ok(Value::Arr(entries))
            }
            "core.config.set" => {
                if plugin_id.is_empty() {
                    return Err("插件配置写入需声明调用方插件 id".into());
                }
                let updates = params.get("updates").cloned().unwrap_or(Value::Null);
                let mut config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return Err("配置管理器锁定失败".into()),
                };
                config
                    .set_ns(plugin_id, &updates)
                    .map(|_| Value::Obj(vec![("saved".into(), Value::Bool(true))]))
            }
            "core.plugin.list" => match self.plugins.lock() {
                Ok(registry) => Ok(Value::Arr(registry.list())),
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
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.record("probe", "INFO", &line);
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
                    Ok(log) => log.list(limit, 0, None, None),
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
                    .map(|text| text.to_string());
                let source = params
                    .get("source")
                    .and_then(|v| v.as_str())
                    .map(|text| text.to_string());
                let entries = match self.log_mgr.lock() {
                    Ok(log) => log.list(limit, offset, level.as_deref(), source.as_deref()),
                    Err(_) => vec![],
                };
                Ok(Value::Obj(vec![("entries".into(), Value::Arr(entries))]))
            }
            name if name.starts_with("core.host.") || name.starts_with("core.tools.") => {
                self.host_cap(name, params)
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
                self.dispatch_event(topic, &payload)
            }
            "core.plugin.service.list" => {
                let assembly = self
                    .assembly
                    .lock()
                    .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                let services: Vec<Value> = assembly
                    .services
                    .list_all()
                    .iter()
                    .map(|service| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(service.plugin_id.clone())),
                            ("name".into(), Value::Str(service.name.clone())),
                            ("version".into(), Value::Str(service.version.clone())),
                            ("enabled".into(), Value::Bool(service.enabled)),
                        ])
                    })
                    .collect();
                Ok(Value::Arr(services))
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
                    assembly.services.resolve(name).cloned()
                };
                match found {
                    Some(service) => {
                        let paused = {
                            let assembly = self
                                .assembly
                                .lock()
                                .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                            assembly.is_paused(&service.plugin_id)
                        };
                        if paused {
                            return Err(format!(
                                "服务 {} 的提供者 {} 已暂停",
                                name, service.plugin_id
                            ));
                        }
                        Ok(Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(service.plugin_id.clone())),
                            ("name".into(), Value::Str(service.name.clone())),
                            ("version".into(), Value::Str(service.version.clone())),
                            ("enabled".into(), Value::Bool(service.enabled)),
                        ]))
                    }
                    None => Err(format!("服务 {} 未找到", name)),
                }
            }
            "core.plugin.service.invoke" => {
                let service = params
                    .get("service")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                let method = params
                    .get("method")
                    .and_then(|v| v.as_str())
                    .unwrap_or_default();
                if service.is_empty() || method.is_empty() {
                    return Err("core.plugin.service.invoke 需 service+method".into());
                }
                let owner = {
                    let assembly = self
                        .assembly
                        .lock()
                        .map_err(|e| format!("装配引擎锁定失败:{e}"))?;
                    assembly
                        .services
                        .resolve(service)
                        .map(|service| service.plugin_id.clone())
                };
                let owner = owner.ok_or_else(|| format!("服务 {service} 未注册"))?;
                if !self.plugin_may_call(plugin_id, &owner) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {owner}，禁止调用其服务"
                    ));
                }
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                self.call_plugin_method(&owner, method, &payload)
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
                if !self.plugin_may_call(plugin_id, target) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {target}，禁止跨插件调用"
                    ));
                }
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                self.call_plugin_method(target, method, &payload)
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
                if !self.plugin_may_call(plugin_id, target) {
                    return Err(format!(
                        "插件 {plugin_id} 未声明依赖 {target}，禁止读取其资源"
                    ));
                }
                self.read_plugin_resource(target, path)
            }
            _ => Err(format!("未知宿主命令: {method}")),
        }
    }

    fn host_cap(&self, method: &str, params: &Value) -> Result<Value, String> {
        if let Some(operation) = method.strip_prefix("core.host.pc.") {
            return self.pc_dispatch(operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.filesystem.") {
            let sandbox = self
                .fs_sandbox
                .lock()
                .map_err(|e| format!("文件系统沙箱锁定失败:{e}"))?;
            return fs_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.shell.") {
            let sandbox = self
                .shell_sandbox
                .lock()
                .map_err(|e| format!("终端沙箱锁定失败:{e}"))?;
            return shell_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.screen.") {
            let sandbox = self
                .screen_sandbox
                .lock()
                .map_err(|e| format!("屏幕沙箱锁定失败:{e}"))?;
            return screen_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.device.") {
            let sandbox = self
                .device_sandbox
                .lock()
                .map_err(|e| format!("设备沙箱锁定失败:{e}"))?;
            return device_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.hardware.") {
            let sandbox = self
                .hardware_sandbox
                .lock()
                .map_err(|e| format!("硬件沙箱锁定失败:{e}"))?;
            return hardware_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.home.") {
            let sandbox = self
                .home_sandbox
                .lock()
                .map_err(|e| format!("家电沙箱锁定失败:{e}"))?;
            return home_invoke(&sandbox, operation, params);
        }
        if let Some(operation) = method.strip_prefix("core.host.network.") {
            let sandbox = self
                .network_sandbox
                .lock()
                .map_err(|e| format!("网络沙箱锁定失败:{e}"))?;
            return network_invoke(&sandbox, operation, params);
        }
        if method == "core.tools.list" {
            let mut sandbox = self
                .tools_sandbox
                .lock()
                .map_err(|e| format!("工具沙箱锁定失败:{e}"))?;
            return tools_invoke(&mut sandbox, "list", params);
        }
        if method == "core.tools.invoke" {
            let mut sandbox = self
                .tools_sandbox
                .lock()
                .map_err(|e| format!("工具沙箱锁定失败:{e}"))?;
            return tools_invoke(&mut sandbox, "invoke", params);
        }
        Err(format!("未知宿主能力:{method}"))
    }

    fn pc_dispatch(&self, op: &str, params: &Value) -> Result<Value, String> {
        let driver_slot = PC_DRIVER.get_or_init(|| Mutex::new(None));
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
                *driver_slot
                    .lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))? =
                    Some(plugin_id.to_string());
                Ok(Value::Obj(vec![
                    ("registered".into(), Value::Bool(true)),
                    ("driver".into(), Value::Str(plugin_id.to_string())),
                ]))
            }
            "status" => {
                let driver = driver_slot
                    .lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))?
                    .clone();
                let alive = driver
                    .as_deref()
                    .map(|driver_id| {
                        self.assembly
                            .lock()
                            .ok()
                            .map(|assembly| assembly.sidecars.has(driver_id))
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
                let driver = match driver_slot
                    .lock()
                    .map_err(|e| format!("PC 驱动注册表锁定失败:{e}"))?
                    .clone()
                {
                    Some(driver_id) if !driver_id.is_empty() => driver_id,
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
        self.plugins
            .lock()
            .ok()
            .map(|registry| {
                registry.list_descriptors().iter().any(|descriptor| {
                    descriptor.manifest.id == caller
                        && descriptor
                            .manifest
                            .depends
                            .iter()
                            .any(|dependency| dependency.id == target)
                })
            })
            .unwrap_or(false)
    }

    fn plugin_exists_enabled(&self, plugin_id: &str) -> bool {
        self.plugins
            .lock()
            .ok()
            .map(|registry| {
                registry
                    .list_descriptors()
                    .iter()
                    .any(|descriptor| descriptor.manifest.id == plugin_id && descriptor.enabled)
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
        let rpc_request_id = self.next_req;
        let request = Value::Obj(vec![
            ("jsonrpc".into(), Value::Str("2.0".into())),
            ("method".into(), Value::Str(method.to_string())),
            ("params".into(), payload.clone()),
            ("id".into(), Value::Num(rpc_request_id as f64)),
        ]);
        let response = assembly
            .sidecars
            .send_request(target, &to_string(&request))?;
        Ok(parse(&response).unwrap_or(Value::Str(response)))
    }

    fn read_plugin_resource(&self, target: &str, rel_path: &str) -> Result<Value, String> {
        let plugin_dir = {
            let registry = self
                .plugins
                .lock()
                .map_err(|e| format!("插件管理器锁定失败:{e}"))?;
            registry
                .list_descriptors()
                .iter()
                .find(|descriptor| descriptor.manifest.id == target)
                .map(|descriptor| descriptor.dir.clone())
                .ok_or_else(|| format!("插件 {target} 不存在"))?
        };
        let candidate = Path::new(&plugin_dir).join(rel_path);
        let base_dir =
            std::fs::canonicalize(&plugin_dir).map_err(|e| format!("解析插件目录失败:{e}"))?;
        let target_path = match std::fs::canonicalize(&candidate) {
            Ok(resolved) => resolved,
            Err(_) => candidate,
        };
        if !target_path.starts_with(&base_dir) {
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

    fn route(&mut self, request_id: Option<u64>, method: &str, params: &Value) -> Value {
        macro_rules! err {
            ($m:expr) => {
                error_obj(request_id, "method-error", $m)
            };
        }
        match method {
            "initialize" => ok(request_id, params, "interface", "yoruprism-rpc"),
            "ping" => ok(request_id, params, "pong", true),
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
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.record("probe", "INFO", &line);
                }
                ok(request_id, params, "ok", true)
            }
            "active" => ok(request_id, params, "count", self.active as u64),
            "activate" => {
                self.active += 1;
                ok(request_id, params, "active", self.active as u64)
            }
            "deactivate" => {
                let decrement = params_field_i64(params, "n").unwrap_or(1);
                let removed = (self.active as i64).saturating_add(-decrement).max(0) as usize;
                self.active = removed;
                ok(request_id, params, "active", self.active as u64)
            }
            "pause" | "resume" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                if plugin_id.is_empty() {
                    return ok(request_id, params, "active", self.active as u64);
                }
                if !self.plugin_exists_enabled(&plugin_id) {
                    return err!(&format!("插件 {plugin_id} 不存在或未启用"));
                }
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let is_pause = method == "pause";
                if is_pause {
                    assembly.pause_plugin(&plugin_id);
                } else {
                    assembly.resume_plugin(&plugin_id);
                }
                let events_frozen = assembly
                    .events
                    .list()
                    .iter()
                    .filter(|event| event.plugin_id == plugin_id)
                    .count();
                let services_hidden = assembly
                    .services
                    .list()
                    .iter()
                    .filter(|service| service.plugin_id == plugin_id)
                    .count();
                let state_info = Value::Obj(vec![
                    ("plugin_id".into(), Value::Str(plugin_id.clone())),
                    ("paused".into(), Value::Bool(is_pause)),
                    ("events_frozen".into(), Value::Num(events_frozen as f64)),
                    ("services_hidden".into(), Value::Num(services_hidden as f64)),
                ]);
                ok(request_id, params, "state", state_info)
            }
            "dispose" => {
                self.active = 0;
                self.terminate_all_sidecars();
                ok(request_id, params, "active", 0u64)
            }
            "register" => {
                err!("register 已废弃：服务请声明在 manifest provides，经 core.plugin.service.invoke 调用")
            }
            "invoke" => {
                let service = params_field_str(params, "service").unwrap_or_default();
                let method =
                    params_field_str(params, "method").unwrap_or_else(|| "invoke".to_string());
                if service.is_empty() {
                    return err!("invoke 需 service");
                }
                let owner = {
                    let assembly = match self.assembly.lock() {
                        Ok(assembly) => assembly,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    match assembly.services.resolve(&service) {
                        Some(service) => service.plugin_id.clone(),
                        None => return err!(&format!("服务 {service} 未注册")),
                    }
                };
                let payload = params.get("params").cloned().unwrap_or(Value::Null);
                match self.call_plugin_method(&owner, &method, &payload) {
                    Ok(result) => ok(request_id, params, "result", result),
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
                    Ok(result) => ok(request_id, params, "event", result),
                    Err(e) => err!(&e),
                }
            }
            "spawn_sidecar" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                let exec = params_field_str(params, "exec");
                let args = params_field_vec_str(params, "args");
                let sidecar_id = self.next_sidecar;
                self.next_sidecar += 1;
                let entry = match exec {
                    Some(executable) => {
                        match std::process::Command::new(&executable)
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
                self.sidecars.insert(sidecar_id, entry);
                ok(request_id, params, "sidecar_id", sidecar_id)
            }
            "terminate_sidecar" => {
                let Some(sidecar_id) = params_field_u64(params, "sidecar_id") else {
                    return err!("terminate_sidecar 需 sidecar_id");
                };
                let Some(entry) = self.sidecars.get_mut(&sidecar_id) else {
                    return err!(&format!("未知 sidecar_id：{sidecar_id}"));
                };
                let mut exit_code: Option<i64> = None;
                if let Some(mut child) = entry.proc.take() {
                    let _ = child.kill();
                    exit_code = match child.wait() {
                        Ok(status) => status.code().map(|code| code as i64),
                        Err(_) => None,
                    };
                }
                entry.running = false;
                let mut response = Value::Obj(vec![
                    ("type".into(), Value::Str("response".into())),
                    (
                        "request_id".into(),
                        request_id
                            .map(|id| Value::Num(id as f64))
                            .unwrap_or(Value::Null),
                    ),
                    ("status".into(), Value::Str("ok".into())),
                    ("terminated".into(), Value::Num(sidecar_id as f64)),
                ]);
                if let Some(code) = exit_code {
                    if let Value::Obj(fields) = &mut response {
                        fields.push(("exit_code".into(), Value::Num(code as f64)));
                    }
                }
                response
            }
            "list_sidecars" => {
                let sidecars: Vec<Value> = self
                    .sidecars
                    .iter()
                    .map(|(sidecar_id, entry)| {
                        Value::Obj(vec![
                            ("id".into(), Value::Num(*sidecar_id as f64)),
                            ("name".into(), Value::Str(entry.name.clone())),
                            ("running".into(), Value::Bool(entry.running)),
                            ("real".into(), Value::Bool(entry.real)),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "sidecars", sidecars)
            }
            "snapshot_save" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                let kind = params_field_str(params, "kind").unwrap_or_default();
                let content = params_field_str(params, "content").unwrap_or_default();
                match self.store.save(&name, &kind, &content, params_tags(params)) {
                    Ok(snapshot_id) => ok(request_id, params, "snapshot_id", snapshot_id),
                    Err(e) => error_obj(request_id, "persist", &e),
                }
            }
            "snapshot_list" => {
                let snapshots = self
                    .store
                    .list()
                    .iter()
                    .map(snapshot_to_value)
                    .collect::<Vec<_>>();
                ok_arr(request_id, params, "snapshots", snapshots)
            }
            "snapshot_get" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("snapshot_get 需 snapshot_id");
                };
                match self.store.get_by_id(id) {
                    Some(snapshot) => {
                        ok(request_id, params, "snapshot", snapshot_to_value(snapshot))
                    }
                    None => err!("无此 snapshot_id：{id}"),
                }
            }
            "snapshot_delete" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("snapshot_delete 需 snapshot_id");
                };
                let deleted = self.store.delete(id);
                ok(request_id, params, "deleted", deleted)
            }
            "restore" => {
                let Some(id) = params_field_u64(params, "snapshot_id") else {
                    return err!("restore 需 snapshot_id");
                };
                let Some(snapshot) = self.store.get_by_id(id) else {
                    return err!("restore 无此 snapshot_id");
                };
                ok(request_id, params, "restored", snapshot.content.clone())
            }
            "shutdown" => {
                self.terminate_all_sidecars();
                ok(request_id, params, "shutdown", true)
            }
            "reset" => {
                self.active = 0;
                self.terminate_all_sidecars();
                ok(request_id, params, "reset", true)
            }
            "health" => {
                let sidecars: Vec<Value> = self
                    .sidecars
                    .iter()
                    .map(|(sidecar_id, entry)| {
                        Value::Obj(vec![
                            ("id".into(), Value::Num(*sidecar_id as f64)),
                            ("name".into(), Value::Str(entry.name.clone())),
                            ("running".into(), Value::Bool(entry.running)),
                            ("real".into(), Value::Bool(entry.real)),
                        ])
                    })
                    .collect();

                Value::Obj(vec![
                    ("type".into(), Value::Str("response".into())),
                    (
                        "request_id".into(),
                        request_id
                            .map(|x| Value::Num(x as f64))
                            .unwrap_or(Value::Null),
                    ),
                    ("status".into(), Value::Str("ok".into())),
                    ("active".into(), Value::Num(self.active as f64)),
                    ("sidecars".into(), Value::Arr(sidecars)),
                    (
                        "snapshot_count".into(),
                        Value::Num(self.store.list().len() as f64),
                    ),
                ])
            }
            "core.plugins.list" => {
                let plugin_list = match self.plugins.lock() {
                    Ok(registry) => registry.list(),
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                ok_arr(request_id, params, "plugins", plugin_list)
            }
            "core.plugins.status" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("status 需 id");
                }
                let registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                match registry.get_status(&id) {
                    Some(status) => ok(request_id, params, "status", status),
                    None => err!(&format!("未知插件 id：{id}")),
                }
            }
            "core.plugins.running" => {
                let registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let count = registry.running_count();
                ok(request_id, params, "running", count as u64)
            }
            "core.plugins.install_dir" => {
                let dir = params_field_str(params, "dir").unwrap_or_default();
                let mut registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = registry.install_dir(&dir);
                drop(registry);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok(request_id, params, "installed", "ok")
                    }
                    Err(e) => error_obj(request_id, "install", &e),
                }
            }
            "core.plugins.uninstall" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("uninstall 需 id");
                }
                let mut registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = registry.uninstall(&id);
                drop(registry);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok(request_id, params, "uninstalled", "ok")
                    }
                    Err(e) => error_obj(request_id, "uninstall", &e),
                }
            }
            "core.plugins.set_enabled" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let enabled = match params.get("enabled") {
                    Some(Value::Bool(flag)) => *flag,
                    Some(value) => value
                        .as_str()
                        .map(|text| text == "true" || text == "1")
                        .unwrap_or(false),
                    None => false,
                };
                if id.is_empty() {
                    return err!("set_enabled 需 id");
                }
                let mut registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let result = registry.set_enabled(&id, enabled);
                let plugin_list = registry.list();
                drop(registry);
                match result {
                    Ok(_) => {
                        self.assemble_plugins();
                        ok_arr(request_id, params, "plugins", plugin_list)
                    }
                    Err(e) => error_obj(request_id, "set_enabled", &e),
                }
            }
            "core.plugins.rescan" => {
                let plugin_list = {
                    let mut registry = match self.plugins.lock() {
                        Ok(registry) => registry,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    registry.rescan();
                    registry.list()
                };
                self.assemble_plugins();
                ok_arr(request_id, params, "plugins", plugin_list)
            }
            "core.hot.reload" => {
                let spawned = self.hot_reload_now();
                ok(request_id, params, "spawned", Value::Num(spawned as f64))
            }
            "core.debug.clear_memory" => {
                let cleared = self.chat.clear_memory();
                ok(request_id, params, "cleared", Value::Num(cleared as f64))
            }
            "core.plugins.install_dir_path" => {
                let registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                ok(request_id, params, "path", registry.install_dir_path())
            }
            "core.plugins.open_dir" => {
                let registry = match self.plugins.lock() {
                    Ok(registry) => registry,
                    Err(_) => return err!("插件管理器锁定失败"),
                };
                let path = registry.install_dir_path();
                let mut command = if cfg!(target_os = "windows") {
                    let mut command = Command::new("explorer.exe");
                    command.arg(&path);
                    command
                } else if cfg!(target_os = "macos") {
                    let mut command = Command::new("open");
                    command.arg(&path);
                    command
                } else {
                    let mut command = Command::new("xdg-open");
                    command.arg(&path);
                    command
                };
                match command.status() {
                    Ok(_) => ok(request_id, params, "opened", path),
                    Err(e) => error_obj(request_id, "open_dir", &format!("无法打开文件夹: {e}")),
                }
            }
            "core.runtime.sidecars" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let sidecars = assembly.sidecars.list();
                let sidecar_values: Vec<Value> = sidecars
                    .iter()
                    .map(|sidecar| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(sidecar.id.clone())),
                            ("plugin_id".into(), Value::Str(sidecar.plugin_id.clone())),
                            ("state".into(), Value::Str(format!("{:?}", sidecar.state))),
                            ("command".into(), Value::Str(sidecar.command.clone())),
                            (
                                "paused".into(),
                                Value::Bool(assembly.paused_plugins.contains(&sidecar.plugin_id)),
                            ),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "sidecars", sidecar_values)
            }
            "core.runtime.services" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let services: Vec<&crate::plugin_runtime::ServiceEntry> = assembly
                    .services
                    .list()
                    .into_iter()
                    .filter(|service| !paused_plugins.contains(&service.plugin_id))
                    .collect();
                let service_values: Vec<Value> = services
                    .iter()
                    .map(|service| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(service.plugin_id.clone())),
                            ("name".into(), Value::Str(service.name.clone())),
                            ("version".into(), Value::Str(service.version.clone())),
                            ("enabled".into(), Value::Bool(service.enabled)),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "services", service_values)
            }
            "core.runtime.prompts" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let prompts: Vec<&crate::plugin_runtime::PromptEntry> = assembly
                    .prompts
                    .list()
                    .into_iter()
                    .filter(|prompt| !paused_plugins.contains(&prompt.plugin_id))
                    .collect();
                let prompt_values: Vec<Value> = prompts
                    .iter()
                    .map(|prompt| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(prompt.plugin_id.clone())),
                            ("id".into(), Value::Str(prompt.id.clone())),
                            ("name".into(), Value::Str(prompt.name.clone())),
                            ("kind".into(), Value::Str(format!("{:?}", prompt.kind))),
                            ("enabled".into(), Value::Bool(prompt.enabled)),
                            ("readonly".into(), Value::Bool(prompt.readonly)),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "prompts", prompt_values)
            }
            "core.prompts.list_all" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let (entries, prompts, _backups) = assembly.prompts.list_all();
                let prompt_values: Vec<Value> = entries
                    .iter()
                    .map(prompt_entry_to_value)
                    .chain(prompts.iter().map(prompt_entry_to_value))
                    .collect();
                ok(request_id, params, "prompts", Value::Arr(prompt_values))
            }
            "core.prompts.list_backups" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let backup_values: Vec<Value> = assembly
                    .prompts
                    .list_backups()
                    .iter()
                    .map(prompt_backup_to_value)
                    .collect();
                ok_arr(request_id, params, "backups", backup_values)
            }
            "core.prompts.add" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                let content = params_field_str(params, "content").unwrap_or_default();
                let kind_name = params_field_str(params, "kind").unwrap_or_else(|| "system".into());
                let kind = match kind_name.as_str() {
                    "role" => crate::plugin_runtime::PromptKind::Role,
                    "user_template" => crate::plugin_runtime::PromptKind::UserTemplate,
                    _ => crate::plugin_runtime::PromptKind::System,
                };
                if name.trim().is_empty() || content.trim().is_empty() {
                    return err!("提示词名称与内容不能为空");
                }
                let tags = params_tags(params);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.add(&name, &kind, &content, tags) {
                    Ok(id) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "id", Value::Str(id))
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.update" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let name = params_field_str(params, "name").unwrap_or_default();
                let content = params_field_str(params, "content").unwrap_or_default();
                let tags = params_tags(params);
                if content.trim().is_empty() {
                    return err!("提示词内容不能为空");
                }
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.update(&id, &name, &content, tags) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.remove" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.remove(&id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.toggle" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.toggle(&id) {
                    Ok(enabled) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "enabled", enabled)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.validate" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.validate(&id) {
                    Ok(valid) => ok(request_id, params, "valid", valid),
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.restore_backup" => {
                let backup_id = params_field_u64(params, "backup_id").unwrap_or(u64::MAX);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.restore_backup(backup_id) {
                    Ok(id) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "id", Value::Str(id))
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.delete_backup" => {
                let backup_id = params_field_u64(params, "backup_id").unwrap_or(u64::MAX);
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.delete_backup(backup_id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.prompts.reset_plugin_prompt" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                let data_dir = Path::new(self.store.area()).to_path_buf();
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                match assembly.prompts.reset_plugin_prompt(&id) {
                    Ok(()) => {
                        let _ = assembly.prompts.save(&data_dir);
                        ok(request_id, params, "ok", true)
                    }
                    Err(e) => err!(&e),
                }
            }
            "core.runtime.parsers" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let parsers: Vec<&crate::plugin_runtime::ParserEntry> = assembly
                    .parsers
                    .list()
                    .into_iter()
                    .filter(|parser| !paused_plugins.contains(&parser.plugin_id))
                    .collect();
                let parser_values: Vec<Value> = parsers
                    .iter()
                    .map(|parser| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(parser.plugin_id.clone())),
                            ("id".into(), Value::Str(parser.id.clone())),
                            ("name".into(), Value::Str(parser.name.clone())),
                            ("pattern".into(), Value::Str(parser.pattern.clone())),
                            ("description".into(), Value::Str(parser.description.clone())),
                            ("kind".into(), Value::Str(parser.kind.clone())),
                            ("open".into(), Value::Str(parser.open.clone())),
                            ("close".into(), Value::Str(parser.close.clone())),
                            ("field".into(), Value::Str(parser.field.clone())),
                            (
                                "strip_prefixes".into(),
                                Value::Arr(
                                    parser
                                        .strip_prefixes
                                        .iter()
                                        .map(|prefix| Value::Str(prefix.clone()))
                                        .collect(),
                                ),
                            ),
                            ("replacement".into(), Value::Str(parser.replacement.clone())),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "parsers", parser_values)
            }
            "core.runtime.events" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let events = assembly.events.list();
                let event_values: Vec<Value> = events
                    .iter()
                    .map(|event| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(event.plugin_id.clone())),
                            ("topic".into(), Value::Str(event.topic.clone())),
                            ("method".into(), Value::Str(event.method.clone())),
                            (
                                "paused".into(),
                                Value::Bool(assembly.paused_plugins.contains(&event.plugin_id)),
                            ),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "events", event_values)
            }
            "core.runtime.ui" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let entries: Vec<&crate::plugin_runtime::UiEntry> = assembly
                    .ui
                    .entries
                    .iter()
                    .filter(|entry| !paused_plugins.contains(&entry.plugin_id))
                    .collect();
                let entry_values: Vec<Value> = entries
                    .iter()
                    .map(|entry| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(entry.plugin_id.clone())),
                            ("id".into(), Value::Str(entry.id.clone())),
                            ("slot".into(), Value::Str(entry.slot.clone())),
                            ("kind".into(), Value::Str(entry.kind.clone())),
                            ("title".into(), Value::Str(entry.title.clone())),
                            ("service".into(), Value::Str(entry.service.clone())),
                            ("method".into(), Value::Str(entry.method.clone())),
                            ("renderer".into(), Value::Str(entry.renderer.clone())),
                        ])
                    })
                    .collect();
                let overlays: Vec<&crate::plugin_runtime::UiOverlay> = assembly
                    .ui
                    .overlays
                    .iter()
                    .filter(|overlay| !paused_plugins.contains(&overlay.plugin_id))
                    .collect();
                let overlay_values: Vec<Value> = overlays
                    .iter()
                    .map(|overlay| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(overlay.plugin_id.clone())),
                            ("id".into(), Value::Str(overlay.id.clone())),
                            ("slot".into(), Value::Str(overlay.slot.clone())),
                            ("title".into(), Value::Str(overlay.title.clone())),
                            ("content".into(), Value::Str(overlay.content.clone())),
                        ])
                    })
                    .collect();
                ok(
                    request_id,
                    params,
                    "ui",
                    Value::Obj(vec![
                        ("entries".into(), Value::Arr(entry_values)),
                        ("overlays".into(), Value::Arr(overlay_values)),
                    ]),
                )
            }
            "core.runtime.readiness" => {
                let provided: HashSet<String> = {
                    let assembly = match self.assembly.lock() {
                        Ok(assembly) => assembly,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    assembly
                        .services
                        .list()
                        .into_iter()
                        .filter(|service| !assembly.paused_plugins.contains(&service.plugin_id))
                        .map(|service| service.name.clone())
                        .collect()
                };
                let descriptors = {
                    let registry = match self.plugins.lock() {
                        Ok(registry) => registry,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    registry
                        .list_descriptors()
                        .iter()
                        .filter(|descriptor| descriptor.enabled)
                        .cloned()
                        .collect::<Vec<_>>()
                };
                let mut readiness_values: Vec<Value> = Vec::new();
                for descriptor in &descriptors {
                    let mut missing: Vec<String> = Vec::new();
                    for dependency in &descriptor.manifest.depends {
                        match descriptors
                            .iter()
                            .find(|candidate| candidate.manifest.id == dependency.id)
                        {
                            None => missing.push(format!("{}（未安装或未启用）", dependency.id)),
                            Some(provider) => {
                                let all_visible = provider
                                    .manifest
                                    .provides
                                    .iter()
                                    .all(|capability| provided.contains(&capability.name));
                                if !all_visible {
                                    missing
                                        .push(format!("{}（提供者未就绪或已暂停）", dependency.id));
                                }
                            }
                        }
                    }
                    readiness_values.push(Value::Obj(vec![
                        (
                            "plugin_id".into(),
                            Value::Str(descriptor.manifest.id.clone()),
                        ),
                        ("ready".into(), Value::Bool(missing.is_empty())),
                        (
                            "missing".into(),
                            Value::Arr(
                                missing
                                    .iter()
                                    .map(|item| Value::Str(item.clone()))
                                    .collect(),
                            ),
                        ),
                    ]));
                }
                ok_arr(request_id, params, "readiness", readiness_values)
            }
            "core.ui.themes.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let mut themes_sorted: Vec<&UiTheme> = assembly
                    .ui
                    .themes
                    .iter()
                    .filter(|theme| !paused_plugins.contains(&theme.plugin_id))
                    .collect();
                themes_sorted.sort_by_key(|theme| (theme.order, theme.plugin_id.clone()));
                let theme_values: Vec<Value> = themes_sorted
                    .iter()
                    .map(|theme| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(theme.id.clone())),
                            ("plugin_id".into(), Value::Str(theme.plugin_id.clone())),
                            ("name".into(), Value::Str(theme.name.clone())),
                            (
                                "description".into(),
                                theme
                                    .description
                                    .clone()
                                    .map(Value::Str)
                                    .unwrap_or(Value::Null),
                            ),
                            ("layer".into(), Value::Str(theme.layer.clone())),
                            ("order".into(), Value::Num(theme.order.into())),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "themes", theme_values)
            }
            "core.ui.themes.layers.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let mut layer_set: Vec<String> = Vec::new();
                let mut seen = HashSet::new();
                for theme in assembly
                    .ui
                    .themes
                    .iter()
                    .filter(|theme| !paused_plugins.contains(&theme.plugin_id))
                {
                    if seen.insert(&theme.layer) {
                        layer_set.push(theme.layer.clone());
                    }
                }
                if !layer_set.contains(&"default".to_string()) {
                    layer_set.insert(0, "default".to_string());
                }
                let layers: Vec<Value> = layer_set
                    .iter()
                    .map(|layer| Value::Str(layer.clone()))
                    .collect();
                ok_arr(request_id, params, "layers", layers)
            }
            "core.ui.themes.get" => {
                let id = params_field_str(params, "id").unwrap_or_default();
                if id.is_empty() {
                    return err!("themes.get 需 id");
                }
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                if assembly.paused_plugins.contains(&id) {
                    return err!(&format!("主题 {id} 所属插件已暂停"));
                }
                let theme_entry = assembly.ui.themes.iter().find(|theme| theme.id == id);
                match theme_entry {
                    Some(theme) => {
                        let light: Value = Value::Obj(
                            theme
                                .tokens
                                .light
                                .iter()
                                .map(|(key, value)| (key.clone(), Value::Str(value.clone())))
                                .collect(),
                        );
                        let dark: Value = Value::Obj(
                            theme
                                .tokens
                                .dark
                                .iter()
                                .map(|(key, value)| (key.clone(), Value::Str(value.clone())))
                                .collect(),
                        );
                        ok(
                            request_id,
                            params,
                            "theme",
                            Value::Obj(vec![
                                ("id".into(), Value::Str(theme.id.clone())),
                                ("plugin_id".into(), Value::Str(theme.plugin_id.clone())),
                                ("name".into(), Value::Str(theme.name.clone())),
                                (
                                    "description".into(),
                                    theme
                                        .description
                                        .clone()
                                        .map(Value::Str)
                                        .unwrap_or(Value::Null),
                                ),
                                ("layer".into(), Value::Str(theme.layer.clone())),
                                ("order".into(), Value::Num(theme.order.into())),
                                (
                                    "tokens".into(),
                                    Value::Obj(vec![
                                        ("light".into(), light),
                                        ("dark".into(), dark),
                                    ]),
                                ),
                                ("css".into(), Value::Str(theme.css.clone())),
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
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let token = assembly.ui.hooks.register_element(
                    &plugin_id,
                    &element_type,
                    &parent_selector,
                    &content,
                );
                ok(request_id, params, "token", Value::Str(token))
            }
            "core.ui.hook.unregister" => {
                let token = params_field_str(params, "token").unwrap_or_default();
                if token.is_empty() {
                    return err!("core.ui.hook.unregister 需 token");
                }
                let mut assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let found = assembly.ui.hooks.unregister_token(&token);
                ok(request_id, params, "found", Value::Bool(found))
            }
            "core.ui.hook.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let hook_values: Vec<Value> = assembly
                    .ui
                    .hooks
                    .nodes
                    .iter()
                    .filter(|node| !paused_plugins.contains(&node.plugin_id))
                    .map(|node| {
                        Value::Obj(vec![
                            ("token".into(), Value::Str(node.token.clone())),
                            ("plugin_id".into(), Value::Str(node.plugin_id.clone())),
                            ("element_type".into(), Value::Str(node.element_type.clone())),
                            (
                                "parent_selector".into(),
                                Value::Str(node.parent_selector.clone()),
                            ),
                            ("content".into(), Value::Str(node.content.clone())),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "hooks", hook_values)
            }
            "core.ui.overlays" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let overlay_values: Vec<Value> = assembly
                    .ui
                    .overlays
                    .iter()
                    .filter(|overlay| !paused_plugins.contains(&overlay.plugin_id))
                    .map(|overlay| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(overlay.plugin_id.clone())),
                            ("id".into(), Value::Str(overlay.id.clone())),
                            ("slot".into(), Value::Str(overlay.slot.clone())),
                            ("title".into(), Value::Str(overlay.title.clone())),
                            ("content".into(), Value::Str(overlay.content.clone())),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "overlays", overlay_values)
            }
            "core.ui.slots.list" => {
                use crate::plugin_runtime::KNOWN_UI_SLOTS;
                let declared: Vec<(String, Vec<String>)> = {
                    let registry = match self.plugins.lock() {
                        Ok(registry) => registry,
                        Err(_) => return err!("插件管理器锁定失败"),
                    };
                    let mut slot_map: HashMap<String, Vec<String>> = HashMap::new();
                    for descriptor in registry.list_descriptors() {
                        if !descriptor.enabled {
                            continue;
                        }
                        if let Some(ui) = &descriptor.manifest.ui {
                            for slot in &ui.slots {
                                slot_map
                                    .entry(slot.clone())
                                    .or_default()
                                    .push(descriptor.manifest.id.clone());
                            }
                        }
                    }
                    let mut list: Vec<(String, Vec<String>)> = slot_map.into_iter().collect();
                    list.sort_by(|left, right| left.0.cmp(&right.0));
                    list
                };
                let used: Vec<String> = {
                    let assembly = match self.assembly.lock() {
                        Ok(assembly) => assembly,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    let mut used_slots: Vec<String> = Vec::new();
                    for entry in &assembly.ui.entries {
                        if !used_slots.contains(&entry.slot) {
                            used_slots.push(entry.slot.clone());
                        }
                    }
                    for overlay in &assembly.ui.overlays {
                        if !used_slots.contains(&overlay.slot) {
                            used_slots.push(overlay.slot.clone());
                        }
                    }
                    used_slots
                };
                let mut rows: Vec<Value> = Vec::new();
                for slot in KNOWN_UI_SLOTS {
                    let users = declared
                        .iter()
                        .find(|(name, _)| name == slot)
                        .map(|(_, plugins)| plugins.clone())
                        .unwrap_or_default();
                    rows.push(Value::Obj(vec![
                        ("name".into(), Value::Str(slot.to_string())),
                        ("kind".into(), Value::Str("known".into())),
                        (
                            "plugins".into(),
                            Value::Arr(
                                users
                                    .iter()
                                    .map(|plugin_id| Value::Str(plugin_id.clone()))
                                    .collect(),
                            ),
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
                            Value::Arr(
                                plugins
                                    .iter()
                                    .map(|plugin_id| Value::Str(plugin_id.clone()))
                                    .collect(),
                            ),
                        ),
                    ]));
                }
                let declared_names: Vec<String> =
                    declared.iter().map(|(name, _)| name.clone()).collect();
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
                ok_arr(request_id, params, "slots", rows)
            }
            "core.ui.menus.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let mut entries: Vec<&crate::plugin_runtime::UiEntry> = assembly
                    .ui
                    .entries
                    .iter()
                    .filter(|entry| !paused_plugins.contains(&entry.plugin_id))
                    .collect();
                entries.sort_by(|left, right| {
                    left.order
                        .cmp(&right.order)
                        .then_with(|| left.id.cmp(&right.id))
                });
                let entry_values: Vec<Value> = entries
                    .iter()
                    .map(|entry| {
                        Value::Obj(vec![
                            ("id".into(), Value::Str(entry.id.clone())),
                            ("title".into(), Value::Str(entry.title.clone())),
                            ("renderer".into(), Value::Str(entry.renderer.clone())),
                            (
                                "icon".into(),
                                Value::Str(
                                    entry.icon.clone().unwrap_or_else(|| entry.kind.clone()),
                                ),
                            ),
                            ("service".into(), Value::Str(entry.service.clone())),
                            ("plugin_id".into(), Value::Str(entry.plugin_id.clone())),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "entries", entry_values)
            }
            "core.content.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let paused_plugins = &assembly.paused_plugins;
                let entry_values: Vec<Value> = assembly
                    .content
                    .list()
                    .into_iter()
                    .filter(|entry| !paused_plugins.contains(&entry.plugin_id))
                    .map(|entry| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(entry.plugin_id.clone())),
                            ("id".into(), Value::Str(entry.id.clone())),
                            ("anchor".into(), Value::Str(entry.anchor.clone())),
                            ("order".into(), Value::Num(entry.order.into())),
                            ("title".into(), Value::Str(entry.title.clone())),
                            ("html".into(), Value::Str(entry.html.clone())),
                        ])
                    })
                    .collect();
                let known: Vec<Value> = crate::plugin_runtime::KNOWN_CONTENT_ANCHORS
                    .iter()
                    .map(|anchor| Value::Str(anchor.to_string()))
                    .collect();
                ok(
                    request_id,
                    params,
                    "content",
                    Value::Obj(vec![
                        ("known_anchors".into(), Value::Arr(known)),
                        ("entries".into(), Value::Arr(entry_values)),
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
                if let Some(native_result) = self.try_native_chat(
                    request_id,
                    params,
                    &plugin_id,
                    &method,
                    &params_obj_native,
                ) {
                    if let Ok(logger) = self.log_mgr.lock() {
                        logger.record(
                            "probe",
                            "INFO",
                            &format!("#host.rpc.native plugin={} method={}", plugin_id, method),
                        );
                    }
                    return native_result;
                }
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                if assembly.sidecars.has(&plugin_id) {
                    drop(assembly);
                    let rpc_request_id = self.next_req;
                    self.next_req += 1;
                    let params_obj = params.get("params").cloned().unwrap_or(Value::Null);
                    let request = Value::Obj(vec![
                        ("jsonrpc".into(), Value::Str("2.0".into())),
                        ("method".into(), Value::Str(method.clone())),
                        ("params".into(), params_obj),
                        ("id".into(), Value::Num(rpc_request_id as f64)),
                    ]);
                    let request_json = to_string(&request);
                    match self.rpc_to_sidecar(&plugin_id, &request_json) {
                        Ok(response) => match parse(&response) {
                            Ok(value) => ok(request_id, params, "response", value),
                            Err(_) => ok(request_id, params, "response", Value::Str(response)),
                        },
                        Err(e) => err!(&format!("RPC 失败: {}", e)),
                    }
                } else {
                    drop(assembly);
                    let is_relay = params
                        .get("relay")
                        .and_then(|v| v.as_bool())
                        .unwrap_or(false);
                    if is_relay {
                        match self.whitelist_run(&plugin_id, &method, params) {
                            Ok(result) => ok(request_id, params, "response", result),
                            Err(e) => err!(&format!("宿主代理失败: {}", e)),
                        }
                    } else {
                        let descriptors = match self.plugins.lock() {
                            Ok(registry) => registry.list_descriptors(),
                            Err(_) => return err!("插件管理器锁定失败"),
                        };
                        let found = descriptors
                            .iter()
                            .find(|descriptor| descriptor.manifest.id == plugin_id);
                        match found {
                            Some(descriptor) => {
                                let kind_str = match descriptor.manifest.kind {
                                    crate::plugin_runtime::PluginKind::Rust => "rust",
                                    crate::plugin_runtime::PluginKind::Python => "python",
                                    crate::plugin_runtime::PluginKind::Js => "js",
                                    crate::plugin_runtime::PluginKind::Wasm => "wasm",
                                    crate::plugin_runtime::PluginKind::Resource => "resource",
                                    crate::plugin_runtime::PluginKind::Lua => "lua",
                                };
                                ok(
                                    request_id,
                                    params,
                                    "info",
                                    Value::Obj(vec![
                                        ("plugin_id".into(), Value::Str(plugin_id.clone())),
                                        ("kind".into(), Value::Str(kind_str.to_string())),
                                        (
                                            "name".into(),
                                            Value::Str(descriptor.manifest.name.clone()),
                                        ),
                                        (
                                            "version".into(),
                                            Value::Str(descriptor.manifest.version.clone()),
                                        ),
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
                                request_id,
                                params,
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
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let entry = assembly
                    .ui
                    .entries
                    .iter()
                    .find(|entry| entry.id == entry_id);
                match entry {
                    Some(entry) => {
                        let source = entry.source_file.as_ref().and_then(|relative| {
                            let path = entry.plugin_dir.join(relative);
                            std::fs::read_to_string(&path).ok()
                        });
                        ok(
                            request_id,
                            params,
                            "renderer",
                            Value::Obj(vec![
                                ("id".into(), Value::Str(entry.id.clone())),
                                ("slot".into(), Value::Str(entry.slot.clone())),
                                ("order".into(), Value::Num(entry.order as f64)),
                                ("kind".into(), Value::Str(entry.kind.clone())),
                                ("title".into(), Value::Str(entry.title.clone())),
                                ("service".into(), Value::Str(entry.service.clone())),
                                ("method".into(), Value::Str(entry.method.clone())),
                                ("renderer".into(), Value::Str(entry.renderer.clone())),
                                (
                                    "source".into(),
                                    match source {
                                        Some(source_text) => Value::Str(source_text),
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
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let has_sidecar = assembly.sidecars.has(&plugin_id);
                let test_methods = [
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
                    .map(|(method, description)| {
                        let available = has_sidecar;
                        Value::Obj(vec![
                            ("method".into(), Value::Str(method.to_string())),
                            ("description".into(), Value::Str(description.to_string())),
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
                    request_id,
                    params,
                    "test",
                    Value::Obj(vec![
                        ("summary".into(), summary),
                        ("methods".into(), Value::Arr(results)),
                    ]),
                )
            }
            "core.config.get" => {
                let config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                ok(request_id, params, "config", config.get())
            }
            "core.config.set" => {
                let updates = params.clone();
                let mut config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.set(&updates) {
                    Ok(_) => ok(request_id, params, "saved", "ok"),
                    Err(e) => error_obj(request_id, "config_set", &e),
                }
            }
            "core.config.reset" => {
                let mut config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.reset() {
                    Ok(_) => ok(request_id, params, "reset", true),
                    Err(e) => error_obj(request_id, "config_reset", &e),
                }
            }
            "core.theme.colors.get" => {
                let config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let colors = config
                    .get()
                    .get("themeColors")
                    .cloned()
                    .unwrap_or(Value::Null);
                ok(request_id, params, "colors", colors)
            }
            "core.theme.colors.set" => {
                let light = params.get("light").cloned().unwrap_or(Value::Null);
                let dark = params.get("dark").cloned().unwrap_or(Value::Null);
                let mut config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let new_colors = Value::Obj(vec![("light".into(), light), ("dark".into(), dark)]);
                match config.set(&Value::Obj(vec![("themeColors".into(), new_colors)])) {
                    Ok(_) => ok(request_id, params, "saved", "ok"),
                    Err(e) => error_obj(request_id, "theme_colors_set", &e),
                }
            }
            "core.config.ns.list" => {
                let config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                let namespace_values: Vec<Value> = config
                    .all_ns()
                    .iter()
                    .map(|(plugin_id, value)| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(plugin_id.clone())),
                            ("config".into(), value.clone()),
                        ])
                    })
                    .collect();
                ok_arr(request_id, params, "namespaces", namespace_values)
            }
            "core.config.ns.get" => {
                let plugin_id = params_field_str(params, "plugin_id").unwrap_or_default();
                if plugin_id.is_empty() {
                    return err!("core.config.ns.get 需 plugin_id");
                }
                let config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                ok(
                    request_id,
                    params,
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
                            .filter(|(key, _)| *key != "plugin_id")
                            .map(|(key, value)| (key.clone(), value.clone()))
                            .collect(),
                    ),
                    other => other.clone(),
                };
                let mut config = match self.config.lock() {
                    Ok(config) => config,
                    Err(_) => return err!("配置管理器锁定失败"),
                };
                match config.set_ns(&plugin_id, &updates) {
                    Ok(_) => ok(request_id, params, "saved", true),
                    Err(e) => error_obj(request_id, "config_ns_set", &e),
                }
            }
            "core.log.list" => {
                let limit = params_field_u64(params, "limit").unwrap_or(100) as usize;
                let offset = params_field_u64(params, "offset").unwrap_or(0) as usize;
                let level = params_field_str(params, "level");
                let source = params_field_str(params, "source");
                let logger = match self.log_mgr.lock() {
                    Ok(logger) => logger,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                let entries = logger.list(limit, offset, level.as_deref(), source.as_deref());
                ok_arr(request_id, params, "entries", entries)
            }
            "core.log.export" => {
                let limit = params_field_u64(params, "limit").unwrap_or(1000) as usize;
                let logger = match self.log_mgr.lock() {
                    Ok(logger) => logger,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                match logger.export(limit) {
                    Ok(content) => ok(request_id, params, "content", content),
                    Err(e) => error_obj(request_id, "log_export", &e),
                }
            }
            "core.log.clear" => {
                let logger = match self.log_mgr.lock() {
                    Ok(logger) => logger,
                    Err(_) => return err!("日志管理器锁定失败"),
                };
                match logger.clear() {
                    Ok(_) => ok(request_id, params, "cleared", true),
                    Err(e) => error_obj(request_id, "log_clear", &e),
                }
            }
            "core.event.dispatch" => {
                let topic = params_field_str(params, "topic").unwrap_or_default();
                let payload = params.get("payload").cloned().unwrap_or(Value::Null);
                if topic.is_empty() {
                    return err!("core.event.dispatch 需 topic 字段");
                }
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let results = assembly.events.dispatch(
                    &topic,
                    &payload,
                    &assembly.sidecars,
                    &assembly.paused_plugins,
                );
                drop(assembly);
                ok(request_id, params, "dispatched", Value::Arr(results))
            }
            "core.plugin.service.list" => {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => return err!("装配引擎锁定失败"),
                };
                let services: Vec<Value> = assembly
                    .services
                    .list_all()
                    .iter()
                    .map(|service| {
                        Value::Obj(vec![
                            ("plugin_id".into(), Value::Str(service.plugin_id.clone())),
                            ("name".into(), Value::Str(service.name.clone())),
                            ("version".into(), Value::Str(service.version.clone())),
                            ("enabled".into(), Value::Bool(service.enabled)),
                        ])
                    })
                    .collect();
                drop(assembly);
                ok(request_id, params, "services", Value::Arr(services))
            }
            "core.plugin.service.resolve" => {
                let name = params_field_str(params, "name").unwrap_or_default();
                if name.is_empty() {
                    return err!("core.plugin.service.resolve 需 name 字段");
                }
                let found = {
                    let assembly = match self.assembly.lock() {
                        Ok(assembly) => assembly,
                        Err(_) => return err!("装配引擎锁定失败"),
                    };
                    assembly.services.resolve(&name).cloned()
                };
                match found {
                    Some(service) => {
                        let paused = {
                            let assembly = match self.assembly.lock() {
                                Ok(assembly) => assembly,
                                Err(_) => return err!("装配引擎锁定失败"),
                            };
                            assembly.is_paused(&service.plugin_id)
                        };
                        if paused {
                            return err!(&format!(
                                "服务 {} 的提供者 {} 已暂停",
                                name, service.plugin_id
                            ));
                        }
                        ok(
                            request_id,
                            params,
                            "service",
                            Value::Obj(vec![
                                ("plugin_id".into(), Value::Str(service.plugin_id.clone())),
                                ("name".into(), Value::Str(service.name.clone())),
                                ("version".into(), Value::Str(service.version.clone())),
                                ("enabled".into(), Value::Bool(service.enabled)),
                            ]),
                        )
                    }
                    None => err!(&format!("服务 {} 未找到", name)),
                }
            }
            "app_exit" => ok(request_id, params, "exit", true),
            "core.host.filesystem.read_text" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "read_text", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.read_bytes" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "read_bytes", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.write_text" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "write_text", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.write_bytes" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "write_bytes", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.delete" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "delete", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.list" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "list", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.metadata" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "metadata", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.compress" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "compress", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decompress" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decompress", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.compress_tar_gz" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "compress_tar_gz", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decompress_tar_gz" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decompress_tar_gz", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.encrypt" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "encrypt", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.filesystem.decrypt" => {
                let sandbox = match self.fs_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("文件系统沙箱锁定失败"),
                };
                match fs_invoke(&sandbox, "decrypt", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.shell.run" => {
                let sandbox = match self.shell_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("终端沙箱锁定失败"),
                };
                match shell_invoke(&sandbox, "run", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.screen.capture" => {
                let sandbox = match self.screen_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("屏幕沙箱锁定失败"),
                };
                match screen_invoke(&sandbox, "capture", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.screen.info" => {
                let sandbox = match self.screen_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("屏幕沙箱锁定失败"),
                };
                match screen_invoke(&sandbox, "info", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.device.list_audio_inputs" => {
                let sandbox = match self.device_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("设备沙箱锁定失败"),
                };
                match device_invoke(&sandbox, "list_audio_inputs", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.device.list_cameras" => {
                let sandbox = match self.device_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("设备沙箱锁定失败"),
                };
                match device_invoke(&sandbox, "list_cameras", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.hardware.summary" => {
                let sandbox = match self.hardware_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("硬件沙箱锁定失败"),
                };
                match hardware_invoke(&sandbox, "summary", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.list" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "list", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.get" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "get", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.control" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "control", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.host.home.control_batch" => {
                let sandbox = match self.home_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("家电沙箱锁定失败"),
                };
                match home_invoke(&sandbox, "control_batch", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.tools.list" => {
                let mut sandbox = match self.tools_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("工具沙箱锁定失败"),
                };
                match tools_invoke(&mut sandbox, "list", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            "core.tools.invoke" => {
                let mut sandbox = match self.tools_sandbox.lock() {
                    Ok(sandbox) => sandbox,
                    Err(_) => return err!("工具沙箱锁定失败"),
                };
                match tools_invoke(&mut sandbox, "invoke", params) {
                    Ok(value) => value,
                    Err(e) => err!(&e),
                }
            }
            _ => {
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.append("WARN", "rpc", &format!("unknown method: {}", method));
                }
                err!("未知方法：{method}")
            }
        }
    }
}

fn params_field_str(params: &Value, key: &str) -> Option<String> {
    params
        .get(key)
        .and_then(|value| value.as_str().map(|text| text.to_string()))
}

fn params_field_u64(params: &Value, key: &str) -> Option<u64> {
    params.get(key).and_then(|value| value.as_u64())
}

fn params_field_vec_str(params: &Value, key: &str) -> Vec<String> {
    match params.get(key) {
        Some(Value::Arr(items)) => items
            .iter()
            .filter_map(|item| item.as_str().map(|text| text.to_string()))
            .collect(),
        _ => vec![],
    }
}

fn params_field_i64(params: &Value, key: &str) -> Option<i64> {
    params.get(key).and_then(|value| match value {
        Value::Num(number) if number.fract() == 0.0 => Some(*number as i64),
        _ => None,
    })
}

fn params_tags(params: &Value) -> Vec<String> {
    match params.get("tags") {
        Some(Value::Arr(items)) => items
            .iter()
            .filter_map(|item| item.as_str().map(|text| text.to_string()))
            .collect(),
        _ => vec![],
    }
}

fn prompt_kind_str(kind: &crate::plugin_runtime::PromptKind) -> &'static str {
    use crate::plugin_runtime::PromptKind;
    match kind {
        PromptKind::System => "system",
        PromptKind::Role => "role",
        PromptKind::UserTemplate => "user_template",
    }
}

fn prompt_entry_to_value(prompt: &crate::plugin_runtime::PromptEntry) -> Value {
    Value::Obj(vec![
        ("plugin_id".into(), Value::Str(prompt.plugin_id.clone())),
        ("id".into(), Value::Str(prompt.id.clone())),
        ("name".into(), Value::Str(prompt.name.clone())),
        (
            "kind".into(),
            Value::Str(prompt_kind_str(&prompt.kind).to_string()),
        ),
        ("content".into(), Value::Str(prompt.content.clone())),
        (
            "tags".into(),
            Value::Arr(
                prompt
                    .tags
                    .iter()
                    .map(|tag| Value::Str(tag.clone()))
                    .collect(),
            ),
        ),
        ("enabled".into(), Value::Bool(prompt.enabled)),
        ("readonly".into(), Value::Bool(prompt.readonly)),
        ("created_at".into(), Value::Num(prompt.created_at as f64)),
    ])
}

fn prompt_backup_to_value(backup: &crate::plugin_runtime::PromptBackup) -> Value {
    Value::Obj(vec![
        ("backup_id".into(), Value::Num(backup.backup_id as f64)),
        ("entry".into(), prompt_entry_to_value(&backup.entry)),
        ("created_at".into(), Value::Num(backup.created_at as f64)),
    ])
}

fn snapshot_to_value(snapshot: &Snapshot) -> Value {
    Value::Obj(vec![
        (
            "snapshot_id".into(),
            Value::Num(snapshot.snapshot_id as f64),
        ),
        ("name".into(), Value::Str(snapshot.name.clone())),
        ("kind".into(), Value::Str(snapshot.kind.clone())),
        ("content".into(), Value::Str(snapshot.content.clone())),
        (
            "tags".into(),
            Value::Arr(
                snapshot
                    .tags
                    .iter()
                    .map(|tag| Value::Str(tag.clone()))
                    .collect(),
            ),
        ),
        ("enabled".into(), Value::Bool(snapshot.enabled)),
        ("readonly".into(), Value::Bool(snapshot.readonly)),
        ("created_at".into(), Value::Num(snapshot.created_at as f64)),
    ])
}

fn ok<V: Into<Value>>(request_id: Option<u64>, _params: &Value, key: &str, value: V) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("response".into())),
        (
            "request_id".into(),
            request_id
                .map(|id| Value::Num(id as f64))
                .unwrap_or(Value::Null),
        ),
        ("status".into(), Value::Str("ok".into())),
        (key.into(), value.into()),
    ])
}

fn ok_arr(request_id: Option<u64>, _params: &Value, key: &str, values: Vec<Value>) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("response".into())),
        (
            "request_id".into(),
            request_id
                .map(|id| Value::Num(id as f64))
                .unwrap_or(Value::Null),
        ),
        ("status".into(), Value::Str("ok".into())),
        (key.into(), Value::Arr(values)),
    ])
}

fn error_obj(request_id: Option<u64>, code: &str, message: &str) -> Value {
    Value::Obj(vec![
        ("type".into(), Value::Str("error".into())),
        (
            "request_id".into(),
            request_id
                .map(|id| Value::Num(id as f64))
                .unwrap_or(Value::Null),
        ),
        ("code".into(), Value::Str(code.to_string())),
        ("message".into(), Value::Str(message.to_string())),
    ])
}

pub fn err_line(message: &str) -> String {
    to_string(&error_obj(None, "stdio-error", message))
}

impl Session {
    #[allow(dead_code)]
    fn collect_topic_memory(&mut self, topic: &str, payload: &Value) -> Vec<Value> {
        let subscribers = {
            let assembly = match self.assembly.lock() {
                Ok(assembly) => assembly,
                Err(_) => return vec![],
            };
            assembly
                .events
                .match_topic(topic)
                .into_iter()
                .map(|subscriber| (subscriber.plugin_id.clone(), subscriber.method.clone()))
                .collect::<Vec<_>>()
        };
        if subscribers.is_empty() {
            return vec![];
        }
        for (subscriber_id, _) in &subscribers {
            if let Ok(assembly) = self.assembly.lock() {
                if assembly.sidecars.channels.contains_key(subscriber_id) {
                    let is_ready = assembly.sidecars.wait_ready(subscriber_id, 5000);
                    if !is_ready {
                        if let Ok(logger) = self.log_mgr.lock() {
                            logger.record(
                                "chat",
                                "WARN",
                                &format!("collect 等待 sidecar {subscriber_id} 就绪超时，本轮跳过"),
                            );
                        }
                    }
                }
            }
        }
        let soft_deadline = std::time::Instant::now() + std::time::Duration::from_secs(1);
        let mut results: Vec<Value> = vec![];
        for (subscriber_id, method) in subscribers {
            let paused = {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => continue,
                };
                assembly.is_paused(&subscriber_id)
            };
            if paused {
                continue;
            }
            let rpc_request_id = self.next_req;
            self.next_req += 1;
            let request = Value::Obj(vec![
                ("jsonrpc".into(), Value::Str("2.0".into())),
                ("method".into(), Value::Str(method.clone())),
                ("params".into(), payload.clone()),
                ("id".into(), Value::Num(rpc_request_id as f64)),
            ]);
            let request_json = to_string(&request);
            let (stdin_tx, _receiver, pending_id, last_response) = {
                let assembly = match self.assembly.lock() {
                    Ok(assembly) => assembly,
                    Err(_) => continue,
                };
                let channel = match assembly.sidecars.channels.get(&subscriber_id) {
                    Some(channel) => channel,
                    None => continue,
                };
                let stdin_tx = match channel.stdin_tx.clone() {
                    Some(stdin_tx) => stdin_tx,
                    None => continue,
                };
                (
                    stdin_tx,
                    channel.receiver.clone(),
                    channel.pending_id.clone(),
                    channel.last_response.clone(),
                )
            };
            {
                let mut pending = match pending_id.lock() {
                    Ok(pending) => pending,
                    Err(_) => continue,
                };
                *pending = Some(rpc_request_id);
            }
            if stdin_tx.send(request_json).is_err() {
                continue;
            }
            let mut found_result = false;
            for _ in 0..20 {
                if std::time::Instant::now() > soft_deadline {
                    break;
                }
                std::thread::sleep(std::time::Duration::from_millis(50));
                if let Ok(last) = last_response.lock() {
                    if let Some(response) = last.as_ref() {
                        if let Ok(value) = parse(response) {
                            if value.get("id").and_then(|id| id.as_u64()) == Some(rpc_request_id) {
                                if let Some(result) = value.get("result") {
                                    results.push(result.clone());
                                    found_result = true;
                                }
                                break;
                            }
                        }
                    }
                }
            }
            if !found_result {
                if let Ok(logger) = self.log_mgr.lock() {
                    logger.record(
                        "chat",
                        "WARN",
                        &format!("timeout sub={subscriber_id} topic={topic}"),
                    );
                }
            }
        }
        results
    }
    fn assemble_system_prompt(&mut self, _query: &str) -> String {
        let mut parts: Vec<String> = vec![];
        let role = {
            let config = match self.config.lock() {
                Ok(config) => config,
                Err(_) => return String::new(),
            };
            config
                .get()
                .get("role")
                .and_then(|value| value.as_str())
                .unwrap_or("")
                .to_string()
        };
        if !role.is_empty() {
            parts.push(format!("你是以下角色：\n{role}"));
        }
        let extra = {
            let config = match self.config.lock() {
                Ok(config) => config,
                Err(_) => return parts.join("\n\n"),
            };
            config
                .get()
                .get("system_prompt")
                .and_then(|value| value.as_str())
                .unwrap_or("")
                .to_string()
        };
        if !extra.is_empty() {
            parts.push(extra);
        }
        if let Ok(assembly) = self.assembly.lock() {
            let paused_plugins = &assembly.paused_plugins;
            for prompt in assembly.prompts.list() {
                if paused_plugins.contains(&prompt.plugin_id) {
                    continue;
                }
                if prompt.content.trim().is_empty() {
                    continue;
                }
                let section = match prompt.kind {
                    crate::plugin_runtime::PromptKind::System => {
                        if prompt.plugin_id == crate::plugin_runtime::HOST_BUILTIN_NS {
                            format!("【系统提示词·宿主】\n{}", prompt.content)
                        } else if prompt.readonly {
                            format!(
                                "【系统提示词·插件 {}】\n{}",
                                prompt.plugin_id, prompt.content
                            )
                        } else {
                            format!("【用户系统提示词】\n{}", prompt.content)
                        }
                    }
                    crate::plugin_runtime::PromptKind::Role => {
                        format!("【角色提示词】\n{}", prompt.content)
                    }
                    crate::plugin_runtime::PromptKind::UserTemplate => {
                        format!("【用户提示词模板】\n{}", prompt.content)
                    }
                };
                parts.push(section);
            }
        }
        parts.join("\n\n")
    }
    fn try_native_chat(
        &mut self,
        request_id: Option<u64>,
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
            let conversation_id = params_obj
                .get("conversation_id")
                .and_then(|value| value.as_str())
                .unwrap_or("default")
                .to_string();
            let text = params_obj
                .get("text")
                .and_then(|value| value.as_str())
                .unwrap_or("")
                .to_string();
            let recall_query = if !text.is_empty() {
                text.clone()
            } else {
                messages
                    .as_arr_ref()
                    .and_then(|items| {
                        items.iter().rev().find(|message| {
                            message.get("role").and_then(|value| value.as_str()) == Some("user")
                        })
                    })
                    .and_then(|message| {
                        message
                            .get("content")
                            .and_then(|value| value.as_str())
                            .map(|text| text.to_string())
                    })
                    .unwrap_or_default()
            };
            let system_prompt = self.assemble_system_prompt(&recall_query);
            let parse_rules = {
                let assembly = self.assembly.lock().unwrap_or_else(|p| p.into_inner());
                let paused_plugins = &assembly.paused_plugins;
                let mut rule_values: Vec<Value> = Vec::new();
                for parser in assembly.parsers.list() {
                    if paused_plugins.contains(&parser.plugin_id) {
                        continue;
                    }
                    if parser.kind.is_empty() {
                        continue;
                    }
                    rule_values.push(Value::Obj(vec![
                        ("kind".into(), Value::Str(parser.kind.clone())),
                        ("open".into(), Value::Str(parser.open.clone())),
                        ("close".into(), Value::Str(parser.close.clone())),
                        ("field".into(), Value::Str(parser.field.clone())),
                        ("pattern".into(), Value::Str(parser.pattern.clone())),
                        (
                            "strip_prefixes".into(),
                            Value::Arr(
                                parser
                                    .strip_prefixes
                                    .iter()
                                    .map(|prefix| Value::Str(prefix.clone()))
                                    .collect(),
                            ),
                        ),
                        ("replacement".into(), Value::Str(parser.replacement.clone())),
                    ]));
                }
                Value::Arr(rule_values)
            };
            let payload = Value::Obj(vec![
                ("messages".into(), messages),
                ("conversation_id".into(), Value::Str(conversation_id)),
                ("text".into(), Value::Str(text)),
                ("system_prompt".into(), Value::Str(system_prompt)),
                ("parse_rules".into(), parse_rules),
            ]);
            match self.chat.send(&payload) {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.result" {
            let result = match self.chat.result_get(params_obj) {
                Ok(value) => value,
                Err(e) => return Some(error_obj(request_id, "chat-native-error", e.as_str())),
            };
            if let Some(broadcast) = result.get("broadcast") {
                if !matches!(broadcast, Value::Null) {
                    if let Ok(assembly) = self.assembly.lock() {
                        let paused_plugins = assembly.paused_plugins.clone();
                        let delivered = assembly.events.dispatch(
                            "chat.responded",
                            broadcast,
                            &assembly.sidecars,
                            &paused_plugins,
                        );
                        if let Ok(logger) = self.log_mgr.lock() {
                            logger.record(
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
            Some(ok(request_id, params_full, "response", result))
        } else if plugin_id == "ai-chat" && method == "chat.history" {
            match self.chat.history(params_obj) {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.conversation_list" {
            match self.chat.conversation_list() {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.conversation_delete" {
            match self.chat.conversation_delete(params_obj) {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "ai-chat" && method == "chat.config.get" {
            Some(ok(
                request_id,
                params_full,
                "response",
                self.chat.config_get(),
            ))
        } else if plugin_id == "ai-chat" && method == "chat.config.set" {
            match self.chat.config_set(params_obj) {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else if plugin_id == "api-config" && method == "config.get" {
            Some(ok(
                request_id,
                params_full,
                "response",
                self.chat.config_get(),
            ))
        } else if plugin_id == "api-config" && method == "config.set" {
            match self.chat.config_set(params_obj) {
                Ok(value) => Some(ok(request_id, params_full, "response", value)),
                Err(e) => Some(error_obj(request_id, "chat-native-error", e.as_str())),
            }
        } else {
            None
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(temp_area: &str) -> Session {
        Session::new(temp_area)
    }

    #[test]
    fn legal_json_roundtrip_ping() {
        let mut session = session("");
        let message = session.handle_line(r#"{"request_id":7,"method":"ping"}"#);
        let outputs = session.dispatch(&message);
        assert_eq!(outputs.len(), 1);
        let value: Value = parse(&outputs[0].line).unwrap();
        assert_eq!(value.get("status").unwrap().as_str(), Some("ok"));
        assert_eq!(value.get("request_id").unwrap().as_u64(), Some(7));
    }

    #[test]
    fn fold_or_missing_handled_no_panic() {
        let mut session = session("");
        let outputs = session.dispatch(&session.handle_line(r#"{"request_id":1}"#));
        assert!(outputs[0].line.contains("\"error\""));
        let message = session.handle_line(r#"{"method":"register"}"#);
        let second_outputs = session.dispatch(&message);
        assert!(second_outputs[0].line.contains("\"error\""));
    }

    #[test]
    fn host_cmd_whitelist_drains_and_replies() {
        let temp_area = format!("host_cmd_{}", std::process::id());
        let mut session = session(&temp_area);
        session
            .config
            .lock()
            .unwrap()
            .set_ns("plug-a", &parse(r#"{"appName":"YoruPrism"}"#).unwrap())
            .unwrap();

        let (_input_tx, response_rx): (
            std::sync::mpsc::Sender<String>,
            std::sync::mpsc::Receiver<String>,
        ) = std::sync::mpsc::channel();
        let (stdin_tx, stdin_rx): (
            std::sync::mpsc::Sender<String>,
            std::sync::mpsc::Receiver<String>,
        ) = std::sync::mpsc::channel();
        let host_queue: Arc<std::sync::Mutex<std::collections::VecDeque<String>>> =
            Arc::new(std::sync::Mutex::new(std::collections::VecDeque::new()));
        {
            let mut queue = host_queue.lock().unwrap();
            queue.push_back(r#"{"host":true,"id":5,"method":"ping","params":{}}"#.into());
            queue.push_back(
                r#"{"host":true,"id":6,"method":"core.config.get","params":{"key":"appName"}}"#
                    .into(),
            );
            queue.push_back(r#"{"host":true,"id":7,"method":"nope.x","params":{}}"#.into());
        }
        let channel = crate::plugin_runtime::SidecarChannel {
            stdin_tx: Some(stdin_tx),
            receiver: Arc::new(std::sync::Mutex::new(response_rx)),
            host_cmds: host_queue,
            pending_id: Arc::new(std::sync::Mutex::new(None)),
            last_response: Arc::new(std::sync::Mutex::new(None)),
            exit_code: Arc::new(std::sync::Mutex::new(None)),
            ready: Arc::new(std::sync::Mutex::new(true)),
            consecutive_timeouts: Arc::new(std::sync::Mutex::new(0)),
        };
        session
            .assembly
            .lock()
            .unwrap()
            .sidecars
            .channels
            .insert("plug-a".into(), channel);

        session.drain_host_cmds();

        let reply1 = stdin_rx.try_recv().expect("响应1");
        assert!(reply1.contains("\"pong\":true"), "ping 响应: {reply1}");
        let reply2 = stdin_rx.try_recv().expect("响应2");
        assert!(
            reply2.contains("\"appName\""),
            "config.get 响应含值: {reply2}"
        );
        assert!(reply2.contains("YoruPrism"), "config.get 值: {reply2}");
        let reply3 = stdin_rx.try_recv().expect("响应3");
        assert!(
            reply3.contains("\"error\""),
            "未知宿主命令回 error: {reply3}"
        );
        assert!(stdin_rx.try_recv().is_err(), "不应有多余响应");

        let _ = std::fs::remove_dir_all(&temp_area);
    }

    #[test]
    fn unknown_fields_ignored() {
        let mut session = session("");
        let outputs = session.dispatch(
            &session.handle_line(r#"{"request_id":9,"method":"ping","extra":{"a":1},"also":"x"}"#),
        );
        let value: Value = parse(&outputs[0].line).unwrap();
        assert_eq!(
            value.get("status").unwrap().as_str(),
            Some("ok"),
            "未知字段忽略，请求照常处理"
        );
    }

    #[test]
    fn unknown_method_does_not_hang() {
        let mut session = session("");
        let outputs =
            session.dispatch(&session.handle_line(r#"{"request_id":2,"method":"no_such"}"#));
        assert_eq!(outputs.len(), 1);
        assert!(outputs[0].line.contains("\"error\""));
        let second_outputs =
            session.dispatch(&session.handle_line(r#"{"request_id":3,"method":"ping"}"#));
        assert!(second_outputs[0].line.contains("\"ok\""));
    }

    #[test]
    fn bad_line_does_not_kill_session() {
        let mut session = session("");
        let outputs = session.dispatch(&session.handle_line("{ not json"));
        assert!(outputs[0].line.contains("\"error\""));
        let second_outputs =
            session.dispatch(&session.handle_line(r#"{"request_id":5,"method":"ping"}"#));
        assert!(second_outputs[0].line.contains("\"ok\""));
    }

    #[test]
    fn blank_line_ignored() {
        let mut session = session("");
        assert_eq!(session.dispatch(&session.handle_line("   \n")).len(), 0);
    }

    #[test]
    fn not_object_rejected() {
        let mut session = session("");
        let outputs = session.dispatch(&session.handle_line("[1,2,3]"));
        assert!(outputs[0].line.contains("not-object"));
    }

    #[test]
    fn activate_deactivate_dispose_counts() {
        let mut session = session("");
        let activate_reply = session.dispatch(&session.handle_line(r#"{"method":"activate"}"#));
        assert!(activate_reply[0].line.contains("\"active\":1"));
        let pause_reply = session.dispatch(&session.handle_line(r#"{"method":"pause"}"#));
        assert!(pause_reply[0].line.contains("\"active\":1"));
        let resume_reply = session.dispatch(&session.handle_line(r#"{"method":"resume"}"#));
        assert!(resume_reply[0].line.contains("\"active\":1"));
        let deactivate_reply =
            session.dispatch(&session.handle_line(r#"{"method":"deactivate","params":{"n":1}}"#));
        assert!(deactivate_reply[0].line.contains("\"active\":0"));
        let dispose = session.dispatch(&session.handle_line(r#"{"method":"dispose"}"#));
        assert!(dispose[0].line.contains("\"active\":0"));
    }

    #[test]
    fn activation_id_unique_via_initialize_active() {
        let mut session = session("");
        let activate_reply = session.dispatch(&session.handle_line(r#"{"method":"activate"}"#));
        let second_activate_reply =
            session.dispatch(&session.handle_line(r#"{"method":"activate"}"#));
        assert!(activate_reply[0].line.contains("\"active\":1"));
        assert!(
            second_activate_reply[0].line.contains("\"active\":2"),
            "每次 activate 计数递增（宿主分配唯一）"
        );
    }

    #[test]
    fn sidecar_spawn_terminate() {
        let mut session = session("");
        let spawn_reply = session.dispatch(
            &session.handle_line(r#"{"method":"spawn_sidecar","params":{"name":"ocr"}}"#),
        );
        let value: Value = parse(&spawn_reply[0].line).unwrap();
        let id = value.get("sidecar_id").unwrap().as_u64().unwrap();
        assert!(id >= 1);
        let list_reply = session.dispatch(&session.handle_line(r#"{"method":"list_sidecars"}"#));
        assert!(list_reply[0].line.contains(&format!("\"id\":{id}")));
        let terminate_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"terminate_sidecar","params":{{"sidecar_id":{id}}}}}"#
        )));
        assert!(terminate_reply[0].line.contains("\"ok\""));
        let list_reply_after =
            session.dispatch(&session.handle_line(r#"{"method":"list_sidecars"}"#));
        assert!(
            list_reply_after[0].line.contains("\"running\":false"),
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
        let mut session = session(&dir);
        let save_reply = session.dispatch(&session.handle_line(r#"{"method":"snapshot_save","params":{"name":"n1","kind":"note","content":"hello","tags":["a","b"]}}"#));
        let value: Value = parse(&save_reply[0].line).unwrap();
        let id = value.get("snapshot_id").unwrap().as_u64().unwrap();
        assert!(id >= 1);
        // snapshot_get by id。
        let get_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"snapshot_get","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(get_reply[0].line.contains("\"hello\""));
        // restore by id。
        let restore_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"restore","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(restore_reply[0].line.contains("\"hello\""));
        // delete。
        let delete_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"snapshot_delete","params":{{"snapshot_id":{id}}}}}"#
        )));
        assert!(delete_reply[0].line.contains("\"deleted\":true"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn restore_by_id_not_latest() {
        let dir = std::env::temp_dir()
            .join("yoruprism_session_restore")
            .to_string_lossy()
            .into_owned();
        let _ = std::fs::create_dir_all(&dir);
        let mut session = session(&dir);
        let save_reply = session.dispatch(
            &session.handle_line(r#"{"method":"snapshot_save","params":{"content":"first"}}"#),
        );
        let fid = parse(&save_reply[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        let second_save_reply = session.dispatch(
            &session.handle_line(r#"{"method":"snapshot_save","params":{"content":"second"}}"#),
        );
        let sid = parse(&second_save_reply[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        assert!(sid > fid, "多次覆盖生成多个可区分快照");
        let restore_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"restore","params":{{"snapshot_id":{fid}}}}}"#
        )));
        assert!(
            restore_reply[0].line.contains("\"first\""),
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
        let mut session = session(&dir);
        session.dispatch(&session.handle_line(r#"{"method":"activate"}"#));
        session.dispatch(&session.handle_line(r#"{"method":"activate"}"#));
        session
            .dispatch(&session.handle_line(r#"{"method":"spawn_sidecar","params":{"name":"w"}}"#));
        let snapshot_reply = session.dispatch(
            &session.handle_line(r#"{"method":"snapshot_save","params":{"content":"kept"}}"#),
        );
        let sid = parse(&snapshot_reply[0].line)
            .unwrap()
            .get("snapshot_id")
            .unwrap()
            .as_u64()
            .unwrap();
        let reset_reply = session.dispatch(&session.handle_line(r#"{"method":"reset"}"#));
        assert!(reset_reply[0].line.contains("\"reset\":true"));
        let health_reply = session.dispatch(&session.handle_line(r#"{"method":"health"}"#));
        assert!(
            health_reply[0].line.contains("\"active\":0"),
            "reset 后激活清空"
        );
        assert!(
            health_reply[0].line.contains("\"snapshot_count\":1"),
            "持久化快照保留"
        );
        let get_reply = session.dispatch(&session.handle_line(&format!(
            r#"{{"method":"snapshot_get","params":{{"snapshot_id":{sid}}}}}"#
        )));
        assert!(get_reply[0].line.contains("\"kept\""));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn session_survives_burst_of_garbage() {
        let mut session = session("");
        for line in [
            "{ not json",
            "[1,2,3]",
            "42",
            r#"{"method":"no_such"}"#,
            "{",
            "{\"request_id\":1}",
        ] {
            let outputs = session.dispatch(&session.handle_line(line));
            assert!(!outputs.is_empty());
            assert!(
                outputs[0].line.contains("\"error\""),
                "坏输入应回 error: {line}"
            );
        }
        let ping_reply = session.dispatch(&session.handle_line(r#"{"method":"ping"}"#));
        assert!(ping_reply[0].line.contains("\"ok\""));
    }
}
