use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use crate::json::{parse, to_string, Value};
use crate::plugin_runtime::{wait_sidecar_ready, EventSubscription, SidecarChannel};
use crate::tools::ToolSandbox;

const MAX_AGENT_ROUNDS: usize = 6;
const TOOL_OUTPUT_LIMIT: usize = 6000;
const CTX_MAX_MESSAGES: usize = 80;
const CTX_MAX_CHARS: usize = 24_000;

fn truncate(text: &str, max: usize) -> String {
    if text.chars().count() <= max {
        text.to_string()
    } else {
        let mut truncated: String = text.chars().take(max).collect();
        truncated.push_str("…(已截断)");
        truncated
    }
}

fn save_agent_audit(data_dir: &str, new_entries: &[String]) {
    use std::io::Write as _;
    use std::time::{SystemTime, UNIX_EPOCH};
    if new_entries.is_empty() {
        return;
    }
    let now = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0);
    let dir = std::path::Path::new(data_dir);
    let path = dir.join("agent_audit.json");
    let mut entries: Vec<Value> = Vec::new();
    if let Ok(raw) = std::fs::read_to_string(&path) {
        if let Ok(Value::Arr(existing)) = parse(&raw) {
            entries = existing;
        }
    }
    for entry in new_entries {
        entries.push(Value::Obj(vec![
            ("ts".into(), Value::Num(now as f64)),
            ("call".into(), Value::Str(entry.clone())),
        ]));
    }
    if entries.len() > 500 {
        let keep_from = entries.len() - 500;
        entries.drain(..keep_from);
    }
    let mut payload = to_string(&Value::Arr(entries));
    payload.push('\n');
    let _ = std::fs::create_dir_all(dir);
    let temp_path = path.with_extension("json.tmp");
    if let Ok(mut file) = std::fs::File::create(&temp_path) {
        let _ = file.write_all(payload.as_bytes());
        let _ = file.flush();
        let _ = std::fs::rename(&temp_path, &path);
    } else {
        let _ = std::fs::write(&path, payload);
    }
}

static MSG_SEQ: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);

const MASK: &str = "****";
const DEFAULT_TIMEOUT_SECS: u64 = 120;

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
    conversation_id: String,
    action: Option<String>,
    thought: Option<String>,
    raw: String,
    blocks: Vec<Value>,
    broadcast_done: bool,
    audit: Vec<String>,
    system_prompt: String,
    parse_rules: Vec<ChatRule>,
    user_text: String,
}

#[derive(Debug)]
struct PendingBatch {
    conversation_id: String,
    job_ids: Vec<String>,
}

#[derive(Debug, Clone)]
struct ChatRule {
    kind: String,
    open: String,
    close: String,
    field: String,
    pattern: String,
    strip_prefixes: Vec<String>,
    replacement: String,
}

fn rules_from_json(value: &Value) -> Vec<ChatRule> {
    let mut rules: Vec<ChatRule> = Vec::new();
    if let Some(items) = value.as_arr_ref() {
        for item in items {
            let field = |key: &str| {
                item.get(key)
                    .and_then(|field_value| field_value.as_str())
                    .unwrap_or("")
                    .to_string()
            };
            let prefixes = item
                .get("strip_prefixes")
                .and_then(|field_value| field_value.as_arr_ref())
                .map(|array| {
                    array
                        .iter()
                        .filter_map(|element| element.as_str().map(|text| text.to_string()))
                        .collect()
                })
                .unwrap_or_default();
            let replacement = item
                .get("replacement")
                .and_then(|field_value| field_value.as_str())
                .unwrap_or("")
                .to_string();
            rules.push(ChatRule {
                kind: field("kind"),
                open: field("open"),
                close: field("close"),
                field: field("field"),
                pattern: field("pattern"),
                strip_prefixes: prefixes,
                replacement,
            });
        }
    }
    rules
}

fn collect_delimited_blocks(text: &str, rules: &[ChatRule]) -> Vec<Value> {
    let mut blocks: Vec<Value> = Vec::new();
    for rule in rules.iter().filter(|rule| rule.kind == "delimited") {
        if rule.open.is_empty() || rule.close.is_empty() {
            continue;
        }
        let source = text;
        let mut cursor = 0usize;
        while let Some(open_offset) = source[cursor..].find(&rule.open) {
            let block_start = cursor + open_offset;
            let content_start = block_start + rule.open.len();
            let Some(close_offset) = source[content_start..].find(&rule.close) else {
                break;
            };
            let content_end = content_start + close_offset;
            let block_end = content_end + rule.close.len();
            let raw = source[block_start..block_end].to_string();
            blocks.push(Value::Obj(vec![
                ("field".into(), Value::Str(rule.field.clone())),
                ("open".into(), Value::Str(rule.open.clone())),
                ("close".into(), Value::Str(rule.close.clone())),
                ("pattern".into(), Value::Str(rule.pattern.clone())),
                ("raw".into(), Value::Str(raw)),
            ]));
            cursor = block_end;
        }
    }
    blocks
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum AssignMode {
    Accumulate,
    Overwrite,
    IfNone,
}

fn assign_field(
    field: &str,
    value: String,
    mode: AssignMode,
    action: &mut Option<String>,
    thought: &mut Option<String>,
) {
    if value.trim().is_empty() {
        return;
    }
    match field {
        "action" => match mode {
            AssignMode::Accumulate => match action {
                None => *action = Some(value),
                Some(existing) => *existing = format!("{existing}；{value}"),
            },
            AssignMode::Overwrite => *action = Some(value),
            AssignMode::IfNone => {
                if action.is_none() {
                    *action = Some(value);
                }
            }
        },
        "thought" => match mode {
            AssignMode::Accumulate => *thought = Some(value),
            AssignMode::Overwrite => *thought = Some(value),
            AssignMode::IfNone => {
                if thought.is_none() {
                    *thought = Some(value);
                }
            }
        },
        _ => {}
    }
}

const MERGE_WINDOW_MIN_MS: u64 = 2500;
const MERGE_WINDOW_SPAN_MS: u64 = 2500;

fn log_batch_event(area: &str, event: &str, detail: &str) {
    use std::io::Write as _;
    let dir = std::path::Path::new(area).join("logs");
    if std::fs::create_dir_all(&dir).is_err() {
        return;
    }
    let timestamp = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0);
    let detail = detail.replace(['\n', '\r', '\t'], " ");
    let line = format!("{timestamp}\t{event}\t{detail}\n");
    if let Ok(mut file) = std::fs::OpenOptions::new()
        .create(true)
        .append(true)
        .open(dir.join("chat_batch.log"))
    {
        let _ = file.write_all(line.as_bytes());
    }
}

fn panic_message(payload: &Box<dyn std::any::Any + Send>) -> String {
    if let Some(text) = payload.downcast_ref::<&str>() {
        (*text).to_string()
    } else if let Some(text) = payload.downcast_ref::<String>() {
        text.clone()
    } else {
        "未知 panic".to_string()
    }
}

#[derive(Debug)]
pub struct ChatCollector {
    channels: Arc<Mutex<HashMap<String, SidecarChannel>>>,
    subscribers: Arc<Mutex<Vec<EventSubscription>>>,
    paused: Arc<Mutex<HashSet<String>>>,
    next_id: AtomicU64,
}

impl Default for ChatCollector {
    fn default() -> Self {
        Self {
            channels: Arc::new(Mutex::new(HashMap::new())),
            subscribers: Arc::new(Mutex::new(Vec::new())),
            paused: Arc::new(Mutex::new(HashSet::new())),
            next_id: AtomicU64::new(1 << 40),
        }
    }
}

impl ChatCollector {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn refresh(
        &self,
        channels: HashMap<String, SidecarChannel>,
        subscribers: Vec<EventSubscription>,
        paused: HashSet<String>,
    ) {
        if let Ok(mut guard) = self.channels.lock() {
            *guard = channels;
        }
        if let Ok(mut guard) = self.subscribers.lock() {
            *guard = subscribers;
        }
        if let Ok(mut guard) = self.paused.lock() {
            *guard = paused;
        }
    }

    pub fn has_subscribers(&self) -> bool {
        self.subscribers
            .lock()
            .map(|subscribers| !subscribers.is_empty())
            .unwrap_or(false)
    }

    pub fn collect(&self, topic: &str, query: &str) -> Vec<Value> {
        let (subscribers, paused_plugins) = {
            let subscribers = self.subscribers.lock().unwrap_or_else(|p| p.into_inner());
            let paused_plugins = self.paused.lock().unwrap_or_else(|p| p.into_inner());
            (subscribers.clone(), paused_plugins.clone())
        };
        let mut targets: Vec<(String, String)> = Vec::new();
        let mut seen: HashSet<String> = HashSet::new();
        for subscriber in &subscribers {
            if paused_plugins.contains(&subscriber.plugin_id) {
                continue;
            }
            if !event_topic_match(&subscriber.topic, topic) {
                continue;
            }
            if seen.insert(subscriber.plugin_id.clone()) {
                targets.push((subscriber.plugin_id.clone(), subscriber.method.clone()));
            }
        }
        if targets.is_empty() || query.trim().is_empty() {
            return Vec::new();
        }
        let mut handles: Vec<thread::JoinHandle<Option<Value>>> = Vec::new();
        for (plugin_id, method) in targets {
            let channels = self.channels.clone();
            let query = query.to_string();
            let topic = topic.to_string();
            let subscriber_id = plugin_id.clone();
            let subscriber_method = method.clone();
            let request_id = self.next_id.fetch_add(1, Ordering::Relaxed);
            handles.push(thread::spawn(move || {
                let channel = {
                    let channels = channels.lock().unwrap_or_else(|p| p.into_inner());
                    channels.get(&subscriber_id).cloned()
                };
                let channel = channel?;
                if !wait_sidecar_ready(&channel.ready, 2000) {
                    return None;
                }
                let stdin_tx = match channel.stdin_tx.as_ref() {
                    Some(tx) => tx.clone(),
                    None => return None,
                };
                let params = Value::Obj(vec![("query".into(), Value::Str(query.clone()))]);
                let request = Value::Obj(vec![
                    ("jsonrpc".into(), Value::Str("2.0".into())),
                    ("method".into(), Value::Str(subscriber_method.clone())),
                    ("params".into(), params),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("id".into(), Value::Num(request_id as f64)),
                ]);
                if stdin_tx.send(to_string(&request)).is_err() {
                    return None;
                }
                let deadline = Instant::now() + Duration::from_millis(1200);
                loop {
                    if let Ok(guard) = channel.last_response.lock() {
                        if let Some(line) = guard.as_ref() {
                            if let Ok(value) = parse(line) {
                                if value.get("id").and_then(|x| x.as_u64()) == Some(request_id) {
                                    return value.get("result").cloned();
                                }
                            }
                        }
                    }
                    if Instant::now() >= deadline {
                        return None;
                    }
                    thread::sleep(Duration::from_millis(30));
                }
            }));
        }
        let mut results: Vec<Value> = Vec::new();
        for handle in handles {
            if let Ok(Some(result)) = handle.join() {
                results.push(result);
            }
        }
        results
    }
}

