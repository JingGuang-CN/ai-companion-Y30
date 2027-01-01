//! 原生对话引擎（浅耦合进宿主，参照 K70 耦合法）。
//!
//! 目的：把「对话核心 + API 配置」从 Python sidecar 浅耦合进宿主，根除
//! 「思考转圈→未响应」的卡死。
//!
//! 关键设计：
//! - `chat.send` **立即返回 `{job_id}`**，不在 RPC 线程里等模型——模型调用放
//!   `std::thread` 后台线程，结果存入 job 表，前端用 `chat.result` 轮询拿回。
//!   这绕开了两层同步阻塞（宿主 worker 串行 + Tauri 主线程同步 core_call）。
//! - 路由/降级/Key轮换刷入宿主原生实现（多上游依次尝试 + OpenAI/Claude 双格式）。
//! - 配置沿用既有一处明文 JSON：`{plugins_dir}/api-config/config.json`，与
//!   api-config 插件共用同一文件（SI 页面看到的配置即本引擎所用）。密钥读取时掩码。
//! - 对话历史沿用 `{plugins_dir}/ai-chat/conversations.json`，与旧数据兼容。
//!   保存语义（发送即落盘改版）：用户消息在 `chat.send` 入口即持久化——模型调用
//!   失败不再整轮蒸发；AI 回复在 job 成功后单独落盘。每条消息带 `id`（存量旧消息
//!   由读取路径补确定性派生 id）；历史写入走互斥锁 + tmp/rename 原子写。
//!
//! 内存态（area 为空）时全部落在临时目录，可离线单测。

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::json::{parse, to_string, Value};
use crate::plugin_runtime::{wait_sidecar_ready, EventSubscription, SidecarChannel};
use crate::tools::ToolSandbox;

/// Agent 循环单次任务最大轮数（防止模型反复发 tool_calls 死循环）。
const MAX_AGENT_ROUNDS: usize = 6;
/// 工具返回结果回填给模型的最大字符数（对齐 K70 tool_output_limit，防 token 爆）。
const TOOL_OUTPUT_LIMIT: usize = 6000;
/// 模型上下文窗口上限（条数 / 字符数）：上下文由后端从 conversations.json 装配
/// （唯一权威），必须截尾防长对话 token 线性膨胀。超限从最旧开始丢弃。
const CTX_MAX_MESSAGES: usize = 80;
const CTX_MAX_CHARS: usize = 24_000;

/// 截断字符串（对齐 K70：超大工具输出回填保护）。
fn truncate(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        let mut out: String = s.chars().take(max).collect();
        out.push_str("…(已截断)");
        out
    }
}

/// 把 Agent 工具调用审计追加持久化到 <data_dir>/agent_audit.json（对齐 K70，
/// 供「AI 调用审查器」离线查询模型到底动过哪些能力）。保留最近 500 条。
fn save_agent_audit(data_dir: &str, new_entries: &[String]) {
    use std::io::Write as _;
    use std::time::{SystemTime, UNIX_EPOCH};
    if new_entries.is_empty() {
        return;
    }
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let dir = std::path::Path::new(data_dir);
    let path = dir.join("agent_audit.json");
    let mut arr: Vec<Value> = Vec::new();
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(Value::Arr(existing)) = parse(&raw) {
            arr = existing;
        }
    }
    for e in new_entries {
        arr.push(Value::Obj(vec![
            ("ts".into(), Value::Num(now as f64)),
            ("call".into(), Value::Str(e.clone())),
        ]));
    }
    if arr.len() > 500 {
        let keep_from = arr.len() - 500;
        arr.drain(..keep_from);
    }
    let mut json = to_string(&Value::Arr(arr));
    json.push('\n');
    let _ = std::fs::create_dir_all(dir);
    let tmp = path.with_extension("json.tmp");
    if let Ok(mut f) = std::fs::File::create(&tmp) {
        let _ = f.write_all(json.as_bytes());
        let _ = f.flush();
        let _ = std::fs::rename(&tmp, &path);
    } else {
        let _ = std::fs::write(&path, json);
    }
}

// ─── 常量 ──────────────────────────────────────────────────────────────────

/// 消息 id 的进程级序号（与毫秒时间戳组合保证全进程唯一）。
static MSG_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

/// 密钥掩码占位符（与 api-config 插件一致）。
const MASK: &str = "****";
/// 模型请求最长等待（与原有 router timeout_secs 对齐）。
const DEFAULT_TIMEOUT_SECS: u64 = 120;

// ─── Job 状态 ──────────────────────────────────────────────────────────────

#[derive(Debug, Clone)]
pub enum JobStatus {
    Pending,
    Running,
    Done,
    Error,
}

#[derive(Debug)]
struct JobState {
    status: JobStatus,
    content: String,
    model: String,
    usage: Value,
    error: String,
    /// 完成后的广播载荷（非空即需在 worker 层广播 chat.responded）。
    conversation_id: String,
    action: Option<String>,
    thought: Option<String>,
    raw: String,
    /// 宿主 parses（delimited）摘除出的结构化块：field/open/close/pattern/raw。
    /// 判识权归宿主：订阅插件直接消费这些块落库，不再自行扫描全文、不再自创正则。
    blocks: Vec<Value>,
    broadcast_done: bool,
    /// Agent 工具调用审计（「AI 调用审查器」查询：模型动了哪些能力）。
    audit: Vec<String>,
    /// 发送时装配的系统提示词（合并窗口批回复时取批内首个 job 的值）。
    system_prompt: String,
    /// 发送时注入的活跃解析规则（批回复时取批内首个 job 的值）。
    parse_rules: Vec<ChatRule>,
    /// 本条用户消息正文（订阅 chat.responded 的插件——如向量记忆——需要它组装记忆）。
    user_text: String,
}

/// 调度队列条目：一次 send 一条，同会话的相邻条目在合并窗口内并入同批。
#[derive(Debug)]
struct PendingBatch {
    conversation_id: String,
    job_ids: Vec<String>,
}

/// 活跃的回复解析规则（插件经 manifest parses 声明，session 层过滤暂停插件后注入）。
/// 宿主 parse 引擎只实现这几类通用机制，不认识任何具体协议符号——（动作）/【内心】/
/// 状态区等语义的所有权在声明它们的插件（如 ai-diary）。
#[derive(Debug, Clone)]
struct ChatRule {
    /// wrapped（独立成行成对包裹）| inline（正文内联摘除）| section_split（状态区分隔符）
    kind: String,
    open: String,
    close: String,
    /// 命中内容归入的字段（action / thought；其余字段名仅注册声明、不执行）
    field: String,
    /// section_split 的分隔符（如 "----"）
    pattern: String,
    strip_prefixes: Vec<String>,
    /// delimited 规则：摘除片段后原位放置的文案（空 = 纯删除）
    replacement: String,
}

