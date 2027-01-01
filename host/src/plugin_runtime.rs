//! Y30 插件运行时扩展：完整兼容 Y20 插件协议。
//!
//! 本模块实现 Y20 `core/src/runtime` 的核心能力：
//! - `PluginManifest` 完整解析（Y20 manifest.json 所有字段）
//! - `PlaceholderContext` 占位符展开（{PLUGIN_DIR}/{DATA_DIR}/{runtime:xxx}）
//! - `SidecarEngine` Sidecar 进程管理（spawn/terminate/list）
//! - `ServiceRegistry` 服务注册表（provides）
//! - `PromptStore` 提示词注入（prompts）
//! - `ParserRegistry` 解析规则注册（parses）
//! - `EventBus` 事件总线（subscribes）
//! - `AssemblyEngine` 插件装配引擎（assemble_plugin_set）
//!
//! 设计原则：所有新模块是"膜"——不触碰原有 session/plugins/config/log 模块，
//! 仅在 Session 启动时调用 `AssemblyEngine::assemble()` 完成插件全量装配。

use crate::json::Value;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Path, PathBuf};
use std::process::{Stdio, Command};
use std::io::{BufRead as IoRead, Write as IoWrite};
use std::thread;
use std::sync::{Arc, Mutex as StdMutex, mpsc};
use std::process::Child;

// ─── 1. PluginManifest 完整解析（兼容 Y20 所有字段）────────────────────────
/// 插件形态（与 Y20 对齐）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PluginKind {
    Rust,
    Python,
    /// JS 插件（轻量碎片，贴 UI）
    Js,
    /// WASM 插件（沙箱形态）
    Wasm,
    /// 资源型插件：自包含解释器/模型/工具链，不提供独立进程
    Resource,
    /// Lua 插件：宿主内置 mlua 引擎，进程内常驻运行，零 IPC、零子进程。
    /// 逻辑由 `script`（默认 theme.lua）提供，经 `y30_dispatch(method, params, cfg) -> {result, persist}`
    /// 与宿主同步交互（宿主负责 I/O 与持久化，Lua 保持纯计算）。
    Lua,
}

impl Default for PluginKind {
    fn default() -> Self { Self::Python }
}

/// 依赖声明（带版本约束，对齐 Y20 `Dependency`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Dependency {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
}

/// 服务声明（对齐 Y20 `ServiceDecl`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServiceDecl {
    pub name: String,
    pub version: String,
}

/// 权限声明（对齐 Y20 `Permission`）。
#[derive(Debug, Clone, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Permission {
    ReadPath { path: String },
    WritePath { path: String },
    Network,
    Secret { name: String },
    Service { name: String },
    UiSlot { slot: String },
}

/// Sidecar 运行规范（对齐 Y20 `RuntimeDecl`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuntimeDecl {
    pub command: Option<String>,
    #[serde(default)]
    pub args: Vec<String>,
    #[serde(default)]
    pub env: HashMap<String, String>,
    #[serde(default = "default_rpc_version")]
    pub protocol: String,
    /// 是否在应用启动后由宿主「后台异步预热」到就绪（仅 sidecar 类插件可申请）。
    /// 只轮询 ready 标志、不上前台，因此不拖慢启动——首次 RPC 到达时进程已就绪。
    #[serde(default)]
    pub preload: bool,
}

fn default_rpc_version() -> String { "1.0.0".to_string() }
fn default_order() -> i32 { 0 }

/// 事件订阅声明（对齐 Y20 `SubscribeDecl`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SubscribeDecl {
    pub topic: String,
    pub method: String,
}

/// UI 入口声明（对齐 Y20 `UiEntryDecl`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiEntryDecl {
    pub id: String,
    pub slot: String,
    pub order: i32,
    pub kind: String,
    pub title: String,
    pub service: String,
    pub method: String,
    #[serde(default)]
    pub renderer: String,
    /// 可选：渲染器前端源码文件（相对插件目录，JSX/JS）。经 core.ui.renderer.invoke 返回给前端运行时编译。
    #[serde(default)]
    pub source: Option<String>,
    /// 可选：侧边栏菜单图标名（宿主前端 ICONS 字典的 key）。缺省时回退到 kind。
    #[serde(default)]
    pub icon: Option<String>,
}

/// UI 覆盖层声明（对齐 Y20 `OverlayDecl`）。
///
/// 两种形态：
///  - 静态内容型：`content` 为插件内 HTML 文档相对路径（或内联 HTML），经占位符解析后
///    由宿主注入 <iframe sandbox> 渲染（background/float 等舱位）。
///  - 渲染器型（本机新增，供"鼠标光效"这类需要主文档全局监听 + 常驻 rAF 的特效）：
///    声明 `renderer` + `source`（renderer.jsx 相对路径），宿主把它编译成 React 组件，
///    持久挂载到顶层 `effects` 覆盖层。卸载=揭膜，底层只读。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OverlayDecl {
    pub id: String,
    pub slot: String,
    pub title: String,
    #[serde(default)]
    pub content: String,
    /// 渲染器型覆盖层的注册名（编译后的组件登记 key，须与 `source` 配套）。
    #[serde(default)]
    pub renderer: String,
    /// 渲染器型覆盖层：前端源码文件（相对插件目录，JSX/JS），经 core.ui.renderer.invoke 返回。
    #[serde(default)]
    pub source: Option<String>,
}

/// UI 声明（对齐 Y20 `UiDecl`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiDecl {
    #[serde(default)]
    pub slots: Vec<String>,
    #[serde(default)]
    pub entries: Vec<UiEntryDecl>,
    #[serde(default)]
    pub overlays: Vec<OverlayDecl>,
}

/// 主题色板：mode -> (CSS 变量 -> 值)。mode 通常为 `light` / `dark`。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct UiThemeTokens {
    #[serde(default)]
    pub light: HashMap<String, String>,
    #[serde(default)]
    pub dark: HashMap<String, String>,
}

/// UI 主题声明（主题插件通过 `theme` 字段贡献一套外观）。
///
/// - `name` / `description`：主题展示名与简介。
/// - `layer`：贡献的 UI 层次（如 "colors"、"buttons"、"chat"、"layout"）。
///   未填或为空时回退为 "default"，代表整体主题（兼容旧格式）。
/// - `tokens`：覆盖 CSS 变量的明暗两套色板；未覆盖的变量沿用内置默认。
/// - `css`：可选，指向插件目录内的相对 CSS 文件；其内容会被整段注入。
///   主题完全由"注入的 CSS + 变量"组成，宿主底层只读；卸载主题 = 移除注入 = 揭膜，
///   无需"还原/擦除"。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiThemeDecl {
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub layer: Option<String>,
    #[serde(default = "default_order")]
    pub order: i32,
    #[serde(default)]
    pub tokens: UiThemeTokens,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub css: Option<String>,
}

/// 提示词分类（对齐 Y20 `ManifestPromptKind`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PromptKind {
    System,
    Role,
    UserTemplate,
}

/// 插件贡献的提示词（对齐 Y20 `ManifestPrompt`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ManifestPrompt {
    pub id: String,
    pub name: String,
    pub kind: PromptKind,
    pub content: String,
    #[serde(default)]
    pub tags: Vec<String>,
}

/// 解析规则（对齐 Y20 `ParseRule`）。
///
/// 早期为纯声明式（仅注册表可查询）；自「角色状态协议插件化」改版起具备执行
/// 语义：宿主 parse 引擎按 kind 执行规则，宿主自身不认识任何具体协议符号。
/// - `kind = "wrapped"`：独立成行被 open/close 成对包裹 → 归入 field（如 动作/内心）
/// - `kind = "inline"`：正文内联的 open…close 片段，摘除后归入 field
/// - `kind = "section_split"`：以 pattern 为分隔符把回复切为 正文/状态区 两段
/// - 其余 kind（含空）：仅注册表声明，不参与执行
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ParseRule {
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub pattern: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub open: String,
    #[serde(default)]
    pub close: String,
    /// 规则命中后内容归入的字段（action / thought / ...）。
    #[serde(default)]
    pub field: String,
    /// 命中内容的前缀剥离表（如 「内心想法：」）。
    #[serde(default)]
    pub strip_prefixes: Vec<String>,
    /// delimited 规则：命中片段从正文摘除后，在原位放置的替换文案（空 = 纯删除）。
    #[serde(default)]
    pub replacement: String,
}

/// 内容组件声明（前端内容扩展 · 锚点管线）。
///
/// 插件向宿主某个**内容锚点**投递一个自包含 HTML 组件；宿主负责在对应 UI 位置上
/// 以沙箱 iframe 渲染，并随插件停用/暂停/卸载揭膜。锚点自由声明：
/// - 宿主已知锚点（`sidebar.top` / `workspace.header` / `workspace.footer`）会渲染进宿主预留的孔位；
/// - 宿主未知锚点由前端通用占位容器兜底（不丢弃）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ContentDecl {
    pub id: String,
    /// 内容锚点（如 `sidebar.top`）。
    pub anchor: String,
    #[serde(default = "default_order")]
    pub order: i32,
    #[serde(default)]
    pub title: String,
    /// 自包含 HTML（前端以 `srcDoc` 渲染进沙箱 iframe）。
    pub html: String,
}

/// 完整插件清单（对齐 Y20 `PluginManifest`）。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PluginManifest {
    pub id: String,
    pub name: String,
    pub version: String,
    #[serde(default)]
    pub description: Option<String>,
    #[serde(default)]
    pub author: Option<String>,
    #[serde(default)]
    pub icon: Option<String>,
    #[serde(default)]
    pub kind: PluginKind,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub entry: Option<String>,
    #[serde(default)]
    pub depends: Vec<Dependency>,
    #[serde(default)]
    pub provides: Vec<ServiceDecl>,
    #[serde(default)]
    pub permissions: Vec<Permission>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub runtime: Option<RuntimeDecl>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ui: Option<UiDecl>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub theme: Option<UiThemeDecl>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub subscribes: Vec<SubscribeDecl>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub prompts: Vec<ManifestPrompt>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub parses: Vec<ParseRule>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub content: Vec<ContentDecl>,
    /// Lua 插件入口脚本（kind=lua 时生效，默认 "theme.lua"，位于插件目录下）。
    #[serde(default = "default_lua_script")]
    pub script: String,
}

fn default_lua_script() -> String {
    "theme.lua".to_string()
}

impl PluginManifest {
    /// 从 Value 解析（兼容旧 plugin.json 格式 + 新 manifest.json 格式）。
    pub fn from_value(v: &crate::json::Value) -> Result<Self, String> {
        let get_str = |k: &str| -> String {
            v.get(k)
                .and_then(|x| x.as_str())
                .unwrap_or_default()
                .to_string()
        };

        // 兼容旧格式：旧的 plugin.json 只有基础字段，kind 默认为 Python
        let kind_raw = v.get("kind").and_then(|x| x.as_str()).unwrap_or("");
        let kind = match kind_raw {
            "rust" => PluginKind::Rust,
            "js" => PluginKind::Js,
            "wasm" => PluginKind::Wasm,
            "resource" => PluginKind::Resource,
            "lua" => PluginKind::Lua,
            "" | "python" => PluginKind::Python,
            other => {
                return Err(format!(
                    "未知插件形态 `{other}`（支持：python / js / rust / wasm / resource / lua）"
                ))
            }
        };

        let id = get_str("id");
        if id.is_empty() {
            return Err("plugin.json 缺少 id 字段".to_string());
        }

        // 解析 depends（兼容字符串数组 + 对象数组两种格式）
        let depends = match v.get("depends") {
            Some(Value::Arr(items)) => items
                .iter()
                .map(|i| match i {
                    Value::Str(s) => Dependency { id: s.clone(), version: None },
                    Value::Obj(fields) => {
                        let dep_id = fields
                            .iter()
                            .find(|(k, _)| k == "id")
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let version = fields
                            .iter()
                            .find(|(k, _)| k == "version")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string());
                        Dependency { id: dep_id, version }
                    }
                    _ => Dependency { id: "".to_string(), version: None },
                })
                .filter(|d| !d.id.is_empty())
                .collect(),
            Some(Value::Str(s)) => vec![Dependency { id: s.clone(), version: None }],
            _ => vec![],
        };

        // 尝试解析复杂的嵌套字段（runtime/prompts/parses/ui/provides）
        let runtime = v.get("runtime").and_then(|x| {
            if let Value::Obj(fields) = x {
                let command = fields
                    .iter()
                    .find(|(k, _)| k == "command")
                    .map(|(_, v)| v.as_str().unwrap_or("").to_string())?;
                let args = fields
                    .iter()
                    .find(|(k, _)| k == "args")
                    .and_then(|(_, a)| match a {
                        Value::Arr(items) => Some(
                            items
                                .iter()
                                .filter_map(|i| i.as_str().map(|s| s.to_string()))
                                .collect(),
                        ),
                        _ => None,
                    })
                    .unwrap_or_default();
                let env = match fields
                    .iter()
                    .find(|(k, _)| k == "env")
                    .map(|(_, v)| v) {
                    Some(Value::Obj(kv)) => kv
                        .iter()
                        .filter_map(|(k, v)| {
                            v.as_str().map(|vs| (k.clone(), vs.to_string()))
                        })
                        .collect(),
                    _ => HashMap::new(),
                };
                let protocol = fields
                    .iter()
                    .find(|(k, _)| k == "protocol")
                    .and_then(|(_, p)| p.as_str())
                    .unwrap_or("1.0.0")
                    .to_string();
                let preload = fields
                    .iter()
                    .find(|(k, _)| k == "preload")
                    .and_then(|(_, v)| v.as_bool())
                    .unwrap_or(false);
                Some(RuntimeDecl { command: Some(command), args, env, protocol, preload })
            } else {
                None
            }
        });