fn event_topic_match(sub_topic: &str, topic: &str) -> bool {
    if sub_topic == topic {
        return true;
    }
    if let Some(prefix) = sub_topic.strip_suffix(":*") {
        return topic.starts_with(prefix);
    }
    false
}

#[derive(Debug)]
pub struct ChatEngine {
    area: String,
    collector: Arc<ChatCollector>,
    jobs: Arc<Mutex<HashMap<String, JobState>>>,
    next_job: std::sync::atomic::AtomicU64,
    tools: Arc<Mutex<ToolSandbox>>,
    hist_lock: Arc<Mutex<()>>,
    pending: Arc<(Mutex<Vec<PendingBatch>>, Condvar)>,
}

impl ChatEngine {
    pub fn new(area: &str) -> Self {
        let engine = Self {
            area: area.to_string(),
            collector: Arc::new(ChatCollector::new()),
            jobs: Arc::new(Mutex::new(HashMap::new())),
            next_job: std::sync::atomic::AtomicU64::new(1),
            tools: Arc::new(Mutex::new(ToolSandbox::new())),
            hist_lock: Arc::new(Mutex::new(())),
            pending: Arc::new((Mutex::new(Vec::new()), Condvar::new())),
        };
        engine.spawn_worker();
        engine
    }

    pub fn set_collector_view(
        &self,
        channels: HashMap<String, SidecarChannel>,
        subscribers: Vec<EventSubscription>,
        paused: HashSet<String>,
    ) {
        self.collector.refresh(channels, subscribers, paused);
    }

    fn config_path(&self) -> PathBuf {
        PathBuf::from(&self.area)
            .join("api-config")
            .join("config.json")
    }

    fn conversations_path_of(area: &str) -> PathBuf {
        PathBuf::from(area)
            .join("plugins")
            .join("ai-chat")
            .join("conversations.json")
    }

    fn load_config(&self) -> Value {
        let path = self.config_path();
        match std::fs::read_to_string(&path) {
            Ok(text) => parse(&text).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        }
    }

    fn save_config(&self, config: &Value) -> Result<(), String> {
        let path = self.config_path();
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        std::fs::write(&path, to_string(config)).map_err(|e| format!("保存配置失败: {e}"))
    }

    fn mask_channels(channels: &Value) -> Value {
        let mut masked_channels: Vec<(String, Value)> = Vec::new();
        if let Value::Obj(fields) = channels {
            for (channel_name, channel) in fields {
                let mut masked_fields = Vec::new();
                if let Value::Obj(channel_fields) = channel {
                    for (key, value) in channel_fields {
                        let masked_value = if key == "upstreams" {
                            let mut upstreams = Vec::new();
                            if let Value::Arr(items) = value {
                                for item in items {
                                    let mut upstream_fields = Vec::new();
                                    if let Value::Obj(fields) = item {
                                        for (field_key, field_value) in fields {
                                            let masked = match field_key.as_str() {
                                                "api_key" => {
                                                    if field_value
                                                        .as_str()
                                                        .map(|text| !text.is_empty())
                                                        .unwrap_or(false)
                                                    {
                                                        Value::Str(MASK.to_string())
                                                    } else {
                                                        Value::Str(String::new())
                                                    }
                                                }
                                                "fallback_keys" => {
                                                    let mut fallback_keys = Vec::new();
                                                    if let Value::Arr(keys) = field_value {
                                                        for key_value in keys {
                                                            if key_value
                                                                .as_str()
                                                                .map(|text| !text.is_empty())
                                                                .unwrap_or(false)
                                                            {
                                                                fallback_keys.push(Value::Str(
                                                                    MASK.to_string(),
                                                                ));
                                                            } else {
                                                                fallback_keys.push(Value::Str(
                                                                    String::new(),
                                                                ));
                                                            }
                                                        }
                                                    }
                                                    Value::Arr(fallback_keys)
                                                }
                                                _ => field_value.clone(),
                                            };
                                            upstream_fields.push((field_key.clone(), masked));
                                        }
                                    }
                                    upstreams.push(Value::Obj(upstream_fields));
                                }
                            }
                            Value::Arr(upstreams)
                        } else {
                            value.clone()
                        };
                        masked_fields.push((key.clone(), masked_value));
                    }
                }
                masked_channels.push((channel_name.clone(), Value::Obj(masked_fields)));
            }
        }
        Value::Obj(masked_channels)
    }

    fn is_masked(value: &Value) -> bool {
        match value {
            Value::Str(text) => text.is_empty() || text == MASK,
            Value::Null => true,
            _ => false,
        }
    }

    fn merge_channels(target: &Value, updates: &Value) -> Value {
        let mut merged_channels: Vec<(String, Value)> = Vec::new();
        let mut target_map: HashMap<String, Value> = HashMap::new();
        if let Value::Obj(fields) = target {
            for (key, value) in fields {
                target_map.insert(key.clone(), value.clone());
            }
        }
        if let Value::Obj(update_fields_outer) = updates {
            for (channel_name, channel_update) in update_fields_outer {
                let current = target_map
                    .get(channel_name)
                    .cloned()
                    .unwrap_or(Value::Obj(vec![
                        ("upstreams".into(), Value::Arr(vec![])),
                        ("fallback_to_chat".into(), Value::Bool(true)),
                    ]));
                let mut merged_fields: Vec<(String, Value)> = Vec::new();
                if let Value::Obj(current_fields) = &current {
                    for (key, value) in current_fields {
                        let merged_value = match key.as_str() {
                            "upstreams" => {
                                let incoming = channel_update.get("upstreams");
                                match incoming {
                                    Some(Value::Arr(incoming_list))
                                        if !incoming_list.is_empty() =>
                                    {
                                        let mut existing: Vec<(String, Value)> = Vec::new();
                                        if let Value::Arr(existing_entries) = value {
                                            existing = match existing_entries.iter().next() {
                                                Some(Value::Obj(fields)) => fields.clone(),
                                                _ => vec![],
                                            };
                                        }
                                        let mut merged_upstreams: Vec<Value> = Vec::new();
                                        for incoming_entry in incoming_list.iter() {
                                            let previous: Vec<(String, Value)> = existing.clone();
                                            let mut merged_map: HashMap<String, Value> =
                                                HashMap::new();
                                            for (previous_key, previous_value) in &previous {
                                                merged_map.insert(
                                                    previous_key.clone(),
                                                    previous_value.clone(),
                                                );
                                            }
                                            if let Value::Obj(incoming_fields) = incoming_entry {
                                                for (field_key, field_value) in incoming_fields {
                                                    if field_key == "api_key"
                                                        && Self::is_masked(field_value)
                                                    {
                                                        continue;
                                                    }
                                                    if field_key == "fallback_keys" {
                                                        let mut masked_keys: Vec<Value> =
                                                            Vec::new();
                                                        if let Value::Arr(keys) = field_value {
                                                            for key_value in keys.iter() {
                                                                if Self::is_masked(key_value) {
                                                                    masked_keys.push(Value::Str(
                                                                        MASK.to_string(),
                                                                    ));
                                                                } else {
                                                                    masked_keys
                                                                        .push(key_value.clone());
                                                                }
                                                            }
                                                        }
                                                        merged_map.insert(
                                                            field_key.clone(),
                                                            Value::Arr(masked_keys),
                                                        );
                                                    } else {
                                                        merged_map.insert(
                                                            field_key.clone(),
                                                            field_value.clone(),
                                                        );
                                                    }
                                                }
                                            }
                                            merged_upstreams
                                                .push(Value::Obj(merged_map.into_iter().collect()));
                                        }
                                        Value::Arr(merged_upstreams)
                                    }
                                    _ => value.clone(),
                                }
                            }
                            "fallback_to_chat" => {
                                if let Some(flag) = channel_update.get("fallback_to_chat") {
                                    if flag.as_bool().is_some() {
                                        flag.clone()
                                    } else {
                                        value.clone()
                                    }
                                } else {
                                    value.clone()
                                }
                            }
                            _ => value.clone(),
                        };
                        merged_fields.push((key.clone(), merged_value));
                    }
                }
                merged_channels.push((channel_name.clone(), Value::Obj(merged_fields)));
            }
        }
        for (key, value) in target_map {
            if !merged_channels
                .iter()
                .any(|(channel_key, _)| channel_key == &key)
            {
                merged_channels.push((key.clone(), value));
            }
        }
        Value::Obj(merged_channels)
    }