fn rules_from_json(v: &Value) -> Vec<ChatRule> {
    let mut out: Vec<ChatRule> = Vec::new();
    if let Some(items) = v.as_arr_ref() {
        for it in items {
            let g = |k: &str| it.get(k).and_then(|x| x.as_str()).unwrap_or("").to_string();
            let prefixes = it
                .get("strip_prefixes")
                .and_then(|x| x.as_arr_ref())
                .map(|a| {
                    a.iter()
                        .filter_map(|s| s.as_str().map(|z| z.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            let replacement = it
                .get("replacement")
                .and_then(|x| x.as_str())
                .unwrap_or("")
                .to_string();
            out.push(ChatRule {
                kind: g("kind"),
                open: g("open"),
                close: g("close"),
                field: g("field"),
                pattern: g("pattern"),
                strip_prefixes: prefixes,
                replacement,
            });
        }
    }
    out
}

/// 依宿主 parses 声明（delimited）从模型原文里收集命中的结构化块。
/// 判识权归宿主：插件不再自行扫描全文，而是直接消费这些块。
/// 每块携带 manifest 下发的 pattern，插件用它解析块内字段（不自创协议）。
fn collect_delimited_blocks(text: &str, rules: &[ChatRule]) -> Vec<Value> {
    let mut out: Vec<Value> = Vec::new();
    for rule in rules.iter().filter(|r| r.kind == "delimited") {
        if rule.open.is_empty() || rule.close.is_empty() {
            continue;
        }
        let src = text;
        let mut pos = 0usize;
        loop {
            let Some(s_rel) = src[pos..].find(&rule.open) else { break };
            let s = pos + s_rel;
            let after = s + rule.open.len();
            let Some(e_rel) = src[after..].find(&rule.close) else { break };
            let inner_end = after + e_rel;
            let block_end = inner_end + rule.close.len();
            let raw = src[s..block_end].to_string();
            out.push(Value::Obj(vec![
                ("field".into(), Value::Str(rule.field.clone())),
                ("open".into(), Value::Str(rule.open.clone())),
                ("close".into(), Value::Str(rule.close.clone())),
                ("pattern".into(), Value::Str(rule.pattern.clone())),
                ("raw".into(), Value::Str(raw)),
            ]));
            pos = block_end;
        }
    }
    out
}

/// 字段写入语义：wrapped 动作多条以「；」累积；wrapped 内心后写覆盖；inline 一律只取首个。
#[derive(Debug, Clone, Copy, PartialEq)]
enum AssignMode {
    Accumulate,
    Overwrite,
    IfNone,
}

fn assign_field(
    field: &str,
    val: String,
    mode: AssignMode,
    action: &mut Option<String>,
    thought: &mut Option<String>,
) {
    if val.trim().is_empty() {
        return;
    }
    match field {
        "action" => match mode {
            AssignMode::Accumulate => match action {
                None => *action = Some(val),
                Some(ex) => *ex = format!("{ex}；{val}"),
            },
            AssignMode::Overwrite => *action = Some(val),
            AssignMode::IfNone => {
                if action.is_none() {
                    *action = Some(val);
                }
            }
        },
        "thought" => match mode {
            AssignMode::Accumulate => *thought = Some(val),
            AssignMode::Overwrite => *thought = Some(val),
            AssignMode::IfNone => {
                if thought.is_none() {
                    *thought = Some(val);
                }
            }
        },
        _ => {}
    }
}

/// 合并窗口长度：随机 2.5~5.0s（真人不会逐条秒回；窗口期内同会话连发并入一批）。
const MERGE_WINDOW_MIN_MS: u64 = 2500;
const MERGE_WINDOW_SPAN_MS: u64 = 2500;

/// 批处理生命周期诊断日志（{area}/logs/chat_batch.log）。曾因 worker panic 无任何
/// 痕迹、只能靠盲猜排查（全角括号字节切片崩溃 → 前端永久「正在思考」），此处
/// 逐批记录开始/结束/异常。追加写，失败静默（诊断日志不阻塞业务）。
fn log_batch_event(area: &str, event: &str, detail: &str) {
    use std::io::Write as _;
    let dir = std::path::Path::new(area).join("logs");
    if std::fs::create_dir_all(&dir).is_err() {
        return;
    }
    let ts = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    let detail = detail.replace(['\n', '\r', '\t'], " ");
    let line = format!("{ts}\t{event}\t{detail}\n");
    if let Ok(mut f) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(dir.join("chat_batch.log"))
    {
        let _ = f.write_all(line.as_bytes());
    }
}

/// 把 panic 载荷转成可读消息。
fn panic_message(p: &Box<dyn std::any::Any + Send>) -> String {
    if let Some(s) = p.downcast_ref::<&str>() {
        (*s).to_string()
    } else if let Some(s) = p.downcast_ref::<String>() {
        s.clone()
    } else {
        "未知 panic".to_string()
    }
}

// ─── 引擎 ──────────────────────────────────────────────────────────────────

/// 后台召回装配器（用户所选修复方案一落地）。
///
/// 把「系统召回 collect」从 `chat.send` 的 RPC 线程同步路径拆出：宿主在装配/热重载
/// 后把插件 sidecar 通道、事件订阅、暂停集合的**最小共享快照**刷进来；ChatEngine 的
/// 后台 worker 线程在真正调模型前用它向订阅 `system/combined` 的插件做向量召回。
/// 全程限时降级、失败返回空串，因而 RPC 线程不再等待插件 -> 消除「发送后窗口短暂
/// 未响应」，同时不丢失原有召回语义（取值字段与宿主 collect_topic_memory 一致）。
///
/// 线程安全边界：字段均为 Arc<Mutex<…>>，`SidecarChannel` 各字段是 Arc/sender，浅
/// 共享与宿主同一底层通道；不触碰 AssemblyEngine（含非 Send 的 Lua），可安全跨线程。
#[derive(Debug)]
pub struct ChatCollector {
    /// plugin_id -> sidecar 通道（浅共享，与宿主同一底层通道）。
    channels: Arc<Mutex<HashMap<String, SidecarChannel>>>,
    /// 事件总线订阅快照（plugin_id, topic, method）。
    subs: Arc<Mutex<Vec<EventSubscription>>>,
    /// 暂停插件集合（与宿主 `paused_plugins` 一致的快照）。
    paused: Arc<Mutex<HashSet<String>>>,
    /// 独立 id 空间（高位起始）：避免与宿主 RPC 线程争用同一通道时的响应匹配串扰。
    next_id: AtomicU64,
}

impl Default for ChatCollector {
    fn default() -> Self {
        Self {
            channels: Arc::new(Mutex::new(HashMap::new())),
            subs: Arc::new(Mutex::new(Vec::new())),
            paused: Arc::new(Mutex::new(HashSet::new())),
            next_id: AtomicU64::new(1 << 40),
        }
    }
}

impl ChatCollector {
    pub fn new() -> Self {
        Self::default()
    }

    /// 宿主装配/热重载后刷新最小共享快照（克隆通道，浅共享底层）。
    pub fn refresh(&self, channels: HashMap<String, SidecarChannel>, subs: Vec<EventSubscription>, paused: HashSet<String>) {
        if let Ok(mut c) = self.channels.lock() { *c = channels; }
        if let Ok(mut s) = self.subs.lock() { *s = subs; }
        if let Ok(mut p) = self.paused.lock() { *p = paused; }
    }

    /// 是否有可用的共享订阅（无则跳过，避免空网点）。
    pub fn has_subscribers(&self) -> bool {
        self.subs.lock().map(|s| !s.is_empty()).unwrap_or(false)
    }

    /// 后台线程：向`topic`匹配、未暂停的订阅者做 collect（复刻宿主 collect_topic_memory
    /// 的请求语义），限时降级。返回各订阅者 result 的集合，供调用方按原字段取值。
    pub fn collect(&self, topic: &str, query: &str) -> Vec<Value> {
        let (subs, paused) = {
            let s = self.subs.lock().unwrap_or_else(|p| p.into_inner());
            let p = self.paused.lock().unwrap_or_else(|p| p.into_inner());
            (s.clone(), p.clone())
        };
        let mut targets: Vec<(String, String)> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        for sub in &subs {
            if paused.contains(&sub.plugin_id) { continue; }
            if !event_topic_match(&sub.topic, topic) { continue; }
            if seen.insert(sub.plugin_id.clone()) {
                targets.push((sub.plugin_id.clone(), sub.method.clone()));
            }
        }
        if targets.is_empty() || query.trim().is_empty() {
            return Vec::new();
        }
        let mut handles: Vec<thread::JoinHandle<Option<Value>>> = Vec::new();
        for (pid, method) in targets {
            let channels = self.channels.clone();
            let query = query.to_string();
            let topic = topic.to_string();
            let pid2 = pid.clone();
            let method2 = method.clone();
            let req_id = self.next_id.fetch_add(1, Ordering::Relaxed);
            handles.push(thread::spawn(move || {
                let channel = {
                    let ch = channels.lock().unwrap_or_else(|p| p.into_inner());
                    ch.get(&pid2).map(|c| c.clone())
                };
                let Some(ch) = channel else { return None; };
                // 未就绪限时等待；超时降级跳过（后台线程，不阻塞 UI、不阻塞 RPC）。
                if !wait_sidecar_ready(&ch.ready, 2000) { return None; }
                let tx = match ch.stdin_tx.as_ref() { Some(t) => t.clone(), None => return None };
                let params = Value::Obj(vec![("query".into(), Value::Str(query.clone()))]);
                let req = Value::Obj(vec![
                    ("jsonrpc".into(), Value::Str("2.0".into())),
                    ("method".into(), Value::Str(method2.clone())),
                    ("params".into(), params),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("id".into(), Value::Num(req_id as f64)),
                ]);
                if tx.send(to_string(&req)).is_err() { return None; }
                // 轮询 last_response（stdout 读取线程写出），按 id 过滤，限时 1200ms。
                let deadline = Instant::now() + Duration::from_millis(1200);
                loop {
                    if let Ok(g) = ch.last_response.lock() {
                        if let Some(line) = g.as_ref() {
                            if let Ok(v) = parse(line) {
                                if v.get("id").and_then(|x| x.as_u64()) == Some(req_id) {
                                    return v.get("result").and_then(|r| Some(r.clone()));
                                }
                            }
                        }
                    }
                    if Instant::now() >= deadline { return None; }
                    thread::sleep(Duration::from_millis(30));
                }
            }));
        }
        let mut out: Vec<Value> = Vec::new();
        for h in handles {
            if let Ok(Some(r)) = h.join() { out.push(r); }
        }
        out
    }
}

/// 事件总线 topic 匹配（精确，或 `topic:*` 前缀通配），对齐宿主 EventBus::match_topic。
fn event_topic_match(sub_topic: &str, topic: &str) -> bool {
    if sub_topic == topic { return true; }
    if let Some(prefix) = sub_topic.strip_suffix(":*") {
        return topic.starts_with(prefix);
    }
    false
}

#[derive(Debug)]
pub struct ChatEngine {
    /// 宿主 area（plugins_dir = <area>/plugins）。
    area: String,
    /// 召回装配器：宿主装配/热重载后注入最小共享快照，
    /// 后台 worker 在调模型前用它做 collect（消除 RPC 线程装配阻塞）。
    assemble: Arc<ChatCollector>,
    jobs: Arc<Mutex<HashMap<String, JobState>>>,
    next_job: std::sync::atomic::AtomicU64,
    /// Agent 工具沙箱：AI 经 function calling 真实调用的宿主级工具。
    tools: Arc<Mutex<ToolSandbox>>,
    /// conversations.json 读写锁：所有「load→改→写」序列必须持锁。此前保存被
    /// 前端「发一句等一句」的串行节奏掩盖；改为发送即落盘后，RPC 线程与后台
    /// job 线程会真实并发写历史，无锁即丢更新（后写者整文件覆盖前写者）。
    hist_lock: Arc<Mutex<()>>,
    /// 调度队列：待回复批次 + 唤醒信号。chat.send 只入队，由常驻 worker
    /// 经合并窗口批处理——用户可连续发送（N:N 前置），AI 每窗口至多回一次。
    pending: Arc<(Mutex<Vec<PendingBatch>>, Condvar)>,
}

impl ChatEngine {
    pub fn new(area: &str) -> Self {
        let engine = Self {
            area: area.to_string(),
            assemble: Arc::new(ChatCollector::new()),
            jobs: Arc::new(Mutex::new(HashMap::new())),
            next_job: std::sync::atomic::AtomicU64::new(1),
            tools: Arc::new(Mutex::new(ToolSandbox::new())),
            hist_lock: Arc::new(Mutex::new(())),
            pending: Arc::new((Mutex::new(Vec::new()), Condvar::new())),
        };
        engine.spawn_worker();
        engine
    }

    /// 宿主装配/热重载后调用：把插件 sidecar 通道、订阅、暂停集合的最小共享快照
    /// 刷给内部召回装配器。线程安全，可随时调用（后台 worker 使用最新快照）。
    pub fn set_assembler_view(
        &self,
        channels: HashMap<String, SidecarChannel>,
        subs: Vec<EventSubscription>,
        paused: HashSet<String>,
    ) {
        self.assemble.refresh(channels, subs, paused);
    }

    // ── 路径 ────────────────────────────────────────────────────────────────
    fn config_path(&self) -> PathBuf {
        // K70/Y20 契约：共享配置落位 {area}/api-config/config.json——即 api-config
        // 插件 `--data-dir {DATA_DIR}/api-config` 与 ai-chat sidecar
        // `data_dir.parent/api-config/config.json` 读取的同一份明文 JSON。
        // 曾误用 plugins/api-config/config.json，导致「页面保存、对话读取各看各的文件」，
        // 保存后前端回读不到、通道在页面上消失（保存方式怪异、数据两处分裂）。
        PathBuf::from(&self.area).join("api-config").join("config.json")
    }

    fn conversations_path_of(area: &str) -> PathBuf {
        PathBuf::from(area)
            .join("plugins")
            .join("ai-chat")
            .join("conversations.json")
    }

    // ── 配置 ────────────────────────────────────────────────────────────────

    fn load_config(&self) -> Value {
        let p = self.config_path();
        match std::fs::read_to_string(&p) {
            Ok(s) => parse(&s).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        }
    }

    fn save_config(&self, cfg: &Value) -> Result<(), String> {
        let p = self.config_path();
        if let Some(dir) = p.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        std::fs::write(&p, to_string(cfg))
            .map_err(|e| format!("保存配置失败: {e}"))
    }

    /// P herramienta: 对 channels 里的 api_key / fallback_keys 掩码。
    fn mask_channels(channels: &Value) -> Value {
        let mut out: Vec<(String, Value)> = Vec::new();
        if let Value::Obj(fields) = channels {
            for (cname, chan) in fields {
                let mut chan_out = Vec::new();
                if let Value::Obj(chan_fields) = chan {
                    for (k, v) in chan_fields {
                        let nv = if k == "upstreams" {
                            let mut ups = Vec::new();
                            if let Value::Arr(items) = v {
                                for it in items {
                                    let mut u = Vec::new();
                                    if let Value::Obj(uf) = it {
                                        for (uk, uv) in uf {
                                            let masked = match uk.as_str() {
                                                "api_key" => {
                                                    if uv.as_str().map(|s| !s.is_empty()).unwrap_or(false) {
                                                        Value::Str(MASK.to_string())
                                                    } else {
                                                        Value::Str(String::new())
                                                    }
                                                }
                                                "fallback_keys" => {
                                                    let mut fb = Vec::new();
                                                    if let Value::Arr(ks) = uv {
                                                        for kv in ks {
                                                            if kv.as_str().map(|s| !s.is_empty()).unwrap_or(false) {
                                                                fb.push(Value::Str(MASK.to_string()));
                                                            } else {
                                                                fb.push(Value::Str(String::new()));
                                                            }
                                                        }
                                                    }
                                                    Value::Arr(fb)
                                                }
                                                _ => uv.clone(),
                                            };
                                            u.push((uk.clone(), masked));
                                        }
                                    }
                                    ups.push(Value::Obj(u));
                                }
                            }
                            Value::Arr(ups)
                        } else {
                            v.clone()
                        };
                        chan_out.push((k.clone(), nv));
                    }
                }
                out.push((cname.clone(), Value::Obj(chan_out)));
            }
        }
        Value::Obj(out)
    }

    /// 前端回传掩码或空值时，沿用已保存真实值。
    fn is_masked(v: &Value) -> bool {
        match v {
            Value::Str(s) => s.is_empty() || s == MASK,
            Value::Null => true,
            _ => false,
        }
    }

    /// 合并 channels：逐通道/逐上游，空列表视为未改动，掩码 key 不覆盖。
    fn merge_channels(target: &Value, updates: &Value) -> Value {
        let mut merged_channels: Vec<(String, Value)> = Vec::new();
        let mut t_map: HashMap<String, Value> = HashMap::new();
        if let Value::Obj(fields) = target {
            for (k, v) in fields {
                t_map.insert(k.clone(), v.clone());
            }
        }
        if let Value::Obj(up_fields) = updates {
            for (cname, chan_upd) in up_fields {
                let cur = t_map.get(cname).cloned().unwrap_or(Value::Obj(vec![
                    ("upstreams".into(), Value::Arr(vec![])),
                    ("fallback_to_chat".into(), Value::Bool(true)),
                ]));
                let mut out_chan: Vec<(String, Value)> = Vec::new();
                if let Value::Obj(cur_fields) = &cur {
                    for (k, v) in cur_fields {
                        let nv = match k.as_str() {
                            "upstreams" => {
                                let incoming = chan_upd.get("upstreams");
                                match incoming {
                                    Some(Value::Arr(incoming_list)) if !incoming_list.is_empty() => {
                                        let mut existing: Vec<(String, Value)> = Vec::new();
                                        if let Value::Arr(ef) = v {
                                            existing = match ef.iter().next() {
                                                Some(Value::Obj(e0)) => e0.clone(),
                                                _ => vec![],
                                            };
                                        }
                                        // 逐上游合并
                                        let mut merged: Vec<Value> = Vec::new();
                                        for (i, inc) in incoming_list.iter().enumerate() {
                                            let prev: Vec<(String, Value)> = existing.clone();
                                            let mut nu: HashMap<String, Value> = HashMap::new();
                                            for (pk, pv) in &prev {
                                                nu.insert(pk.clone(), pv.clone());
                                            }
                                            if let Value::Obj(inc_fields) = inc {
                                                for (ik, iv) in inc_fields {
                                                    if ik == "api_key" && Self::is_masked(iv) {
                                                        // 沿用已有的 key
                                                        continue;
                                                    }
                                                    if ik == "fallback_keys" {
                                                        let mut fb: Vec<Value> = Vec::new();
                                                        if let Value::Arr(iks) = iv {
                                                            for (_j, kv) in iks.iter().enumerate() {
                                                                let prev_fb = match &prev[i] {
                                                                    _ => Value::Null,
                                                                };
                                                                let _ = prev_fb;
                                                                if Self::is_masked(kv) {
                                                                    fb.push(Value::Str(MASK.to_string()));
                                                                } else {
                                                                    fb.push(kv.clone());
                                                                }
                                                            }
                                                        }
                                                        nu.insert(ik.clone(), Value::Arr(fb));
                                                    } else {
                                                        nu.insert(ik.clone(), iv.clone());
                                                    }
                                                }
                                            }
                                            merged.push(Value::Obj(nu.into_iter().collect()));
                                        }
                                        Value::Arr(merged)
                                    }
                                    _ => v.clone(),
                                }
                            }
                            "fallback_to_chat" => {
                                if let Some(f) = chan_upd.get("fallback_to_chat") {
                                    if f.as_bool().is_some() {
                                        f.clone()
                                    } else {
                                        v.clone()
                                    }
                                } else {
                                    v.clone()
                                }
                            }
                            _ => v.clone(),
                        };
                        out_chan.push((k.clone(), nv));
                    }
                }
                merged_channels.push((cname.clone(), Value::Obj(out_chan)));
            }
        }
        // 补回 updates 未覆盖的既有通道
        for (k, v) in t_map {
            if !merged_channels.iter().any(|(ck, _)| ck == &k) {
                merged_channels.push((k.clone(), v));
            }
        }
        Value::Obj(merged_channels)
    }

    fn provider_presets(_cfg: &Value) -> Value {
        let presets = [
            ("deepseek", "DeepSeek", "https://api.deepseek.com", "deepseek-chat"),
            ("openai", "OpenAI", "https://api.openai.com", "gpt-4o-mini"),
            ("zhipu", "智谱", "https://open.bigmodel.cn/api/paas", "glm-4-flash"),
            ("qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"),
            ("moonshot", "Moonshot", "https://api.moonshot.cn", "moonshot-v1-8k"),
            ("claude", "Claude", "https://api.anthropic.com", "claude-3-5-sonnet-latest"),
        ];
        let arr: Vec<Value> = presets
            .iter()
            .map(|(id, label, base, model)| {
                Value::Obj(vec![
                    ("id".into(), Value::Str(id.to_string())),
                    ("label".into(), Value::Str(label.to_string())),
                    ("base_url".into(), Value::Str(base.to_string())),
                    ("chat_path".into(), Value::Str("/chat/completions".to_string())),
                    ("default_model".into(), Value::Str(model.to_string())),
                    ("auth_header".into(), Value::Str("Authorization".to_string())),
                    ("auth_prefix".into(), Value::Str("Bearer ".to_string())),
                    ("supports_tools".into(), Value::Bool(true)),
                ])
            })
            .collect();
        Value::Arr(arr)
    }

    // ── 对外：配置 RPC ───────────────────────────────────────────────────────

    /// chat.config.get —— 掩码后返回（含 presets）。
    pub fn config_get(&self) -> Value {
        let mut cfg = self.load_config();
        // 结构化默认兜底
        let mut obj = if let Value::Obj(fields) = &cfg {
            fields.clone()
        } else {
            vec![]
        };
        let channels = obj
            .iter()
            .find(|(k, _)| k == "channels")
            .map(|(_, v)| v.clone())
            .unwrap_or(Value::Obj(vec![]));
        let masked = Self::mask_channels(&channels);
        if let Some(slot) = obj.iter_mut().find(|(k, _)| k == "channels") {
            slot.1 = masked;
        } else {
            obj.push(("channels".into(), masked));
        }
        obj.retain(|(k, _)| k != "providers" || false); // providers 由 presets 提供
        cfg = Value::Obj(obj);
        let mut fields = if let Value::Obj(f) = &cfg { f.clone() } else { vec![] };
        fields.push(("presets".into(), Self::provider_presets(&cfg)));
        Value::Obj(fields)
    }

    /// chat.config.set —— 合并写盘（掩码 key 沿用原值，空 upstreams 视为未改动）。
    pub fn config_set(&self, updates: &Value) -> Result<Value, String> {
        // K70/Y20 契约：前端把整包放在 {updates: {channels, defaults, providers}} 里。
        // 命中 "updates" 包装则解包，否则兼容直接传顶层 channels 的形式。
        let updates = updates.get("updates").unwrap_or(updates);
        let mut cfg = self.load_config();
        let mut obj = if let Value::Obj(fields) = &cfg {
            fields.clone()
        } else {
            vec![]
        };
        let channels = obj
            .iter()
            .find(|(k, _)| k == "channels")
            .map(|(_, v)| v.clone())
            .unwrap_or(Value::Obj(vec![]));
        if let Some(up) = updates.get("channels") {
            let merged = Self::merge_channels(&channels, up);
            if let Some(slot) = obj.iter_mut().find(|(k, _)| k == "channels") {
                slot.1 = merged;
            } else {
                obj.push(("channels".into(), merged));
            }
        }
        if let Some(up) = updates.get("defaults") {
            if let Some(slot) = obj.iter_mut().find(|(k, _)| k == "defaults") {
                if let Value::Obj(sf) = &mut slot.1 {
                    if let Value::Obj(uf) = up {
                        for (k, v) in uf {
                            sf.retain(|(nk, _)| nk != k);
                            sf.push((k.clone(), v.clone()));
                        }
                    }
                }
            }
        }
        cfg = Value::Obj(obj);
        self.save_config(&cfg)?;
        // 返回掩码视图
        let mut out = if let Value::Obj(f) = &cfg { f.clone() } else { vec![] };
        if let Some(slot) = out.iter_mut().find(|(k, _)| k == "channels") {
            slot.1 = Self::mask_channels(&slot.1);
        }
        let _ = &mut out;
        let mut out_obj = Value::Obj(out);
        let mut f = if let Value::Obj(x) = &out_obj { x.clone() } else { vec![] };
        f.push(("presets".into(), Self::provider_presets(&cfg)));
        out_obj = Value::Obj(f);
        Ok(Value::Obj(vec![
            ("saved".into(), Value::Bool(true)),
            ("config".into(), out_obj),
        ]))
    }

    /// api.presets.list 兼容。
    pub fn presets_list(&self) -> Value {
        let mut cfg = self.load_config();
        let _ = &mut cfg;
        Self::provider_presets(&Value::Obj(vec![]))
    }

    // ── 路由：OpenAI / Claude 双格式，多上游降级 + Key 轮换 ─────────────

    /// 从 channels.chat.upstreams 取启用的上游（有 key 才算可用）。
    fn enabled_upstreams(cfg: &Value) -> Vec<Value> {
        let mut ups = Vec::new();
        if let Some(channels) = cfg.get("channels") {
            if let Some(chat) = channels.get("chat") {
                if let Some(list) = chat.get("upstreams") {
                    if let Value::Arr(items) = list {
                        for it in items {
                            let enabled = it.get("enabled").and_then(|v| v.as_bool()).unwrap_or(true);
                            let has_key = it.get("api_key")
                                .and_then(|v| v.as_str())
                                .map(|s| !s.is_empty() && s != MASK)
                                .unwrap_or(false);
                            if enabled && has_key {
                                ups.push(it.clone());
                            }
                        }
                    }
                }
            }
        }
        ups
    }

    /// 单个 OpenAI 兼容上游请求（含 Key 轮换：先主 key 再备用 key）。
    fn try_openai_upstream(
        up: &Value,
        messages: &Value,
        tools_json: Option<&Value>,
    ) -> Result<(String, String, Value, Option<Value>), String> {
        let base = up.get("base_url").and_then(|v| v.as_str()).unwrap_or_default().trim_end_matches('/').to_string();
        let model = up.get("model").and_then(|v| v.as_str()).unwrap_or("deepseek-chat").to_string();
        let max_tokens = up.get("max_tokens").and_then(|v| v.as_u64()).unwrap_or(2048);
        let temperature = up.get("temperature").and_then(|v| v.as_f64()).unwrap_or(0.8);
        let mut keys: Vec<String> = Vec::new();
        if let Some(k) = up.get("api_key").and_then(|v| v.as_str()) {
            if !k.is_empty() {
                keys.push(k.to_string());
            }
        }
        if let Some(Value::Arr(fb)) = up.get("fallback_keys") {
            for fk in fb {
                if let Some(s) = fk.as_str() {
                    if !s.is_empty() && s != MASK {
                        keys.push(s.to_string());
                    }
                }
            }
        }
        if keys.is_empty() {
            return Err("该上游无可用 API Key".into());
        }

        let url = format!("{}/chat/completions", base);
        let mut body_fields = vec![
            ("model".into(), Value::Str(model.clone())),
            ("messages".into(), messages.clone()),
            ("max_tokens".into(), Value::Num(max_tokens as f64)),
            ("temperature".into(), Value::Num(temperature)),
        ];
        // Agent：注入 function calling 的 tools schema（OpenAI 格式）。
        if let Some(Value::Arr(tools)) = tools_json {
            if !tools.is_empty() {
                body_fields.push(("tools".into(), Value::Arr(tools.clone())));
            }
        }
        let body = Value::Obj(body_fields);

        let mut last_err = String::from("无可用 Key");
        for key in &keys {
            match Self::post_json(&url, &body, key) {
                Ok(bytes) => {
                    let text = String::from_utf8_lossy(&bytes).to_string();
                    match parse(&text) {
                        Ok(v) => {
                            match v.get("choices")
                                .and_then(|c| c.as_arr_ref())
                                .and_then(|c| c.first())
                                .and_then(|ch| ch.get("message"))
                            {
                                Some(m) => {
                                    let content = m.get("content").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                    let reasoning = m.get("reasoning_content").and_then(|x| x.as_str()).unwrap_or("").to_string();
                                    let tool_calls = m.get("tool_calls").cloned();
                                    let usage = v.get("usage").cloned().unwrap_or(Value::Null);
                                    // 对齐 Y20：reasoning_content（思维链）是思考过程，不并入最终答复 content，
                                    // 也不塞进工具轮 assistant 消息。否则模型会收到「自己的想法当正文」而愈发困惑，
                                    // 表现为长时间停在思考态。最终答复只用 content。
                                    let _ = reasoning;
                                    return Ok((content, model, usage, tool_calls));
                                }
                                None => {
                                    // 可能是错误响应
                                    last_err = format!("响应缺少 choices: message: {}", text.chars().take(200).collect::<String>());
                                }
                            }
                        }
                        Err(e) => {
                            last_err = format!("响应解析失败: {}", e);
                        }
                    }
                }
                Err(e) => {
                    last_err = e;
                }
            }
        }
        Err(last_err)
    }

    /// 单个 Claude 上游请求。
    fn try_claude_upstream(up: &Value, messages: &Value) -> Result<(String, String, Value, Option<Value>), String> {
        let base = up.get("base_url").and_then(|v| v.as_str()).unwrap_or_default().trim_end_matches('/').to_string();
        let model = up.get("model").and_then(|v| v.as_str()).unwrap_or("claude-3-5-sonnet-latest").to_string();
        let max_tokens = up.get("max_tokens").and_then(|v| v.as_u64()).unwrap_or(2048);
        let key = up.get("api_key").and_then(|v| v.as_str()).and_then(|s| if s.is_empty() || s == MASK { None } else { Some(s.to_string()) });
        let Some(key) = key else {
            return Err("Claude 上游无可用 API Key".into());
        };
        let url = format!("{}/v1/messages", base);

        // Claude 格式：system 消息单独提取
        let mut system = String::new();
        let mut claude_messages: Vec<Value> = Vec::new();
        if let Value::Arr(items) = messages {
            for m in items {
                let role = m.get("role").and_then(|v| v.as_str()).unwrap_or("user");
                let content = m.get("content").and_then(|v| v.as_str()).unwrap_or("");
                if role == "system" {
                    system = content.to_string();
                } else {
                    claude_messages.push(Value::Obj(vec![
                        ("role".into(), Value::Str(role.to_string())),
                        ("content".into(), Value::Str(content.to_string())),
                    ]));
                }
            }
        }
        let mut body_fields = vec![
            ("model".into(), Value::Str(model.clone())),
            ("max_tokens".into(), Value::Num(max_tokens as f64)),
            ("messages".into(), Value::Arr(claude_messages)),
        ];
        if !system.is_empty() {
            body_fields.push(("system".into(), Value::Str(system)));
        }
        let body = Value::Obj(body_fields);
        let url2 = url.clone();
        let bytes = Self::post_json(&url, &body, &key)?;
        let text = String::from_utf8_lossy(&bytes).to_string();
        let v = parse(&text).map_err(|e| format!("Claude 响应解析失败: {e}"))?;
        let content = match v.get("content").and_then(|c| c.as_arr_ref()).and_then(|c| c.first()) {
            Some(m) => m.get("text").and_then(|x| x.as_str()).unwrap_or("").to_string(),
            None => {
                return Err(format!("Claude 响应缺 content: {}", text.chars().take(200).collect::<String>()));
            }
        };
        let _ = url2;
        let resolved_model = v.get("model").and_then(|x| x.as_str()).unwrap_or(&model).to_string();
        let usage = v.get("usage").cloned().unwrap_or(Value::Null);
        Ok((content, resolved_model, usage, None))
    }

    /// 发送 JSON POST（带 Bearer / x-api-key）。返回原始字节。
    fn post_json(url: &str, body: &Value, key: &str) -> Result<Vec<u8>, String> {
        let client = reqwest::blocking::Client::builder()
            .timeout(std::time::Duration::from_secs(DEFAULT_TIMEOUT_SECS))
            .build()
            .map_err(|e| format!("HTTP 客户端初始化失败: {e}"))?;
        let is_claude = url.contains("/v1/messages");
        let resp = if is_claude {
            client
                .post(url)
                .header("x-api-key", key)
                .header("anthropic-version", "2023-06-01")
                .header("Content-Type", "application/json")
                .body(to_string(body))
                .send()
        } else {
            client
                .post(url)
                .header("Authorization", format!("Bearer {}", key))
                .header("Content-Type", "application/json")
                .body(to_string(body))
                .send()
        };
        match resp {
            Ok(r) => {
                let status = r.status().as_u16();
                let bytes = r.bytes().map_err(|e| format!("读取响应失败: {e}"))?.to_vec();
                if status != 200 {
                    let text = String::from_utf8_lossy(&bytes).to_string();
                    return Err(format!("API 错误 ({}): {}", status, text.chars().take(300).collect::<String>()));
                }
                Ok(bytes)
            }
            Err(e) => Err(format!("API 请求失败: {e}")),
        }
    }

    /// 多上游降级：依次尝试，全部失败抛聚合错误。
    fn router_chat_with_cfg(cfg: &Value, messages: &Value, tools_json: Option<&Value>) -> Result<(String, String, Value, Option<Value>), String> {
        let ups = Self::enabled_upstreams(cfg);
        if ups.is_empty() {
            return Err("未配置可用 API Key，请先到 API 配置设置".into());
        }
        let mut last_err = String::new();
        for up in &ups {
            let provider = up.get("provider").and_then(|v| v.as_str()).unwrap_or("").to_lowercase();
            let r = if provider.contains("claude") || provider.contains("anthropic") {
                // Claude 上游暂不支持 function calling；退化为普通对话。
                Self::try_claude_upstream(up, messages)
            } else {
                Self::try_openai_upstream(up, messages, tools_json)
            };
            match r {
                Ok(res) => return Ok(res),
                Err(e) => {
                    last_err = format!("上游 {} 失败: {}", provider, e);
                }
            }
        }
        Err(last_err)
    }

    // ── Agent 能力执行器（照抄 Y20 canvas 的 function calling 循环）────────
    // 走标准 OpenAI function calling（模型原生支持、最不会死循环的通道）：
    //   - 请求体注入 tools schema；
    //   - 模型返回 tool_calls → 宿主真实执行 → 以 assistant(tool_calls)+role=tool
    //     消息回灌 → 续推；本轮无 tool_calls 即得到最终答复。
    //   - reasoning_content（思维链）在 try_openai_upstream 已丢弃、不并入 content，
    //     避免「自己的想法当正文喂回」导致的持续思考不收敛。
    //   - 全程最多 MAX_AGENT_ROUNDS 轮，超限即给清晰文案收尾，结构上不会无限挂死。
    // 另：首条 system 已注入当前本地时间，故「现在几点」这类请求模型可直接作答，
    //     不触发工具调用，也就不会出现工具循环/超时。

    /// 从 ToolSandbox 构建 OpenAI function calling 的 tools schema。
    fn build_tools_schema(tools: &Arc<Mutex<ToolSandbox>>) -> Result<Value, String> {
        let sandbox = tools.lock().map_err(|e| format!("工具沙箱锁定失败: {e}"))?;
        let mut arr: Vec<Value> = Vec::new();
        for def in sandbox.list_tools() {
            let mut props = Value::Obj(Vec::new());
            let mut required: Vec<Value> = Vec::new();
            if let Value::Obj(entries) = &mut props {
                for p in def.param_schemas() {
                    entries.push((
                        p.name.clone(),
                        Value::Obj(vec![
                            ("type".into(), Value::Str(p.param_type.clone())),
                            ("description".into(), Value::Str(p.description.clone())),
                        ]),
                    ));
                    if p.required {
                        required.push(Value::Str(p.name.clone()));
                    }
                }
            }
            arr.push(Value::Obj(vec![
                ("type".into(), Value::Str("function".into())),
                (
                    "function".into(),
                    Value::Obj(vec![
                        ("name".into(), Value::Str(def.name.clone())),
                        ("description".into(), Value::Str(def.description.clone())),
                        (
                            "parameters".into(),
                            Value::Obj(vec![
                                ("type".into(), Value::Str("object".into())),
                                ("properties".into(), props),
                                ("required".into(), Value::Arr(required)),
                            ]),
                        ),
                    ]),
                ),
            ]));
        }
        Ok(Value::Arr(arr))
    }

/// 获取当前本地时间（Y-m-d H:M），用于每条 Agent 请求注入「现在」。用 PowerShell；
/// 失败时降级为 UTC 秒数，保证任何情况下都有可用时间。
fn chat_current_local_time() -> String {
    use std::process::Command;
    let out = Command::new("powershell")
        .args(["-NoProfile", "-NonInteractive", "-Command", "Get-Date -Format 'yyyy-MM-dd HH:mm'"])
        .output();
    match out {
        Ok(o) if o.status.success() => {
            let s = String::from_utf8_lossy(&o.stdout);
            let s = s.trim();
            if s.is_empty() { "未知".to_string() } else { s.to_string() }
        }
        _ => {
            let secs = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0);
            format!("unix-{secs}")
        }
    }
}

/// Agent 执行：标准 function calling 循环（照抄 Y20）。
    /// 注入 tools schema → 模型返回 tool_calls → 宿主真实执行 → 以
    /// assistant(tool_calls)+role=tool 消息回灌 → 续推，直到本轮无 tool_calls
    /// 即得到最终答复。全程最多 max_rounds 轮，超限给清晰文案收尾。
    /// 返回 (最终文本, model, usage, 调用审计)。
    fn run_agent(
        tools: &Arc<Mutex<ToolSandbox>>,
        cfg: &Value,
        mut messages: Value,
        max_rounds: usize,
    ) -> Result<(String, String, Value, Vec<String>), String> {
        // 首条 system 注入当前本地时间，让模型感知「现在」：这类问题直接作答，
        // 不必调用任何工具，也就不会触发工具循环/超时。
        let time_msg = Value::Obj(vec![
            ("role".into(), Value::Str("system".into())),
            ("content".into(), Value::Str(format!("当前本地时间：{}。", Self::chat_current_local_time()))),
        ]);
        if let Value::Arr(items) = &mut messages {
            items.insert(0, time_msg);
        }
        let tools_schema = Self::build_tools_schema(tools)?;
        let mut model = String::new();
        let mut usage = Value::Null;
        let mut audit: Vec<String> = Vec::new();
        let mut rounds = 0usize;

        loop {
            if rounds >= max_rounds {
                return Err(format!(
                    "Agent 工具调用轮次已达上限（{max_rounds}），已停止自动执行，请人工确认后续操作"
                ));
            }
            rounds += 1;
            let (content, m, u, tool_calls) =
                Self::router_chat_with_cfg(cfg, &messages, Some(&tools_schema))?;
            if !m.is_empty() {
                model = m;
            }
            if !matches!(u, Value::Null) {
                usage = u;
            }
            // 无工具调用 → content 即最终答复。
            let calls = match tool_calls {
                Some(Value::Arr(a)) if !a.is_empty() => a,
                _ => return Ok((content, model, usage, audit)),
            };
            // 把模型发起的调用放回消息历史（role=assistant + tool_calls，content 置空）。
            if let Value::Arr(items) = &mut messages {
                items.push(Value::Obj(vec![
                    ("role".into(), Value::Str("assistant".into())),
                    ("content".into(), Value::Str(String::new())),
                    ("tool_calls".into(), Value::Arr(calls.clone())),
                ]));
            }
            // 逐个真实执行，收集 role=tool 回灌消息。
            let mut tool_msgs: Vec<Value> = Vec::new();
            for tc in &calls {
                let id = tc.get("id").and_then(|v| v.as_str()).unwrap_or("").to_string();
                let name = tc
                    .get("function")
                    .and_then(|f| f.get("name"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let args_str = tc
                    .get("function")
                    .and_then(|f| f.get("arguments"))
                    .and_then(|v| v.as_str())
                    .unwrap_or("{}")
                    .to_string();
                let args = parse(&args_str).unwrap_or_else(|_| Value::Obj(Vec::new()));
                let result = {
                    let mut sandbox = tools.lock().map_err(|e| format!("工具沙箱锁定失败: {e}"))?;
                    match sandbox.invoke(&name, &args) {
                        Ok(v) => to_string(&v),
                        Err(e) => format!("{{\"error\":\"{}\"}}", e.replace('"', "\\\"")),
                    }
                };
                audit.push(format!("{}({}) -> {}", name, truncate(&args_str, 200), truncate(&result, 120)));
                tool_msgs.push(Value::Obj(vec![
                    ("role".into(), Value::Str("tool".into())),
                    ("tool_call_id".into(), Value::Str(id)),
                    ("content".into(), Value::Str(truncate(&result, TOOL_OUTPUT_LIMIT))),
                ]));
            }
            // 把执行结果以 role=tool 消息回灌后再次请求。
            if let Value::Arr(items) = &mut messages {
                items.extend(tool_msgs);
            }
        }
    }

    fn strip_ctrl_tokens(text: &str) -> String {
        let mut remaining = text.to_string();
        let mut out = String::new();
        loop {
            match remaining.find("<|") {
                None => {
                    out.push_str(&remaining);
                    break;
                }
                Some(idx) => {
                    let tail = &remaining[idx + 2..];
                    match tail.find("|>") {
                        None => {
                            out.push_str(&remaining);
                            break;
                        }
                        Some(close) => {
                            out.push_str(&remaining[..idx]);
                            remaining = tail[close + 2..].to_string();
                        }
                    }
                }
            }
        }
        out.trim().to_string()
    }

    fn extract_thinking(text: &str) -> (String, Option<String>) {
        let mut remaining = text.to_string();
        let mut thought: Option<String> = None;
        let opens = ["<thinking>", "<thought>", "<reasoning>"];
        loop {
            let mut cands: Vec<(usize, &str)> = Vec::new();
            for t in opens {
                if let Some(p) = remaining.find(t) {
                    cands.push((p, t));
                }
            }
            if cands.is_empty() {
                break;
            }
            cands.sort_by_key(|(p, _)| *p);
            let (open_pos, open_tag) = cands[0];
            let inner_start = open_pos + open_tag.len();
            let close_tag = format!("</{}", &open_tag[1..]);
            if let Some(close_rel) = remaining[inner_start..].find(&close_tag) {
                let inner = remaining[inner_start..inner_start + close_rel].trim().to_string();
                if thought.is_none() && !inner.is_empty() {
                    thought = Some(inner);
                }
                // 必须跳过整个闭合标签的字节长度（曾误写 +1：既留下 "/thinking>" 残留，
                // 也与下方 parse_output 的字节切片一样属于边界错误温床）
                remaining = format!(
                    "{}{}",
                    &remaining[..open_pos],
                    &remaining[inner_start + close_rel + close_tag.len()..]
                );
            } else {
                let inner = remaining[inner_start..].trim().to_string();
                if thought.is_none() && !inner.is_empty() {
                    thought = Some(inner);
                }
                remaining = remaining[..open_pos].trim().to_string();
                break;
            }
        }
        (remaining, thought)
    }

    /// 前缀剥离表命中即剥离（如 「内心想法：」→ 内容）。prefix 是 s 的前缀，
    /// 按其字节长度切片必在字符边界上。
    fn apply_strip_prefixes(s: &str, prefixes: &[String]) -> String {
        let t = s.trim();
        for p in prefixes {
            if !p.is_empty() && t.starts_with(p.as_str()) {
                return t[p.len()..].trim().to_string();
            }
        }
        t.to_string()
    }

    /// 整行被成对括号包裹时取出内容（如 「（微笑）」「【开心】」）。
    /// 必须用 strip_prefix/strip_suffix 而非字节切片：全角括号是 3 字节，
    /// 旧写法 line[1..len-1] 切在多字节字符中间直接 panic（调度 worker 曾因此
    /// 整线程死亡，表现为前端永久「正在思考」）。
    fn strip_wrapped(line: &str, open: &str, close: &str) -> Option<String> {
        let inner = line.strip_prefix(open)?.strip_suffix(close)?;
        Some(inner.trim().to_string())
    }

    /// 取出正文里第一对内联括号并从原文中移除（返回剩余文本 + 括号内内容）。
    /// 闭合符从开括号之后开始找，杜绝「闭括号在开括号之前」时的反向区间。
    fn take_inline(text: &str, open: &str, close: &str) -> (String, Option<String>) {
        if let Some(s) = text.find(open) {
            if let Some(e_rel) = text[s + open.len()..].find(close) {
                let e = s + open.len() + e_rel;
                let inner = text[s + open.len()..e].trim().to_string();
                let rest = format!("{}{}", &text[..s], &text[e + close.len()..]);
                return (rest, Some(inner));
            }
        }
        (text.to_string(), None)
    }

    /// 回复解析（规则驱动）：宿主不认识任何协议符号，一切（动作）/【内心】/状态区
    /// 语义都来自插件注册的规则；无规则时正文原样返回（协议缺席 = 平台不感知）。
    /// 返回 (对话正文, 动作, 内心, 状态区)。
    fn parse_output_with_rules(
        text: &str,
        rules: &[ChatRule],
    ) -> (String, Option<String>, Option<String>, Option<String>) {
        let text = Self::strip_ctrl_tokens(text);
        let (remaining, thinking) = Self::extract_thinking(&text);

        // 状态区分隔（section_split）：规则声明的分隔符把回复切成 正文/状态区 两段。
        let mut body = remaining;
        let mut state_block: Option<String> = None;
        if let Some(sec) = rules
            .iter()
            .find(|r| r.kind == "section_split" && !r.pattern.is_empty())
        {
            let sep_char = match sec.pattern.chars().next() {
                Some(c) => c,
                None => '-',
            };
            let min_len = sec.pattern.chars().count().max(3);
            let split_pos = body.split('\n').position(|line| {
                let t = line.trim();
                t.chars().count() >= min_len && t.chars().all(|c| c == sep_char)
            });
            if let Some(pos) = split_pos {
                let head: Vec<String> =
                    body.split('\n').take(pos).map(|s| s.to_string()).collect();
                let tail: Vec<String> =
                    body.split('\n').skip(pos + 1).map(|s| s.to_string()).collect();
                body = head.join("\n").trim().to_string();
                state_block = if tail.is_empty() {
                    None
                } else {
                    Some(tail.join("\n").trim().to_string())
                };
            }
        }
        let body_before_rules = body.clone();

        // delimited 规则：跨行的成对定界片段（如日记块 <{ … over/}>）——从正文整体
        // 摘除并可在原位留替换文案；命中内容的落库由声明插件自己经 chat.responded
        // 的原始广播完成（平台不代管、不落库）。
        for rule in rules.iter().filter(|r| r.kind == "delimited") {
            if rule.open.is_empty() || rule.close.is_empty() {
                continue;
            }
            let src = body.as_str();
            let mut out = String::new();
            let mut pos = 0usize;
            loop {
                match src[pos..].find(&rule.open) {
                    Some(s_rel) => {
                        let s = pos + s_rel;
                        match src[s + rule.open.len()..].find(&rule.close) {
                            Some(e_rel) => {
                                let e = s + rule.open.len() + e_rel;
                                out.push_str(&src[pos..s]);
                                out.push_str(&rule.replacement);
                                pos = e + rule.close.len();
                            }
                            None => {
                                out.push_str(&src[pos..]);
                                break;
                            }
                        }
                    }
                    None => {
                        out.push_str(&src[pos..]);
                        break;
                    }
                }
            }
            body = out;
        }

        // wrapped / inline 规则：按声明顺序执行。action 多条以「；」累积，
        // thought 后写覆盖；inline 只捕获首个（与既有行为一致）。
        let mut action: Option<String> = None;
        let mut thought: Option<String> = None;
        for rule in rules.iter().filter(|r| r.kind == "wrapped" || r.kind == "inline") {
            if rule.open.is_empty() || rule.close.is_empty() || rule.field.is_empty() {
                continue;
            }
            let mut cleaned: Vec<String> = Vec::new();
            for raw in body.split('\n') {
                let line = raw.trim();
                if line.is_empty() {
                    continue;
                }
                if rule.kind == "wrapped" {
                    if let Some(inner) = Self::strip_wrapped(line, &rule.open, &rule.close) {
                        let v = Self::apply_strip_prefixes(&inner, &rule.strip_prefixes);
                        let mode = if rule.field == "action" {
                            AssignMode::Accumulate
                        } else {
                            AssignMode::Overwrite
                        };
                        assign_field(&rule.field, v, mode, &mut action, &mut thought);
                        continue; // 该行被规则消费，不进正文
                    }
                    cleaned.push(line.to_string());
                } else {
                    // inline：逐对摘除，只捕获首个
                    let mut d = line.to_string();
                    let mut captured: Option<String> = None;
                    loop {
                        let (rest, cap) = Self::take_inline(&d, &rule.open, &rule.close);
                        d = rest;
                        match cap {
                            Some(v) => {
                                if captured.is_none() {
                                    captured = Some(v);
                                }
                            }
                            None => break,
                        }
                    }
                    if let Some(v0) = captured {
                        let v = Self::apply_strip_prefixes(&v0, &rule.strip_prefixes);
                        assign_field(&rule.field, v, AssignMode::IfNone, &mut action, &mut thought);
                    }
                    let pure = d.trim().to_string();
                    if !pure.is_empty() {
                        cleaned.push(pure);
                    }
                }
            }
            body = cleaned.join("\n");
        }

        let mut dialogue = body.trim().to_string();
        if dialogue.is_empty() && !body_before_rules.trim().is_empty() {
            dialogue = body_before_rules.trim().to_string();
        }
        // <thinking> 类思维链标签是通用模型产物（非人格协议），其内容兜底为内心。
        if thought.is_none() {
            if let Some(t) = thinking {
                if !t.is_empty() {
                    let prefixes: Vec<String> = rules
                        .iter()
                        .filter(|r| r.field == "thought")
                        .flat_map(|r| r.strip_prefixes.iter().cloned())
                        .collect();
                    thought = Some(Self::apply_strip_prefixes(&t, &prefixes));
                }
            }
        }
        (dialogue, action, thought, state_block)
    }

    // ── 会话历史 ───────────────────────────────────────────────────────────

    /// 消息 id 发生器：毫秒时间戳 + 进程级单调序号（同毫秒也不碰撞）。
    fn next_message_id() -> String {
        let ms = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let seq = MSG_SEQ.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        format!("m{ms}{seq:04}")
    }

    /// 给缺 id 的存量消息补派生 id（`{conversation_id}#{index}`）。确定性：同一份
    /// 文件重复加载得到同一批 id，可放心当去重/轮询键。会话只追加不插删，index 稳定。
    fn ensure_ids(conversation_id: &str, msgs: &mut [Value]) {
        for (i, m) in msgs.iter_mut().enumerate() {
            if let Value::Obj(fields) = m {
                if !fields.iter().any(|(k, _)| k == "id") {
                    fields.insert(
                        0,
                        ("id".into(), Value::Str(format!("{conversation_id}#{i}"))),
                    );
                }
            }
        }
    }

    fn load_conversations_at(area: &str) -> Value {
        let p = Self::conversations_path_of(area);
        let mut conv = match std::fs::read_to_string(&p) {
            Ok(s) => parse(&s).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        };
        if let Value::Obj(fields) = &mut conv {
            for (cid, v) in fields.iter_mut() {
                if let Value::Arr(msgs) = v {
                    Self::ensure_ids(cid, msgs);
                }
            }
        }
        conv
    }

    /// 原子写：先落 `.tmp` 再改名。发送即落盘后写频提高，整文件裸写一旦写一半
    /// 崩溃就整份历史损坏；agent_audit.json 已用同款模式。
    fn save_conversations_at(area: &str, conv: &Value) -> Result<(), String> {
        use std::io::Write as _;
        let p = Self::conversations_path_of(area);
        if let Some(dir) = p.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let mut json = to_string(conv);
        json.push('\n');
        let tmp = p.with_extension("json.tmp");
        match std::fs::File::create(&tmp) {
            Ok(mut f) => {
                let written = f.write_all(json.as_bytes()).and_then(|_| f.flush());
                if let Err(e) = written {
                    return Err(format!("保存历史失败: {e}"));
                }
                std::fs::rename(&tmp, &p).map_err(|e| format!("保存历史失败: {e}"))
            }
            Err(_) => std::fs::write(&p, json).map_err(|e| format!("保存历史失败: {e}")),
        }
    }

    /// 核心写入路径：持 hist_lock 做 load→改→写。RPC 线程与后台 job 线程都汇入这里。
    fn add_message_impl(
        area: &str,
        hist_lock: &Mutex<()>,
        conversation_id: &str,
        role: &str,
        content: &str,
        meta: Option<&Value>,
    ) {
        let _guard = hist_lock.lock().unwrap_or_else(|p| p.into_inner());
        let mut conv = Self::load_conversations_at(area);
        let mut obj = if let Value::Obj(f) = &conv { f.clone() } else { vec![] };
        let mut list: Vec<Value> = obj
            .iter()
            .find(|(k, _)| k == conversation_id)
            .map(|(_, v)| match v {
                Value::Arr(a) => a.clone(),
                _ => vec![],
            })
            .unwrap_or_default();
        let mut entry = Vec::new();
        entry.push(("id".into(), Value::Str(Self::next_message_id())));
        entry.push(("role".into(), Value::Str(role.to_string())));
        entry.push(("content".into(), Value::Str(content.to_string())));
        entry.push(("timestamp".into(), Value::Str(Self::now_iso())));
        if let Some(m) = meta {
            entry.push(("meta".into(), m.clone()));
        }
        list.push(Value::Obj(entry));
        if let Some(slot) = obj.iter_mut().find(|(k, _)| k == conversation_id) {
            slot.1 = Value::Arr(list);
        } else {
            obj.push((conversation_id.to_string(), Value::Arr(list)));
        }
        conv = Value::Obj(obj);
        let _ = Self::save_conversations_at(area, &conv);
    }

    fn load_conversations(&self) -> Value {
        Self::load_conversations_at(&self.area)
    }

    fn add_message(&self, conversation_id: &str, role: &str, content: &str, meta: Option<&Value>) {
        Self::add_message_impl(&self.area, &self.hist_lock, conversation_id, role, content, meta);
    }

    fn now_iso() -> String {
        let secs = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
        // 简化为毫秒时间戳（兼容 renderer formatTime 可解析性）
        format!("{:03}", secs.to_string() + "000")
    }

    /// 删除 AI 的记忆（测试用，后期隐藏）：**整个删除**会话历史文件
    /// `{plugins_dir}/ai-chat/conversations.json`，让 AI 不再能回忆到任何历史对话。
    /// 仅触碰记忆，不影响配置/提示词/回收站/插件。
    ///
    /// 安全性：`load_conversations` 对"文件不存在"回退为空对象；`add_message` 写入前
    /// 会 `create_dir_all` 并重建文件 —— 故删除后下一轮对话会自动重新生成，前端经
    /// 宿主读取也只看到"无历史"，不会报错。返回被清空的会话数（原本无历史则 0）。
    pub fn clear_memory(&self) -> usize {
        // 与写入路径互斥：否则并发 add_message 会在删除后把内存里的旧全量写回，
        // 「清空记忆」变成空操作。
        let _guard = self.hist_lock.lock().unwrap_or_else(|p| p.into_inner());
        let conv = Self::load_conversations_at(&self.area);
        let n = if let Value::Obj(f) = &conv { f.len() } else { 0 };
        // 整个删除文件（而非写空对象）。文件本就不存在时 remove_file 报错，忽略即可。
        let _ = std::fs::remove_file(Self::conversations_path_of(&self.area));
        n
    }

    // ── 对外：异步 job ──────────────────────────────────────────────────────

    /// 从 conversations.json 装配模型上下文（唯一权威，不信任前端重发）。
    /// 只取 user/assistant 且正文非空的消息，尾部截断（CTX_MAX_*）。
    fn context_messages_from_history(area: &str, conversation_id: &str) -> Value {
        let conv = Self::load_conversations_at(area);
        let mut out: Vec<Value> = Vec::new();
        if let Some(msgs) = conv.get(conversation_id).and_then(|v| v.as_arr_ref()) {
            for m in msgs {
                let role = m.get("role").and_then(|v| v.as_str()).unwrap_or("");
                let content = m.get("content").and_then(|v| v.as_str()).unwrap_or("");
                if (role != "user" && role != "assistant") || content.trim().is_empty() {
                    continue;
                }
                out.push(Value::Obj(vec![
                    ("role".into(), Value::Str(role.to_string())),
                    ("content".into(), Value::Str(content.to_string())),
                ]));
            }
        }
        // 尾部截断：从最旧开始丢弃，直到条数与字符预算都满足。
        let mut start = out.len();
        let mut chars = 0usize;
        for m in out.iter().rev() {
            let c = m
                .get("content")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .chars()
                .count();
            if chars + c > CTX_MAX_CHARS || out.len() - start >= CTX_MAX_MESSAGES {
                break;
            }
            chars += c;
            start -= 1;
        }
        let tail = out.split_off(start.min(out.len()));
        Value::Arr(tail)
    }


    /// chat.send：立即返回 job_id，模型在后台线程跑完，前端轮询 chat.result。
    ///
    /// 完成信息（对话/动作/内心/原始文本）存入 job；宿主在 worker 层首次 `chat.result`
    /// 轮询到 done 时触发 `chat.responded` 广播（事件总线需在 worker 上下文派发）。
    pub fn send(&self, params: &Value) -> Result<Value, String> {
        // 上下文自本改版起由后端从历史文件装配（唯一权威）；前端带来的 messages
        // 仅作兼容保留，不再作为模型输入——后续前端可只发增量新消息。
        let _legacy_messages = params.get("messages").cloned().unwrap_or(Value::Null);
        // 解析规则：插件声明（manifest parses），session 层已过滤暂停插件。
        let parse_rules = rules_from_json(&params.get("parse_rules").cloned().unwrap_or(Value::Null));
        let conversation_id = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .unwrap_or("default")
            .to_string();

        // 「发送即落盘」：用户消息在派生后台线程**之前**持久化。哪怕模型调用失败、
        // Agent 轮次超限、宿主中途重启，这句也已经留痕——微信语义：发出即送达，
        // 回不回是对方的事。（此前是成功后才连用户消息一起补写，失败即整轮蒸发。）
        // 用户正文来源：新调用直传 text；兼容旧前端全量重发（取最后一条 user）。
        let user_text = match params.get("text").and_then(|v| v.as_str()) {
            Some(t) => t.to_string(),
            None => Self::msg_text(&_legacy_messages),
        };
        if user_text.trim().is_empty() {
            return Err("缺用户消息（text 或 messages 末条 content）".into());
        }
        self.add_message(&conversation_id, "user", &user_text, None);

        let job_id = self.next_job.fetch_add(1, std::sync::atomic::Ordering::SeqCst).to_string();
        // 提前提取 system_prompt，避免后台线程捕获 params 引用（跨线程逃逸）。
        let system_prompt = params
            .get("system_prompt")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        {
            let mut jobs = self.jobs.lock().map_err(|e| format!("job 表锁定失败:{e}"))?;
            jobs.insert(
                job_id.clone(),
                JobState {
                    status: JobStatus::Pending,
                    content: String::new(),
                    model: String::new(),
                    usage: Value::Null,
                    error: String::new(),
                    conversation_id: conversation_id.clone(),
                    action: None,
                    thought: None,
                    raw: String::new(),
                    blocks: Vec::new(),
                    broadcast_done: false,
                    audit: Vec::new(),
                    system_prompt: system_prompt.clone(),
                    parse_rules: parse_rules.clone(),
                    user_text: user_text.clone(),
                },
            );
        }

        // 入队即返回：不在此处等模型。常驻 worker 按合并窗口批处理（N:N 前置）。
        {
            let (lock, cv) = &*self.pending;
            let mut q = lock.lock().map_err(|e| format!("调度队列锁定失败:{e}"))?;
            q.push(PendingBatch {
                conversation_id: conversation_id.clone(),
                job_ids: vec![job_id.clone()],
            });
            cv.notify_all();
        }

        Ok(Value::Obj(vec![("job_id".into(), Value::Str(job_id.clone()))]))
    }

    /// 调度器 worker：常驻线程。等待首批消息 → 合并窗口（同会话连发并入一批）
    /// → 一次模型调用 → 批回复落盘 → 批内所有 job 写回。
    /// 因子器 v0：恒回（概率投掷与 AI 决策门在 Phase 5 接入）。
    fn spawn_worker(&self) {
        let pending = self.pending.clone();
        let jobs = self.jobs.clone();
        let area = self.area.clone();
        let tools = self.tools.clone();
        let hist_lock = self.hist_lock.clone();
        let assemble = self.assemble.clone();
        std::thread::spawn(move || loop {
            // 等待首批（空队列则挂起，零 CPU 占用）
            let first_cid = {
                let (lock, cv) = &*pending;
                let mut q = lock.lock().unwrap_or_else(|p| p.into_inner());
                while q.is_empty() {
                    q = cv.wait(q).unwrap_or_else(|p| p.into_inner());
                }
                q[0].conversation_id.clone()
            };
            // 合并窗口：窗口期内同会话新消息并入本批
            let nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.subsec_nanos() as u64)
                .unwrap_or(0);
            let window_ms = MERGE_WINDOW_MIN_MS + nanos % MERGE_WINDOW_SPAN_MS;
            std::thread::sleep(std::time::Duration::from_millis(window_ms));
            let mut batch_job_ids: Vec<String> = Vec::new();
            {
                let (lock, _cv) = &*pending;
                let mut q = lock.lock().unwrap_or_else(|p| p.into_inner());
                let mut rest: Vec<PendingBatch> = Vec::new();
                for item in q.drain(..) {
                    if item.conversation_id == first_cid {
                        batch_job_ids.extend(item.job_ids);
                    } else {
                        rest.push(item);
                    }
                }
                *q = rest;
            }
            if batch_job_ids.is_empty() {
                continue;
            }
            log_batch_event(
                &area,
                "batch_start",
                &format!("jobs={} cid={} window_ms={}", batch_job_ids.len(), first_cid, window_ms),
            );
            let started = std::time::Instant::now();
            // panic 防护：批处理任何崩溃都不得杀死 worker（否则后续所有批次无人
            // 处理，前端永久「正在思考」）。崩溃批次以 error 写回 job 后继续服务。
            let batch_ids = batch_job_ids.clone();
            let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                Self::run_reply_batch(&area, &hist_lock, &tools, &jobs, &assemble, &first_cid, &batch_ids)
            }));
            match outcome {
                Ok(Ok(())) => {
                    log_batch_event(
                        &area,
                        "batch_end",
                        &format!("jobs={} ms={} ok", batch_job_ids.len(), started.elapsed().as_millis()),
                    );
                }
                Ok(Err(e)) => {
                    log_batch_event(
                        &area,
                        "batch_end",
                        &format!("jobs={} ms={} error={}", batch_job_ids.len(), started.elapsed().as_millis(), e),
                    );
                }
                Err(p) => {
                    let msg = panic_message(&p);
                    log_batch_event(
                        &area,
                        "batch_panic",
                        &format!("jobs={} ms={} panic={}", batch_job_ids.len(), started.elapsed().as_millis(), msg),
                    );
                    Self::fail_batch_jobs(&jobs, &batch_job_ids, format!("内部处理异常（已恢复，请重试）: {msg}"));
                }
            }
        });
    }

    /// 崩溃兜底：批内首个 job 携带错误，其余静默完成（与 run_reply_batch 的失败
    /// 语义一致，避免前端对一次批渲染多条错误）。
    fn fail_batch_jobs(jobs: &Arc<Mutex<HashMap<String, JobState>>>, batch_job_ids: &[String], error: String) {
        let mut is_first = true;
        for jid in batch_job_ids {
            if let Ok(mut jmap) = jobs.lock() {
                if let Some(job) = jmap.get_mut(jid) {
                    if is_first {
                        job.status = JobStatus::Error;
                        job.error = error.clone();
                    } else {
                        job.status = JobStatus::Done;
                        job.broadcast_done = true;
                    }
                }
            }
            is_first = false;
        }
    }

    /// 执行一次批回复：装配上下文 → Agent 循环 → 解析 → AI 回复落盘 → 批内 job 全部完成。
    /// 批内首个 job 携带完整回复与 chat.responded 广播权；其余 job 以空内容 Done 收尾
    /// （同一批一次回复，前端只渲染一条气泡），失败时错误也只挂在首个 job 上。
    /// 返回 Err 仅供诊断日志；job 状态在本函数内已写回。
    fn run_reply_batch(
        area: &str,
        hist_lock: &Arc<Mutex<()>>,
        tools: &Arc<Mutex<ToolSandbox>>,
        jobs: &Arc<Mutex<HashMap<String, JobState>>>,
        assemble: &Arc<ChatCollector>,
        conversation_id: &str,
        batch_job_ids: &[String],
    ) -> Result<(), String> {
        let cfg = Self::load_config_static(area);
        // 批内首个 job 的 system_prompt 与解析规则（send 时由 session 层装配，同批必然一致）
        let (system_prompt, parse_rules, recall_query) = {
            let jmap = jobs.lock().unwrap_or_else(|p| p.into_inner());
            let first = batch_job_ids.first().and_then(|jid| jmap.get(jid));
            (
                first.map(|j| j.system_prompt.clone()).unwrap_or_default(),
                first.map(|j| j.parse_rules.clone()).unwrap_or_default(),
                first.map(|j| j.user_text.clone()).unwrap_or_default(),
            )
        };
        // 上下文装配：历史文件为唯一权威（含发送即落盘的各条用户消息），尾部截断防
        // 膨胀。读取与写入共用 hist_lock——Windows 上 rename 与并发裸读可能撞共享冲突。
        let context = {
            let _guard = hist_lock.lock().unwrap_or_else(|p| p.into_inner());
            Self::context_messages_from_history(area, conversation_id)
        };
        // 后台向量召回：在调模型前于 worker 线程做 collect（system/combined 召回）。
        // 原来这段在 `chat.send` 的 RPC 线程同步执行并阻塞等待插件 → 造成「发送后窗口
        // 短暂未响应」；改到后台线程后 RPC 立即返回，UI 不卡，召回语义与取值完全一致。
        let mut effective_system = system_prompt;
        if !recall_query.trim().is_empty() && assemble.has_subscribers() {
            let recalled = assemble.collect("system/combined", &recall_query);
            for mem in recalled {
                // 兼容两种回注键：persona-state 返回 content；vector-memory/ai-diary 返回 memory。
                let text = mem
                    .get("content")
                    .and_then(|v| v.as_str())
                    .or_else(|| mem.get("memory").and_then(|v| v.as_str()));
                if let Some(text) = text {
                    if !text.trim().is_empty() {
                        effective_system.push_str("\n\n");
                        effective_system.push_str(text);
                    }
                }
            }
        }
        // 系统提示词注入：优先用上下文里已带的 role==system 消息；否则前置 system_prompt。
        let messages = Self::ensure_system_prompt(context, &effective_system);
        // Agent 能力调用：带 tools 请求模型；若返回 tool_calls 则真实执行并回填循环。
        let result = Self::run_agent(tools, &cfg, messages, MAX_AGENT_ROUNDS);
        log_batch_event(area, "batch_parse", &format!("rules={} cid={}", parse_rules.len(), conversation_id));
        let mut dialogue = String::new();
        let mut model = String::new();
        let mut usage = Value::Null;
        let mut error = String::new();
        let mut action: Option<String> = None;
        let mut thought: Option<String> = None;
        let mut raw = String::new();
        let mut audit: Vec<String> = Vec::new();
        match result {
            Ok((raw_ok, m, u, aud)) => {
                raw = raw_ok;
                audit = aud;
                let (d, a, t, _sb) = Self::parse_output_with_rules(&raw, &parse_rules);
                dialogue = d.clone();
                action = a.clone();
                thought = t.clone();
                model = m;
                usage = u;
                // 存 AI 回复（经共享 hist_lock 与 RPC 线程的写入互斥）
                let mut meta: Vec<(String, Value)> = Vec::new();
                if let Some(a2) = action.clone() {
                    meta.push(("action".into(), Value::Str(a2)));
                }
                if let Some(t2) = thought.clone() {
                    meta.push(("thought".into(), Value::Str(t2)));
                }
                let meta_val = if meta.is_empty() {
                    None
                } else {
                    Some(Value::Obj(meta))
                };
                Self::add_message_impl(area, hist_lock, conversation_id, "assistant", &dialogue, meta_val.as_ref());
            }
            Err(e) => error = e,
        }
        // 广播载荷的用户消息：合并窗口一批可能含多条，全部带给订阅方
        let batch_user = {
            let jmap = jobs.lock().unwrap_or_else(|p| p.into_inner());
            batch_job_ids
                .iter()
                .filter_map(|jid| jmap.get(jid))
                .map(|j| j.user_text.clone())
                .collect::<Vec<_>>()
                .join("
")
        };
        let mut is_first = true;
        for jid in batch_job_ids {
            if let Ok(mut jmap) = jobs.lock() {
                if let Some(job) = jmap.get_mut(jid) {
                    if error.is_empty() {
                        job.status = JobStatus::Done;
                        if is_first {
                            job.user_text = batch_user.clone();
                            job.content = dialogue.clone();
                            job.model = model.clone();
                            job.usage = usage.clone();
                            job.action = action.clone();
                            job.thought = thought.clone();
                            job.raw = raw.clone();
                            job.blocks = collect_delimited_blocks(raw.as_str(), &parse_rules);
                        } else {
                            // 同批后续 job：空内容收尾，不重复广播
                            job.broadcast_done = true;
                        }
                        job.audit = audit.clone();
                    } else if is_first {
                        job.status = JobStatus::Error;
                        job.error = error.clone();
                    } else {
                        // 失败批：错误只报一次，其余静默完成（前端据空内容不渲染气泡）
                        job.status = JobStatus::Done;
                        job.broadcast_done = true;
                    }
                }
            }
            is_first = false;
        }
        if error.is_empty() && !audit.is_empty() {
            // 把本次工具调用审计持久化（供「AI 调用审查器」离线查询），每批只存一次。
            save_agent_audit(area, &audit);
        }
        if error.is_empty() {
            Ok(())
        } else {
            Err(error)
        }
    }

    /// 通用：从消息数组取最后一条 user 正文。
    fn msg_text(messages: &Value) -> String {
        if let Value::Arr(items) = messages {
            for m in items.iter().rev() {
                if m.get("role").and_then(|v| v.as_str()).unwrap_or("") == "user" {
                    return m.get("content").and_then(|v| v.as_str()).unwrap_or("").to_string();
                }
            }
            if let Some(last) = items.last() {
                return last.get("content").and_then(|v| v.as_str()).unwrap_or("").to_string();
            }
        }
        String::new()
    }

    /// 将 `system_prompt` 注入消息数组：若已有 role==system 则以其为准不回退；
    /// 否则把 system_prompt 作为首条 system 消息前置（保证下发到模型）。
    fn ensure_system_prompt(messages: Value, system_prompt: &str) -> Value {
        let has_system = match &messages {
            Value::Arr(items) => items
                .iter()
                .any(|m| m.get("role").and_then(|v| v.as_str()).unwrap_or("") == "system"),
            _ => false,
        };
        if has_system || system_prompt.trim().is_empty() {
            return messages;
        }
        let mut arr = match messages {
            Value::Arr(items) => items,
            _ => vec![],
        };
        arr.insert(
            0,
            Value::Obj(vec![
                ("role".into(), Value::Str("system".into())),
                ("content".into(), Value::Str(system_prompt.to_string())),
            ]),
        );
        Value::Arr(arr)
    }

    /// chat.result：查询 job（done/error/running）。
    pub fn result_get(&self, params: &Value) -> Result<Value, String> {
        let job_id = params
            .get("job_id")
            .and_then(|v| v.as_str())
            .ok_or("缺 job_id")?
            .to_string();
        let mut jobs = self.jobs.lock().map_err(|e| format!("job 表锁定失败:{e}"))?;
        let Some(job) = jobs.get_mut(&job_id) else {
            return Ok(Value::Obj(vec![
                ("job_id".into(), Value::Str(job_id)),
                ("status".into(), Value::Str("expired".into())),
                ("done".into(), Value::Bool(false)),
            ]));
        };
        let status = match job.status {
            JobStatus::Done => "done",
            JobStatus::Running => "running",
            JobStatus::Pending => "pending",
            JobStatus::Error => "error",
        };
        let done = matches!(job.status, JobStatus::Done | JobStatus::Error);
        // 首次读到 done 时带回广播载荷，供宿主在 worker 层广播 chat.responded。
        let needs_broadcast = matches!(job.status, JobStatus::Done) && !job.broadcast_done;
        if needs_broadcast {
            job.broadcast_done = true;
        }
        let mut fields = vec![
            ("job_id".into(), Value::Str(job_id)),
            ("status".into(), Value::Str(status.to_string())),
            ("done".into(), Value::Bool(done)),
            ("content".into(), Value::Str(job.content.clone())),
            ("model".into(), Value::Str(job.model.clone())),
            ("usage".into(), job.usage.clone()),
            ("error".into(), Value::Str(job.error.clone())),
        ];
        // Agent 工具调用审计：供「AI 调用审查器」查询模型动过哪些能力。
        let audit_arr: Vec<Value> = job
            .audit
            .iter()
            .map(|s| Value::Str(s.clone()))
            .collect();
        fields.push(("tool_calls".into(), Value::Arr(audit_arr)));
        if needs_broadcast {
            fields.push((
                "broadcast".into(),
                Value::Obj(vec![
                    ("conversation_id".into(), Value::Str(job.conversation_id.clone())),
                    ("user".into(), Value::Str(job.user_text.clone())),
                    ("dialogue".into(), Value::Str(job.content.clone())),
                    ("action".into(), job.action.clone().map(Value::Str).unwrap_or(Value::Null)),
                    ("thought".into(), job.thought.clone().map(Value::Str).unwrap_or(Value::Null)),
                    ("raw".into(), Value::Str(job.raw.clone())),
                    ("blocks".into(), Value::Arr(job.blocks.clone())),
                ]),
            ));
        }
        Ok(Value::Obj(fields))
    }

    /// chat.history：读会话历史。
    pub fn history(&self, params: &Value) -> Result<Value, String> {
        let conversation_id = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .unwrap_or("default")
            .to_string();
        let conv = self.load_conversations();
        let messages = conv
            .get(&conversation_id)
            .cloned()
            .unwrap_or(Value::Arr(vec![]));
        Ok(Value::Obj(vec![
            ("conversation_id".into(), Value::Str(conversation_id)),
            ("messages".into(), messages),
        ]))
    }

    /// chat.conversation.list
    pub fn conversation_list(&self) -> Result<Value, String> {
        let conv = self.load_conversations();
        let mut out: Vec<Value> = Vec::new();
        if let Value::Obj(fields) = &conv {
            for (cid, msgs) in fields {
                let mut last = String::new();
                let mut last_time = String::new();
                let mut count = 0;
                if let Value::Arr(items) = msgs {
                    count = items.len();
                    if let Some(l) = items.last() {
                        last = l.get("content").and_then(|v| v.as_str()).unwrap_or("").chars().take(100).collect();
                        last_time = l.get("timestamp").and_then(|v| v.as_str()).unwrap_or("").to_string();
                    }
                }
                out.push(Value::Obj(vec![
                    ("id".into(), Value::Str(cid.clone())),
                    ("message_count".into(), Value::Num(count as f64)),
                    ("last_message".into(), Value::Str(last)),
                    ("last_time".into(), Value::Str(last_time)),
                ]));
            }
        }
        Ok(Value::Obj(vec![("conversations".into(), Value::Arr(out))]))
    }

    /// chat.conversation.delete
    pub fn conversation_delete(&self, params: &Value) -> Result<Value, String> {
        let cid = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .ok_or("缺 conversation_id")?
            .to_string();
        let _guard = self.hist_lock.lock().unwrap_or_else(|p| p.into_inner());
        let mut conv = Self::load_conversations_at(&self.area);
        if let Value::Obj(fields) = &mut conv {
            fields.retain(|(k, _)| k != &cid);
        }
        Self::save_conversations_at(&self.area, &conv)?;
        Ok(Value::Obj(vec![("deleted".into(), Value::Bool(true))]))
    }
}

// ─── 静态助手（给后台线程用，避免持 &self 跨线程）─────────────────────────

impl ChatEngine {
    fn load_config_static(area: &str) -> Value {
        // 与 config_path() 同源：{area}/api-config/config.json（K70/Y20 共享配置）。
        let p = PathBuf::from(area).join("api-config").join("config.json");
        match std::fs::read_to_string(&p) {
            Ok(s) => parse(&s).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        }
    }
}

// ─── json Value 辅助扩展 ──────────────────────────────────────────────────

impl Value {
    /// 取数组引用（本项目惯例：以 as_arr_ref 命名避免与 as_u64 冲突）。
    pub fn as_arr_ref(&self) -> Option<&Vec<Value>> {
        match self {
            Value::Arr(a) => Some(a),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Value::Num(n) => Some(*n),
            _ => None,
        }
    }
}
// ─── 测试：发送即落盘 / 消息 id / 并发写不丢更新 ─────────────────────────

#[cfg(test)]
mod save_tests {
    use super::*;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir().join(format!("y30_chat_test_{}_{}", tag, std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().to_string()
    }

    #[test]
    fn add_message_writes_id_role_content() {
        let area = tmp_area("basic");
        let e = ChatEngine::new(&area);
        e.add_message("c1", "user", "你好", None);
        e.add_message("c1", "assistant", "嗯", None);
        let conv = ChatEngine::load_conversations_at(&area);
        let msgs = conv.get("c1").unwrap().as_arr_ref().unwrap().clone();
        assert_eq!(msgs.len(), 2);
        let id0 = msgs[0].get("id").and_then(|v| v.as_str()).unwrap().to_string();
        assert!(id0.starts_with('m'), "新消息 id 应为 m 前缀: {id0}");
        assert_eq!(msgs[0].get("role").and_then(|v| v.as_str()), Some("user"));
        assert_ne!(
            msgs[0].get("id").and_then(|v| v.as_str()),
            msgs[1].get("id").and_then(|v| v.as_str()),
            "两条消息 id 不得重复"
        );
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn legacy_entries_get_stable_derived_ids() {
        let area = tmp_area("legacy");
        let p = ChatEngine::conversations_path_of(&area);
        std::fs::create_dir_all(p.parent().unwrap()).unwrap();
        // 模拟旧格式：无 id 字段
        std::fs::write(
            &p,
            r#"{"c1":[{"role":"user","content":"旧消息","timestamp":"1"}]}"#,
        )
        .unwrap();
        // 两次加载必须得到同一批派生 id（确定性，可当轮询去重键）
        let a = ChatEngine::load_conversations_at(&area);
        let b = ChatEngine::load_conversations_at(&area);
        let ia = a.get("c1").unwrap().as_arr_ref().unwrap()[0]
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let ib = b.get("c1").unwrap().as_arr_ref().unwrap()[0]
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        assert_eq!(ia, ib, "派生 id 必须稳定");
        assert!(ia.contains("#"), "派生 id 形如 cid#idx: {ia}");
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn concurrent_add_messages_do_not_lose_updates() {
        // Phase 1 的核心保证：RPC 线程（发送即落盘）与后台 job 线程并发写历史，
        // 无锁时后写者整文件覆盖前写者 → 丢更新。持锁后 4×10 条必须一条不少。
        let area = tmp_area("race");
        let e = ChatEngine::new(&area);
        let mut handles = Vec::new();
        for t in 0..4 {
            let lock = e.hist_lock.clone();
            let area2 = area.clone();
            handles.push(std::thread::spawn(move || {
                for i in 0..10 {
                    ChatEngine::add_message_impl(&area2, &lock, "c1", "user", &format!("t{t}m{i}"), None);
                }
            }));
        }
        for h in handles {
            h.join().unwrap();
        }
        let conv = ChatEngine::load_conversations_at(&area);
        let msgs = conv.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(msgs.len(), 40, "并发写入不得丢失任何一条");
        // id 全局唯一
        let mut ids: Vec<&str> = msgs
            .iter()
            .map(|m| m.get("id").and_then(|v| v.as_str()).unwrap())
            .collect();
        ids.sort_unstable();
        let before = ids.len();
        ids.dedup();
        assert_eq!(ids.len(), before, "并发下 id 不得碰撞");
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn atomic_write_leaves_no_tmp_and_roundtrips() {
        let area = tmp_area("atomic");
        let e = ChatEngine::new(&area);
        e.add_message("c1", "user", "一条", None);
        let p = ChatEngine::conversations_path_of(&area);
        assert!(p.exists(), "历史文件应存在");
        assert!(!p.with_extension("json.tmp").exists(), "原子写完成后不得残留 .tmp");
        let raw = std::fs::read_to_string(&p).unwrap();
        assert!(parse(&raw).is_ok(), "历史文件必须是可解析 JSON");
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn context_from_history_respects_window_and_roles() {
        let area = tmp_area("ctx");
        let e = ChatEngine::new(&area);
        // 120 条短消息（含应被过滤的空正文），条数上限 80 → 只留尾部 80 条
        for i in 0..120 {
            e.add_message("c1", "user", &format!("消息{i}"), None);
            e.add_message("c1", "assistant", &format!("回复{i}"), None);
        }
        e.add_message("c1", "assistant", "", None); // 空正文必须被过滤
        let ctx = ChatEngine::context_messages_from_history(&area, "c1");
        let arr = ctx.as_arr_ref().unwrap();
        assert_eq!(arr.len(), CTX_MAX_MESSAGES, "上下文条数必须截到窗口上限");
        // 每条只含 role/content，且角色合法
        for m in arr {
            let role = m.get("role").and_then(|v| v.as_str()).unwrap();
            assert!(role == "user" || role == "assistant");
            assert!(m.get("content").and_then(|v| v.as_str()).unwrap().len() > 0);
        }
        // 尾部语义：最后一条应是最后写入的 assistant"回复119"
        let last = arr.last().unwrap();
        assert_eq!(
            last.get("content").and_then(|v| v.as_str()),
            Some("回复119"),
            "截断必须保留最新消息"
        );
        // 其它会话不串味
        let ctx2 = ChatEngine::context_messages_from_history(&area, "不存在");
        assert_eq!(ctx2.as_arr_ref().unwrap().len(), 0);
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn send_persists_user_message_even_when_model_fails() {
        // 发送即落盘核心场景：area 无任何 API 配置 → 后台线程必然路由失败，
        // 但用户消息必须在 send 返回时就已经在历史文件里（不等 job 结果）。
        let area = tmp_area("sendfail");
        let e = ChatEngine::new(&area);
        let params = parse(r#"{"conversation_id":"c1","messages":[{"role":"user","content":"这句必须留痕"}]}"#).unwrap();
        let resp = e.send(&params).unwrap();
        assert!(resp.get("job_id").is_some(), "send 必须立即返回 job_id");
        // 不轮询、不等 job：此刻文件里就该有用户消息
        let conv = ChatEngine::load_conversations_at(&area);
        let msgs = conv.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(msgs.len(), 1, "失败场景下用户消息也应已落盘");
        assert_eq!(msgs[0].get("content").and_then(|v| v.as_str()), Some("这句必须留痕"));
        let _ = std::fs::remove_dir_all(&area);
    }
}

#[cfg(test)]
mod scheduler_tests {
    use super::*;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir().join(format!("y30_chat_sched_{}_{}", tag, std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().to_string()
    }

    /// 轮询直到 job 完成（done/error），超时返回 None。
    fn poll_until_done(e: &ChatEngine, job_id: &str, timeout_ms: u64) -> Option<Value> {
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
        let p = parse(&format!(r#"{{"job_id":"{job_id}"}}"#)).unwrap();
        while std::time::Instant::now() < deadline {
            if let Ok(r) = e.result_get(&p) {
                if r.get("done").and_then(|v| v.as_bool()).unwrap_or(false) {
                    return Some(r);
                }
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
        None
    }

    #[test]
    fn batched_sends_share_one_reply_and_fail_together() {
        // 同会话连发两句 → 合并窗口批处理 → 一次模型调用（此处必然路由失败）→
        // 批内首个 job 携带错误，其余 job 以空内容 Done 收尾；两句用户消息都已落盘。
        let area = tmp_area("batch");
        let e = ChatEngine::new(&area);
        let j1 = e
            .send(&parse(r#"{"conversation_id":"c1","text":"第一句"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let j2 = e
            .send(&parse(r#"{"conversation_id":"c1","text":"第二句"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let r1 = poll_until_done(&e, &j1, 30000).expect("job1 应在窗口+路由失败后完成");
        let r2 = poll_until_done(&e, &j2, 30000).expect("job2 应与 job1 同批完成");
        assert_eq!(
            r1.get("status").and_then(|v| v.as_str()),
            Some("error"),
            "无 API 配置时首个 job 应为 error: {r1:?}"
        );
        assert_eq!(
            r2.get("status").and_then(|v| v.as_str()),
            Some("done"),
            "同批后续 job 应静默 Done"
        );
        assert_eq!(
            r2.get("content").and_then(|v| v.as_str()),
            Some(""),
            "同批后续 job 不得重复携带回复内容"
        );
        // 两句用户消息都已落盘，且没有 AI 回复（路由失败）
        let conv = ChatEngine::load_conversations_at(&area);
        let msgs = conv.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(msgs.len(), 2, "两句用户消息都应落盘");
        assert!(msgs.iter().all(|m| m.get("role").and_then(|v| v.as_str()) == Some("user")));
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn single_send_completes_with_route_error() {
        // 单发（无批）也要走完整调度链路：入队 → 窗口 → 失败写回 job。
        let area = tmp_area("single");
        let e = ChatEngine::new(&area);
        let jid = e
            .send(&parse(r#"{"conversation_id":"c1","text":"你好"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        // 刚发出时应处于未完成态（pending/running），不得立即 done
        let early = e.result_get(&parse(&format!(r#"{{"job_id":"{jid}"}}"#)).unwrap()).unwrap();
        assert_eq!(early.get("done").and_then(|v| v.as_bool()), Some(false));
        let r = poll_until_done(&e, &jid, 30000).expect("job 应完成");
        assert_eq!(r.get("status").and_then(|v| v.as_str()), Some("error"));
        let err = r.get("error").and_then(|v| v.as_str()).unwrap_or("");
        assert!(err.contains("API Key") || err.contains("API"), "错误信息应指向无可用上游: {err}");
        let _ = std::fs::remove_dir_all(&area);
    }
}

#[cfg(test)]
mod parser_tests {
    use super::*;

    // 与 ai-diary manifest parses 声明一致的规则集（动作/内心/状态区分隔）
    fn persona_rules() -> Vec<ChatRule> {
        let mk = |kind: &str, open: &str, close: &str, field: &str, pattern: &str, prefixes: &[&str]| ChatRule {
            kind: kind.into(),
            open: open.into(),
            close: close.into(),
            field: field.into(),
            pattern: pattern.into(),
            strip_prefixes: prefixes.iter().map(|s| s.to_string()).collect(),
            replacement: String::new(),
        };
        vec![
            mk("section_split", "", "", "", "----", &[]),
            mk("wrapped", "（", "）", "action", "", &[]),
            mk("wrapped", "【", "】", "thought", "", &["内心想法：", "内心想法:", "想法：", "想法:"]),
            mk("inline", "（", "）", "action", "", &[]),
            mk("inline", "【", "】", "thought", "", &["内心想法：", "内心想法:", "想法：", "想法:"]),
        ]
    }

    #[test]
    fn fullwidth_parens_do_not_panic_and_are_extracted() {
        // 曾因全角括号 3 字节被 line[1..len-1] / d[s+1..e] 字节切片切在字符中间
        // panic，杀死调度 worker → 前端永久「正在思考」。以下用例覆盖全部崩溃路径。
        // 1) 独立成行的（动作）
        let (d, a, t, _) = ChatEngine::parse_output_with_rules("你好呀\n（微微一笑）\n【有点开心】", &persona_rules());
        assert_eq!(d, "你好呀");
        assert_eq!(a.as_deref(), Some("微微一笑"));
        assert_eq!(t.as_deref(), Some("有点开心"));
        // 2) 内联（…）与【…】混排（含前后多字节文本）
        let (d, a, t, _) = ChatEngine::parse_output_with_rules("我来啦（拍拍手）你看【灵机一动】这个", &persona_rules());
        assert_eq!(d, "我来啦你看这个");
        assert_eq!(a.as_deref(), Some("拍拍手"));
        assert_eq!(t.as_deref(), Some("灵机一动"));
        // 3) 只有开括号/只有闭括号（不成对）——原样保留，不得 panic
        let (d, a, _t, _) = ChatEngine::parse_output_with_rules("这有个孤单的（括号，还有一个）前面开的", &persona_rules());
        assert!(!d.is_empty());
        assert!(a.is_some() || d.contains('（'));
        let (d, _, _, _) = ChatEngine::parse_output_with_rules("闭括号在前）然后（才开", &persona_rules());
        assert!(!d.is_empty());
        // 4) emoji / 生僻字混排（多字节边界压力）
        let (d, a, _, _) = ChatEngine::parse_output_with_rules("早上好🌈（伸懒腰）☀", &persona_rules());
        assert!(a.as_deref() == Some("伸懒腰"));
        assert!(d.contains('🌈') && d.contains('☀'));
    }

    #[test]
    fn thinking_tag_leaves_no_residue() {
        // 曾误用 +1 跳过闭合标签，导致 "/thinking>" 残留进正文
        let (d, _, t, _) = ChatEngine::parse_output_with_rules("<thinking>内心盘算一下</thinking>最终答复", &persona_rules());
        assert_eq!(d, "最终答复");
        assert!(t.as_deref() == Some("内心盘算一下"));
        let (d, _, _, _) = ChatEngine::parse_output_with_rules("a<thought>x</thought>b<reasoning>y</reasoning>c", &persona_rules());
        assert_eq!(d, "abc");
    }

    #[test]
    fn delimited_rule_strips_diary_block_with_replacement() {
        // 照抄 Y20 日记协议：<{ 标题：正文 over/}> 块从正文摘除，原位留替换文案；
        // 落库由 ai-diary 自己经 chat.responded 的原始广播完成（平台不代管）。
        let mk = |open: &str, close: &str, repl: &str| ChatRule {
            kind: "delimited".into(),
            open: open.into(),
            close: close.into(),
            field: "diary".into(),
            pattern: String::new(),
            strip_prefixes: Vec::new(),
            replacement: repl.into(),
        };
        let rules = vec![mk("<{", "over/}>", "（已成功记录日记）")];
        let raw = "今天过得不错
<{日记标题：

陪用户调了半天代码

over/}>
明天继续";
        let (d, _, _, _) = ChatEngine::parse_output_with_rules(raw, &rules);
        assert!(!d.contains("over/"), "日记块必须整体摘除: {d}");
        assert!(!d.contains("陪用户调"), "日记正文不得留在对话正文: {d}");
        assert!(d.contains("（已成功记录日记）"), "替换文案应原位出现: {d}");
        assert!(d.contains("今天过得不错") && d.contains("明天继续"), "前后正文保留: {d}");
        // 两块日记 + 未闭合容错
        let raw2 = "<{a over/}>中间<{b over/}>尾<{未闭合";
        let (d2, _, _, _) = ChatEngine::parse_output_with_rules(raw2, &rules);
        assert!(d2.contains("（已成功记录日记）中间（已成功记录日记）尾"), "多处摘除: {d2}");
        assert!(d2.contains("<{未闭合"), "未闭合块原样保留: {d2}");
    }

    #[test]
    fn no_rules_means_no_protocol_platform_blind() {
        // 协议缺席 = 平台不感知：无规则时（动作）留在正文、不提取任何字段；
        // 状态区分隔符也不生效。这正是「协议所有权在插件」的执行面证据。
        let (d, a, t, sb) = ChatEngine::parse_output_with_rules(
            "你好（微笑）
----
心情：快乐",
            &[],
        );
        assert!(d.contains("（微笑）"), "无规则时括号应留在正文: {d}");
        assert!(d.contains("心情：快乐"), "无规则时状态区应留在正文: {d}");
        assert_eq!(a, None);
        assert_eq!(t, None);
        assert_eq!(sb, None);
    }

    #[test]
    fn rules_from_manifest_json_roundtrip() {
        let rules = rules_from_json(&parse(r#"[
            {"kind":"section_split","pattern":"----"},
            {"kind":"wrapped","open":"（","close":"）","field":"action"},
            {"kind":"wrapped","open":"【","close":"】","field":"thought","strip_prefixes":["内心想法："]},
            {"kind":"inline","open":"（","close":"）","field":"action"},
            {"kind":"inline","open":"【","close":"】","field":"thought"}
        ]"#).unwrap());
        assert_eq!(rules.len(), 5);
        let (d, a, t, sb) = ChatEngine::parse_output_with_rules(
            "好（点头）
【内心想法：记下了】
----
心情：平静
好感度：+3",
            &rules,
        );
        assert_eq!(d, "好");
        assert_eq!(a.as_deref(), Some("点头"));
        assert_eq!(t.as_deref(), Some("记下了"), "前缀剥离应经规则生效");
        assert_eq!(sb.as_deref(), Some("心情：平静
好感度：+3"));
    }
}