        let provides = match v.get("provides") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Obj(fields) = i {
                        let name = fields
                            .iter()
                            .find(|(k, _)| k == "name")
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())?;
                        let version = fields
                            .iter()
                            .find(|(k, _)| k == "version")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        Some(ServiceDecl { name, version })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let subscribes = match v.get("subscribes") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Obj(fields) = i {
                        let topic = fields
                            .iter()
                            .find(|(k, _)| k == "topic")
                            .or_else(|| fields.iter().find(|(k, _)| k == "event"))
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        // 注意：缺失 method 的订阅不再被 .filter_map 整条丢弃，
                        // 而是保留为空串交给 validate_manifest 报错（不静默丢弃残缺清单）。
                        let method = fields
                            .iter()
                            .find(|(k, _)| k == "method")
                            .or_else(|| fields.iter().find(|(k, _)| k == "handler"))
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        Some(SubscribeDecl { topic, method })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let prompts = match v.get("prompts") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Obj(fields) = i {
                        let pid = fields
                            .iter()
                            .find(|(k, _)| k == "id")
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default(); // 残缺交给校验器，不静默丢弃
                        let pname = fields
                            .iter()
                            .find(|(k, _)| k == "name")
                            .or_else(|| fields.iter().find(|(k, _)| k == "role"))
                            .and_then(|(_, n)| n.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let kind_raw = fields
                            .iter()
                            .find(|(k, _)| k == "kind")
                            .or_else(|| fields.iter().find(|(k, _)| k == "role"))
                            .and_then(|(_, v)| v.as_str())
                            .unwrap_or("system");
                        let kind = match kind_raw {
                            "role" => PromptKind::Role,
                            "user_template" => PromptKind::UserTemplate,
                            _ => PromptKind::System,
                        };
                        let content = fields
                            .iter()
                            .find(|(k, _)| k == "content")
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default(); // 残缺交给校验器，不静默丢弃
                        let tags = fields
                            .iter()
                            .find(|(k, _)| k == "tags")
                            .and_then(|(_, t)| match t {
                                Value::Arr(items) => Some(
                                    items
                                        .iter()
                                        .filter_map(|i| i.as_str().map(|s| s.to_string()))
                                        .collect(),
                                ),
                                _ => None,
                            })
                            .unwrap_or_default();
                        Some(ManifestPrompt {
                            id: pid,
                            name: pname,
                            kind,
                            content,
                            tags,
                        })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let parses = match v.get("parses") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Obj(fields) = i {
                        let pid = fields
                            .iter()
                            .find(|(k, _)| k == "id")
                            .map(|(_, v)| v.as_str().unwrap_or("").to_string())
                            .unwrap_or_default(); // 残缺交给校验器，不静默丢弃
                        let pname = fields
                            .iter()
                            .find(|(k, _)| k == "name")
                            .and_then(|(_, n)| n.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let pattern = fields
                            .iter()
                            .find(|(k, _)| k == "pattern")
                            .and_then(|(_, p)| p.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let desc = fields
                            .iter()
                            .find(|(k, _)| k == "description")
                            .and_then(|(_, d)| d.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        // 执行语义字段（kind/open/close/field/strip_prefixes/replacement）
                        // 必须如实透传：parse 引擎按 kind 分派执行，丢失即整条规则退化为
                        // 纯声明（宿主永不摘除、动作/内心/状态区全部失效）。
                        let g_str = |k: &str| -> String {
                            fields
                                .iter()
                                .find(|(key, _)| key == k)
                                .and_then(|(_, v)| v.as_str())
                                .map(|s| s.to_string())
                                .unwrap_or_default()
                        };
                        let strip_prefixes = fields
                            .iter()
                            .find(|(key, _)| key == "strip_prefixes")
                            .and_then(|(_, v)| v.as_arr_ref())
                            .map(|a| {
                                a.iter()
                                    .filter_map(|s| s.as_str().map(|z| z.to_string()))
                                    .collect()
                            })
                            .unwrap_or_default();
                        Some(ParseRule {
                            id: pid,
                            name: pname,
                            pattern,
                            description: desc,
                            kind: g_str("kind"),
                            open: g_str("open"),
                            close: g_str("close"),
                            field: g_str("field"),
                            strip_prefixes,
                            replacement: g_str("replacement"),
                        })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        // 内容组件（前端内容扩展 · 锚点管线）。
        // 锚点自由声明；id/anchor/html 残缺时保留空串交给校验器报错（不静默丢弃）。
        let content = match v.get("content") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Obj(fields) = i {
                        let cid = fields
                            .iter()
                            .find(|(k, _)| k == "id")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let anchor = fields
                            .iter()
                            .find(|(k, _)| k == "anchor")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let order = fields
                            .iter()
                            .find(|(k, _)| k == "order")
                            .and_then(|(_, v)| v.as_u64())
                            .map(|n| n as i32)
                            .unwrap_or(0);
                        let title = fields
                            .iter()
                            .find(|(k, _)| k == "title")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        let html = fields
                            .iter()
                            .find(|(k, _)| k == "html")
                            .and_then(|(_, v)| v.as_str())
                            .map(|s| s.to_string())
                            .unwrap_or_default();
                        Some(ContentDecl {
                            id: cid,
                            anchor,
                            order,
                            title,
                            html,
                        })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let ui = v.get("ui").and_then(|x| {
            if let Value::Obj(fields) = x {
                let slots = fields
                    .iter()
                    .find(|(k, _)| k == "slots")
                    .and_then(|(_, s)| match s {
                        Value::Arr(items) => Some(
                            items
                                .iter()
                                .filter_map(|i| i.as_str().map(|s| s.to_string()))
                                .collect(),
                        ),
                        _ => None,
                    })
                    .unwrap_or_default();
                let entries = match fields
                    .iter()
                    .find(|(k, _)| k == "entries")
                    .map(|(_, v)| v) {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|i| {
                            if let Value::Obj(f) = i {
                                let eid = f.iter().find(|(k,_)| k=="id").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let eslot = f.iter().find(|(k,_)| k=="slot").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let eorder = f.iter().find(|(k,_)| k=="order").and_then(|(_,v)| v.as_u64()).unwrap_or(0) as i32;
                                let ekind = f.iter().find(|(k,_)| k=="kind").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let etitle = f.iter().find(|(k,_)| k=="title").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let eservice = f.iter().find(|(k,_)| k=="service").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let emethod = f.iter().find(|(k,_)| k=="method").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let erenderer = f.iter().find(|(k,_)| k=="renderer").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let esource = f.iter().find(|(k,_)| k=="source").and_then(|(_,v)| v.as_str()).map(|s|s.to_string());
                                let eicon = f.iter().find(|(k,_)| k=="icon").and_then(|(_,v)| v.as_str()).map(|s|s.to_string());
                                Some(UiEntryDecl { id:eid, slot:eslot, order:eorder, kind:ekind, title:etitle, service:eservice, method:emethod, renderer:erenderer, source:esource, icon:eicon })
                            } else { None }
                        })
                        .collect(),
                    _ => vec![],
                };
                let overlays = match fields
                    .iter()
                    .find(|(k, _)| k == "overlays")
                    .map(|(_, v)| v) {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|i| {
                            if let Value::Obj(f) = i {
                                let oid = f.iter().find(|(k,_)| k=="id").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let oslot = f.iter().find(|(k,_)| k=="slot").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let otitle = f.iter().find(|(k,_)| k=="title").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let ocontent = f.iter().find(|(k,_)| k=="content").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let orenderer = f.iter().find(|(k,_)| k=="renderer").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                let osource = f.iter().find(|(k,_)| k=="source").and_then(|(_,v)| v.as_str()).map(|s|s.to_string());
                                Some(OverlayDecl { id:oid, slot:oslot, title:otitle, content:ocontent, renderer:orenderer, source:osource })
                            } else { None }
                        })
                        .collect(),
                    _ => vec![],
                };
                Some(UiDecl { slots, entries, overlays })
            } else {
                None
            }
        });

        // 解析主题（theme）字段
        let theme = v.get("theme").and_then(|x| {
            if let Value::Obj(fields) = x {
                let name = fields
                    .iter()
                    .find(|(k, _)| k == "name")
                    .and_then(|(_, v)| v.as_str())
                    .unwrap_or("")
                    .to_string();
                let description = fields
                    .iter()
                    .find(|(k, _)| k == "description")
                    .and_then(|(_, v)| v.as_str())
                    .map(|s| s.to_string());
                let layer = fields
                    .iter()
                    .find(|(k, _)| k == "layer")
                    .and_then(|(_, v)| v.as_str())
                    .map(|s| s.to_string());
                let order = fields
                    .iter()
                    .find(|(k, _)| k == "order")
                    .and_then(|(_, v)| v.as_u64())
                    .map(|n| n as i32)
                    .unwrap_or(0);
                let css = fields
                    .iter()
                    .find(|(k, _)| k == "css")
                    .and_then(|(_, v)| v.as_str())
                    .map(|s| s.to_string());
                // tokens: { light: { "--x": "v" }, dark: { ... } }
                let mut light = HashMap::new();
                let mut dark = HashMap::new();
                if let Some(Value::Obj(mode_fields)) = fields.iter().find(|(k, _)| k == "tokens").map(|(_, v)| v) {
                    for (mode, mask) in mode_fields {
                        if let Value::Obj(vars) = mask {
                            let map: HashMap<String, String> = vars
                                .iter()
                                .filter_map(|(k, v)| v.as_str().map(|s| (k.clone(), s.to_string())))
                                .collect();
                            match mode.as_str() {
                                "dark" => dark = map,
                                _ => light = map,
                            }
                        }
                    }
                }
                Some(UiThemeDecl { name, description, layer, order, tokens: UiThemeTokens { light, dark }, css })
            } else {
                None
            }
        });

        // 权限（兼容简单数组和对象数组）
        let permissions = match v.get("permissions") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Str(s) = i {
                        // 简单字符串格式，解析为 UiSlot
                        Some(Permission::UiSlot { slot: s.clone() })
                    } else if let Value::Obj(fields) = i {
                        let ptype = fields.iter().find(|(k,_)| k=="type").and_then(|(_,v)| v.as_str()).unwrap_or("");
                        match ptype {
                            "read_path" => {
                                let path = fields.iter().find(|(k,_)| k=="path").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                Some(Permission::ReadPath { path })
                            }
                            "write_path" => {
                                let path = fields.iter().find(|(k,_)| k=="path").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                Some(Permission::WritePath { path })
                            }
                            "network" => Some(Permission::Network),
                            "secret" => {
                                let name = fields.iter().find(|(k,_)| k=="name").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                Some(Permission::Secret { name })
                            }
                            "service" => {
                                let name = fields.iter().find(|(k,_)| k=="name").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                Some(Permission::Service { name })
                            }
                            "ui_slot" => {
                                // 补齐此前缺失的分支：ui_slot 权限此前被整个静默丢弃，
                                // 有声明却从未生效（且校验无从发现）。
                                let slot = fields.iter().find(|(k,_)| k=="slot").and_then(|(_,v)| v.as_str()).map(|s|s.to_string()).unwrap_or_default();
                                Some(Permission::UiSlot { slot })
                            }
                            "filesystem" => {
                                let scope = fields.iter().find(|(k,_)| k=="scope").and_then(|(_,v)| v.as_str()).unwrap_or("");
                                match scope {
                                    "plugin" => Some(Permission::ReadPath { path: format!("[{}/**]", id) }),
                                    "data" => Some(Permission::ReadPath { path: format!("[{}/**]", v.get("data_dir").and_then(|x| x.as_str()).unwrap_or("data")) }),
                                    _ => Some(Permission::Network),
                                }
                            }
                            "process" => {
                                let scope = fields.iter().find(|(k,_)| k=="scope").and_then(|(_,v)| v.as_str()).unwrap_or("");
                                match scope {
                                    "command" | "env" => Some(Permission::Service { name: scope.to_string() }),
                                    _ => Some(Permission::Network),
                                }
                            }
                            _ => None,
                        }
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        Ok(PluginManifest {
            id: id.clone(),
            name: get_str("name"),
            version: get_str("version"),
            description: v.get("description").and_then(|x| x.as_str()).map(|s| s.to_string()),
            author: v.get("author").and_then(|x| x.as_str()).map(|s| s.to_string()),
            icon: v.get("icon").and_then(|x| x.as_str()).map(|s| s.to_string()),
            kind,
            entry: v.get("entry").and_then(|x| x.as_str()).map(|s| s.to_string()),
            depends,
            provides,
            permissions,
            runtime,
            ui,
            theme,
            subscribes,
            prompts,
            parses,
            content,
            script: v.get("script").and_then(|x| x.as_str()).unwrap_or("theme.lua").to_string(),
        })
    }

    /// 从文件路径解析。
    pub fn from_file(path: &Path) -> Result<Self, String> {
        let content = std::fs::read_to_string(path)
            .map_err(|e| format!("读取 manifest 失败 {}: {e}", path.display()))?;
        let v = crate::json::parse(&content)
            .map_err(|e| format!("manifest JSON 解析失败 {}: {e}", path.display()))?;
        Self::from_value(&v)
    }
}

// ─── 1.5 Manifest 校验 + 槽位事实源（M1）───────────────────────────────────

/// 运行栈已知的 UI 槽位 ——「宿主承诺的固定区域」的唯一事实源。
/// 插件想要宿主没有的区域，在 `ui.slots` 里声明自定义槽位即可（M2：槽位可注册）。
/// 注意：`core/seams/ui.rs` 的 `UiSlotRegistry::slots()`（core.chat 等）是设计骨架词汇，
/// 未被运行栈消费；二者以运行栈这份为准。
pub const KNOWN_UI_SLOTS: &[&str] = &["background", "float", "effects"];

/// 该插件被允许使用的槽位集合 = 已知槽位 ∪ `ui.slots` 中声明的自定义槽位。
pub fn allowed_slots(manifest: &PluginManifest) -> Vec<String> {
    let mut out: Vec<String> = KNOWN_UI_SLOTS.iter().map(|s| s.to_string()).collect();
    if let Some(ui) = &manifest.ui {
        for s in &ui.slots {
            if !out.contains(s) {
                out.push(s.clone());
            }
        }
    }
    out
}

/// 结构化 manifest 校验（M1）：返回错误列表，每条一个可定位原因。
/// 校验失败的插件不注册、不拉起，并进入装配失败清单 —— 如实上报，绝不静默回退/静默接受残缺清单。
pub fn validate_manifest(manifest: &PluginManifest) -> Vec<String> {
    let mut errors: Vec<String> = Vec::new();
    if manifest.id.trim().is_empty() {
        errors.push("id 不能为空".to_string());
    }
    if manifest.name.trim().is_empty() {
        errors.push("name 不能为空".to_string());
    }
    if manifest.version.trim().is_empty() {
        errors.push("version 不能为空".to_string());
    }
    // 非 resource/lua 形态必须给可执行入口（command 允许含占位符，装配时再解析）。
    // resource 自包含无需命令；lua 由宿主内置引擎加载 script，也无需外部命令。
    if manifest.kind != PluginKind::Resource && manifest.kind != PluginKind::Lua {
        let has_cmd = manifest
            .runtime
            .as_ref()
            .and_then(|r| r.command.as_deref())
            .map_or(false, |c| !c.trim().is_empty());
        if !has_cmd {
            errors.push(format!(
                "形态 {:?} 必须声明 runtime.command（可用 {{runtime:python}} 等占位符），否则无法拉起",
                manifest.kind
            ));
        }
    }
    // UI 槽位：必须落在「已知 ∪ 本插件 ui.slots 声明」，否则拒绝（引导声明，而非默默接受）。
    let allowed = allowed_slots(manifest);
    if let Some(ui) = &manifest.ui {
        let mut seen = std::collections::HashSet::new();
        for e in &ui.entries {
            if e.id.trim().is_empty() {
                errors.push("ui.entries: 存在 id 为空的条目".to_string());
            }
            if !seen.insert(e.id.as_str()) {
                errors.push(format!("ui.entries: id '{}' 重复", e.id));
            }
            let slot = e.slot.trim().to_string();
            if slot.is_empty() {
                errors.push(format!("ui.entries[{}]: slot 不能为空", e.id));
            } else if !allowed.contains(&slot) {
                errors.push(format!(
                    "ui.entries[{}]: 槽位 '{}' 未声明 —— 请在 ui.slots 数组里声明你的自定义槽位（已知：{}）",
                    e.id,
                    slot,
                    KNOWN_UI_SLOTS.join(", ")
                ));
            }
        }
        let mut seen_overlay = std::collections::HashSet::new();
        for (i, o) in ui.overlays.iter().enumerate() {
            if o.id.trim().is_empty() {
                errors.push(format!("ui.overlays[{}]: id 不能为空", i));
            }
            if !seen_overlay.insert(o.id.as_str()) {
                errors.push(format!("ui.overlays: id '{}' 重复", o.id));
            }
            let slot = o.slot.trim().to_string();
            if slot.is_empty() {
                errors.push(format!("ui.overlays[{}]: slot 不能为空", i));
            } else if !allowed.contains(&slot) {
                errors.push(format!(
                    "ui.overlays[{}]: 槽位 '{}' 未声明 —— 请在 ui.slots 数组里声明",
                    i, slot
                ));
            }
        }
    }
    // 权限里的 ui_slot 同样须落在允许集合内。
    for perm in &manifest.permissions {
        if let Permission::UiSlot { slot } = perm {
            if !allowed.contains(slot) {
                errors.push(format!(
                    "permissions: ui_slot '{}' 未声明 —— 请在 ui.slots 数组里声明你的自定义槽位",
                    slot
                ));
            }
        }
    }
    // 主题。
    if let Some(theme) = &manifest.theme {
        if theme.name.trim().is_empty() {
            errors.push("theme.name 不能为空".to_string());
        }
    }
    // 提示词 / 解析规则 / 订阅。
    for p in &manifest.prompts {
        if p.id.trim().is_empty() {
            errors.push("prompts: 存在 id 为空的提示词".to_string());
        }
        if p.content.trim().is_empty() {
            errors.push(format!("prompts[{}]: content 不能为空", p.id));
        }
    }
    for r in &manifest.parses {
        if r.id.trim().is_empty() {
            errors.push("parses: 存在 id 为空的解析规则".to_string());
        }
    }
    // 内容组件（前端内容扩展）。
    for c in &manifest.content {
        if c.id.trim().is_empty() {
            errors.push("content: 存在 id 为空的内容组件".to_string());
        }
        if c.anchor.trim().is_empty() {
            errors.push(format!("content[{}]: anchor 不能为空", c.id));
        }
        if c.html.trim().is_empty() {
            errors.push(format!("content[{}]: html 不能为空", c.id));
        }
    }
    for s in &manifest.subscribes {
        if s.topic.trim().is_empty() || s.method.trim().is_empty() {
            errors.push(format!(
                "subscribes: topic 与 method 不能为空（当前 {} / {}）",
                s.topic, s.method
            ));
        }
    }
    errors
}

// ─── 2. PlaceholderContext（占位符展开）──────────────────────────────────────

/// 资源插件解析后暴露的运行上下文。
#[derive(Debug, Clone, Default)]
pub struct ResolvedRuntime {
    pub command: String,
    pub env: HashMap<String, String>,
}

/// 占位符解析上下文。
#[derive(Debug, Clone, Default)]
pub struct PlaceholderContext {
    pub data_dir: PathBuf,
    pub resources: HashMap<String, ResolvedRuntime>,
}

impl PlaceholderContext {
    pub fn new(data_dir: impl Into<PathBuf>) -> Self {
        let mut ctx = Self { data_dir: data_dir.into(), resources: HashMap::new() };
        ctx.auto_discover_runtimes();
        ctx
    }

    /// 自动探测系统可用的运行时并注册为内置资源。
    fn auto_discover_runtimes(&mut self) {
        // python：统一以 "python" 为 key 注册。
        // 插件 manifest 里用 {runtime:python} / {runtime:python:exec}，
        // 因此不能按探测到的 name（可能是 "python3"）注册，否则 key 不匹配。
        // 优先真实 python，再回退 python3。
        let py_probe = ["python", "python3"]
            .iter()
            .find_map(|&n| which_exec(n));
        if let Some(path) = py_probe {
            self.insert_resource("python".to_string(), ResolvedRuntime {
                command: path,
                env: HashMap::new(),
            });
        }
        // node / nodejs
        for name in &["node", "nodejs"] {
            if let Some(path) = which_exec(name) {
                self.insert_resource(name.to_string(), ResolvedRuntime {
                    command: path,
                    env: HashMap::new(),
                });
                break;
            }
        }
        // rustc（用于 rust 插件的编译路径提示）
        if let Some(path) = which_exec("rustc") {
            self.insert_resource("rustc".to_string(), ResolvedRuntime {
                command: path,
                env: HashMap::new(),
            });
        }
    }

    pub fn insert_resource(&mut self, id: impl Into<String>, rt: ResolvedRuntime) {
        self.resources.insert(id.into(), rt);
    }

    /// 解析含占位符的文本。
    pub fn resolve(&self, text: &str, plugin_dir: Option<&PathBuf>) -> String {
        let mut out = text.to_string();
        let sentinels = self.raw_tokens(&mut out, plugin_dir);
        for (token, value) in sentinels {
            out = out.replace(&token, &value);
        }
        out
    }

    fn raw_tokens(&self, text: &mut String, plugin_dir: Option<&PathBuf>) -> Vec<(String, String)> {
        let mut sentinels = Vec::new();
        let idx = 0usize;
        // 简单单次扫描：找 {XXX} 并替换为哨兵
        let mut result = String::new();
        let chars: Vec<char> = text.chars().collect();
        let mut i = 0;
        while i < chars.len() {
            if chars[i] == '{' {
                if let Some(end) = chars[i..].iter().position(|&c| c == '}') {
                    let end = i + end + 1;
                    let inner: String = chars[i+1..end-1].iter().collect();
                    let value = self.resolve_one(&inner, plugin_dir);
                    let token = format!("\u{0}PH{idx}\u{0}");
                    sentinels.push((token.clone(), value));
                    result.push_str(&token);
                    i = end;
                } else {
                    result.push(chars[i]);
                    i += 1;
                }
            } else {
                result.push(chars[i]);
                i += 1;
            }
        }
        *text = result;
        sentinels
    }

    fn resolve_one(&self, inner: &str, plugin_dir: Option<&PathBuf>) -> String {
        match inner {
            "PLUGIN_DIR" => plugin_dir
                .map(|p| p.to_string_lossy().into_owned())
                .unwrap_or_else(|| format!("{{{inner}}}")),
            "DATA_DIR" => self.data_dir.to_string_lossy().into_owned(),
            _ => {
                if let Some(rest) = inner.strip_prefix("runtime:") {
                    let key = if let Some((id, key)) = rest.split_once(":env:") {
                        // {runtime:id:env:key}
                        self.resources
                            .get(id)
                            .and_then(|r| r.env.get(key))
                            .cloned()
                            .unwrap_or_else(|| format!("{{{inner}}}"))
                    } else {
                        // {runtime:id} 或 {runtime:id:exec} — 去掉 :exec 后缀
                        let id = rest.strip_suffix(":exec").unwrap_or(rest).to_string();
                        self.resources
                            .get(&id)
                            .map(|r| r.command.clone())
                            .unwrap_or_else(|| format!("{{{inner}}}"))
                    };
                    key
                } else {
                    format!("{{{inner}}}")
                }
            }
        }
    }
}

// ─── 3. ServiceRegistry（服务注册表）────────────────────────────────────────

/// 服务条目（插件提供的能力）。
#[derive(Debug, Clone)]
pub struct ServiceEntry {
    pub plugin_id: String,
    pub name: String,
    pub version: String,
    pub enabled: bool,
}

/// 服务注册表。
#[derive(Debug, Default)]
pub struct ServiceRegistry {
    services: Vec<ServiceEntry>,
}

impl ServiceRegistry {
    pub fn new() -> Self { Self::default() }

    pub fn register(&mut self, plugin_id: &str, decl: &ServiceDecl, log: &impl LogStore) -> Result<(), String> {
        if self.services.iter().any(|s| s.name == decl.name) {
            let msg = format!(
                "service '{}' 已由插件 '{}' 注册，插件 '{}' 的重名注册被拒绝",
                decl.name,
                self.services.iter().find(|s| s.name == decl.name).map(|s| &s.plugin_id).unwrap_or(&String::new()),
                plugin_id
            );
            log.record("host", "WARN", &msg);
            return Err(msg);
        }
        self.services.push(ServiceEntry {
            plugin_id: plugin_id.to_string(),
            name: decl.name.clone(),
            version: decl.version.clone(),
            enabled: true,
        });
        Ok(())
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.services.retain(|s| !s.plugin_id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ServiceEntry> {
        self.services.iter().collect()
    }

    pub fn contains(&self, name: &str) -> bool {
        self.services.iter().any(|s| s.name == name)
    }

    pub fn for_plugin(&self, plugin_id: &str) -> Vec<&ServiceEntry> {
        self.services.iter().filter(|s| s.plugin_id == plugin_id).collect()
    }

    pub fn list_all(&self) -> Vec<&ServiceEntry> {
        self.services.iter().collect()
    }

    pub fn resolve(&self, name: &str) -> Option<&ServiceEntry> {
        self.services.iter().find(|s| s.name == name)
    }
}

// ─── 4. PromptStore（提示词存储）─────────────────────────────────────────────

/// 回收站备份条目。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PromptBackup {
    pub backup_id: u64,
    pub entry: PromptEntry,
    pub created_at: u64,
}

/// 提示词条目。
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PromptEntry {
    pub plugin_id: String,
    pub id: String,
    pub name: String,
    pub kind: PromptKind,
    pub content: String,
    pub tags: Vec<String>,
    pub enabled: bool,
    pub readonly: bool,
    #[serde(default)]
    pub created_at: u64,
}

/// 宿主内置提示词的保留命名空间。区别于任何真实插件 id，即便 prompt-consolidator
/// 等插件卸载，这些提示词仍由宿主持有，不随插件生命周期消失（Agent 引导即属此类）。
pub const HOST_BUILTIN_NS: &str = "core";

/// 宿主内置（readonly）提示词集合。仅定义"宿主必备的引导/基线"，绝不承担用户可
/// 新增、调整的提示词——那部分归用户条目与插件条目，由提示词整合页统一管理。
pub struct BuiltinPromptDef {
    pub id: &'static str,
    pub name: &'static str,
    pub kind: PromptKind,
    pub content: &'static str,
    pub tags: &'static [&'static str],
}

/// 宿主内置提示词的具体定义。
pub const HOST_BUILTIN_PROMPTS: &[BuiltinPromptDef] = &[
    BuiltinPromptDef {
        id: "agent-capability",
        name: "电脑操作能力（函数调用）",
        kind: PromptKind::System,
        content: "=== 电脑操作能力（真实函数调用）===\n你具备在本机（Windows）真实执行工具的能力：可读取/写入/删除文件、列出目录、执行系统命令、读取进程与系统信息、获取当前时间等。相关能力以工具的方式提供，你正常发起函数调用即可，宿主会真实执行并把真实结果回传给你。\n\n使用规则：\n1. 仅在完成当前回答确需读取真实本机信息（网络/磁盘/进程/文件/目录/时间/系统信息等）时才调用工具；一般问答直接用文字回复即可，不要无谓调用工具。\n2. 调用工具后，必须依据宿主回传的**真实结果**作答；若结果为空、报错或找不到，就如实向用户说明，严禁凭空编造貌似合理的答案。\n3. 能一步拿到的信息（如当前时间）一次调用足够，不要为同一件事反复发起调用。",
        tags: &["agent", "capability"],
    },
];

/// 提示词存储。
/// - `entries`：用户自有提示词（持久化，可 CRUD）。
/// - `prompts`：插件贡献 + 宿主内置提示词（内存态，readonly，插件卸载移除其插件段，宿主段常驻）。
/// - `factory_entries`：插件提示词出厂快照（用于恢复出厂）。
/// - `backups`：回收站（持久化，用户删除/覆盖操作保留）。
#[derive(Debug, Default)]
pub struct PromptStore {
    entries: Vec<PromptEntry>,
    prompts: Vec<PromptEntry>,
    factory_entries: Vec<PromptEntry>,
    backups: Vec<PromptBackup>,
    next_backup_id: u64,
}

impl PromptStore {
    pub fn new() -> Self { Self::default() }

    fn entry_from_value(v: &crate::json::Value) -> Option<PromptEntry> {
        let obj = match v {
            crate::json::Value::Obj(fields) => fields,
            _ => return None,
        };
        let f = |k: &str| obj.iter().find(|(kk, _)| kk == k).map(|(_, vv)| vv);
        let strf = |k: &str| f(k).and_then(|v| v.as_str()).map(|s| s.to_string());
        let kind_raw = strf("kind").unwrap_or_default();
        let kind = match kind_raw.as_str() {
            "role" => PromptKind::Role,
            "user_template" => PromptKind::UserTemplate,
            _ => PromptKind::System,
        };
        let tags = f("tags").and_then(|v| match v {
            crate::json::Value::Arr(items) => Some(
                items.iter().filter_map(|i| i.as_str().map(|s| s.to_string())).collect(),
            ),
            _ => None,
        }).unwrap_or_default();
        Some(PromptEntry {
            plugin_id: strf("plugin_id").unwrap_or_default(),
            id: strf("id").unwrap_or_default(),
            name: strf("name").unwrap_or_default(),
            kind,
            content: strf("content").unwrap_or_default(),
            tags,
            enabled: f("enabled").and_then(|v| v.as_bool()).unwrap_or(true),
            readonly: f("readonly").and_then(|v| v.as_bool()).unwrap_or(false),
            created_at: f("created_at").and_then(|v| v.as_u64()).unwrap_or(0),
        })
    }

    fn backup_from_value(v: &crate::json::Value) -> Option<PromptBackup> {
        let obj = match v {
            crate::json::Value::Obj(fields) => fields,
            _ => return None,
        };
        let f = |k: &str| obj.iter().find(|(kk, _)| kk == k).map(|(_, vv)| vv);
        Some(PromptBackup {
            backup_id: f("backup_id").and_then(|v| v.as_u64()).unwrap_or(0),
            entry: f("entry").and_then(Self::entry_from_value)?,
            created_at: f("created_at").and_then(|v| v.as_u64()).unwrap_or(0),
        })
    }

    fn kind_to_str(kind: &PromptKind) -> &'static str {
        match kind {
            PromptKind::System => "system",
            PromptKind::Role => "role",
            PromptKind::UserTemplate => "user_template",
        }
    }

    fn entry_to_value(e: &PromptEntry) -> crate::json::Value {
        crate::json::Value::Obj(vec![
            ("plugin_id".into(), crate::json::Value::Str(e.plugin_id.clone())),
            ("id".into(), crate::json::Value::Str(e.id.clone())),
            ("name".into(), crate::json::Value::Str(e.name.clone())),
            ("kind".into(), crate::json::Value::Str(Self::kind_to_str(&e.kind).to_string())),
            ("content".into(), crate::json::Value::Str(e.content.clone())),
            ("tags".into(), crate::json::Value::Arr(e.tags.iter().map(|s| crate::json::Value::Str(s.clone())).collect())),
            ("enabled".into(), crate::json::Value::Bool(e.enabled)),
            ("readonly".into(), crate::json::Value::Bool(e.readonly)),
            ("created_at".into(), crate::json::Value::Num(e.created_at as f64)),
        ])
    }

    fn backup_to_value(b: &PromptBackup) -> crate::json::Value {
        crate::json::Value::Obj(vec![
            ("backup_id".into(), crate::json::Value::Num(b.backup_id as f64)),
            ("entry".into(), Self::entry_to_value(&b.entry)),
            ("created_at".into(), crate::json::Value::Num(b.created_at as f64)),
        ])
    }

    /// 从持久化文件加载用户提示词和回收站。
    pub fn load(&mut self, data_dir: &Path) {
        let p = data_dir.join("prompts.json");
        if let Ok(raw) = std::fs::read_to_string(&p) {
            if let Ok(crate::json::Value::Obj(fields)) = crate::json::parse(&raw) {
                let f = |k: &str| fields.iter().find(|(kk, _)| kk == k).map(|(_, vv)| vv);
                if let Some(crate::json::Value::Arr(items)) = f("entries") {
                    self.entries = items.iter().filter_map(Self::entry_from_value).collect();
                }
                if let Some(crate::json::Value::Arr(items)) = f("backups") {
                    self.backups = items.iter().filter_map(Self::backup_from_value).collect();
                }
                if let Some(n) = f("next_backup_id").and_then(|v| v.as_u64()) {
                    self.next_backup_id = n;
                }
            }
        }
    }

    /// 原子写入用户提示词和回收站到持久化文件。
    pub fn save(&self, data_dir: &Path) -> Result<(), String> {
        use std::io::Write as _;
        let p = data_dir.join("prompts.json");
        let obj = crate::json::Value::Obj(vec![
            ("entries".into(), crate::json::Value::Arr(self.entries.iter().map(Self::entry_to_value).collect())),
            ("backups".into(), crate::json::Value::Arr(self.backups.iter().map(Self::backup_to_value).collect())),
            ("next_backup_id".into(), crate::json::Value::Num(self.next_backup_id as f64)),
        ]);
        let mut raw = crate::json::to_string(&obj);
        raw.push('\n');
        let tmp = data_dir.join("prompts.json.tmp");
        let mut f = std::fs::File::create(&tmp).map_err(|e| format!("prompts write create: {e}"))?;
        f.write_all(raw.as_bytes()).map_err(|e| format!("prompts write: {e}"))?;
        f.flush().map_err(|e| format!("prompts flush: {e}"))?;
        std::fs::rename(&tmp, &p).map_err(|e| format!("prompts rename: {e}"))?;
        Ok(())
    }

    /// 播种宿主内置提示词（Agent 引导等）。幂等：每次先清空宿主段再插入。
    /// 宿主段以 `{HOST_BUILTIN_NS}.` 命名空间注册，独立于任何插件，卸载插件不回收；
    /// 只读、不可被用户编辑，保证引导逻辑不被乱改破坏。
    pub fn seed_builtin_prompts(&mut self) {
        let prefix = format!("{HOST_BUILTIN_NS}.");
        self.prompts.retain(|p| !p.id.starts_with(&prefix));
        self.factory_entries.retain(|p| !p.id.starts_with(&prefix));
        for def in HOST_BUILTIN_PROMPTS {
            let entry = PromptEntry {
                plugin_id: HOST_BUILTIN_NS.to_string(),
                id: format!("{prefix}{}", def.id),
                name: def.name.to_string(),
                kind: def.kind,
                content: def.content.to_string(),
                tags: def.tags.iter().map(|s| s.to_string()).collect(),
                enabled: true,
                readonly: true,
                created_at: 0,
            };
            self.prompts.push(entry.clone());
            self.factory_entries.push(entry);
        }
    }

    pub fn set_plugin_prompts(&mut self, plugin_id: &str, prompt_defs: &[ManifestPrompt], plugin_dir: &Path, placeholder: &PlaceholderContext) {
        // 移除该插件旧条目
        let prefix = format!("{plugin_id}.");
        self.prompts.retain(|p| !p.id.starts_with(&prefix));
        self.entries.retain(|p| p.plugin_id != plugin_id);
        // 同步清理 factory_entries
        self.factory_entries.retain(|p| !p.id.starts_with(&prefix));
        // 添加新条目
        for mp in prompt_defs {
            let content = placeholder.resolve(&mp.content, Some(&plugin_dir.to_path_buf()));
            let entry = PromptEntry {
                plugin_id: plugin_id.to_string(),
                id: format!("{prefix}{}", mp.id),
                name: mp.name.clone(),
                kind: mp.kind,
                content: content.clone(),
                tags: mp.tags.clone(),
                enabled: true,
                readonly: true,
                created_at: 0,
            };
            self.prompts.push(entry.clone());
            self.factory_entries.push(entry);
        }
    }

    pub fn drop_plugin_prompts(&mut self, plugin_id: &str) {
        let prefix = format!("{plugin_id}.");
        self.prompts.retain(|p| !p.id.starts_with(&prefix));
        self.factory_entries.retain(|p| !p.id.starts_with(&prefix));
    }

    pub fn list(&self) -> Vec<&PromptEntry> {
        self.entries.iter().filter(|p| p.enabled).chain(self.prompts.iter().filter(|p| p.enabled)).collect()
    }

    pub fn get_all(&self) -> Vec<&PromptEntry> {
        self.entries.iter().chain(self.prompts.iter()).collect()
    }

    /// 新增用户提示词。
    pub fn add(&mut self, name: &str, kind: &PromptKind, content: &str, tags: Vec<String>) -> Result<String, String> {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs()).unwrap_or(0);
        let id = format!("user_{now}");
        self.entries.push(PromptEntry {
            plugin_id: String::new(),
            id: id.clone(),
            name: name.to_string(),
            kind: *kind,
            content: content.to_string(),
            tags,
            enabled: true,
            readonly: false,
            created_at: now,
        });
        Ok(id)
    }

    /// 更新用户提示词；更新前创建备份。
    pub fn update(&mut self, id: &str, name: &str, content: &str, tags: Vec<String>) -> Result<(), String> {
        if let Some(pos) = self.entries.iter().position(|p| p.id == id && !p.readonly) {
            let entry = self.entries[pos].clone();
            self.push_backup(&entry);
            let entry = self.entries.get_mut(pos).unwrap();
            entry.name = name.to_string();
            entry.content = content.to_string();
            entry.tags = tags;
            Ok(())
        } else {
            Err(format!("提示词不存在或不可编辑：{id}"))
        }
    }

    /// 删除用户提示词（入回收站）。
    pub fn remove(&mut self, id: &str) -> Result<(), String> {
        if let Some(pos) = self.entries.iter().position(|p| p.id == id && !p.readonly) {
            let entry = self.entries.remove(pos);
            self.push_backup(&entry);
            Ok(())
        } else {
            Err(format!("提示词不存在或不可删除：{id}"))
        }
    }

    /// 启用/停用用户提示词。
    pub fn toggle(&mut self, id: &str) -> Result<bool, String> {
        if let Some(pos) = self.entries.iter().position(|p| p.id == id && !p.readonly) {
            let entry = self.entries.get_mut(pos).unwrap();
            entry.enabled = !entry.enabled;
            Ok(entry.enabled)
        } else {
            Err(format!("提示词不存在：{id}"))
        }
    }

    /// 恢复出厂：用 factory_entries 中的原始内容替换当前插件提示词。
    pub fn reset_plugin_prompt(&mut self, id: &str) -> Result<(), String> {
        if let Some(factory) = self.factory_entries.iter().find(|f| f.id == id) {
            if let Some(current) = self.prompts.iter_mut().find(|p| p.id == id) {
                current.content = factory.content.clone();
                current.enabled = factory.enabled;
                current.tags = factory.tags.clone();
                current.name = factory.name.clone();
                Ok(())
            } else {
                Err(format!("提示词不存在：{id}"))
            }
        } else {
            Err(format!("未找到出厂备份：{id}"))
        }
    }

    /// 从回收站恢复一条提示词。
    pub fn restore_backup(&mut self, backup_id: u64) -> Result<String, String> {
        if let Some(pos) = self.backups.iter().position(|b| b.backup_id == backup_id) {
            let backup = self.backups.remove(pos);
            let mut entry = backup.entry.clone();
            entry.id = format!("restored_{backup_id}");
            self.entries.push(entry.clone());
            Ok(entry.id)
        } else {
            Err(format!("备份不存在：{backup_id}"))
        }
    }

    /// 彻底删除一条备份。
    pub fn delete_backup(&mut self, backup_id: u64) -> Result<(), String> {
        if let Some(pos) = self.backups.iter().position(|b| b.backup_id == backup_id) {
            self.backups.remove(pos);
            Ok(())
        } else {
            Err(format!("备份不存在：{backup_id}"))
        }
    }

    /// 校验提示词是否存在，返回其内容非空状态。
    /// 用户自有 + 插件贡献均只做存在性检查（插件条目的规则校验在 session 层结合 parser 处理）。
    pub fn validate(&self, id: &str) -> Result<bool, String> {
        if let Some(entry) = self.entries.iter().chain(self.prompts.iter()).find(|p| p.id == id) {
            Ok(!entry.content.trim().is_empty())
        } else {
            Err(format!("提示词不存在：{id}"))
        }
    }

    /// 列出所有提示词：用户条目、插件条目、回收站。
    pub fn list_all(&self) -> (&[PromptEntry], &[PromptEntry], &[PromptBackup]) {
        (&self.entries, &self.prompts, &self.backups)
    }

    /// 返回回收站列表。
    pub fn list_backups(&self) -> &[PromptBackup] {
        &self.backups
    }

    fn push_backup(&mut self, entry: &PromptEntry) {
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs()).unwrap_or(0);
        let bid = self.next_backup_id;
        self.next_backup_id += 1;
        self.backups.push(PromptBackup {
            backup_id: bid,
            entry: entry.clone(),
            created_at: now,
        });
        // 最多保留 10 条，超出的丢弃
        if self.backups.len() > 10 {
            self.backups.drain(..self.backups.len() - 10);
        }
    }
}

// ─── 5. ParserRegistry（解析规则注册表）──────────────────────────────────────

#[derive(Debug, Clone)]
pub struct ParserEntry {
    pub plugin_id: String,
    pub id: String,
    pub name: String,
    pub pattern: String,
    pub description: String,
    pub kind: String,
    pub open: String,
    pub close: String,
    pub field: String,
    pub strip_prefixes: Vec<String>,
    pub replacement: String,
}

#[derive(Debug, Default)]
pub struct ParserRegistry {
    parsers: Vec<ParserEntry>,
}

impl ParserRegistry {
    pub fn new() -> Self { Self::default() }

    pub fn register(&mut self, plugin_id: &str, rule: &ParseRule) {
        let id = format!("{}.{}", plugin_id, rule.id);
        // 幂等注册：同名规则覆盖旧条目而非追加。激活路径没有先 unregister（回收路径
        // 只清已禁用的插件），重复激活/热重载若直接 push 会产生重复规则——同一协议
        // 符号被解析多次（动作重复累积、日记块重复摘除）。
        self.parsers.retain(|p| p.id != id);
        self.parsers.push(ParserEntry {
            plugin_id: plugin_id.to_string(),
            id,
            name: rule.name.clone(),
            pattern: rule.pattern.clone(),
            description: rule.description.clone(),
            kind: rule.kind.clone(),
            open: rule.open.clone(),
            close: rule.close.clone(),
            field: rule.field.clone(),
            strip_prefixes: rule.strip_prefixes.clone(),
            replacement: rule.replacement.clone(),
        });
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.parsers.retain(|p| !p.id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ParserEntry> {
        self.parsers.iter().collect()
    }
}

// ─── 5.5 ContentRegistry（前端内容组件 · 锚点管线）───────────────────────────

/// 宿主已知的内容锚点：前端会为这些锚点在真实 UI 里预留"孔位"渲染插件组件；
/// 插件声明了宿主未知的锚点也不拒绝，由前端通用占位容器兜底渲染（不丢弃）。
pub const KNOWN_CONTENT_ANCHORS: &[&str] = &["sidebar.top", "workspace.header", "workspace.footer"];

/// 一条已注册的内容组件条目。
#[derive(Debug, Clone)]
pub struct ContentEntry {
    pub plugin_id: String,
    /// 命名空间前缀的条目 id（`{插件id}.{声明id}`）。
    pub id: String,
    /// 内容锚点。
    pub anchor: String,
    pub order: i32,
    pub title: String,
    /// 自包含 HTML（前端以 srcDoc 进沙箱 iframe 渲染）。
    pub html: String,
}

/// 内容组件注册表：插件声明的 `content` 全部注册于此，
/// 按插件整批回收（停用/卸载/暂停过滤），按锚点查询。
#[derive(Debug, Default)]
pub struct ContentRegistry {
    items: Vec<ContentEntry>,
}

impl ContentRegistry {
    pub fn new() -> Self { Self::default() }

    /// 以插件为单位注册（先清该插件旧条目，幂等重注册）。
    pub fn register(&mut self, plugin_id: &str, decls: &[ContentDecl]) {
        self.unregister_prefix(plugin_id);
        for d in decls {
            self.items.push(ContentEntry {
                plugin_id: plugin_id.to_string(),
                id: format!("{}.{}", plugin_id, d.id),
                anchor: d.anchor.clone(),
                order: d.order,
                title: d.title.clone(),
                html: d.html.clone(),
            });
        }
    }

    /// 整批回收某插件的全部内容组件（停用/卸载 = 揭膜）。
    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.items
            .retain(|e| e.plugin_id != prefix && !e.id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ContentEntry> {
        self.items.iter().collect()
    }

    /// 某锚点下按 order 升序、id 兜底的条目。
    pub fn for_anchor(&self, anchor: &str) -> Vec<&ContentEntry> {
        let mut v: Vec<&ContentEntry> = self
            .items
            .iter()
            .filter(|e| e.anchor == anchor)
            .collect();
        v.sort_by(|a, b| a.order.cmp(&b.order).then_with(|| a.id.cmp(&b.id)));
        v
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

// ─── 6. EventBus（事件总线）─────────────────────────────────────────────────

#[derive(Debug, Clone)]
pub struct EventSubscription {
    pub plugin_id: String,
    pub topic: String,
    pub method: String,
}

#[derive(Debug, Default)]
pub struct EventBus {
    subscriptions: Vec<EventSubscription>,
}

impl EventBus {
    pub fn new() -> Self { Self::default() }

    pub fn register(&mut self, plugin_id: &str, subscribes: &[SubscribeDecl]) {
        for sub in subscribes {
            self.subscriptions.push(EventSubscription {
                plugin_id: plugin_id.to_string(),
                topic: sub.topic.clone(),
                method: sub.method.clone(),
            });
        }
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.subscriptions.retain(|s| !s.plugin_id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&EventSubscription> {
        self.subscriptions.iter().collect()
    }

    /// 按 topic 筛选匹配的订阅（支持通配符前缀匹配，如 "on:config:*" 匹配 "on:config/change"）。
    pub fn match_topic(&self, topic: &str) -> Vec<&EventSubscription> {
        self.subscriptions
            .iter()
            .filter(|s| {
                // 精确匹配
                if s.topic == topic {
                    return true;
                }
                // 前缀通配符：订阅 "on:config:*" 匹配 topic "on:config/change"
                if s.topic.ends_with(":*") {
                    let prefix = &s.topic[..s.topic.len() - 1]; // 去掉 "*"
                    return topic.starts_with(prefix);
                }
                false
            })
            .collect()
    }

    /// 分发事件：向所有匹配 topic 的**未暂停**订阅者非阻塞地发通知（fire-and-forget）。
    /// 事件是广播语义，发布方不等待订阅者的回执，避免发布方被慢订阅者拖垮，
    /// 也避免订阅者在 handler 内同步调宿主时与发布方发生互等死锁。
    /// `paused`（M3）：已暂停插件的订阅被冻结 —— 主题仍匹配，但不派发。
    pub fn dispatch(&self, topic: &str, payload: &Value, sidecars: &SidecarEngine, paused: &std::collections::HashSet<String>) -> Vec<Value> {
        self.match_topic(topic)
            .into_iter()
            .filter(|sub| !paused.contains(&sub.plugin_id))
            .map(|sub| {
                let req = Value::Obj(vec![
                    ("jsonrpc".into(), Value::Str("2.0".into())),
                    ("method".into(), Value::Str(sub.method.clone())),
                    ("params".into(), payload.clone()),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("id".into(), Value::Num(0_f64)),
                ]);
                let line = crate::json::to_string(&req);
                sidecars.notify(&sub.plugin_id, &line);
                Value::Obj(vec![
                    ("plugin_id".into(), Value::Str(sub.plugin_id.clone())),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("method".into(), Value::Str(sub.method.clone())),
                    ("queued".into(), Value::Bool(true)),
                ])
            })
            .collect()
    }
}

// ─── 7. UI Registry（UI 条目注册表）─────────────────────────────────────────

#[derive(Debug, Clone)]
pub struct UiEntry {
    pub plugin_id: String,
    pub id: String,
    pub slot: String,
    pub order: i32,
    pub kind: String,
    pub title: String,
    pub service: String,
    pub method: String,
    pub renderer: String,
    /// 可选：侧边栏菜单图标名（宿主前端 ICONS 字典的 key）。缺省时回退到 kind。
    pub icon: Option<String>,
    /// 可选：渲染器源码文件（相对 plugin_dir）。
    pub source_file: Option<String>,
    /// 插件目录（用于运行时读取渲染器源码）。
    pub plugin_dir: PathBuf,
}

#[derive(Debug, Clone)]
pub struct UiOverlay {
    pub plugin_id: String,
    pub id: String,
    pub slot: String,
    pub title: String,
    pub content: String,
    /// 渲染器型覆盖层的注册名（空串 = 静态内容型）。
    pub renderer: String,
    /// 渲染器型覆盖层：源码文件（相对 plugin_dir）。
    pub source_file: Option<String>,
    /// 插件目录（用于运行时读取渲染器源码）。
    pub plugin_dir: PathBuf,
}

/// 已装配的 UI 主题（来源于主题插件）。
#[derive(Debug, Clone)]
pub struct UiTheme {
    pub id: String,
    pub plugin_id: String,
    pub name: String,
    pub description: Option<String>,
    pub layer: String,
    pub order: i32,
    pub tokens: UiThemeTokens,
    /// 注入的主题 CSS（已展开占位符）。
    pub css: String,
}

// ─── UI Hook Registry（插件 DOM 注册契约）────────────────────────────────────

/// 一个被插件注册的 UI 元素节点。
#[derive(Debug, Clone)]
pub struct UiHookNode {
    pub token: String,
    pub plugin_id: String,
    pub element_type: String,
    pub parent_selector: String,
    pub content: String,
}

/// UI Hook 注册表：插件通过此契约向宿主注册可交互元素。
#[derive(Debug, Default)]
pub struct UiHookRegistry {
    pub nodes: Vec<UiHookNode>,
}

impl UiHookRegistry {
    pub fn new() -> Self { Self::default() }

    pub fn clear(&mut self) {
        self.nodes.clear();
    }

    /// 注册一个可交互元素，返回唯一 token。
    /// 若相同 plugin_id+parent_selector+content 已注册，返回已有 token（幂等）。
    pub fn register_element(
        &mut self,
        plugin_id: &str,
        element_type: &str,
        parent_selector: &str,
        content: &str,
    ) -> String {
        // 幂等：相同内容已注册则返回已有 token
        if let Some(existing) = self.nodes.iter().find(|n| {
            n.plugin_id == plugin_id
                && n.parent_selector == parent_selector
                && n.content == content
        }) {
            return existing.token.clone();
        }
        let token = format!("hook-{}-{}", plugin_id, uuid_v4_hash(plugin_id, element_type, parent_selector, content));
        self.nodes.push(UiHookNode {
            token: token.clone(),
            plugin_id: plugin_id.to_string(),
            element_type: element_type.to_string(),
            parent_selector: parent_selector.to_string(),
            content: content.to_string(),
        });
        token
    }

    /// 批量注销某个插件的所有元素。
    pub fn unregister_plugin(&mut self, plugin_id: &str) {
        self.nodes.retain(|n| n.plugin_id != plugin_id);
    }

    /// 按 token 删除单个元素。
    pub fn unregister_token(&mut self, token: &str) -> bool {
        let before = self.nodes.len();
        self.nodes.retain(|n| n.token != token);
        self.nodes.len() < before
    }
}

/// 简单的确定性 hash（用于生成 token，不要求加密安全）。
fn uuid_v4_hash(a: &str, b: &str, c: &str, d: &str) -> u64 {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut h = DefaultHasher::new();
    a.hash(&mut h);
    b.hash(&mut h);
    c.hash(&mut h);
    d.hash(&mut h);
    h.finish()
}

#[derive(Debug, Default)]
pub struct UiRegistry {
    pub entries: Vec<UiEntry>,
    pub overlays: Vec<UiOverlay>,
    pub themes: Vec<UiTheme>,
    pub hooks: UiHookRegistry,
}

impl UiRegistry {
    pub fn new() -> Self { Self::default() }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.overlays.clear();
        self.themes.clear();
        self.hooks.clear();
    }

    pub fn register_theme(&mut self, plugin_id: &str, decl: &UiThemeDecl, placeholder: &PlaceholderContext, plugin_dir: &Path, log: &impl LogStore) -> Result<(), String> {
        let css = match &decl.css {
            Some(rel) => {
                let path = plugin_dir.join(rel);
                if path.is_file() {
                    let raw = std::fs::read_to_string(&path)
                        .map_err(|e| format!("读取主题 CSS 失败 {}: {}", path.display(), e))?;
                    placeholder.resolve(&raw, Some(&plugin_dir.to_path_buf()))
                } else {
                    "".to_string()
                }
            }
            None => String::new(),
        };
        self.themes.retain(|t| t.id != plugin_id);
        let layer = decl.layer.clone().unwrap_or_else(|| "default".to_string());
        let order = decl.order;
        // 检测同 layer 的 order 冲突
        if let Some(conflict) = self.themes.iter().find(|t| t.layer == layer && t.order == order) {
            log.record("host", "WARN", &format!(
                "主题 order 冲突：layer='{}' order={} 已被插件 '{}'（{}）占用，插件 '{}' 的主题将覆盖它",
                layer, order, conflict.plugin_id, conflict.name, plugin_id
            ));
        }
        self.themes.push(UiTheme {
            id: plugin_id.to_string(),
            plugin_id: plugin_id.to_string(),
            name: decl.name.clone(),
            description: decl.description.clone(),
            layer,
            order,
            tokens: decl.tokens.clone(),
            css,
        });
        Ok(())
    }

    pub fn register_entries(&mut self, plugin_id: &str, ui_decl: &UiDecl, plugin_dir: &Path) {
        for entry in &ui_decl.entries {
            self.entries.push(UiEntry {
                plugin_id: plugin_id.to_string(),
                id: entry.id.clone(),
                slot: entry.slot.clone(),
                order: entry.order,
                kind: entry.kind.clone(),
                title: entry.title.clone(),
                service: entry.service.clone(),
                method: entry.method.clone(),
                renderer: entry.renderer.clone(),
                icon: entry.icon.clone(),
                source_file: entry.source.clone(),
                plugin_dir: plugin_dir.to_path_buf(),
            });
        }
    }

    pub fn register_overlays(&mut self, plugin_id: &str, overlays: &[OverlayDecl], placeholder: &PlaceholderContext, plugin_dir: &Path) {
        for overlay in overlays {
            let content = placeholder.resolve(&overlay.content, Some(&plugin_dir.to_path_buf()));
            self.overlays.push(UiOverlay {
                plugin_id: plugin_id.to_string(),
                id: format!("{}.{}", plugin_id, overlay.id),
                slot: overlay.slot.clone(),
                title: overlay.title.clone(),
                content,
                renderer: overlay.renderer.clone(),
                source_file: overlay.source.clone(),
                plugin_dir: plugin_dir.to_path_buf(),
            });
        }
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        // 按 plugin_id 精确匹配（entry/overlay/theme 的 id 不再拼接插件前缀，
        // 改用独立字段 plugin_id 标识归属，避免前缀歧义）。
        self.entries.retain(|e| e.plugin_id != prefix);
        self.overlays.retain(|e| e.plugin_id != prefix);
        self.themes.retain(|e| e.plugin_id != prefix);
        self.hooks.unregister_plugin(prefix);
    }
}

// ─── 8. SidecarEngine（Sidecar 进程管理）────────────────────────────────────

/// Sidecar 状态。
#[derive(Debug, Clone, PartialEq)]
pub enum SidecarState {
    Running,
    Stopped,
    Failed(String),
    Starting,
}

/// Sidecar 进程信息。
#[derive(Debug, Clone)]
pub struct SidecarInfo {
    pub id: String,
    pub plugin_id: String,
    pub state: SidecarState,
    pub command: String,
}

/// NDJSON-RPC 响应接收器（带 request_id 匹配）。
#[derive(Debug)]
#[derive(Clone)]
pub struct SidecarChannel {
    /// 发送请求到插件 stdin 的管道（由外部持有 ChildStdin 写入）。
    pub stdin_tx: Option<mpsc::Sender<String>>,
    /// 插件 stdout 的 NDJSON 行通道。
    pub receiver: Arc<StdMutex<mpsc::Receiver<String>>>,
    /// 插件发起的「宿主命令」（{host:true} 标记）队列。
    pub host_cmds: Arc<StdMutex<VecDeque<String>>>,
    /// 最近一次请求的 id（用于匹配响应）。
    pub pending_id: Arc<StdMutex<Option<u64>>>,
    /// 最近一次响应的完整 JSON 行。
    pub last_response: Arc<StdMutex<Option<String>>>,
    /// 进程退出码（进程终止后填充）。
    pub exit_code: Arc<StdMutex<Option<i32>>>,
    /// 是否已收到插件就绪握手（plugin.ready）。由 stdout 读取线程置位；
    /// 供首批 RPC 在冷启动期间等待，替代原先在 spawn 里的同步阻塞等待。
    pub ready: Arc<StdMutex<bool>>,
    /// 连续超时次数：rpc_to_sidecar 超时后递增，收到响应后清零。
    /// 超过 CONSECUTIVE_TIMEOUT_THRESHOLD 次后视为"半死不活"，由宿主熔断（kill 进程）。
    pub consecutive_timeouts: Arc<StdMutex<u32>>,
}

/// 连续超时熔断阈值：连续 N 次超时后自动 kill 插件进程。
pub const CONSECUTIVE_TIMEOUT_THRESHOLD: u32 = 3;

/// 侧车冷启动去抖：发送首个请求前最多等 plugin.ready 的时间。
/// 嵌入式 Python import httpx/anyio/router 等往往超过旧版硬编码的 5s 响应窗口，
/// 导致「第一个请求（保存/首次对话）必然超时」。等就绪后再发，插件已温、响应即毫秒级。
pub const COLD_START_READY_TIMEOUT_MS: u64 = 30_000;
/// 一次同步 RPC 等待响应的最大时长。与 api-config 默认模型超时（timeout_secs=120）对齐，
/// 使慢模型/长回复也能在超时时限内返回，而不是每次都 5s 假超时。等待期间 session 会
/// 同时 drain 各插件的宿主命令，故不会被静默卡死；真正挂死不退的请求由 120s 兜底 + 连续超时熔断。
pub const RPC_RESPONSE_TIMEOUT_SECS: u64 = 120;

/// 等待侧车就绪标志（由 stdout 读取线程在收到 plugin.ready 时置位）。
/// 就绪已被 stdout 线程就地消费，故这里只轮询布尔标志，不触碰响应通道。
/// 返回 true 表示在超时内就绪；false 表示超时（仍让调用方继续尝试，由响应超时兜底）。
pub fn wait_sidecar_ready(ready: &Arc<StdMutex<bool>>, timeout_ms: u64) -> bool {
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
    loop {
        let ok = ready.lock().map(|g| *g).unwrap_or(false);
        if ok {
            return true;
        }
        if std::time::Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
}

/// 判定一行 NDJSON 是否插件发起的宿主命令（带 `"host":true` 标记）。
fn is_host_command(line: &str) -> bool {
    match crate::json::parse(line) {
        Ok(Value::Obj(fields)) => fields
            .iter()
            .any(|(k, v)| k == "host" && (v == &Value::Bool(true))),
        _ => false,
    }
}

#[derive(Debug, Default)]
pub struct SidecarEngine {
    /// plugin_id -> SidecarInfo
    pub sidecars: HashMap<String, SidecarInfo>,
    /// plugin_id -> channel for RPC communication
    pub channels: HashMap<String, SidecarChannel>,
    /// plugin_id -> 子进程句柄（保留以读取退出码）
    pub children: HashMap<String, Child>,
}

impl SidecarEngine {
    pub fn new() -> Self { Self::default() }

    /// 启动插件 Sidecar（实际 spawn 进程，stdin/stdout 接入管道）。
    pub fn spawn(&mut self, plugin_id: &str, manifest: &PluginManifest, plugin_dir: &Path, placeholder: &PlaceholderContext, log: &impl LogStore) -> Result<(), String> {
        // 权限校验：检查 Secret 权限引用的密钥是否存在
        for perm in &manifest.permissions {
            match perm {
                Permission::Secret { name } => {
                    // 宿主流水线中 secret 由环境变量注入；仅做警告不阻断
                    log.record("host", "WARN", &format!("插件 {} 声明 Secret 权限: {}（当前未做强制校验）", plugin_id, name));
                }
                _ => {}
            }
        }
        // 权限校验：检查 UiSlot 权限引用的 slot 是否在「已知 ∪ 声明」允许集合内。
        // manifest 校验（M1）已在装配期拒绝非法槽位，此处为进程层防御性复检。
        let allowed = allowed_slots(manifest);
        for perm in &manifest.permissions {
            if let Permission::UiSlot { slot } = perm {
                if !allowed.contains(slot) {
                    log.record("host", "WARN", &format!("插件 {} 声明未知 UI Slot: {}", plugin_id, slot));
                }
            }
        }

        let rt = manifest.runtime.as_ref().ok_or_else(|| format!("插件 {} 缺少 runtime 声明", plugin_id))?;

        let command = match &rt.command {
            Some(cmd) => placeholder.resolve(cmd, Some(&plugin_dir.to_path_buf())),
            None => return Err(format!("插件 {} runtime.command 不能为空", plugin_id)),
        };
        let args: Vec<String> = rt.args.iter()
            .map(|a| placeholder.resolve(a, Some(&plugin_dir.to_path_buf())))
            .collect();
        let env: HashMap<String, String> = rt.env.iter()
            .map(|(k, v)| (k.clone(), placeholder.resolve(v, Some(&plugin_dir.to_path_buf()))))
            .collect();

        self.sidecars.insert(plugin_id.to_string(), SidecarInfo {
            id: format!("sc_{}", plugin_id),
            plugin_id: plugin_id.to_string(),
            state: SidecarState::Starting,
            command: format!("{} {}", command, args.iter().map(|a| a.replace(' ', "\\ ")).collect::<Vec<_>>().join(" ")),
        });

        log.record("host", "INFO", &format!("正在启动插件 Sidecar: {} - {}", plugin_id, command));

        let mut cmd = Command::new(&command);
        cmd.args(&args)
           .envs(&env)
           .stdin(Stdio::piped())
           .stdout(Stdio::piped())
           .stderr(Stdio::piped());

        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(e) => {
                if let Some(info) = self.sidecars.get_mut(plugin_id) {
                    info.state = SidecarState::Failed(e.to_string());
                }
                log.record("host", "ERROR", &format!("启动插件 Sidecar 失败: {} - {}", plugin_id, e));
                return Err(format!("启动插件失败: {}", e));
            }
        };

        let plugin_id = plugin_id.to_string();

        // stderr 排空线程：子进程 stderr 也被管道接住，但若宿主从不读取，管道缓冲占满后
        // 子进程向 stderr 的 write() 会被永久阻塞 → sidecar 整体挂死、宿主 5s RPC 超时。
        // 此处单独开线程把 stderr 行转发到宿主自身 stderr（BAT 控制台可见），只排空不存储。
        if let Some(stderr) = child.stderr.take() {
            let sc_tag = plugin_id.clone();
            thread::spawn(move || {
                let reader = std::io::BufReader::new(stderr);
                for line in reader.lines() {
                    match line {
                        Ok(l) => eprintln!("[sidecar:{}] {}", sc_tag, l),
                        Err(_) => break,
                    }
                }
            });
        }

        let stdout = child.stdout.take().unwrap();
        let (tx, rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();
        let rx_arc = Arc::new(StdMutex::new(rx));
        let host_cmds_arc: Arc<StdMutex<VecDeque<String>>> = Arc::new(StdMutex::new(VecDeque::new()));
        // 就绪标志：由 stdout 读取线程在收到 plugin.ready 时置位。
        let ready_arc: Arc<StdMutex<bool>> = Arc::new(StdMutex::new(false));
        let ready_clone = ready_arc.clone();
        let host_cmds_clone = host_cmds_arc.clone();
        // stdout 读取线程：把插件输出的 NDJSON 行推入通道。
        // 带 {host:true} 标记的行 → 宿主命令队列（插件主动调宿主）；其余 → 响应通道。
        // plugin.ready → 置就绪标志并丢弃（不再转发到响应通道），后续消费者无需跳过。
        thread::spawn(move || {
            let reader = std::io::BufReader::new(stdout);
            for line in reader.lines() {
                match line {
                    Ok(l) => {
                        let is_ready = crate::json::parse(&l)
                            .map(|v| v.get("method").and_then(|m| m.as_str()) == Some("plugin.ready"))
                            .unwrap_or(false);
                        if is_ready {
                            if let Ok(mut r) = ready_clone.lock() {
                                *r = true;
                            }
                            // 就绪握手行就地消费，不进入响应通道。
                            continue;
                        }
                        if is_host_command(&l) {
                            if let Ok(mut q) = host_cmds_clone.lock() {
                                q.push_back(l);
                            }
                        } else if let Err(_) = tx.send(l) {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        });

        // 保留 child 句柄（stdin 已 take，用 stdin_tx 发送请求）
        let child_stdin = child.stdin.take().unwrap();
        let (stdin_tx, stdin_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();
        // stdin 写入线程：把 stdin_tx 收到的请求行写入子进程 stdin
        thread::spawn(move || {
            let mut writer = std::io::BufWriter::new(child_stdin);
            for line in stdin_rx {
                let ok = writer.write_all(line.as_bytes()).is_ok()
                    && writer.write_all(b"\n").is_ok()
                    && writer.flush().is_ok();
                if !ok {
                    break;
                }
            }
        });

        // 保留 child 用于 terminate 时 kill + wait 回收退出码
        self.children.insert(plugin_id.clone(), child);

        self.channels.insert(plugin_id.clone(), SidecarChannel {
            stdin_tx: Some(stdin_tx),
            receiver: rx_arc.clone(),
            host_cmds: host_cmds_arc,
            pending_id: Arc::new(StdMutex::new(None)),
            last_response: Arc::new(StdMutex::new(None)),
            exit_code: Arc::new(StdMutex::new(None)),
            ready: ready_arc,
            consecutive_timeouts: Arc::new(StdMutex::new(0)),
        });

        log.record("host", "INFO", &format!("插件 Sidecar 已启动: {}", plugin_id));
        // 就绪握手改为后台异步：不再在此同步阻塞宿主线程（单线程 stdio 下会让
        // 启用/禁用/冷启动整应用假死最多 8s/插件）。就绪置位由 stdout 读取线程完成，
        // 首批 RPC 在 send_request 内等待 ready，详见其实现。
        Ok(())
    }

    /// 停止插件 Sidecar（kill + wait 回收退出码）。
    pub fn terminate(&mut self, plugin_id: &str) -> Option<i32> {
        // 先移除 channel（关闭 stdin_tx 会终止写入线程）
        self.channels.remove(plugin_id);
        // kill + wait 进程，回收退出码
        if let Some(mut child) = self.children.remove(plugin_id) {
            let _ = child.kill();
            match child.wait() {
                Ok(status) => {
                    let code = status.code().unwrap_or(-1);
                    if let Some(info) = self.sidecars.get_mut(plugin_id) {
                        info.state = SidecarState::Stopped;
                    }
                    Some(code)
                }
                Err(_) => {
                    if let Some(info) = self.sidecars.get_mut(plugin_id) {
                        info.state = SidecarState::Stopped;
                    }
                    Some(-1)
                }
            }
        } else {
            if let Some(info) = self.sidecars.get_mut(plugin_id) {
                info.state = SidecarState::Stopped;
            }
            None
        }
    }

    /// 列出所有 Sidecar。
    pub fn list(&self) -> Vec<&SidecarInfo> {
        self.sidecars.values().collect()
    }

    /// 检查插件是否有 Sidecar。
    pub fn has(&self, plugin_id: &str) -> bool {
        self.sidecars.contains_key(plugin_id)
    }

    /// 等待插件发出 plugin.ready 握手行（协议就绪），幂等消费该行。
    ///
    /// 背景：嵌入式 python 等运行时冷启动需数秒；此前宿主 spawn 后立即对外服务，
    /// 首批 RPC 会整批撞上 5 秒硬超时（日志中相邻 core.plugin.rpc 恰差 5 秒即此症状）。
    /// 本方法在**首次调用该插件**时最多等待 `timeout_ms`；握手行被消费即表示就绪，
    /// 等待期间插件主动发出的 host 命令照常入队等待进食服务。超时返回 false
    /// （插件未按 1.0.0 协议打印 ready，调用方应降级放行而非继续阻塞）。
    ///
    /// 注意：由 Session.rpc_to_sidecar 在首次调用时触发，不改变装配/启动时序。
    pub fn wait_ready(&self, plugin_id: &str, timeout_ms: u64) -> bool {
        let Some(channel) = self.channels.get(plugin_id) else {
            return false;
        };
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
        loop {
            let line = match channel.receiver.lock() {
                Ok(g) => g.try_recv(),
                Err(_) => return false,
            };
            match line {
                Ok(l) => {
                    let trimmed = l.trim().to_string();
                    if trimmed.is_empty() {
                        continue;
                    }
                    if is_host_command(&trimmed) {
                        if let Ok(mut q) = channel.host_cmds.lock() {
                            q.push_back(trimmed);
                        }
                        continue;
                    }
                    if let Ok(v) = crate::json::parse(&trimmed) {
                        if v.get("method").and_then(|x| x.as_str()) == Some("plugin.ready") {
                            return true;
                        }
                    }
                    // 其它早期非匹配行（如旧协议即时应答）静默丢弃，语义与既有的
                    // rpc_to_sidecar 对非匹配 id 行的处理一致。
                }
                Err(_) => {}
            }
            if std::time::Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }

    /// 向插件 stdin 非阻塞地发一条通知（fire-and-forget，不等响应）。
    /// 用于事件广播：发布方不应因订阅者而阻塞/拖垮。无通道或缺通道则静默忽略。
    pub fn notify(&self, plugin_id: &str, request_json: &str) {
        if let Some(ch) = self.channels.get(plugin_id) {
            if let Some(tx) = &ch.stdin_tx {
                let _ = tx.send(request_json.to_string());
            }
        }
    }

    /// 发送 NDJSON-RPC 请求到插件 stdin，并等待匹配的响应（按 request_id）。
    pub fn send_request(&self, plugin_id: &str, request_json: &str) -> Result<String, String> {
        let channel = self.channels.get(plugin_id)
            .ok_or_else(|| format!("插件 {} 未运行或无通道", plugin_id))?;

        let stdin_tx = channel.stdin_tx.as_ref()
            .ok_or_else(|| format!("插件 {} stdin 通道不可用", plugin_id))?;

        // 记录本次请求 id
        let req_id: Option<u64> = serde_json_from_str(request_json)
            .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
            .and_then(|id| id.as_u64());

        // 冷启动去抖：若尚未就绪，先等 plugin.ready（COLD_START_READY_TIMEOUT_MS 内）。
        // 旧逻辑「不等 ready 直接发」依赖 stdin 内核缓冲把请求排队，但嵌入式 Python import
        // 常超 5s，首个请求会撞上响应超时 → api.config.save/首次对话必失败。
        wait_sidecar_ready(&channel.ready, COLD_START_READY_TIMEOUT_MS);

        {
            let mut pending = match channel.pending_id.lock() {
                Ok(g) => g,
                Err(e) => {
                    eprintln!("[plugin_runtime] pending_id lock poisoned: {}", e);
                    return Err(format!("pending_id 锁被毒化: {}", e));
                }
            };
            *pending = req_id;
        }

        // 写入请求
        stdin_tx.send(request_json.to_string())
            .map_err(|e| format!("发送请求失败: {}", e))?;

        // 等待匹配的响应（最多 RPC_RESPONSE_TIMEOUT_SECS 秒）
        let target_id = req_id;
        let deadline = std::time::Instant::now() + std::time::Duration::from_secs(RPC_RESPONSE_TIMEOUT_SECS);
        loop {
            {
                let guard = match channel.receiver.lock() {
                    Ok(g) => g,
                    Err(e) => {
                        eprintln!("[plugin_runtime] receiver lock poisoned: {}", e);
                        return Err(format!("receiver 锁被毒化: {}", e));
                    }
                };
                // 非阻塞尝试读取
                match guard.try_recv() {
                    Ok(line) => {
                        let trimmed = line.trim().to_string();
                        if trimmed.is_empty() { continue; }
                        // 检查 request_id 是否匹配
                        let line_id: Option<u64> = serde_json_from_str(&trimmed)
                            .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
                            .and_then(|id| id.as_u64());
                        if line_id == target_id {
                            let mut resp = match channel.last_response.lock() {
                                Ok(g) => g,
                                Err(e) => {
                                    eprintln!("[plugin_runtime] last_response lock poisoned: {}", e);
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *resp = Some(trimmed.clone());
                            // 成功收到匹配响应，清零连续超时计数
                            if let Ok(mut cnt) = channel.consecutive_timeouts.lock() {
                                *cnt = 0;
                            }
                            return Ok(trimmed);
                        }
                        // 不匹配的响应也存为 last_response（兜底）
                        if target_id.is_none() {
                            let mut resp = match channel.last_response.lock() {
                                Ok(g) => g,
                                Err(e) => {
                                    eprintln!("[plugin_runtime] last_response lock poisoned: {}", e);
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *resp = Some(trimmed.clone());
                            // 成功收到响应，清零连续超时计数
                            if let Ok(mut cnt) = channel.consecutive_timeouts.lock() {
                                *cnt = 0;
                            }
                            return Ok(trimmed);
                        }
                    }
                    Err(mpsc::TryRecvError::Empty) => {},
                    Err(mpsc::TryRecvError::Disconnected) => break,
                }
            }
            if std::time::Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }

        // 超时：与 session::rpc_to_sidecar 语义保持一致——绝不把「上一次请求的陈旧响应」
        // 或占位字符串当作本次成功返回（否则保存是否成功完全不可信）。如实例带失败。
        // 熔断机制：连续超时超过阈值后 kill 进程，避免后续请求持续阻塞（每个超时最长 RPC_RESPONSE_TIMEOUT_SECS 秒）。
        {
            let mut cnt = match channel.consecutive_timeouts.lock() {
                Ok(g) => g,
                Err(e) => {
                    eprintln!("[plugin_runtime] consecutive_timeouts lock poisoned: {}", e);
                    return Err(format!("consecutive_timeouts 锁被毒化: {}", e));
                }
            };
            *cnt += 1;
            let c = *cnt;
            eprintln!("[plugin_runtime] 插件 {} RPC 超时（连续第 {} 次），{}/{} 次后熔断",
                plugin_id, c, c, CONSECUTIVE_TIMEOUT_THRESHOLD);
            if c >= CONSECUTIVE_TIMEOUT_THRESHOLD {
                // 熔断：连续超时计数已超阈值。send_request 为 &self 不能直接 kill，
                // 交由下次 assemble 扫描通道计数后 terminate（并跳过重启，留给用户手动恢复）。
                eprintln!("[plugin_runtime] 插件 {} 连续超时 {} 次，待熔断（assemble 阶段 kill）", plugin_id, c);
                drop(cnt);
                return Err(format!("插件 {} 已熔断（连续 {} 次超时）", plugin_id, CONSECUTIVE_TIMEOUT_THRESHOLD));
            }
        }
        Err(format!("等待插件响应超时({}s): plugin={} req={:?}", RPC_RESPONSE_TIMEOUT_SECS, plugin_id, target_id))
    }
}

/// 轻量 JSON 解析（仅用于提取 request_id，避免引入 serde_json 依赖）。
fn serde_json_from_str(s: &str) -> Option<HashMap<String, Value>> {
    // 使用已有的 json 模块解析
    use crate::json::{parse, Value};
    parse(s).ok().and_then(|v| {
        if let Value::Obj(fields) = v {
            Some(fields.into_iter().map(|(k, v)| (k, v)).collect())
        } else {
            None
        }
    })
}

// ─── 9. AssemblyEngine（插件装配引擎）───────────────────────────────────────

/// 插件描述符（包含 manifest + 目录路径）。
#[derive(Debug, Clone)]
pub struct PluginDescriptor {
    pub manifest: PluginManifest,
    pub dir: PathBuf,
    /// 是否处于启用状态。停用/卸载的插件不参与主题等装配。
    pub enabled: bool,
}

#[derive(Debug)]
pub struct AssemblyResult {
    pub spawned: Vec<String>,
    pub failed: Vec<(String, String)>,
    pub prompts_count: usize,
    pub parses_count: usize,
    pub services_count: usize,
    pub ui_entries_count: usize,
    pub themes_count: usize,
}

#[derive(Debug, Default)]
pub struct AssemblyEngine {
    pub sidecars: SidecarEngine,
    pub services: ServiceRegistry,
    pub prompts: PromptStore,
    pub parsers: ParserRegistry,
    pub events: EventBus,
    pub ui: UiRegistry,
    /// 内容组件注册表（前端内容扩展 · 锚点管线）。
    pub content: ContentRegistry,
    /// 软暂停集合（M3）：已暂停插件的 plugin_id。贡献对查询端隐藏、事件冻结、直调拒绝；
    /// 进程保留，`resume` 后恢复。装配重建时清空（重启即全部恢复运行）。
    pub paused_plugins: HashSet<String>,
    /// 宿主内置 Lua 引擎（进程内常驻）。零 IPC、零子进程。
    pub lua: LuaEngine,
}

impl AssemblyEngine {
    pub fn new() -> Self { Self::default() }

    /// 软暂停：标记暂停，不杀进程。此后该插件的贡献变成"不可见/不派发/不可直调"。
    pub fn pause_plugin(&mut self, plugin_id: &str) {
        self.paused_plugins.insert(plugin_id.to_string());
    }

    /// 恢复：清除暂停标记。
    pub fn resume_plugin(&mut self, plugin_id: &str) {
        self.paused_plugins.remove(plugin_id);
    }

    pub fn is_paused(&self, plugin_id: &str) -> bool {
        self.paused_plugins.contains(plugin_id)
    }

    /// 完整装配插件集（对齐 Y20 assemble_plugin_set）。
    pub fn assemble(
        &mut self,
        plugins: &[PluginDescriptor],
        data_dir: &Path,
        log: &impl LogStore,
    ) -> AssemblyResult {
        // 步骤-1：加载持久化的用户提示词与回收站（重启可读）。
        self.prompts.load(data_dir);
        // 播种宿主内置提示词（Agent 引导等）。宿主段独立于插件，卸载插件不回收。
        self.prompts.seed_builtin_prompts();

        // 步骤0：manifest 校验（M1）。校验失败的插件不注册、不拉起，如实进入失败清单，
        // 并把其残留 sidecar 一并回收 —— 杜绝"静默回退/静默接受残缺清单"。
        let mut invalid: Vec<(String, String)> = Vec::new();
        for d in plugins.iter().filter(|d| d.enabled) {
            let errs = validate_manifest(&d.manifest);
            if !errs.is_empty() {
                let joined = errs.join("；");
                log.record("host", "ERROR", &format!("插件 {} manifest 校验失败: {}", d.manifest.id, joined));
                invalid.push((d.manifest.id.clone(), joined));
            }
        }
        let invalid_ids: HashSet<String> = invalid.iter().map(|(id, _)| id.clone()).collect();

        // 步骤1：回收（已禁用/卸载/校验失败的插件）
        // 仅在启用且校验通过的插件集合中的插件才有权保留进程；其余会被回收（terminate）。
        let enabled_ids: HashSet<&str> = plugins
            .iter()
            .filter(|d| d.enabled
                && d.manifest.kind != PluginKind::Resource // 停用的不保留；Resource 不 spawn
                && !invalid_ids.contains(&d.manifest.id))
            .map(|d| d.manifest.id.as_str())
            .collect();

        // 回收未启用（或校验失败）的插件
        for id in self.sidecars.sidecars.keys().cloned().collect::<Vec<_>>() {
            if !enabled_ids.contains(id.as_str()) {
                self.sidecars.terminate(&id);
                self.services.unregister_prefix(&id);
                self.parsers.unregister_prefix(&id);
                self.events.unregister_prefix(&id);
                self.ui.unregister_prefix(&id);
                self.prompts.drop_plugin_prompts(&id);
                self.content.unregister_prefix(&id);
                log.record("host", "INFO", &format!("插件 {id} 已回收"));
            }
        }

        // 步骤2：重建占位符上下文
        let mut placeholder = PlaceholderContext::new(data_dir);
        for d in plugins {
            if d.manifest.kind != PluginKind::Resource {
                continue;
            }
            if let Some(rt) = &d.manifest.runtime {
                let command = match &rt.command {
                    Some(cmd) => placeholder.resolve(cmd, Some(&d.dir)),
                    None => String::new(),
                };
                let env: HashMap<String, String> = rt.env.iter()
                    .map(|(k, v)| (k.clone(), placeholder.resolve(v, Some(&d.dir))))
                    .collect();
                placeholder.insert_resource(d.manifest.id.clone(), ResolvedRuntime { command, env });
            }
        }

        // 步骤2.5：依赖健康检查（前置型：依赖的插件缺失/未启用/版本不匹配 → 提示，不阻断装配）
        {
            let enabled_map: HashMap<&str, &str> = plugins
                .iter()
                .filter(|d| d.enabled)
                .map(|d| (d.manifest.id.as_str(), d.manifest.version.as_str()))
                .collect();
            for d in plugins.iter().filter(|d| d.enabled) {
                for dep in &d.manifest.depends {
                    match enabled_map.get(dep.id.as_str()) {
                        None => log.record("host", "WARN", &format!(
                            "插件 {} 依赖的 {} 未启用或未安装，可能出现能力缺失",
                            d.manifest.id, dep.id
                        )),
                        Some(installed) => {
                            if let Some(req) = &dep.version {
                                // 仅对"精确版本号"做比较（含 < > ^ ~ * 范围符则跳过，避免误报）
                                let is_exact = !req.contains(['<', '>', '^', '~', '*']);
                                if is_exact && !req.is_empty() && req != installed {
                                    log.record("host", "WARN", &format!(
                                        "插件 {} 要求 {} 版本 {}，已装 {}",
                                        d.manifest.id, dep.id, req, installed
                                    ));
                                }
                            }
                        }
                    }
                }
            }
        }

        // 步骤3：注册（解析器 / 事件 / UI / 主题 / 提示词）
        self.ui.clear();
        let mut prompts_count = 0;
        let mut parses_count = 0;
        let mut services_count = 0;
        let mut ui_entries_count = 0;
        let mut themes_count = 0;

        for d in plugins {
            let id = &d.manifest.id;

            // 停用或校验失败的插件一律不参与装配（主题/服务/UI/提示词/事件），只保留在目录里。
            if !d.enabled || invalid_ids.contains(id) {
                continue;
            }

            // 主题注册不依赖形态（resource / 其它均可贡献主题）。
            if let Some(theme_decl) = &d.manifest.theme {
                match self.ui.register_theme(id, theme_decl, &placeholder, &d.dir, log) {
                    Ok(()) => themes_count += 1,
                    Err(e) => log.record("host", "WARN", &format!("注册主题失败 {}: {}", id, e)),
                }
            }

            // 内容组件注册也不依赖形态（resource 插件同样可贡献静态内容组件）。
            if !d.manifest.content.is_empty() {
                self.content.register(id, &d.manifest.content);
            }

            // Resource 型插件不产生进程（步骤5 会以 WARN 跳过执行），但
            // UI 条目 / 提示词 / 事件订阅 / 解析规则等纯静态声明与 theme、
            // content 一样必须照常注册 —— 原 continue 导致此类插件 UI 永远缺席。

            // 解析规则
            for rule in &d.manifest.parses {
                self.parsers.register(id, rule);
                parses_count += 1;
            }

            // 事件订阅
            self.events.register(id, &d.manifest.subscribes);

            // UI 条目
            if let Some(ui_decl) = &d.manifest.ui {
                self.ui.register_entries(id, ui_decl, &d.dir);
                ui_entries_count += ui_decl.entries.len();
                self.ui.register_overlays(id, &ui_decl.overlays, &placeholder, &d.dir);
            }

            // 提示词
            if !d.manifest.prompts.is_empty() {
                self.prompts.set_plugin_prompts(id, &d.manifest.prompts, &d.dir, &placeholder);
                prompts_count += d.manifest.prompts.len();
            }

            // 服务注册
            for decl in &d.manifest.provides {
                match self.services.register(id, decl, log) {
                    Ok(()) => services_count += 1,
                    Err(e) => log.record("host", "WARN", &format!("服务注册失败 {}: {}", id, e)),
                }
            }
        }

        // 步骤4：检测崩溃进程并重新拉起
        let needs_restart: Vec<String> = self.sidecars.sidecars.iter_mut()
            .filter(|(_, info)| info.state == SidecarState::Running)
            .filter_map(|(id, _)| {
                if let Some(child) = self.sidecars.children.get_mut(id) {
                    match child.try_wait() {
                        Ok(Some(_)) => {
                            log.record("host", "WARN", &format!("插件 {} 进程已退出，准备重启", id));
                            Some(id.clone())
                        }
                        Ok(None) => None, // 还在运行，跳过
                        Err(_) => None,
                    }
                } else {
                    None
                }
            })
            .collect();
        for pid in &needs_restart {
            // 清理崩溃的进程
            self.sidecars.terminate(pid);
            log.record("host", "INFO", &format!("插件 {} 崩溃进程已清理", pid));
        }

        // 步骤5：拉起 Sidecar（按拓扑顺序，包含崩溃重启）
        let mut spawned = Vec::new();
        let mut failed = Vec::new();
        // 声明 runtime.preload 的插件的 id 集合：装配完成后，宿主为它们各建一个「就绪快照」，
        // 并交给一个后台线程轮询——把「冷启动 import→ready」的时段放在装配之后、不占用前台，
        // 因此不拖慢应用启动。首次 RPC 到达时这些进程通常已就绪，Worker 不必为其干等。
        let mut preload_ids: Vec<String> = Vec::new();

        let sorted_plugins = Self::topological_sort(plugins, log);
        for d in &sorted_plugins {
            // 停用或校验失败的插件不拉起进程（步骤1 会回收其残留 sidecar）。
            if !d.enabled || invalid_ids.contains(&d.manifest.id) {
                continue;
            }
            match d.manifest.kind {
                PluginKind::Python | PluginKind::Wasm | PluginKind::Js => {
                    // 检查是否是崩溃重启
                    let is_restart = needs_restart.contains(&d.manifest.id);
                    // 熔断处理：已存活但连续超时超标的插件，kill 后不重启（留给用户手动恢复）
                    if self.sidecars.channels.contains_key(&d.manifest.id) && !is_restart {
                        // 先取阈值判定结果（复制），再释放 channels 的不可变借用，随后 terminate 需 &mut。
                        let over = self.sidecars.channels
                            .get(&d.manifest.id)
                            .and_then(|ch| ch.consecutive_timeouts.lock().ok())
                            .map(|cnt| *cnt >= CONSECUTIVE_TIMEOUT_THRESHOLD)
                            .unwrap_or(false);
                        if over {
                            log.record("host", "WARN", &format!("插件 {} 连续超时超标，kill 后跳过重启", d.manifest.id));
                            self.sidecars.terminate(&d.manifest.id);
                            continue;
                        }
                        continue;
                    }
                    match self.sidecars.spawn(&d.manifest.id, &d.manifest, &d.dir, &placeholder, log) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            if is_restart {
                                log.record("host", "INFO", &format!("插件 {} 崩溃后已重启", d.manifest.id));
                            }
                        }
                        Err(e) => failed.push((d.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Rust if d.manifest.runtime.is_some() => {
                    let is_restart = needs_restart.contains(&d.manifest.id);
                    // 与 Python/JS/Wasm 一致：已存活则跳过，避免重复 spawn 泄漏进程。
                    if self.sidecars.channels.contains_key(&d.manifest.id) && !is_restart {
                        continue;
                    }
                    match self.sidecars.spawn(&d.manifest.id, &d.manifest, &d.dir, &placeholder, log) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            if is_restart {
                                log.record("host", "INFO", &format!("插件 {} 崩溃后已重启", d.manifest.id));
                            }
                        }
                        Err(e) => failed.push((d.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Lua => {
                    // 宿主内置 Lua 引擎：进程内常驻，零 IPC。加载词典脚本到专属 VM。
                    let script_path = d.dir.join(&d.manifest.script);
                    // Lua 探针落盘到宿主日志目录（lua-probe.ndjson），宿主在此建目录。
                    let probe_dir = data_dir.join("logs");
                    let probe_path = probe_dir.join("lua-probe.ndjson");
                    let _ = std::fs::create_dir_all(&probe_dir);
                    match self.lua.load(&d.manifest.id, &script_path, &probe_path) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            log.record("host", "INFO", &format!("Lua 插件 {} 已装载（{}）", d.manifest.id, script_path.display()));
                        }
                        Err(e) => failed.push((d.manifest.id.clone(), format!("Lua 加载失败: {e}"))),
                    }
                }
                PluginKind::Rust | PluginKind::Resource => {
                    if d.manifest.runtime.is_none() {
                        log.record("host", "WARN", &format!(
                            "插件 {} 形态 {:?} 未声明 runtime.command，跳过执行（Rust 插件需要 runtime.command 指定入口，Resource 插件不提供可执行进程）",
                            d.manifest.id, d.manifest.kind
                        ));
                    } else {
                        log.record("host", "INFO", &format!("插件 {} 形态 {:?} 走宿主内置路径", d.manifest.id, d.manifest.kind));
                    }
                }
            }
        }

        // 校验失败的插件进失败清单（如实上报，前端/用户可见原因）。
        for (pid, reason) in invalid {
            failed.push((pid, format!("manifest 校验失败: {reason}")));
        }

        log.record("host", "INFO", &format!(
            "插件装配完成：启动 {} 个，失败 {} 个，提示词 {} 条，解析规则 {} 条，服务 {} 个，UI 条目 {} 个，主题 {} 个",
            spawned.len(), failed.len(), prompts_count, parses_count, services_count, ui_entries_count, themes_count
        ));
        // 装配失败明细（id + 原因）：否则自检只剩一个计数，用户无法定位是哪个插件、为何失败。
        for (pid, reason) in &failed {
            log.record("host", "WARN", &format!("插件装配失败: {} - {}", pid, reason));
        }

        // ── 后台预热（异步，不拖慢启动） ──────────────────────────────
        // 仅对启用、校验通过、且声明 runtime.preload=true 的 sidecar 插件生效；
        // 只有 Python/JS/Rust 等真正会冷启动的 sidecar 才可能声明，Resource/Lua 无此语义。
        // 装配阶段已把进程 spawn 出来（与本窗口并行冷启动），这里再取 each 的就绪标志
        // 快照，交给独立后台线程轮询，把「import→plugin.ready」的时段在启动窗口内消磨掉，
        // 并记录已就绪，便于诊断。线程在装配完成后才启动，不占用启动前台。
        let warmers: Vec<std::sync::Arc<StdMutex<bool>>> = sorted_plugins
            .iter()
            .filter(|d| d.enabled && !invalid_ids.contains(&d.manifest.id))
            .filter(|d| d.manifest.runtime.as_ref().map_or(false, |rt| rt.preload))
            .filter_map(|d| {
                self.sidecars.channels.get(&d.manifest.id).map(|ch| {
                    preload_ids.push(d.manifest.id.clone());
                    ch.ready.clone()
                })
            })
            .collect();
        if !warmers.is_empty() {
            log.record("host", "INFO", &format!(
                "后台预热 {} 个 sidecar（异步、不拖慢启动）：{}",
                warmers.len(),
                preload_ids.join(", ")
            ));
            use std::thread::Builder;
            let _ = Builder::new()
                .name("y30-preheat".into())
                .spawn(move || {
                    // 最长预热 30 秒；每个插件读到就绪即停。此线程只读共享标志、
                    // 不触碰前台 Worker，任何人不必为其等待这一热身后的结果。
                    let deadline = std::time::Instant::now()
                        + std::time::Duration::from_secs(30);
                    for ready in &warmers {
                        loop {
                            if std::time::Instant::now() >= deadline {
                                break;
                            }
                            if let Ok(g) = ready.lock() {
                                if *g { break; }
                            } else {
                                eprintln!("[plugin_runtime] preheat ready lock poisoned, giving up");
                                break;
                            }
                            std::thread::sleep(std::time::Duration::from_millis(100));
                        }
                    }
                });
        }

        AssemblyResult {
            spawned,
            failed,
            prompts_count,
            parses_count,
            services_count,
            ui_entries_count,
            themes_count,
        }
    }

    /// 按依赖关系对插件进行拓扑排序（Kahn 算法）。
    /// 依赖插件排在前面，未声明的依赖排在末尾。
    fn topological_sort(
        plugins: &[PluginDescriptor],
        log: &impl LogStore,
    ) -> Vec<PluginDescriptor> {
        let id_set: HashSet<&str> = plugins.iter().map(|d| d.manifest.id.as_str()).collect();
        let id_map: HashMap<&str, &PluginDescriptor> =
            plugins.iter().map(|d| (d.manifest.id.as_str(), d)).collect();

        // 构建入度图和邻接表
        let mut in_degree: HashMap<&str, usize> = HashMap::new();
        let mut dependents: HashMap<&str, Vec<&str>> = HashMap::new();
        for id in id_set.iter().copied() {
            in_degree.entry(id).or_insert(0);
        }
        for d in plugins {
            for dep in &d.manifest.depends {
                if id_set.contains(dep.id.as_str()) {
                    // 入度属于当前插件：它必须等所有依赖完成后才能出队。
                    *in_degree.entry(d.manifest.id.as_str()).or_insert(0) += 1;
                    dependents
                        .entry(dep.id.as_str())
                        .or_default()
                        .push(d.manifest.id.as_str());
                }
            }
        }

        // Kahn 算法
        let mut queue = VecDeque::new();
        for (id, &deg) in &in_degree {
            if deg == 0 {
                queue.push_back(*id);
            }
        }

        let mut sorted: Vec<String> = Vec::new();
        while let Some(id) = queue.pop_front() {
            sorted.push(id.to_string());
            if let Some(deps) = dependents.get(id) {
                for dep_id in deps {
                    if let Some(deg) = in_degree.get_mut(dep_id) {
                        *deg -= 1;
                        if *deg == 0 {
                            queue.push_back(*dep_id);
                        }
                    }
                }
            }
        }

        // 处理有环或未声明依赖的插件
        let remaining: Vec<String> = id_set
            .iter()
            .copied()
            .filter(|id| !sorted.contains(&id.to_string()))
            .map(|s| s.to_string())
            .collect();
        if !remaining.is_empty() {
            log.record("host", "WARN", &format!(
                "插件依赖环或未知依赖，追加到末尾: {}",
                remaining.join(", ")
            ));
            sorted.extend(remaining);
        }

        // 按排序结果重新排序插件描述符
        sorted
            .iter()
            .filter_map(|id| id_map.get(id.as_str()).copied())
            .cloned()
            .collect()
    }

}

#[cfg(test)]
mod assembly_tests {
    use super::*;

    fn descriptor(id: &str, depends: &[&str]) -> PluginDescriptor {
        PluginDescriptor {
            manifest: PluginManifest {
                id: id.to_string(), name: id.to_string(), version: "1.0.0".to_string(),
                description: None, author: None, icon: None, kind: PluginKind::Resource,
                entry: None,
                depends: depends.iter().map(|dep| Dependency { id: (*dep).to_string(), version: None }).collect(),
                provides: Vec::new(), permissions: Vec::new(), runtime: None, ui: None,
                theme: None, subscribes: Vec::new(), prompts: Vec::new(), parses: Vec::new(),
                content: Vec::new(), script: "theme.lua".to_string(),
            },
            dir: PathBuf::new(), enabled: true,
        }
    }

    #[test]
    fn topological_sort_places_dependencies_before_dependents() {
        let log = crate::log::LogManager::new("");
        let plugins = vec![descriptor("mouse-fx", &["ba-click-fx"]), descriptor("ba-click-fx", &[])];
        let sorted = AssemblyEngine::topological_sort(&plugins, &log);
        let ids: Vec<&str> = sorted.iter().map(|plugin| plugin.manifest.id.as_str()).collect();
        assert_eq!(ids, vec!["ba-click-fx", "mouse-fx"]);
    }
}

// ─── 9.5 LuaEngine（宿主内置 Lua 引擎）──────────────────────────────────────
// 架构：每个 Lua 插件持有一个独立 mlua 虚拟机（VM 隔离 = 插件互不干扰，卸载即丢）。
// 进程内同步调用，零 IPC、零子进程、零阻塞读——从根上消除 Python 版同步阻塞读 stdin 的并发冲突。
// 契约：脚本定义全局 `y30_dispatch(method, paramsTable, cfgTable) -> { result=..., persist=...|nil }`。
// 宿主负责全部 I/O（持久化经 namespace config），Lua 保持纯计算，杜绝死锁与重入。
pub struct LuaEngine {
    /// plugin_id -> 专属 VM。虚拟机内部用 Mutex（跨线程安全，进程内单 VM 串行执行）。
    vms: HashMap<String, std::sync::Mutex<mlua::Lua>>,
}

impl Default for LuaEngine {
    fn default() -> Self { Self { vms: HashMap::new() } }
}

impl std::fmt::Debug for LuaEngine {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("LuaEngine").field("vms_count", &self.vms.len()).finish()
    }
}

impl LuaEngine {
    pub fn has(&self, plugin_id: &str) -> bool { self.vms.contains_key(plugin_id) }

    pub fn len(&self) -> usize { self.vms.len() }

    /// 卸载插件（揭膜）。宿主退出/插件禁用时调用，丢弃 VM。
    pub fn unload(&mut self, plugin_id: &str) -> bool { self.vms.remove(plugin_id).is_some() }

    /// 装载插件脚本到专属 VM。幂等：已装载则直接返回 Ok。
    /// `probe_path`: Lua 探针（`y30_probe`）落盘的日志文件路径（宿主负责建目录）。
    pub fn load(
        &mut self,
        plugin_id: &str,
        script_path: &std::path::Path,
        probe_path: &std::path::Path,
    ) -> Result<(), String> {
        if self.vms.contains_key(plugin_id) {
            return Ok(());
        }
        let src = std::fs::read_to_string(script_path)
            .map_err(|e| format!("读取 Lua 脚本 {} 失败: {e}", script_path.display()))?;
        let lua = mlua::Lua::new();

        // 注入 `y30_probe(tag, stat, data)`：Lua 侧可选探针，追加写入 probe 日志文件。
        // 闭包仅捕获 owned 的 pid / probe_path，故满足 mlua 要求的 'static，不含对外借用的 log。
        let pid = plugin_id.to_string();
        let probe_file = probe_path.to_path_buf();
        let probe_fn = lua
            .create_function(move |_, args: (String, String, String)| {
                use std::io::Write;
                if let Ok(mut f) = std::fs::OpenOptions::new()
                    .create(true)
                    .append(true)
                    .open(&probe_file)
                {
                    let _ = writeln!(
                        f,
                        "{{\"src\":\"lua-probe\",\"pid\":\"{}\",\"tag\":\"{}\",\"stat\":\"{}\",\"data\":\"{}\"}}",
                        pid, args.0, args.1, args.2
                    );
                }
                Ok(())
            })
            .map_err(|e| format!("Lua 注册 y30_probe 失败: {e}"))?;
        lua.globals().set("y30_probe", probe_fn).map_err(|e| format!("Lua set y30_probe 失败: {e}"))?;

        lua.load(&src)
            .set_name(script_path.to_string_lossy().into_owned())
            .exec()
            .map_err(|e| format!("Lua 脚本执行失败: {e}"))?;

        // 校验契约：必须导出 y30_dispatch。
        lua.globals().get::<mlua::Function>("y30_dispatch")
            .map_err(|e| format!("Lua 插件 {} 缺少 y30_dispatch 导出: {e}", script_path.display()))?;

        self.vms.insert(plugin_id.to_string(), std::sync::Mutex::new(lua));
        Ok(())
    }

    /// 派发 RPC 调用到 Lua 插件。
    /// `cfg`: 宿主注入的持久化上下文；返回 Lua 的 { result, persist }。
    pub fn dispatch(
        &self,
        plugin_id: &str,
        method: &str,
        params: &crate::json::Value,
        cfg: &crate::json::Value,
    ) -> Result<crate::json::Value, String> {
        let guard = self
            .vms
            .get(plugin_id)
            .ok_or_else(|| format!("Lua 插件 {plugin_id} 未装载"))?;
        let lua = guard
            .lock()
            .map_err(|_| format!("Lua 插件 {plugin_id} VM 锁获取失败"))?;
        let dispatch_fn: mlua::Function = lua
            .globals()
            .get("y30_dispatch")
            .map_err(|e| format!("Lua 插件 {plugin_id} 缺少 y30_dispatch: {e}"))?;
        let params_l = value_to_lua(&lua, params)
            .map_err(|e| format!("Lua 转换 params 失败: {e}"))?;
        let cfg_l = value_to_lua(&lua, cfg)
            .map_err(|e| format!("Lua 转换 cfg 失败: {e}"))?;
        let t0 = std::time::Instant::now();
        let result_l: mlua::Value = dispatch_fn
            .call((method.to_string(), params_l, cfg_l))
            .map_err(|e| format!("Lua 派发 {plugin_id}.{method} 失败: {e}"))?;
        let out = lua_to_value(&lua, result_l)
            .map_err(|e| format!("Lua 返回转换失败 {plugin_id}.{method}: {e}"))?;
        if matches!(out, crate::json::Value::Null) {
            // 契约为空 → 按空结果返回，宿主按 null 处理。
            return Ok(crate::json::Value::Null);
        }
        let _ = t0;
        Ok(out)
    }
}

/// crate::json::Value → mlua::Value。
fn value_to_lua(lua: &mlua::Lua, v: &crate::json::Value) -> mlua::Result<mlua::Value> {
    Ok(match v {
        crate::json::Value::Null => mlua::Value::Nil,
        crate::json::Value::Bool(b) => mlua::Value::Boolean(*b),
        crate::json::Value::Num(n) => mlua::Value::Number(*n),
        crate::json::Value::Str(s) => mlua::Value::String(lua.create_string(s.as_bytes())?),
        crate::json::Value::Arr(a) => {
            let t = lua.create_table()?;
            for (i, item) in a.iter().enumerate() {
                t.raw_set(i + 1, value_to_lua(lua, item)?)?;
            }
            mlua::Value::Table(t)
        }
        crate::json::Value::Obj(fields) => {
            let t = lua.create_table()?;
            for (k, v) in fields {
                t.raw_set(k.as_str(), value_to_lua(lua, v)?)?;
            }
            mlua::Value::Table(t)
        }
    })
}

/// mlua::Value → crate::json::Value。整数键连续视为数组，含字符串键视为对象。
fn lua_to_value(lua: &mlua::Lua, v: mlua::Value) -> mlua::Result<crate::json::Value> {
    Ok(match v {
        mlua::Value::Nil => crate::json::Value::Null,
        mlua::Value::Boolean(b) => crate::json::Value::Bool(b),
        mlua::Value::Integer(i) => crate::json::Value::Num(i as f64),
        mlua::Value::Number(n) => crate::json::Value::Num(n),
        mlua::Value::String(s) => crate::json::Value::Str(s.to_str()?.to_string()),
        mlua::Value::Table(t) => {
            let mut arr: Vec<crate::json::Value> = Vec::new();
            let mut fields: Vec<(String, crate::json::Value)> = Vec::new();
            for pair in t.pairs::<mlua::Value, mlua::Value>() {
                let (k, item) = pair?;
                let item_v = lua_to_value(lua, item)?;
                match k {
                    mlua::Value::Integer(i) if i >= 1 => {
                        let idx = i as usize;
                        if idx > arr.len() {
                            arr.resize(idx - 1, crate::json::Value::Null);
                        }
                        if idx == arr.len() + 1 {
                            arr.push(item_v);
                        } else if idx <= arr.len() {
                            arr[idx - 1] = item_v;
                        }
                    }
                    mlua::Value::String(s) => {
                        fields.push((s.to_str()?.to_string(), item_v));
                    }
                    other => {
                        fields.push((format!("{other:?}"), item_v));
                    }
                }
            }
            if fields.is_empty() && !arr.is_empty() {
                crate::json::Value::Arr(arr)
            } else {
                // 空表/含字符串键 → 对象（空 override 等需保底为 {}，不可误判为 []）
                crate::json::Value::Obj(fields)
            }
        }
        mlua::Value::Error(e) => return Err(*e),
        _ => crate::json::Value::Null,
    })
}

// ─── 10. 辅助函数 ────────────────────────────────────────────────────────────

/// 在 PATH 中查找可执行文件，找到返回绝对路径，否则返回 None。
fn which_exec(name: &str) -> Option<String> {
    // 优先用 which/where。但不要强依赖：在 Windows 上 `where` 对
    // App Execution Alias（如 Store 版 python）常找不到，需回退手动遍历 PATH。
    let probe = Command::new(if cfg!(target_os = "windows") { "where" } else { "which" })
        .arg(name)
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .output()
        .ok();
    if let Some(out) = probe {
        if out.status.success() {
            let path = String::from_utf8_lossy(&out.stdout)
                .lines()
                .next()
                .unwrap_or("")
                .trim()
                .to_string();
            if !path.is_empty() {
                return Some(path);
            }
        }
    }
    manual_which(name)
}

/// 手动遍历 PATH（+ PATHEXT）查找可执行文件，避免依赖 `which`/`where` 命令。
fn manual_which(name: &str) -> Option<String> {
    let exts: Vec<String> = if cfg!(target_os = "windows") {
        let mut list: Vec<String> = std::env::var("PATHEXT")
            .unwrap_or_else(|_| ".COM;.EXE;.BAT;.CMD".into())
            .split(';')
            .filter(|s| !s.is_empty())
            .map(|s| s.to_string())
            .collect();
        list.push(String::new());
        list
    } else {
        vec![String::new()]
    };
    let paths = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&paths) {
        for ext in &exts {
            let candidate = dir.join(format!("{name}{ext}"));
            if candidate.is_file() {
                return Some(candidate.to_string_lossy().into_owned());
            }
        }
    }
    None
}

// ─── 11. LogStore trait（日志接口）───────────────────────────────────────────

pub trait LogStore {
    fn record(&self, source: &str, level: &str, message: &str);
}


#[cfg(test)]
mod parser_registry_tests {
    use super::*;

    fn rule(id: &str) -> ParseRule {
        ParseRule {
            id: id.to_string(),
            name: "测试规则".into(),
            pattern: String::new(),
            description: String::new(),
            kind: "wrapped".into(),
            open: "（".into(),
            close: "）".into(),
            field: "action".into(),
            strip_prefixes: Vec::new(),
            replacement: String::new(),
        }
    }

    #[test]
    fn register_is_idempotent_no_duplicate_rules() {
        let mut reg = ParserRegistry::new();
        reg.register("ai-diary", &rule("diary_block"));
        reg.register("ai-diary", &rule("diary_block"));
        reg.register("ai-diary", &rule("diary_block"));
        assert_eq!(reg.list().len(), 1, "同 id 规则重复注册必须覆盖而非追加");
        // 不同 id / 不同插件互不影响
        reg.register("ai-diary", &rule("other"));
        reg.register("persona-state", &rule("diary_block"));
        assert_eq!(reg.list().len(), 3);
        // 停用后前缀回收干净
        reg.unregister_prefix("ai-diary");
        assert_eq!(reg.list().len(), 1);
        assert_eq!(reg.list()[0].plugin_id, "persona-state");
    }
}