    fn provider_presets(_cfg: &Value) -> Value {
        let presets = [
            (
                "deepseek",
                "DeepSeek",
                "https://api.deepseek.com",
                "deepseek-chat",
            ),
            ("openai", "OpenAI", "https://api.openai.com", "gpt-4o-mini"),
            (
                "zhipu",
                "智谱",
                "https://open.bigmodel.cn/api/paas",
                "glm-4-flash",
            ),
            (
                "qwen",
                "通义千问",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen-plus",
            ),
            (
                "moonshot",
                "Moonshot",
                "https://api.moonshot.cn",
                "moonshot-v1-8k",
            ),
            (
                "claude",
                "Claude",
                "https://api.anthropic.com",
                "claude-3-5-sonnet-latest",
            ),
        ];
        let preset_values: Vec<Value> = presets
            .iter()
            .map(|(id, label, base_url, model)| {
                Value::Obj(vec![
                    ("id".into(), Value::Str(id.to_string())),
                    ("label".into(), Value::Str(label.to_string())),
                    ("base_url".into(), Value::Str(base_url.to_string())),
                    (
                        "chat_path".into(),
                        Value::Str("/chat/completions".to_string()),
                    ),
                    ("default_model".into(), Value::Str(model.to_string())),
                    (
                        "auth_header".into(),
                        Value::Str("Authorization".to_string()),
                    ),
                    ("auth_prefix".into(), Value::Str("Bearer ".to_string())),
                    ("supports_tools".into(), Value::Bool(true)),
                ])
            })
            .collect();
        Value::Arr(preset_values)
    }

    pub fn config_get(&self) -> Value {
        let mut config = self.load_config();
        let mut object = if let Value::Obj(fields) = &config {
            fields.clone()
        } else {
            vec![]
        };
        let channels = object
            .iter()
            .find(|(key, _)| key == "channels")
            .map(|(_, value)| value.clone())
            .unwrap_or(Value::Obj(vec![]));
        let masked = Self::mask_channels(&channels);
        if let Some(slot) = object.iter_mut().find(|(key, _)| key == "channels") {
            slot.1 = masked;
        } else {
            object.push(("channels".into(), masked));
        }
        object.retain(|(key, _)| key != "providers" || false);
        config = Value::Obj(object);
        let mut fields = if let Value::Obj(fields) = &config {
            fields.clone()
        } else {
            vec![]
        };
        fields.push(("presets".into(), Self::provider_presets(&config)));
        Value::Obj(fields)
    }

    pub fn config_set(&self, updates: &Value) -> Result<Value, String> {
        let updates = updates.get("updates").unwrap_or(updates);
        let mut config = self.load_config();
        let mut object = if let Value::Obj(fields) = &config {
            fields.clone()
        } else {
            vec![]
        };
        let channels = object
            .iter()
            .find(|(key, _)| key == "channels")
            .map(|(_, value)| value.clone())
            .unwrap_or(Value::Obj(vec![]));
        if let Some(update) = updates.get("channels") {
            let merged = Self::merge_channels(&channels, update);
            if let Some(slot) = object.iter_mut().find(|(key, _)| key == "channels") {
                slot.1 = merged;
            } else {
                object.push(("channels".into(), merged));
            }
        }
        if let Some(update) = updates.get("defaults") {
            if let Some(slot) = object.iter_mut().find(|(key, _)| key == "defaults") {
                if let Value::Obj(defaults_fields) = &mut slot.1 {
                    if let Value::Obj(update_fields) = update {
                        for (key, value) in update_fields {
                            defaults_fields.retain(|(existing_key, _)| existing_key != key);
                            defaults_fields.push((key.clone(), value.clone()));
                        }
                    }
                }
            }
        }
        config = Value::Obj(object);
        self.save_config(&config)?;
        let mut response_fields = if let Value::Obj(fields) = &config {
            fields.clone()
        } else {
            vec![]
        };
        if let Some(slot) = response_fields
            .iter_mut()
            .find(|(key, _)| key == "channels")
        {
            slot.1 = Self::mask_channels(&slot.1);
        }
        let _ = &mut response_fields;
        let mut response_config = Value::Obj(response_fields);
        let mut fields = if let Value::Obj(fields) = &response_config {
            fields.clone()
        } else {
            vec![]
        };
        fields.push(("presets".into(), Self::provider_presets(&config)));
        response_config = Value::Obj(fields);
        Ok(Value::Obj(vec![
            ("saved".into(), Value::Bool(true)),
            ("config".into(), response_config),
        ]))
    }

    pub fn presets_list(&self) -> Value {
        let mut config = self.load_config();
        let _ = &mut config;
        Self::provider_presets(&Value::Obj(vec![]))
    }

    fn enabled_upstreams(config: &Value) -> Vec<Value> {
        let mut upstreams = Vec::new();
        if let Some(channels) = config.get("channels") {
            if let Some(chat) = channels.get("chat") {
                if let Some(Value::Arr(items)) = chat.get("upstreams") {
                    for upstream in items {
                        let enabled = upstream
                            .get("enabled")
                            .and_then(|value| value.as_bool())
                            .unwrap_or(true);
                        let has_key = upstream
                            .get("api_key")
                            .and_then(|value| value.as_str())
                            .map(|key| !key.is_empty() && key != MASK)
                            .unwrap_or(false);
                        if enabled && has_key {
                            upstreams.push(upstream.clone());
                        }
                    }
                }
            }
        }
        upstreams
    }

    fn try_openai_upstream(
        upstream: &Value,
        messages: &Value,
        tools_json: Option<&Value>,
    ) -> Result<(String, String, Value, Option<Value>), String> {
        let base = upstream
            .get("base_url")
            .and_then(|value| value.as_str())
            .unwrap_or_default()
            .trim_end_matches('/')
            .to_string();
        let model = upstream
            .get("model")
            .and_then(|value| value.as_str())
            .unwrap_or("deepseek-chat")
            .to_string();
        let max_tokens = upstream
            .get("max_tokens")
            .and_then(|value| value.as_u64())
            .unwrap_or(2048);
        let temperature = upstream
            .get("temperature")
            .and_then(|value| value.as_f64())
            .unwrap_or(0.8);
        let mut keys: Vec<String> = Vec::new();
        if let Some(api_key) = upstream.get("api_key").and_then(|value| value.as_str()) {
            if !api_key.is_empty() {
                keys.push(api_key.to_string());
            }
        }
        if let Some(Value::Arr(fallback_keys)) = upstream.get("fallback_keys") {
            for fallback_key in fallback_keys {
                if let Some(key_text) = fallback_key.as_str() {
                    if !key_text.is_empty() && key_text != MASK {
                        keys.push(key_text.to_string());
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
        if let Some(Value::Arr(tools)) = tools_json {
            if !tools.is_empty() {
                body_fields.push(("tools".into(), Value::Arr(tools.clone())));
            }
        }
        let body = Value::Obj(body_fields);

        let mut last_error = String::from("无可用 Key");
        for key in &keys {
            match Self::post_json(&url, &body, key) {
                Ok(bytes) => {
                    let text = String::from_utf8_lossy(&bytes).to_string();
                    match parse(&text) {
                        Ok(value) => {
                            match value
                                .get("choices")
                                .and_then(|choices| choices.as_arr_ref())
                                .and_then(|choices| choices.first())
                                .and_then(|choice| choice.get("message"))
                            {
                                Some(message) => {
                                    let content = message
                                        .get("content")
                                        .and_then(|field| field.as_str())
                                        .unwrap_or("")
                                        .to_string();
                                    let reasoning = message
                                        .get("reasoning_content")
                                        .and_then(|field| field.as_str())
                                        .unwrap_or("")
                                        .to_string();
                                    let tool_calls = message.get("tool_calls").cloned();
                                    let usage = value.get("usage").cloned().unwrap_or(Value::Null);
                                    let _ = reasoning;
                                    return Ok((content, model, usage, tool_calls));
                                }
                                None => {
                                    last_error = format!(
                                        "响应缺少 choices: message: {}",
                                        text.chars().take(200).collect::<String>()
                                    );
                                }
                            }
                        }
                        Err(error) => {
                            last_error = format!("响应解析失败: {}", error);
                        }
                    }
                }
                Err(error) => {
                    last_error = error;
                }
            }
        }
        Err(last_error)
    }

    fn try_claude_upstream(
        upstream: &Value,
        messages: &Value,
    ) -> Result<(String, String, Value, Option<Value>), String> {
        let base = upstream
            .get("base_url")
            .and_then(|value| value.as_str())
            .unwrap_or_default()
            .trim_end_matches('/')
            .to_string();
        let model = upstream
            .get("model")
            .and_then(|value| value.as_str())
            .unwrap_or("claude-3-5-sonnet-latest")
            .to_string();
        let max_tokens = upstream
            .get("max_tokens")
            .and_then(|value| value.as_u64())
            .unwrap_or(2048);
        let key = upstream
            .get("api_key")
            .and_then(|value| value.as_str())
            .and_then(|key_text| {
                if key_text.is_empty() || key_text == MASK {
                    None
                } else {
                    Some(key_text.to_string())
                }
            });
        let Some(key) = key else {
            return Err("Claude 上游无可用 API Key".into());
        };
        let url = format!("{}/v1/messages", base);

        let mut system = String::new();
        let mut claude_messages: Vec<Value> = Vec::new();
        if let Value::Arr(items) = messages {
            for message in items {
                let role = message
                    .get("role")
                    .and_then(|value| value.as_str())
                    .unwrap_or("user");
                let content = message
                    .get("content")
                    .and_then(|value| value.as_str())
                    .unwrap_or("");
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
        let bytes = Self::post_json(&url, &body, &key)?;
        let text = String::from_utf8_lossy(&bytes).to_string();
        let value = parse(&text).map_err(|error| format!("Claude 响应解析失败: {error}"))?;
        let content = match value
            .get("content")
            .and_then(|choices| choices.as_arr_ref())
            .and_then(|choices| choices.first())
        {
            Some(message) => message
                .get("text")
                .and_then(|field| field.as_str())
                .unwrap_or("")
                .to_string(),
            None => {
                return Err(format!(
                    "Claude 响应缺 content: {}",
                    text.chars().take(200).collect::<String>()
                ));
            }
        };
        let resolved_model = value
            .get("model")
            .and_then(|field| field.as_str())
            .unwrap_or(&model)
            .to_string();
        let usage = value.get("usage").cloned().unwrap_or(Value::Null);
        Ok((content, resolved_model, usage, None))
    }

    fn post_json(url: &str, body: &Value, api_key: &str) -> Result<Vec<u8>, String> {
        let client = reqwest::blocking::Client::builder()
            .timeout(std::time::Duration::from_secs(DEFAULT_TIMEOUT_SECS))
            .build()
            .map_err(|e| format!("HTTP 客户端初始化失败: {e}"))?;
        let is_claude = url.contains("/v1/messages");
        let response = if is_claude {
            client
                .post(url)
                .header("x-api-key", api_key)
                .header("anthropic-version", "2023-06-01")
                .header("Content-Type", "application/json")
                .body(to_string(body))
                .send()
        } else {
            client
                .post(url)
                .header("Authorization", format!("Bearer {}", api_key))
                .header("Content-Type", "application/json")
                .body(to_string(body))
                .send()
        };
        match response {
            Ok(response) => {
                let status = response.status().as_u16();
                let bytes = response
                    .bytes()
                    .map_err(|e| format!("读取响应失败: {e}"))?
                    .to_vec();
                if status != 200 {
                    let text = String::from_utf8_lossy(&bytes).to_string();
                    return Err(format!(
                        "API 错误 ({}): {}",
                        status,
                        text.chars().take(300).collect::<String>()
                    ));
                }
                Ok(bytes)
            }
            Err(e) => Err(format!("API 请求失败: {e}")),
        }
    }

    fn router_chat_with_cfg(
        config: &Value,
        messages: &Value,
        tools_json: Option<&Value>,
    ) -> Result<(String, String, Value, Option<Value>), String> {
        let upstreams = Self::enabled_upstreams(config);
        if upstreams.is_empty() {
            return Err("未配置可用 API Key，请先到 API 配置设置".into());
        }
        let mut last_err = String::new();
        for upstream in &upstreams {
            let provider = upstream
                .get("provider")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_lowercase();
            let result = if provider.contains("claude") || provider.contains("anthropic") {
                Self::try_claude_upstream(upstream, messages)
            } else {
                Self::try_openai_upstream(upstream, messages, tools_json)
            };
            match result {
                Ok(response) => return Ok(response),
                Err(e) => {
                    last_err = format!("上游 {} 失败: {}", provider, e);
                }
            }
        }
        Err(last_err)
    }

    fn build_tools_schema(tools: &Arc<Mutex<ToolSandbox>>) -> Result<Value, String> {
        let sandbox = tools.lock().map_err(|e| format!("工具沙箱锁定失败: {e}"))?;
        let mut functions: Vec<Value> = Vec::new();
        for def in sandbox.list_tools() {
            let mut properties = Value::Obj(Vec::new());
            let mut required: Vec<Value> = Vec::new();
            if let Value::Obj(entries) = &mut properties {
                for param in def.param_schemas() {
                    entries.push((
                        param.name.clone(),
                        Value::Obj(vec![
                            ("type".into(), Value::Str(param.param_type.clone())),
                            ("description".into(), Value::Str(param.description.clone())),
                        ]),
                    ));
                    if param.required {
                        required.push(Value::Str(param.name.clone()));
                    }
                }
            }
            functions.push(Value::Obj(vec![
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
                                ("properties".into(), properties),
                                ("required".into(), Value::Arr(required)),
                            ]),
                        ),
                    ]),
                ),
            ]));
        }
        Ok(Value::Arr(functions))
    }

    fn chat_current_local_time() -> String {
        use std::process::Command;
        let output = Command::new("powershell")
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-Command",
                "Get-Date -Format 'yyyy-MM-dd HH:mm'",
            ])
            .output();
        match output {
            Ok(output) if output.status.success() => {
                let text = String::from_utf8_lossy(&output.stdout);
                let text = text.trim();
                if text.is_empty() {
                    "未知".to_string()
                } else {
                    text.to_string()
                }
            }
            _ => {
                let seconds = SystemTime::now()
                    .duration_since(UNIX_EPOCH)
                    .map(|duration| duration.as_secs())
                    .unwrap_or(0);
                format!("unix-{seconds}")
            }
        }
    }

    fn run_agent(
        tools: &Arc<Mutex<ToolSandbox>>,
        config: &Value,
        mut messages: Value,
        max_rounds: usize,
    ) -> Result<(String, String, Value, Vec<String>), String> {
        let time_msg = Value::Obj(vec![
            ("role".into(), Value::Str("system".into())),
            (
                "content".into(),
                Value::Str(format!(
                    "当前本地时间：{}。",
                    Self::chat_current_local_time()
                )),
            ),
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
            let (content, model_name, usage_value, tool_calls) =
                Self::router_chat_with_cfg(config, &messages, Some(&tools_schema))?;
            if !model_name.is_empty() {
                model = model_name;
            }
            if !matches!(usage_value, Value::Null) {
                usage = usage_value;
            }
            let calls = match tool_calls {
                Some(Value::Arr(calls)) if !calls.is_empty() => calls,
                _ => return Ok((content, model, usage, audit)),
            };
            if let Value::Arr(items) = &mut messages {
                items.push(Value::Obj(vec![
                    ("role".into(), Value::Str("assistant".into())),
                    ("content".into(), Value::Str(String::new())),
                    ("tool_calls".into(), Value::Arr(calls.clone())),
                ]));
            }
            let mut tool_msgs: Vec<Value> = Vec::new();
            for tool_call in &calls {
                let id = tool_call
                    .get("id")
                    .and_then(|value| value.as_str())
                    .unwrap_or("")
                    .to_string();
                let name = tool_call
                    .get("function")
                    .and_then(|function| function.get("name"))
                    .and_then(|value| value.as_str())
                    .unwrap_or("")
                    .to_string();
                let arguments_json = tool_call
                    .get("function")
                    .and_then(|function| function.get("arguments"))
                    .and_then(|value| value.as_str())
                    .unwrap_or("{}")
                    .to_string();
                let args = parse(&arguments_json).unwrap_or_else(|_| Value::Obj(Vec::new()));
                let result = {
                    let mut sandbox = tools.lock().map_err(|e| format!("工具沙箱锁定失败: {e}"))?;
                    match sandbox.invoke(&name, &args) {
                        Ok(value) => to_string(&value),
                        Err(e) => format!("{{\"error\":\"{}\"}}", e.replace('"', "\\\"")),
                    }
                };
                audit.push(format!(
                    "{}({}) -> {}",
                    name,
                    truncate(&arguments_json, 200),
                    truncate(&result, 120)
                ));
                tool_msgs.push(Value::Obj(vec![
                    ("role".into(), Value::Str("tool".into())),
                    ("tool_call_id".into(), Value::Str(id)),
                    (
                        "content".into(),
                        Value::Str(truncate(&result, TOOL_OUTPUT_LIMIT)),
                    ),
                ]));
            }
            if let Value::Arr(items) = &mut messages {
                items.extend(tool_msgs);
            }
        }
    }

    fn strip_ctrl_tokens(text: &str) -> String {
        let mut remaining = text.to_string();
        let mut cleaned = String::new();
        loop {
            match remaining.find("<|") {
                None => {
                    cleaned.push_str(&remaining);
                    break;
                }
                Some(open_index) => {
                    let tail = &remaining[open_index + 2..];
                    match tail.find("|>") {
                        None => {
                            cleaned.push_str(&remaining);
                            break;
                        }
                        Some(close_offset) => {
                            cleaned.push_str(&remaining[..open_index]);
                            remaining = tail[close_offset + 2..].to_string();
                        }
                    }
                }
            }
        }
        cleaned.trim().to_string()
    }

    fn extract_thinking(text: &str) -> (String, Option<String>) {
        let mut remaining = text.to_string();
        let mut thought: Option<String> = None;
        let opens = ["<thinking>", "<thought>", "<reasoning>"];
        loop {
            let mut candidates: Vec<(usize, &str)> = Vec::new();
            for tag in opens {
                if let Some(position) = remaining.find(tag) {
                    candidates.push((position, tag));
                }
            }
            if candidates.is_empty() {
                break;
            }
            candidates.sort_by_key(|(position, _)| *position);
            let (open_pos, open_tag) = candidates[0];
            let inner_start = open_pos + open_tag.len();
            let close_tag = format!("</{}", &open_tag[1..]);
            if let Some(close_offset) = remaining[inner_start..].find(&close_tag) {
                let inner = remaining[inner_start..inner_start + close_offset]
                    .trim()
                    .to_string();
                if thought.is_none() && !inner.is_empty() {
                    thought = Some(inner);
                }
                remaining = format!(
                    "{}{}",
                    &remaining[..open_pos],
                    &remaining[inner_start + close_offset + close_tag.len()..]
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

    fn apply_strip_prefixes(text: &str, prefixes: &[String]) -> String {
        let trimmed = text.trim();
        for prefix in prefixes {
            if !prefix.is_empty() && trimmed.starts_with(prefix.as_str()) {
                return trimmed[prefix.len()..].trim().to_string();
            }
        }
        trimmed.to_string()
    }

    fn strip_wrapped(line: &str, open: &str, close: &str) -> Option<String> {
        let inner = line.strip_prefix(open)?.strip_suffix(close)?;
        Some(inner.trim().to_string())
    }

    fn take_inline(text: &str, open: &str, close: &str) -> (String, Option<String>) {
        if let Some(start) = text.find(open) {
            if let Some(close_offset) = text[start + open.len()..].find(close) {
                let end = start + open.len() + close_offset;
                let inner = text[start + open.len()..end].trim().to_string();
                let rest = format!("{}{}", &text[..start], &text[end + close.len()..]);
                return (rest, Some(inner));
            }
        }
        (text.to_string(), None)
    }

    fn parse_output_with_rules(
        text: &str,
        rules: &[ChatRule],
    ) -> (String, Option<String>, Option<String>, Option<String>) {
        let text = Self::strip_ctrl_tokens(text);
        let (remaining, thinking) = Self::extract_thinking(&text);

        let mut body = remaining;
        let mut state_block: Option<String> = None;
        if let Some(section_rule) = rules
            .iter()
            .find(|rule| rule.kind == "section_split" && !rule.pattern.is_empty())
        {
            let separator_char = section_rule.pattern.chars().next().unwrap_or('-');
            let min_length = section_rule.pattern.chars().count().max(3);
            let split_position = body.split('\n').position(|line| {
                let trimmed = line.trim();
                trimmed.chars().count() >= min_length
                    && trimmed.chars().all(|ch| ch == separator_char)
            });
            if let Some(split_at) = split_position {
                let head: Vec<String> = body
                    .split('\n')
                    .take(split_at)
                    .map(|part| part.to_string())
                    .collect();
                let tail: Vec<String> = body
                    .split('\n')
                    .skip(split_at + 1)
                    .map(|part| part.to_string())
                    .collect();
                body = head.join("\n").trim().to_string();
                state_block = if tail.is_empty() {
                    None
                } else {
                    Some(tail.join("\n").trim().to_string())
                };
            }
        }
        let body_before_rules = body.clone();

        for rule in rules.iter().filter(|rule| rule.kind == "delimited") {
            if rule.open.is_empty() || rule.close.is_empty() {
                continue;
            }
            let source = body.as_str();
            let mut cleaned = String::new();
            let mut cursor = 0usize;
            loop {
                match source[cursor..].find(&rule.open) {
                    Some(open_offset) => {
                        let block_start = cursor + open_offset;
                        match source[block_start + rule.open.len()..].find(&rule.close) {
                            Some(close_offset) => {
                                let close_pos = block_start + rule.open.len() + close_offset;
                                cleaned.push_str(&source[cursor..block_start]);
                                cleaned.push_str(&rule.replacement);
                                cursor = close_pos + rule.close.len();
                            }
                            None => {
                                cleaned.push_str(&source[cursor..]);
                                break;
                            }
                        }
                    }
                    None => {
                        cleaned.push_str(&source[cursor..]);
                        break;
                    }
                }
            }
            body = cleaned;
        }

        let mut action: Option<String> = None;
        let mut thought: Option<String> = None;
        for rule in rules
            .iter()
            .filter(|rule| rule.kind == "wrapped" || rule.kind == "inline")
        {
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
                        let value = Self::apply_strip_prefixes(&inner, &rule.strip_prefixes);
                        let mode = if rule.field == "action" {
                            AssignMode::Accumulate
                        } else {
                            AssignMode::Overwrite
                        };
                        assign_field(&rule.field, value, mode, &mut action, &mut thought);
                        continue;
                    }
                    cleaned.push(line.to_string());
                } else {
                    let mut remaining_line = line.to_string();
                    let mut captured: Option<String> = None;
                    loop {
                        let (rest, captured_part) =
                            Self::take_inline(&remaining_line, &rule.open, &rule.close);
                        remaining_line = rest;
                        match captured_part {
                            Some(value) => {
                                if captured.is_none() {
                                    captured = Some(value);
                                }
                            }
                            None => break,
                        }
                    }
                    if let Some(raw_value) = captured {
                        let value = Self::apply_strip_prefixes(&raw_value, &rule.strip_prefixes);
                        assign_field(
                            &rule.field,
                            value,
                            AssignMode::IfNone,
                            &mut action,
                            &mut thought,
                        );
                    }
                    let leftover = remaining_line.trim().to_string();
                    if !leftover.is_empty() {
                        cleaned.push(leftover);
                    }
                }
            }
            body = cleaned.join("\n");
        }

        let mut dialogue = body.trim().to_string();
        if dialogue.is_empty() && !body_before_rules.trim().is_empty() {
            dialogue = body_before_rules.trim().to_string();
        }
        if thought.is_none() {
            if let Some(thinking_text) = thinking {
                if !thinking_text.is_empty() {
                    let prefixes: Vec<String> = rules
                        .iter()
                        .filter(|rule| rule.field == "thought")
                        .flat_map(|rule| rule.strip_prefixes.iter().cloned())
                        .collect();
                    thought = Some(Self::apply_strip_prefixes(&thinking_text, &prefixes));
                }
            }
        }
        (dialogue, action, thought, state_block)
    }

    fn next_message_id() -> String {
        let millis = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_millis())
            .unwrap_or(0);
        let seq = MSG_SEQ.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        format!("m{millis}{seq:04}")
    }

    fn ensure_ids(conversation_id: &str, msgs: &mut [Value]) {
        for (index, message) in msgs.iter_mut().enumerate() {
            if let Value::Obj(fields) = message {
                if !fields.iter().any(|(key, _)| key == "id") {
                    fields.insert(
                        0,
                        (
                            "id".into(),
                            Value::Str(format!("{conversation_id}#{index}")),
                        ),
                    );
                }
            }
        }
    }

    fn load_conversations_at(area: &str) -> Value {
        let path = Self::conversations_path_of(area);
        let mut conversations = match std::fs::read_to_string(&path) {
            Ok(text) => parse(&text).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        };
        if let Value::Obj(fields) = &mut conversations {
            for (conversation_id, messages) in fields.iter_mut() {
                if let Value::Arr(message_list) = messages {
                    Self::ensure_ids(conversation_id, message_list);
                }
            }
        }
        conversations
    }

    fn save_conversations_at(area: &str, conversations: &Value) -> Result<(), String> {
        use std::io::Write as _;
        let path = Self::conversations_path_of(area);
        if let Some(dir) = path.parent() {
            let _ = std::fs::create_dir_all(dir);
        }
        let mut payload = to_string(conversations);
        payload.push('\n');
        let temp_path = path.with_extension("json.tmp");
        match std::fs::File::create(&temp_path) {
            Ok(mut file) => {
                let written = file
                    .write_all(payload.as_bytes())
                    .and_then(|_| file.flush());
                if let Err(e) = written {
                    return Err(format!("保存历史失败: {e}"));
                }
                std::fs::rename(&temp_path, &path).map_err(|e| format!("保存历史失败: {e}"))
            }
            Err(_) => std::fs::write(&path, payload).map_err(|e| format!("保存历史失败: {e}")),
        }
    }

    fn add_message_impl(
        area: &str,
        hist_lock: &Mutex<()>,
        conversation_id: &str,
        role: &str,
        content: &str,
        meta: Option<&Value>,
    ) {
        let _guard = hist_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut conversations = Self::load_conversations_at(area);
        let mut object = if let Value::Obj(fields) = &conversations {
            fields.clone()
        } else {
            vec![]
        };
        let mut list: Vec<Value> = object
            .iter()
            .find(|(key, _)| key == conversation_id)
            .map(|(_, value)| match value {
                Value::Arr(existing) => existing.clone(),
                _ => vec![],
            })
            .unwrap_or_default();
        let mut entry = vec![
            ("id".into(), Value::Str(Self::next_message_id())),
            ("role".into(), Value::Str(role.to_string())),
            ("content".into(), Value::Str(content.to_string())),
            ("timestamp".into(), Value::Str(Self::now_iso())),
        ];
        if let Some(meta_value) = meta {
            entry.push(("meta".into(), meta_value.clone()));
        }
        list.push(Value::Obj(entry));
        if let Some(slot) = object.iter_mut().find(|(key, _)| key == conversation_id) {
            slot.1 = Value::Arr(list);
        } else {
            object.push((conversation_id.to_string(), Value::Arr(list)));
        }
        conversations = Value::Obj(object);
        let _ = Self::save_conversations_at(area, &conversations);
    }

    fn load_conversations(&self) -> Value {
        Self::load_conversations_at(&self.area)
    }

    fn add_message(&self, conversation_id: &str, role: &str, content: &str, meta: Option<&Value>) {
        Self::add_message_impl(
            &self.area,
            &self.hist_lock,
            conversation_id,
            role,
            content,
            meta,
        );
    }

    fn now_iso() -> String {
        let seconds = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|duration| duration.as_secs())
            .unwrap_or(0);
        format!("{:03}", seconds.to_string() + "000")
    }

    pub fn clear_memory(&self) -> usize {
        let _guard = self
            .hist_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let conversations = Self::load_conversations_at(&self.area);
        let count = if let Value::Obj(fields) = &conversations {
            fields.len()
        } else {
            0
        };
        let _ = std::fs::remove_file(Self::conversations_path_of(&self.area));
        count
    }

    fn context_messages_from_history(area: &str, conversation_id: &str) -> Value {
        let conversations = Self::load_conversations_at(area);
        let mut selected: Vec<Value> = Vec::new();
        if let Some(msgs) = conversations
            .get(conversation_id)
            .and_then(|v| v.as_arr_ref())
        {
            for message in msgs {
                let role = message.get("role").and_then(|v| v.as_str()).unwrap_or("");
                let content = message
                    .get("content")
                    .and_then(|v| v.as_str())
                    .unwrap_or("");
                if (role != "user" && role != "assistant") || content.trim().is_empty() {
                    continue;
                }
                selected.push(Value::Obj(vec![
                    ("role".into(), Value::Str(role.to_string())),
                    ("content".into(), Value::Str(content.to_string())),
                ]));
            }
        }
        let mut start_index = selected.len();
        let mut total_chars = 0usize;
        for message in selected.iter().rev() {
            let char_count = message
                .get("content")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .chars()
                .count();
            if total_chars + char_count > CTX_MAX_CHARS
                || selected.len() - start_index >= CTX_MAX_MESSAGES
            {
                break;
            }
            total_chars += char_count;
            start_index -= 1;
        }
        let tail_messages = selected.split_off(start_index.min(selected.len()));
        Value::Arr(tail_messages)
    }

    pub fn send(&self, params: &Value) -> Result<Value, String> {
        let _legacy_messages = params.get("messages").cloned().unwrap_or(Value::Null);
        let parse_rules =
            rules_from_json(&params.get("parse_rules").cloned().unwrap_or(Value::Null));
        let conversation_id = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .unwrap_or("default")
            .to_string();

        let user_text = match params.get("text").and_then(|v| v.as_str()) {
            Some(text) => text.to_string(),
            None => Self::msg_text(&_legacy_messages),
        };
        if user_text.trim().is_empty() {
            return Err("缺用户消息（text 或 messages 末条 content）".into());
        }
        self.add_message(&conversation_id, "user", &user_text, None);

        let job_id = self
            .next_job
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst)
            .to_string();
        let system_prompt = params
            .get("system_prompt")
            .and_then(|v| v.as_str())
            .unwrap_or("")
            .to_string();
        {
            let mut jobs = self
                .jobs
                .lock()
                .map_err(|e| format!("job 表锁定失败:{e}"))?;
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

        {
            let (queue_lock, condvar) = &*self.pending;
            let mut queue = queue_lock
                .lock()
                .map_err(|e| format!("调度队列锁定失败:{e}"))?;
            queue.push(PendingBatch {
                conversation_id: conversation_id.clone(),
                job_ids: vec![job_id.clone()],
            });
            condvar.notify_all();
        }

        Ok(Value::Obj(vec![(
            "job_id".into(),
            Value::Str(job_id.clone()),
        )]))
    }

    fn spawn_worker(&self) {
        let pending = self.pending.clone();
        let jobs = self.jobs.clone();
        let area = self.area.clone();
        let tools = self.tools.clone();
        let hist_lock = self.hist_lock.clone();
        let collector = self.collector.clone();
        std::thread::spawn(move || loop {
            let first_conversation_id = {
                let (queue_lock, condvar) = &*pending;
                let mut queue = queue_lock
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                while queue.is_empty() {
                    queue = condvar
                        .wait(queue)
                        .unwrap_or_else(|poisoned| poisoned.into_inner());
                }
                queue[0].conversation_id.clone()
            };
            let subsec_nanos = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|duration| duration.subsec_nanos() as u64)
                .unwrap_or(0);
            let window_ms = MERGE_WINDOW_MIN_MS + subsec_nanos % MERGE_WINDOW_SPAN_MS;
            std::thread::sleep(std::time::Duration::from_millis(window_ms));
            let mut batch_job_ids: Vec<String> = Vec::new();
            {
                let (queue_lock, _condvar) = &*pending;
                let mut queue = queue_lock
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                let mut remaining: Vec<PendingBatch> = Vec::new();
                for item in queue.drain(..) {
                    if item.conversation_id == first_conversation_id {
                        batch_job_ids.extend(item.job_ids);
                    } else {
                        remaining.push(item);
                    }
                }
                *queue = remaining;
            }
            if batch_job_ids.is_empty() {
                continue;
            }
            log_batch_event(
                &area,
                "batch_start",
                &format!(
                    "jobs={} cid={} window_ms={}",
                    batch_job_ids.len(),
                    first_conversation_id,
                    window_ms
                ),
            );
            let started = std::time::Instant::now();
            let batch_ids = batch_job_ids.clone();
            let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                Self::run_reply_batch(
                    &area,
                    &hist_lock,
                    &tools,
                    &jobs,
                    &collector,
                    &first_conversation_id,
                    &batch_ids,
                )
            }));
            match outcome {
                Ok(Ok(())) => {
                    log_batch_event(
                        &area,
                        "batch_end",
                        &format!(
                            "jobs={} ms={} ok",
                            batch_job_ids.len(),
                            started.elapsed().as_millis()
                        ),
                    );
                }
                Ok(Err(error)) => {
                    log_batch_event(
                        &area,
                        "batch_end",
                        &format!(
                            "jobs={} ms={} error={}",
                            batch_job_ids.len(),
                            started.elapsed().as_millis(),
                            error
                        ),
                    );
                }
                Err(payload) => {
                    let message = panic_message(&payload);
                    log_batch_event(
                        &area,
                        "batch_panic",
                        &format!(
                            "jobs={} ms={} panic={}",
                            batch_job_ids.len(),
                            started.elapsed().as_millis(),
                            message
                        ),
                    );
                    Self::fail_batch_jobs(
                        &jobs,
                        &batch_job_ids,
                        format!("内部处理异常（已恢复，请重试）: {message}"),
                    );
                }
            }
        });
    }

    fn fail_batch_jobs(
        jobs: &Arc<Mutex<HashMap<String, JobState>>>,
        batch_job_ids: &[String],
        error: String,
    ) {
        let mut is_first = true;
        for job_id in batch_job_ids {
            if let Ok(mut job_map) = jobs.lock() {
                if let Some(job) = job_map.get_mut(job_id) {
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

    fn run_reply_batch(
        area: &str,
        hist_lock: &Arc<Mutex<()>>,
        tools: &Arc<Mutex<ToolSandbox>>,
        jobs: &Arc<Mutex<HashMap<String, JobState>>>,
        collector: &Arc<ChatCollector>,
        conversation_id: &str,
        batch_job_ids: &[String],
    ) -> Result<(), String> {
        let config = Self::load_config_static(area);
        let (system_prompt, parse_rules, recall_query) = {
            let job_map = jobs.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            let first = batch_job_ids.first().and_then(|job_id| job_map.get(job_id));
            (
                first
                    .map(|job| job.system_prompt.clone())
                    .unwrap_or_default(),
                first.map(|job| job.parse_rules.clone()).unwrap_or_default(),
                first.map(|job| job.user_text.clone()).unwrap_or_default(),
            )
        };
        let context = {
            let _guard = hist_lock
                .lock()
                .unwrap_or_else(|poisoned| poisoned.into_inner());
            Self::context_messages_from_history(area, conversation_id)
        };
        let mut effective_system = system_prompt;
        if !recall_query.trim().is_empty() && collector.has_subscribers() {
            let recalled = collector.collect("system/combined", &recall_query);
            for memory in recalled {
                let text = memory
                    .get("content")
                    .and_then(|v| v.as_str())
                    .or_else(|| memory.get("memory").and_then(|v| v.as_str()));
                if let Some(text) = text {
                    if !text.trim().is_empty() {
                        effective_system.push_str("\n\n");
                        effective_system.push_str(text);
                    }
                }
            }
        }
        let messages = Self::ensure_system_prompt(context, &effective_system);
        let result = Self::run_agent(tools, &config, messages, MAX_AGENT_ROUNDS);
        log_batch_event(
            area,
            "batch_parse",
            &format!("rules={} cid={}", parse_rules.len(), conversation_id),
        );
        let mut dialogue = String::new();
        let mut model = String::new();
        let mut usage = Value::Null;
        let mut error = String::new();
        let mut action: Option<String> = None;
        let mut thought: Option<String> = None;
        let mut raw = String::new();
        let mut audit: Vec<String> = Vec::new();
        match result {
            Ok((raw_ok, model_name, usage_value, audit_entries)) => {
                raw = raw_ok;
                audit = audit_entries;
                let (dialogue_text, action_text, thought_text, _state_block) =
                    Self::parse_output_with_rules(&raw, &parse_rules);
                dialogue = dialogue_text.clone();
                action = action_text.clone();
                thought = thought_text.clone();
                model = model_name;
                usage = usage_value;
                let mut meta: Vec<(String, Value)> = Vec::new();
                if let Some(action_snapshot) = action.clone() {
                    meta.push(("action".into(), Value::Str(action_snapshot)));
                }
                if let Some(thought_snapshot) = thought.clone() {
                    meta.push(("thought".into(), Value::Str(thought_snapshot)));
                }
                let meta_value = if meta.is_empty() {
                    None
                } else {
                    Some(Value::Obj(meta))
                };
                Self::add_message_impl(
                    area,
                    hist_lock,
                    conversation_id,
                    "assistant",
                    &dialogue,
                    meta_value.as_ref(),
                );
            }
            Err(error_text) => error = error_text,
        }
        let batch_user = {
            let job_map = jobs.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
            batch_job_ids
                .iter()
                .filter_map(|job_id| job_map.get(job_id))
                .map(|job| job.user_text.clone())
                .collect::<Vec<_>>()
                .join(
                    "
",
                )
        };
        let mut is_first = true;
        for job_id in batch_job_ids {
            if let Ok(mut job_map) = jobs.lock() {
                if let Some(job) = job_map.get_mut(job_id) {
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
                            job.broadcast_done = true;
                        }
                        job.audit = audit.clone();
                    } else if is_first {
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
        if error.is_empty() && !audit.is_empty() {
            save_agent_audit(area, &audit);
        }
        if error.is_empty() {
            Ok(())
        } else {
            Err(error)
        }
    }

    fn msg_text(messages: &Value) -> String {
        if let Value::Arr(items) = messages {
            for message in items.iter().rev() {
                if message.get("role").and_then(|v| v.as_str()).unwrap_or("") == "user" {
                    return message
                        .get("content")
                        .and_then(|v| v.as_str())
                        .unwrap_or("")
                        .to_string();
                }
            }
            if let Some(last) = items.last() {
                return last
                    .get("content")
                    .and_then(|v| v.as_str())
                    .unwrap_or("")
                    .to_string();
            }
        }
        String::new()
    }

    fn ensure_system_prompt(messages: Value, system_prompt: &str) -> Value {
        let has_system = match &messages {
            Value::Arr(items) => items.iter().any(|message| {
                message.get("role").and_then(|v| v.as_str()).unwrap_or("") == "system"
            }),
            _ => false,
        };
        if has_system || system_prompt.trim().is_empty() {
            return messages;
        }
        let mut message_list = match messages {
            Value::Arr(items) => items,
            _ => vec![],
        };
        message_list.insert(
            0,
            Value::Obj(vec![
                ("role".into(), Value::Str("system".into())),
                ("content".into(), Value::Str(system_prompt.to_string())),
            ]),
        );
        Value::Arr(message_list)
    }

    pub fn result_get(&self, params: &Value) -> Result<Value, String> {
        let job_id = params
            .get("job_id")
            .and_then(|v| v.as_str())
            .ok_or("缺 job_id")?
            .to_string();
        let mut jobs = self
            .jobs
            .lock()
            .map_err(|e| format!("job 表锁定失败:{e}"))?;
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
        let audit_values: Vec<Value> = job
            .audit
            .iter()
            .map(|entry| Value::Str(entry.clone()))
            .collect();
        fields.push(("tool_calls".into(), Value::Arr(audit_values)));
        if needs_broadcast {
            fields.push((
                "broadcast".into(),
                Value::Obj(vec![
                    (
                        "conversation_id".into(),
                        Value::Str(job.conversation_id.clone()),
                    ),
                    ("user".into(), Value::Str(job.user_text.clone())),
                    ("dialogue".into(), Value::Str(job.content.clone())),
                    (
                        "action".into(),
                        job.action.clone().map(Value::Str).unwrap_or(Value::Null),
                    ),
                    (
                        "thought".into(),
                        job.thought.clone().map(Value::Str).unwrap_or(Value::Null),
                    ),
                    ("raw".into(), Value::Str(job.raw.clone())),
                    ("blocks".into(), Value::Arr(job.blocks.clone())),
                ]),
            ));
        }
        Ok(Value::Obj(fields))
    }

    pub fn history(&self, params: &Value) -> Result<Value, String> {
        let conversation_id = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .unwrap_or("default")
            .to_string();
        let conversations = self.load_conversations();
        let messages = conversations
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
        let conversations = self.load_conversations();
        let mut entries: Vec<Value> = Vec::new();
        if let Value::Obj(fields) = &conversations {
            for (conversation_id, messages) in fields {
                let mut preview = String::new();
                let mut preview_time = String::new();
                let mut count = 0;
                if let Value::Arr(items) = messages {
                    count = items.len();
                    if let Some(latest) = items.last() {
                        preview = latest
                            .get("content")
                            .and_then(|v| v.as_str())
                            .unwrap_or("")
                            .chars()
                            .take(100)
                            .collect();
                        preview_time = latest
                            .get("timestamp")
                            .and_then(|v| v.as_str())
                            .unwrap_or("")
                            .to_string();
                    }
                }
                entries.push(Value::Obj(vec![
                    ("id".into(), Value::Str(conversation_id.clone())),
                    ("message_count".into(), Value::Num(count as f64)),
                    ("last_message".into(), Value::Str(preview)),
                    ("last_time".into(), Value::Str(preview_time)),
                ]));
            }
        }
        Ok(Value::Obj(vec![(
            "conversations".into(),
            Value::Arr(entries),
        )]))
    }

    /// chat.conversation.delete
    pub fn conversation_delete(&self, params: &Value) -> Result<Value, String> {
        let conversation_id = params
            .get("conversation_id")
            .and_then(|v| v.as_str())
            .ok_or("缺 conversation_id")?
            .to_string();
        let _guard = self
            .hist_lock
            .lock()
            .unwrap_or_else(|poisoned| poisoned.into_inner());
        let mut conversations = Self::load_conversations_at(&self.area);
        if let Value::Obj(fields) = &mut conversations {
            fields.retain(|(key, _)| key != &conversation_id);
        }
        Self::save_conversations_at(&self.area, &conversations)?;
        Ok(Value::Obj(vec![("deleted".into(), Value::Bool(true))]))
    }
}

impl ChatEngine {
    fn load_config_static(area: &str) -> Value {
        let path = PathBuf::from(area).join("api-config").join("config.json");
        match std::fs::read_to_string(&path) {
            Ok(text) => parse(&text).unwrap_or(Value::Obj(vec![])),
            Err(_) => Value::Obj(vec![]),
        }
    }
}

impl Value {
    pub fn as_arr_ref(&self) -> Option<&Vec<Value>> {
        match self {
            Value::Arr(items) => Some(items),
            _ => None,
        }
    }

    pub fn as_f64(&self) -> Option<f64> {
        match self {
            Value::Num(number) => Some(*number),
            _ => None,
        }
    }
}

#[cfg(test)]
mod save_tests {
    use super::*;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir().join(format!(
            "yoruprism_chat_test_{}_{}",
            tag,
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().to_string()
    }

    #[test]
    fn add_message_writes_id_role_content() {
        let area = tmp_area("basic");
        let engine = ChatEngine::new(&area);
        engine.add_message("c1", "user", "你好", None);
        engine.add_message("c1", "assistant", "嗯", None);
        let conversations = ChatEngine::load_conversations_at(&area);
        let messages = conversations
            .get("c1")
            .unwrap()
            .as_arr_ref()
            .unwrap()
            .clone();
        assert_eq!(messages.len(), 2);
        let first_id = messages[0]
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        assert!(
            first_id.starts_with('m'),
            "新消息 id 应为 m 前缀: {first_id}"
        );
        assert_eq!(
            messages[0].get("role").and_then(|v| v.as_str()),
            Some("user")
        );
        assert_ne!(
            messages[0].get("id").and_then(|v| v.as_str()),
            messages[1].get("id").and_then(|v| v.as_str()),
            "两条消息 id 不得重复"
        );
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn legacy_entries_get_stable_derived_ids() {
        let area = tmp_area("legacy");
        let path = ChatEngine::conversations_path_of(&area);
        std::fs::create_dir_all(path.parent().unwrap()).unwrap();
        std::fs::write(
            &path,
            r#"{"c1":[{"role":"user","content":"旧消息","timestamp":"1"}]}"#,
        )
        .unwrap();
        let first_load = ChatEngine::load_conversations_at(&area);
        let second_load = ChatEngine::load_conversations_at(&area);
        let first_id = first_load.get("c1").unwrap().as_arr_ref().unwrap()[0]
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let second_id = second_load.get("c1").unwrap().as_arr_ref().unwrap()[0]
            .get("id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        assert_eq!(first_id, second_id, "派生 id 必须稳定");
        assert!(first_id.contains("#"), "派生 id 形如 cid#idx: {first_id}");
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn concurrent_add_messages_do_not_lose_updates() {
        let area = tmp_area("race");
        let engine = ChatEngine::new(&area);
        let mut handles = Vec::new();
        for thread_index in 0..4 {
            let lock = engine.hist_lock.clone();
            let area2 = area.clone();
            handles.push(std::thread::spawn(move || {
                for index in 0..10 {
                    ChatEngine::add_message_impl(
                        &area2,
                        &lock,
                        "c1",
                        "user",
                        &format!("t{thread_index}m{index}"),
                        None,
                    );
                }
            }));
        }
        for handle in handles {
            handle.join().unwrap();
        }
        let conversations = ChatEngine::load_conversations_at(&area);
        let messages = conversations.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(messages.len(), 40, "并发写入不得丢失任何一条");
        let mut ids: Vec<&str> = messages
            .iter()
            .map(|message| message.get("id").and_then(|v| v.as_str()).unwrap())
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
        let engine = ChatEngine::new(&area);
        engine.add_message("c1", "user", "一条", None);
        let path = ChatEngine::conversations_path_of(&area);
        assert!(path.exists(), "历史文件应存在");
        assert!(
            !path.with_extension("json.tmp").exists(),
            "原子写完成后不得残留 .tmp"
        );
        let raw = std::fs::read_to_string(&path).unwrap();
        assert!(parse(&raw).is_ok(), "历史文件必须是可解析 JSON");
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn context_from_history_respects_window_and_roles() {
        let area = tmp_area("ctx");
        let engine = ChatEngine::new(&area);
        for index in 0..120 {
            engine.add_message("c1", "user", &format!("消息{index}"), None);
            engine.add_message("c1", "assistant", &format!("回复{index}"), None);
        }
        engine.add_message("c1", "assistant", "", None);
        let context = ChatEngine::context_messages_from_history(&area, "c1");
        let window = context.as_arr_ref().unwrap();
        assert_eq!(window.len(), CTX_MAX_MESSAGES, "上下文条数必须截到窗口上限");
        for message in window {
            let role = message.get("role").and_then(|v| v.as_str()).unwrap();
            assert!(role == "user" || role == "assistant");
            assert!(!message
                .get("content")
                .and_then(|v| v.as_str())
                .unwrap()
                .is_empty());
        }
        let latest = window.last().unwrap();
        assert_eq!(
            latest.get("content").and_then(|v| v.as_str()),
            Some("回复119"),
            "截断必须保留最新消息"
        );
        let missing_context = ChatEngine::context_messages_from_history(&area, "不存在");
        assert_eq!(missing_context.as_arr_ref().unwrap().len(), 0);
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn send_persists_user_message_even_when_model_fails() {
        let area = tmp_area("sendfail");
        let engine = ChatEngine::new(&area);
        let params = parse(
            r#"{"conversation_id":"c1","messages":[{"role":"user","content":"这句必须留痕"}]}"#,
        )
        .unwrap();
        let response = engine.send(&params).unwrap();
        assert!(response.get("job_id").is_some(), "send 必须立即返回 job_id");
        let conversations = ChatEngine::load_conversations_at(&area);
        let messages = conversations.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(messages.len(), 1, "失败场景下用户消息也应已落盘");
        assert_eq!(
            messages[0].get("content").and_then(|v| v.as_str()),
            Some("这句必须留痕")
        );
        let _ = std::fs::remove_dir_all(&area);
    }
}

#[cfg(test)]
mod scheduler_tests {
    use super::*;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir().join(format!(
            "yoruprism_chat_sched_{}_{}",
            tag,
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&dir);
        dir.to_string_lossy().to_string()
    }

    fn poll_until_done(engine: &ChatEngine, job_id: &str, timeout_ms: u64) -> Option<Value> {
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
        let params = parse(&format!(r#"{{"job_id":"{job_id}"}}"#)).unwrap();
        while std::time::Instant::now() < deadline {
            if let Ok(result) = engine.result_get(&params) {
                if result
                    .get("done")
                    .and_then(|v| v.as_bool())
                    .unwrap_or(false)
                {
                    return Some(result);
                }
            }
            std::thread::sleep(std::time::Duration::from_millis(100));
        }
        None
    }

    #[test]
    fn batched_sends_share_one_reply_and_fail_together() {
        let area = tmp_area("batch");
        let engine = ChatEngine::new(&area);
        let first_job_id = engine
            .send(&parse(r#"{"conversation_id":"c1","text":"第一句"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let second_job_id = engine
            .send(&parse(r#"{"conversation_id":"c1","text":"第二句"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let first_result =
            poll_until_done(&engine, &first_job_id, 30000).expect("job1 应在窗口+路由失败后完成");
        let second_result =
            poll_until_done(&engine, &second_job_id, 30000).expect("job2 应与 job1 同批完成");
        assert_eq!(
            first_result.get("status").and_then(|v| v.as_str()),
            Some("error"),
            "无 API 配置时首个 job 应为 error: {first_result:?}"
        );
        assert_eq!(
            second_result.get("status").and_then(|v| v.as_str()),
            Some("done"),
            "同批后续 job 应静默 Done"
        );
        assert_eq!(
            second_result.get("content").and_then(|v| v.as_str()),
            Some(""),
            "同批后续 job 不得重复携带回复内容"
        );
        let conversations = ChatEngine::load_conversations_at(&area);
        let messages = conversations.get("c1").unwrap().as_arr_ref().unwrap();
        assert_eq!(messages.len(), 2, "两句用户消息都应落盘");
        assert!(messages
            .iter()
            .all(|message| message.get("role").and_then(|v| v.as_str()) == Some("user")));
        let _ = std::fs::remove_dir_all(&area);
    }

    #[test]
    fn single_send_completes_with_route_error() {
        let area = tmp_area("single");
        let engine = ChatEngine::new(&area);
        let job_id = engine
            .send(&parse(r#"{"conversation_id":"c1","text":"你好"}"#).unwrap())
            .unwrap()
            .get("job_id")
            .and_then(|v| v.as_str())
            .unwrap()
            .to_string();
        let early = engine
            .result_get(&parse(&format!(r#"{{"job_id":"{job_id}"}}"#)).unwrap())
            .unwrap();
        assert_eq!(early.get("done").and_then(|v| v.as_bool()), Some(false));
        let result = poll_until_done(&engine, &job_id, 30000).expect("job 应完成");
        assert_eq!(result.get("status").and_then(|v| v.as_str()), Some("error"));
        let error_message = result.get("error").and_then(|v| v.as_str()).unwrap_or("");
        assert!(
            error_message.contains("API Key") || error_message.contains("API"),
            "错误信息应指向无可用上游: {error_message}"
        );
        let _ = std::fs::remove_dir_all(&area);
    }
}

#[cfg(test)]
mod parser_tests {
    use super::*;

    fn persona_rules() -> Vec<ChatRule> {
        let make_rule =
            |kind: &str, open: &str, close: &str, field: &str, pattern: &str, prefixes: &[&str]| {
                ChatRule {
                    kind: kind.into(),
                    open: open.into(),
                    close: close.into(),
                    field: field.into(),
                    pattern: pattern.into(),
                    strip_prefixes: prefixes.iter().map(|prefix| prefix.to_string()).collect(),
                    replacement: String::new(),
                }
            };
        vec![
            make_rule("section_split", "", "", "", "----", &[]),
            make_rule("wrapped", "（", "）", "action", "", &[]),
            make_rule(
                "wrapped",
                "【",
                "】",
                "thought",
                "",
                &["内心想法：", "内心想法:", "想法：", "想法:"],
            ),
            make_rule("inline", "（", "）", "action", "", &[]),
            make_rule(
                "inline",
                "【",
                "】",
                "thought",
                "",
                &["内心想法：", "内心想法:", "想法：", "想法:"],
            ),
        ]
    }

    #[test]
    fn fullwidth_parens_do_not_panic_and_are_extracted() {
        let (dialogue, action, thought, _) = ChatEngine::parse_output_with_rules(
            "你好呀\n（微微一笑）\n【有点开心】",
            &persona_rules(),
        );
        assert_eq!(dialogue, "你好呀");
        assert_eq!(action.as_deref(), Some("微微一笑"));
        assert_eq!(thought.as_deref(), Some("有点开心"));
        let (dialogue, action, thought, _) = ChatEngine::parse_output_with_rules(
            "我来啦（拍拍手）你看【灵机一动】这个",
            &persona_rules(),
        );
        assert_eq!(dialogue, "我来啦你看这个");
        assert_eq!(action.as_deref(), Some("拍拍手"));
        assert_eq!(thought.as_deref(), Some("灵机一动"));
        let (dialogue, action, _thought, _) = ChatEngine::parse_output_with_rules(
            "这有个孤单的（括号，还有一个）前面开的",
            &persona_rules(),
        );
        assert!(!dialogue.is_empty());
        assert!(action.is_some() || dialogue.contains('（'));
        let (dialogue, _, _, _) =
            ChatEngine::parse_output_with_rules("闭括号在前）然后（才开", &persona_rules());
        assert!(!dialogue.is_empty());
        let (dialogue, action, _, _) =
            ChatEngine::parse_output_with_rules("早上好🌈（伸懒腰）☀", &persona_rules());
        assert!(action.as_deref() == Some("伸懒腰"));
        assert!(dialogue.contains('🌈') && dialogue.contains('☀'));
    }

    #[test]
    fn thinking_tag_leaves_no_residue() {
        let (dialogue, _, thought, _) = ChatEngine::parse_output_with_rules(
            "<thinking>内心盘算一下</thinking>最终答复",
            &persona_rules(),
        );
        assert_eq!(dialogue, "最终答复");
        assert!(thought.as_deref() == Some("内心盘算一下"));
        let (dialogue, _, _, _) = ChatEngine::parse_output_with_rules(
            "a<thought>x</thought>b<reasoning>y</reasoning>c",
            &persona_rules(),
        );
        assert_eq!(dialogue, "abc");
    }

    #[test]
    fn delimited_rule_strips_diary_block_with_replacement() {
        let make_rule = |open: &str, close: &str, replacement: &str| ChatRule {
            kind: "delimited".into(),
            open: open.into(),
            close: close.into(),
            field: "diary".into(),
            pattern: String::new(),
            strip_prefixes: Vec::new(),
            replacement: replacement.into(),
        };
        let rules = vec![make_rule("<{", "over/}>", "（已成功记录日记）")];
        let raw = "今天过得不错
<{日记标题：

陪用户调了半天代码

over/}>
明天继续";
        let (dialogue, _, _, _) = ChatEngine::parse_output_with_rules(raw, &rules);
        assert!(
            !dialogue.contains("over/"),
            "日记块必须整体摘除: {dialogue}"
        );
        assert!(
            !dialogue.contains("陪用户调"),
            "日记正文不得留在对话正文: {dialogue}"
        );
        assert!(
            dialogue.contains("（已成功记录日记）"),
            "替换文案应原位出现: {dialogue}"
        );
        assert!(
            dialogue.contains("今天过得不错") && dialogue.contains("明天继续"),
            "前后正文保留: {dialogue}"
        );
        let raw2 = "<{a over/}>中间<{b over/}>尾<{未闭合";
        let (dialogue2, _, _, _) = ChatEngine::parse_output_with_rules(raw2, &rules);
        assert!(
            dialogue2.contains("（已成功记录日记）中间（已成功记录日记）尾"),
            "多处摘除: {dialogue2}"
        );
        assert!(
            dialogue2.contains("<{未闭合"),
            "未闭合块原样保留: {dialogue2}"
        );
    }

    #[test]
    fn no_rules_means_no_protocol_platform_blind() {
        let (dialogue, action, thought, state_block) = ChatEngine::parse_output_with_rules(
            "你好（微笑）
----
心情：快乐",
            &[],
        );
        assert!(
            dialogue.contains("（微笑）"),
            "无规则时括号应留在正文: {dialogue}"
        );
        assert!(
            dialogue.contains("心情：快乐"),
            "无规则时状态区应留在正文: {dialogue}"
        );
        assert_eq!(action, None);
        assert_eq!(thought, None);
        assert_eq!(state_block, None);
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
        let (dialogue, action, thought, state_block) = ChatEngine::parse_output_with_rules(
            "好（点头）
【内心想法：记下了】
----
心情：平静
好感度：+3",
            &rules,
        );
        assert_eq!(dialogue, "好");
        assert_eq!(action.as_deref(), Some("点头"));
        assert_eq!(thought.as_deref(), Some("记下了"), "前缀剥离应经规则生效");
        assert_eq!(
            state_block.as_deref(),
            Some(
                "心情：平静
好感度：+3"
            )
        );
    }
}
