use crate::json::Value;
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{BufRead as IoRead, Write as IoWrite};
use std::path::{Path, PathBuf};
use std::process::Child;
use std::process::{Command, Stdio};
use std::sync::{mpsc, Arc, Mutex as StdMutex};
use std::thread;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
#[derive(Default)]
pub enum PluginKind {
    Rust,
    #[default]
    Python,
    Js,
    Wasm,
    Resource,
    Lua,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct Dependency {
    pub id: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub version: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ServiceDecl {
    pub name: String,
    pub version: String,
}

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

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct RuntimeDecl {
    pub command: Option<String>,
    #[serde(default)]
    pub args: Vec<String>,
    #[serde(default)]
    pub env: HashMap<String, String>,
    #[serde(default = "default_rpc_version")]
    pub protocol: String,
    #[serde(default)]
    pub preload: bool,
}

fn default_rpc_version() -> String {
    "1.0.0".to_string()
}
fn default_order() -> i32 {
    0
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SubscribeDecl {
    pub topic: String,
    pub method: String,
}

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
    #[serde(default)]
    pub source: Option<String>,
    #[serde(default)]
    pub icon: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct OverlayDecl {
    pub id: String,
    pub slot: String,
    pub title: String,
    #[serde(default)]
    pub content: String,
    #[serde(default)]
    pub renderer: String,
    #[serde(default)]
    pub source: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct UiDecl {
    #[serde(default)]
    pub slots: Vec<String>,
    #[serde(default)]
    pub entries: Vec<UiEntryDecl>,
    #[serde(default)]
    pub overlays: Vec<OverlayDecl>,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct UiThemeTokens {
    #[serde(default)]
    pub light: HashMap<String, String>,
    #[serde(default)]
    pub dark: HashMap<String, String>,
}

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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum PromptKind {
    System,
    Role,
    UserTemplate,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ManifestPrompt {
    pub id: String,
    pub name: String,
    pub kind: PromptKind,
    pub content: String,
    #[serde(default)]
    pub tags: Vec<String>,
}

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
    #[serde(default)]
    pub field: String,
    #[serde(default)]
    pub strip_prefixes: Vec<String>,
    #[serde(default)]
    pub replacement: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ContentDecl {
    pub id: String,
    pub anchor: String,
    #[serde(default = "default_order")]
    pub order: i32,
    #[serde(default)]
    pub title: String,
    pub html: String,
}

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
    #[serde(default = "default_lua_script")]
    pub script: String,
}

fn default_lua_script() -> String {
    "theme.lua".to_string()
}

impl PluginManifest {
    pub fn from_value(value: &crate::json::Value) -> Result<Self, String> {
        let get_str = |key: &str| -> String {
            value
                .get(key)
                .and_then(|field| field.as_str())
                .unwrap_or_default()
                .to_string()
        };

        let kind_name = value
            .get("kind")
            .and_then(|field| field.as_str())
            .unwrap_or("");
        let kind = match kind_name {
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

        let depends = match value.get("depends") {
            Some(Value::Arr(items)) => items
                .iter()
                .map(|item| match item {
                    Value::Str(text) => Dependency {
                        id: text.clone(),
                        version: None,
                    },
                    Value::Obj(fields) => {
                        let dependency_id = fields
                            .iter()
                            .find(|(key, _)| key == "id")
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let version = fields
                            .iter()
                            .find(|(key, _)| key == "version")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string());
                        Dependency {
                            id: dependency_id,
                            version,
                        }
                    }
                    _ => Dependency {
                        id: "".to_string(),
                        version: None,
                    },
                })
                .filter(|dependency| !dependency.id.is_empty())
                .collect(),
            Some(Value::Str(text)) => vec![Dependency {
                id: text.clone(),
                version: None,
            }],
            _ => vec![],
        };

        let runtime = value.get("runtime").and_then(|field| {
            if let Value::Obj(fields) = field {
                let command = fields
                    .iter()
                    .find(|(key, _)| key == "command")
                    .map(|(_, value)| value.as_str().unwrap_or("").to_string())?;
                let args = fields
                    .iter()
                    .find(|(key, _)| key == "args")
                    .and_then(|(_, array)| match array {
                        Value::Arr(items) => Some(
                            items
                                .iter()
                                .filter_map(|item| item.as_str().map(|text| text.to_string()))
                                .collect(),
                        ),
                        _ => None,
                    })
                    .unwrap_or_default();
                let env = match fields
                    .iter()
                    .find(|(key, _)| key == "env")
                    .map(|(_, value)| value)
                {
                    Some(Value::Obj(env_fields)) => env_fields
                        .iter()
                        .filter_map(|(key, value)| {
                            value.as_str().map(|text| (key.clone(), text.to_string()))
                        })
                        .collect(),
                    _ => HashMap::new(),
                };
                let protocol = fields
                    .iter()
                    .find(|(key, _)| key == "protocol")
                    .and_then(|(_, field)| field.as_str())
                    .unwrap_or("1.0.0")
                    .to_string();
                let preload = fields
                    .iter()
                    .find(|(key, _)| key == "preload")
                    .and_then(|(_, value)| value.as_bool())
                    .unwrap_or(false);
                Some(RuntimeDecl {
                    command: Some(command),
                    args,
                    env,
                    protocol,
                    preload,
                })
            } else {
                None
            }
        });

        let provides = match value.get("provides") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Obj(fields) = item {
                        let name = fields
                            .iter()
                            .find(|(key, _)| key == "name")
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())?;
                        let version = fields
                            .iter()
                            .find(|(key, _)| key == "version")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        Some(ServiceDecl { name, version })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let subscribes = match value.get("subscribes") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Obj(fields) = item {
                        let topic = fields
                            .iter()
                            .find(|(key, _)| key == "topic")
                            .or_else(|| fields.iter().find(|(key, _)| key == "event"))
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let method = fields
                            .iter()
                            .find(|(key, _)| key == "method")
                            .or_else(|| fields.iter().find(|(key, _)| key == "handler"))
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        Some(SubscribeDecl { topic, method })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let prompts = match value.get("prompts") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Obj(fields) = item {
                        let prompt_id = fields
                            .iter()
                            .find(|(key, _)| key == "id")
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let prompt_name = fields
                            .iter()
                            .find(|(key, _)| key == "name")
                            .or_else(|| fields.iter().find(|(key, _)| key == "role"))
                            .and_then(|(_, name_value)| name_value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let kind_raw = fields
                            .iter()
                            .find(|(key, _)| key == "kind")
                            .or_else(|| fields.iter().find(|(key, _)| key == "role"))
                            .and_then(|(_, value)| value.as_str())
                            .unwrap_or("system");
                        let kind = match kind_raw {
                            "role" => PromptKind::Role,
                            "user_template" => PromptKind::UserTemplate,
                            _ => PromptKind::System,
                        };
                        let content = fields
                            .iter()
                            .find(|(key, _)| key == "content")
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let tags = fields
                            .iter()
                            .find(|(key, _)| key == "tags")
                            .and_then(|(_, tag_values)| match tag_values {
                                Value::Arr(items) => Some(
                                    items
                                        .iter()
                                        .filter_map(|item| {
                                            item.as_str().map(|text| text.to_string())
                                        })
                                        .collect(),
                                ),
                                _ => None,
                            })
                            .unwrap_or_default();
                        Some(ManifestPrompt {
                            id: prompt_id,
                            name: prompt_name,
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

        let parses = match value.get("parses") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Obj(fields) = item {
                        let parse_id = fields
                            .iter()
                            .find(|(key, _)| key == "id")
                            .map(|(_, value)| value.as_str().unwrap_or("").to_string())
                            .unwrap_or_default();
                        let parse_name = fields
                            .iter()
                            .find(|(key, _)| key == "name")
                            .and_then(|(_, name_value)| name_value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let pattern = fields
                            .iter()
                            .find(|(key, _)| key == "pattern")
                            .and_then(|(_, field)| field.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let description = fields
                            .iter()
                            .find(|(key, _)| key == "description")
                            .and_then(|(_, description_value)| description_value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let get_field = |field_name: &str| -> String {
                            fields
                                .iter()
                                .find(|(key, _)| key == field_name)
                                .and_then(|(_, value)| value.as_str())
                                .map(|text| text.to_string())
                                .unwrap_or_default()
                        };
                        let strip_prefixes = fields
                            .iter()
                            .find(|(key, _)| key == "strip_prefixes")
                            .and_then(|(_, value)| value.as_arr_ref())
                            .map(|array| {
                                array
                                    .iter()
                                    .filter_map(|prefix_value| {
                                        prefix_value
                                            .as_str()
                                            .map(|prefix_text| prefix_text.to_string())
                                    })
                                    .collect()
                            })
                            .unwrap_or_default();
                        Some(ParseRule {
                            id: parse_id,
                            name: parse_name,
                            pattern,
                            description,
                            kind: get_field("kind"),
                            open: get_field("open"),
                            close: get_field("close"),
                            field: get_field("field"),
                            strip_prefixes,
                            replacement: get_field("replacement"),
                        })
                    } else {
                        None
                    }
                })
                .collect(),
            _ => vec![],
        };

        let content = match value.get("content") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Obj(fields) = item {
                        let content_id = fields
                            .iter()
                            .find(|(key, _)| key == "id")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let anchor = fields
                            .iter()
                            .find(|(key, _)| key == "anchor")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let order = fields
                            .iter()
                            .find(|(key, _)| key == "order")
                            .and_then(|(_, value)| value.as_u64())
                            .map(|order_value| order_value as i32)
                            .unwrap_or(0);
                        let title = fields
                            .iter()
                            .find(|(key, _)| key == "title")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        let html = fields
                            .iter()
                            .find(|(key, _)| key == "html")
                            .and_then(|(_, value)| value.as_str())
                            .map(|text| text.to_string())
                            .unwrap_or_default();
                        Some(ContentDecl {
                            id: content_id,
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

        let ui = value.get("ui").and_then(|field| {
            if let Value::Obj(fields) = field {
                let slots = fields
                    .iter()
                    .find(|(key, _)| key == "slots")
                    .and_then(|(_, text)| match text {
                        Value::Arr(items) => Some(
                            items
                                .iter()
                                .filter_map(|item| item.as_str().map(|text| text.to_string()))
                                .collect(),
                        ),
                        _ => None,
                    })
                    .unwrap_or_default();
                let entries = match fields
                    .iter()
                    .find(|(key, _)| key == "entries")
                    .map(|(_, value)| value)
                {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|item| {
                            if let Value::Obj(entry_fields) = item {
                                let entry_id = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "id")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_slot = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "slot")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_order = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "order")
                                    .and_then(|(_, value)| value.as_u64())
                                    .unwrap_or(0)
                                    as i32;
                                let entry_kind = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "kind")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_title = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "title")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_service = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "service")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_method = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "method")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_renderer = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "renderer")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let entry_source = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "source")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string());
                                let entry_icon = entry_fields
                                    .iter()
                                    .find(|(key, _)| key == "icon")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string());
                                Some(UiEntryDecl {
                                    id: entry_id,
                                    slot: entry_slot,
                                    order: entry_order,
                                    kind: entry_kind,
                                    title: entry_title,
                                    service: entry_service,
                                    method: entry_method,
                                    renderer: entry_renderer,
                                    source: entry_source,
                                    icon: entry_icon,
                                })
                            } else {
                                None
                            }
                        })
                        .collect(),
                    _ => vec![],
                };
                let overlays = match fields
                    .iter()
                    .find(|(key, _)| key == "overlays")
                    .map(|(_, value)| value)
                {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|item| {
                            if let Value::Obj(overlay_fields) = item {
                                let overlay_id = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "id")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let overlay_slot = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "slot")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let overlay_title = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "title")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let overlay_content = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "content")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let overlay_renderer = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "renderer")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                let overlay_source = overlay_fields
                                    .iter()
                                    .find(|(key, _)| key == "source")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string());
                                Some(OverlayDecl {
                                    id: overlay_id,
                                    slot: overlay_slot,
                                    title: overlay_title,
                                    content: overlay_content,
                                    renderer: overlay_renderer,
                                    source: overlay_source,
                                })
                            } else {
                                None
                            }
                        })
                        .collect(),
                    _ => vec![],
                };
                Some(UiDecl {
                    slots,
                    entries,
                    overlays,
                })
            } else {
                None
            }
        });

        let theme = value.get("theme").and_then(|field| {
            if let Value::Obj(fields) = field {
                let name = fields
                    .iter()
                    .find(|(key, _)| key == "name")
                    .and_then(|(_, value)| value.as_str())
                    .unwrap_or("")
                    .to_string();
                let description = fields
                    .iter()
                    .find(|(key, _)| key == "description")
                    .and_then(|(_, value)| value.as_str())
                    .map(|text| text.to_string());
                let layer = fields
                    .iter()
                    .find(|(key, _)| key == "layer")
                    .and_then(|(_, value)| value.as_str())
                    .map(|text| text.to_string());
                let order = fields
                    .iter()
                    .find(|(key, _)| key == "order")
                    .and_then(|(_, value)| value.as_u64())
                    .map(|order_value| order_value as i32)
                    .unwrap_or(0);
                let css = fields
                    .iter()
                    .find(|(key, _)| key == "css")
                    .and_then(|(_, value)| value.as_str())
                    .map(|text| text.to_string());
                // tokens: { light: { "--x": "v" }, dark: { ... } }
                let mut light = HashMap::new();
                let mut dark = HashMap::new();
                if let Some(Value::Obj(mode_fields)) = fields
                    .iter()
                    .find(|(key, _)| key == "tokens")
                    .map(|(_, value)| value)
                {
                    for (mode, mode_fields) in mode_fields {
                        if let Value::Obj(variables) = mode_fields {
                            let token_map: HashMap<String, String> = variables
                                .iter()
                                .filter_map(|(key, value)| {
                                    value.as_str().map(|text| (key.clone(), text.to_string()))
                                })
                                .collect();
                            match mode.as_str() {
                                "dark" => dark = token_map,
                                _ => light = token_map,
                            }
                        }
                    }
                }
                Some(UiThemeDecl {
                    name,
                    description,
                    layer,
                    order,
                    tokens: UiThemeTokens { light, dark },
                    css,
                })
            } else {
                None
            }
        });

        let permissions = match value.get("permissions") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|item| {
                    if let Value::Str(text) = item {
                        Some(Permission::UiSlot { slot: text.clone() })
                    } else if let Value::Obj(fields) = item {
                        let permission_type = fields
                            .iter()
                            .find(|(key, _)| key == "type")
                            .and_then(|(_, value)| value.as_str())
                            .unwrap_or("");
                        match permission_type {
                            "read_path" => {
                                let path = fields
                                    .iter()
                                    .find(|(key, _)| key == "path")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                Some(Permission::ReadPath { path })
                            }
                            "write_path" => {
                                let path = fields
                                    .iter()
                                    .find(|(key, _)| key == "path")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                Some(Permission::WritePath { path })
                            }
                            "network" => Some(Permission::Network),
                            "secret" => {
                                let name = fields
                                    .iter()
                                    .find(|(key, _)| key == "name")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                Some(Permission::Secret { name })
                            }
                            "service" => {
                                let name = fields
                                    .iter()
                                    .find(|(key, _)| key == "name")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                Some(Permission::Service { name })
                            }
                            "ui_slot" => {
                                let slot = fields
                                    .iter()
                                    .find(|(key, _)| key == "slot")
                                    .and_then(|(_, value)| value.as_str())
                                    .map(|text| text.to_string())
                                    .unwrap_or_default();
                                Some(Permission::UiSlot { slot })
                            }
                            "filesystem" => {
                                let scope = fields
                                    .iter()
                                    .find(|(key, _)| key == "scope")
                                    .and_then(|(_, value)| value.as_str())
                                    .unwrap_or("");
                                match scope {
                                    "plugin" => Some(Permission::ReadPath {
                                        path: format!("[{}/**]", id),
                                    }),
                                    "data" => Some(Permission::ReadPath {
                                        path: format!(
                                            "[{}/**]",
                                            value
                                                .get("data_dir")
                                                .and_then(|field| field.as_str())
                                                .unwrap_or("data")
                                        ),
                                    }),
                                    _ => Some(Permission::Network),
                                }
                            }
                            "process" => {
                                let scope = fields
                                    .iter()
                                    .find(|(key, _)| key == "scope")
                                    .and_then(|(_, value)| value.as_str())
                                    .unwrap_or("");
                                match scope {
                                    "command" | "env" => Some(Permission::Service {
                                        name: scope.to_string(),
                                    }),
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
            description: value
                .get("description")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
            author: value
                .get("author")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
            icon: value
                .get("icon")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
            kind,
            entry: value
                .get("entry")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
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
            script: value
                .get("script")
                .and_then(|field| field.as_str())
                .unwrap_or("theme.lua")
                .to_string(),
        })
    }

    pub fn from_file(path: &Path) -> Result<Self, String> {
        let content = std::fs::read_to_string(path)
            .map_err(|e| format!("读取 manifest 失败 {}: {e}", path.display()))?;
        let value = crate::json::parse(&content)
            .map_err(|e| format!("manifest JSON 解析失败 {}: {e}", path.display()))?;
        Self::from_value(&value)
    }
}

pub const KNOWN_UI_SLOTS: &[&str] = &["background", "float", "effects"];

pub fn allowed_slots(manifest: &PluginManifest) -> Vec<String> {
    let mut slots: Vec<String> = KNOWN_UI_SLOTS
        .iter()
        .map(|slot_name| slot_name.to_string())
        .collect();
    if let Some(ui) = &manifest.ui {
        for slot in &ui.slots {
            if !slots.contains(slot) {
                slots.push(slot.clone());
            }
        }
    }
    slots
}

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
    if manifest.kind != PluginKind::Resource && manifest.kind != PluginKind::Lua {
        let has_cmd = manifest
            .runtime
            .as_ref()
            .and_then(|runtime| runtime.command.as_deref())
            .is_some_and(|command| !command.trim().is_empty());
        if !has_cmd {
            errors.push(format!(
                "形态 {:?} 必须声明 runtime.command（可用 {{runtime:python}} 等占位符），否则无法拉起",
                manifest.kind
            ));
        }
    }
    let allowed = allowed_slots(manifest);
    if let Some(ui) = &manifest.ui {
        let mut seen = std::collections::HashSet::new();
        for entry in &ui.entries {
            if entry.id.trim().is_empty() {
                errors.push("ui.entries: 存在 id 为空的条目".to_string());
            }
            if !seen.insert(entry.id.as_str()) {
                errors.push(format!("ui.entries: id '{}' 重复", entry.id));
            }
            let slot = entry.slot.trim().to_string();
            if slot.is_empty() {
                errors.push(format!("ui.entries[{}]: slot 不能为空", entry.id));
            } else if !allowed.contains(&slot) {
                errors.push(format!(
                    "ui.entries[{}]: 槽位 '{}' 未声明 —— 请在 ui.slots 数组里声明你的自定义槽位（已知：{}）",
                    entry.id,
                    slot,
                    KNOWN_UI_SLOTS.join(", ")
                ));
            }
        }
        let mut seen_overlays = std::collections::HashSet::new();
        for (index, overlay) in ui.overlays.iter().enumerate() {
            if overlay.id.trim().is_empty() {
                errors.push(format!("ui.overlays[{}]: id 不能为空", index));
            }
            if !seen_overlays.insert(overlay.id.as_str()) {
                errors.push(format!("ui.overlays: id '{}' 重复", overlay.id));
            }
            let slot = overlay.slot.trim().to_string();
            if slot.is_empty() {
                errors.push(format!("ui.overlays[{}]: slot 不能为空", index));
            } else if !allowed.contains(&slot) {
                errors.push(format!(
                    "ui.overlays[{}]: 槽位 '{}' 未声明 —— 请在 ui.slots 数组里声明",
                    index, slot
                ));
            }
        }
    }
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
    if let Some(theme) = &manifest.theme {
        if theme.name.trim().is_empty() {
            errors.push("theme.name 不能为空".to_string());
        }
    }
    for prompt in &manifest.prompts {
        if prompt.id.trim().is_empty() {
            errors.push("prompts: 存在 id 为空的提示词".to_string());
        }
        if prompt.content.trim().is_empty() {
            errors.push(format!("prompts[{}]: content 不能为空", prompt.id));
        }
    }
    for rule in &manifest.parses {
        if rule.id.trim().is_empty() {
            errors.push("parses: 存在 id 为空的解析规则".to_string());
        }
    }
    for content in &manifest.content {
        if content.id.trim().is_empty() {
            errors.push("content: 存在 id 为空的内容组件".to_string());
        }
        if content.anchor.trim().is_empty() {
            errors.push(format!("content[{}]: anchor 不能为空", content.id));
        }
        if content.html.trim().is_empty() {
            errors.push(format!("content[{}]: html 不能为空", content.id));
        }
    }
    for subscription in &manifest.subscribes {
        if subscription.topic.trim().is_empty() || subscription.method.trim().is_empty() {
            errors.push(format!(
                "subscribes: topic 与 method 不能为空（当前 {} / {}）",
                subscription.topic, subscription.method
            ));
        }
    }
    errors
}

#[derive(Debug, Clone, Default)]
pub struct ResolvedRuntime {
    pub command: String,
    pub env: HashMap<String, String>,
}

#[derive(Debug, Clone, Default)]
pub struct PlaceholderContext {
    pub data_dir: PathBuf,
    pub resources: HashMap<String, ResolvedRuntime>,
}

impl PlaceholderContext {
    pub fn new(data_dir: impl Into<PathBuf>) -> Self {
        let mut context = Self {
            data_dir: data_dir.into(),
            resources: HashMap::new(),
        };
        context.auto_discover_runtimes();
        context
    }

    fn auto_discover_runtimes(&mut self) {
        let python_path = ["python", "python3"]
            .iter()
            .find_map(|&name| which_exec(name));
        if let Some(path) = python_path {
            self.insert_resource(
                "python".to_string(),
                ResolvedRuntime {
                    command: path,
                    env: HashMap::new(),
                },
            );
        }
        // node / nodejs
        for name in &["node", "nodejs"] {
            if let Some(path) = which_exec(name) {
                self.insert_resource(
                    name.to_string(),
                    ResolvedRuntime {
                        command: path,
                        env: HashMap::new(),
                    },
                );
                break;
            }
        }
        if let Some(path) = which_exec("rustc") {
            self.insert_resource(
                "rustc".to_string(),
                ResolvedRuntime {
                    command: path,
                    env: HashMap::new(),
                },
            );
        }
    }

    pub fn insert_resource(&mut self, id: impl Into<String>, runtime: ResolvedRuntime) {
        self.resources.insert(id.into(), runtime);
    }

    pub fn resolve(&self, text: &str, plugin_dir: Option<&PathBuf>) -> String {
        let mut resolved = text.to_string();
        let sentinels = self.raw_tokens(&mut resolved, plugin_dir);
        for (token, value) in sentinels {
            resolved = resolved.replace(&token, &value);
        }
        resolved
    }

    fn raw_tokens(&self, text: &mut String, plugin_dir: Option<&PathBuf>) -> Vec<(String, String)> {
        let mut sentinels = Vec::new();
        let token_index = 0usize;
        let mut output = String::new();
        let chars: Vec<char> = text.chars().collect();
        let mut index = 0;
        while index < chars.len() {
            if chars[index] == '{' {
                if let Some(close_offset) = chars[index..].iter().position(|&ch| ch == '}') {
                    let close_index = index + close_offset + 1;
                    let inner: String = chars[index + 1..close_index - 1].iter().collect();
                    let value = self.resolve_one(&inner, plugin_dir);
                    let token = format!("\u{0}PH{token_index}\u{0}");
                    sentinels.push((token.clone(), value));
                    output.push_str(&token);
                    index = close_index;
                } else {
                    output.push(chars[index]);
                    index += 1;
                }
            } else {
                output.push(chars[index]);
                index += 1;
            }
        }
        *text = output;
        sentinels
    }

    fn resolve_one(&self, inner: &str, plugin_dir: Option<&PathBuf>) -> String {
        match inner {
            "PLUGIN_DIR" => plugin_dir
                .map(|path| path.to_string_lossy().into_owned())
                .unwrap_or_else(|| format!("{{{inner}}}")),
            "DATA_DIR" => self.data_dir.to_string_lossy().into_owned(),
            _ => {
                if let Some(rest) = inner.strip_prefix("runtime:") {
                    let resolved = if let Some((runtime_id, env_key)) = rest.split_once(":env:") {
                        // {runtime:id:env:key}
                        self.resources
                            .get(runtime_id)
                            .and_then(|runtime| runtime.env.get(env_key))
                            .cloned()
                            .unwrap_or_else(|| format!("{{{inner}}}"))
                    } else {
                        let runtime_id = rest.strip_suffix(":exec").unwrap_or(rest).to_string();
                        self.resources
                            .get(&runtime_id)
                            .map(|runtime| runtime.command.clone())
                            .unwrap_or_else(|| format!("{{{inner}}}"))
                    };
                    resolved
                } else {
                    format!("{{{inner}}}")
                }
            }
        }
    }
}

#[derive(Debug, Clone)]
pub struct ServiceEntry {
    pub plugin_id: String,
    pub name: String,
    pub version: String,
    pub enabled: bool,
}

#[derive(Debug, Default)]
pub struct ServiceRegistry {
    services: Vec<ServiceEntry>,
}

impl ServiceRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(
        &mut self,
        plugin_id: &str,
        declaration: &ServiceDecl,
        log: &impl LogStore,
    ) -> Result<(), String> {
        if self
            .services
            .iter()
            .any(|service| service.name == declaration.name)
        {
            let message = format!(
                "service '{}' 已由插件 '{}' 注册，插件 '{}' 的重名注册被拒绝",
                declaration.name,
                self.services
                    .iter()
                    .find(|service| service.name == declaration.name)
                    .map(|service| &service.plugin_id)
                    .unwrap_or(&String::new()),
                plugin_id
            );
            log.record("host", "WARN", &message);
            return Err(message);
        }
        self.services.push(ServiceEntry {
            plugin_id: plugin_id.to_string(),
            name: declaration.name.clone(),
            version: declaration.version.clone(),
            enabled: true,
        });
        Ok(())
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.services
            .retain(|service| !service.plugin_id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ServiceEntry> {
        self.services.iter().collect()
    }

    pub fn contains(&self, name: &str) -> bool {
        self.services.iter().any(|service| service.name == name)
    }

    pub fn for_plugin(&self, plugin_id: &str) -> Vec<&ServiceEntry> {
        self.services
            .iter()
            .filter(|service| service.plugin_id == plugin_id)
            .collect()
    }

    pub fn list_all(&self) -> Vec<&ServiceEntry> {
        self.services.iter().collect()
    }

    pub fn resolve(&self, name: &str) -> Option<&ServiceEntry> {
        self.services.iter().find(|service| service.name == name)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PromptBackup {
    pub backup_id: u64,
    pub entry: PromptEntry,
    pub created_at: u64,
}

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

pub const HOST_BUILTIN_NS: &str = "core";

pub struct BuiltinPromptDef {
    pub id: &'static str,
    pub name: &'static str,
    pub kind: PromptKind,
    pub content: &'static str,
    pub tags: &'static [&'static str],
}

pub const HOST_BUILTIN_PROMPTS: &[BuiltinPromptDef] = &[
    BuiltinPromptDef {
        id: "agent-capability",
        name: "电脑操作能力（函数调用）",
        kind: PromptKind::System,
        content: "=== 电脑操作能力（真实函数调用）===\n你具备在本机（Windows）真实执行工具的能力：可读取/写入/删除文件、列出目录、执行系统命令、读取进程与系统信息、获取当前时间等。相关能力以工具的方式提供，你正常发起函数调用即可，宿主会真实执行并把真实结果回传给你。\n\n使用规则：\n1. 仅在完成当前回答确需读取真实本机信息（网络/磁盘/进程/文件/目录/时间/系统信息等）时才调用工具；一般问答直接用文字回复即可，不要无谓调用工具。\n2. 调用工具后，必须依据宿主回传的**真实结果**作答；若结果为空、报错或找不到，就如实向用户说明，严禁凭空编造貌似合理的答案。\n3. 能一步拿到的信息（如当前时间）一次调用足够，不要为同一件事反复发起调用。",
        tags: &["agent", "capability"],
    },
];

#[derive(Debug, Default)]
pub struct PromptStore {
    entries: Vec<PromptEntry>,
    prompts: Vec<PromptEntry>,
    factory_entries: Vec<PromptEntry>,
    backups: Vec<PromptBackup>,
    next_backup_id: u64,
}

impl PromptStore {
    pub fn new() -> Self {
        Self::default()
    }

    fn entry_from_value(value: &crate::json::Value) -> Option<PromptEntry> {
        let object = match value {
            crate::json::Value::Obj(fields) => fields,
            _ => return None,
        };
        let find_field = |field_name: &str| {
            object
                .iter()
                .find(|(key, _)| key == field_name)
                .map(|(_, field_value)| field_value)
        };
        let get_str = |field_name: &str| {
            find_field(field_name)
                .and_then(|field_value| field_value.as_str())
                .map(|text| text.to_string())
        };
        let kind_name = get_str("kind").unwrap_or_default();
        let kind = match kind_name.as_str() {
            "role" => PromptKind::Role,
            "user_template" => PromptKind::UserTemplate,
            _ => PromptKind::System,
        };
        let tags = find_field("tags")
            .and_then(|field_value| match field_value {
                crate::json::Value::Arr(items) => Some(
                    items
                        .iter()
                        .filter_map(|item| item.as_str().map(|text| text.to_string()))
                        .collect(),
                ),
                _ => None,
            })
            .unwrap_or_default();
        Some(PromptEntry {
            plugin_id: get_str("plugin_id").unwrap_or_default(),
            id: get_str("id").unwrap_or_default(),
            name: get_str("name").unwrap_or_default(),
            kind,
            content: get_str("content").unwrap_or_default(),
            tags,
            enabled: find_field("enabled")
                .and_then(|field_value| field_value.as_bool())
                .unwrap_or(true),
            readonly: find_field("readonly")
                .and_then(|field_value| field_value.as_bool())
                .unwrap_or(false),
            created_at: find_field("created_at")
                .and_then(|field_value| field_value.as_u64())
                .unwrap_or(0),
        })
    }

    fn backup_from_value(value: &crate::json::Value) -> Option<PromptBackup> {
        let object = match value {
            crate::json::Value::Obj(fields) => fields,
            _ => return None,
        };
        let find_field = |field_name: &str| {
            object
                .iter()
                .find(|(key, _)| key == field_name)
                .map(|(_, field_value)| field_value)
        };
        Some(PromptBackup {
            backup_id: find_field("backup_id")
                .and_then(|field_value| field_value.as_u64())
                .unwrap_or(0),
            entry: find_field("entry").and_then(Self::entry_from_value)?,
            created_at: find_field("created_at")
                .and_then(|field_value| field_value.as_u64())
                .unwrap_or(0),
        })
    }

    fn kind_to_str(kind: &PromptKind) -> &'static str {
        match kind {
            PromptKind::System => "system",
            PromptKind::Role => "role",
            PromptKind::UserTemplate => "user_template",
        }
    }

    fn entry_to_value(entry: &PromptEntry) -> crate::json::Value {
        crate::json::Value::Obj(vec![
            (
                "plugin_id".into(),
                crate::json::Value::Str(entry.plugin_id.clone()),
            ),
            ("id".into(), crate::json::Value::Str(entry.id.clone())),
            ("name".into(), crate::json::Value::Str(entry.name.clone())),
            (
                "kind".into(),
                crate::json::Value::Str(Self::kind_to_str(&entry.kind).to_string()),
            ),
            (
                "content".into(),
                crate::json::Value::Str(entry.content.clone()),
            ),
            (
                "tags".into(),
                crate::json::Value::Arr(
                    entry
                        .tags
                        .iter()
                        .map(|tag| crate::json::Value::Str(tag.clone()))
                        .collect(),
                ),
            ),
            ("enabled".into(), crate::json::Value::Bool(entry.enabled)),
            ("readonly".into(), crate::json::Value::Bool(entry.readonly)),
            (
                "created_at".into(),
                crate::json::Value::Num(entry.created_at as f64),
            ),
        ])
    }

    fn backup_to_value(backup: &PromptBackup) -> crate::json::Value {
        crate::json::Value::Obj(vec![
            (
                "backup_id".into(),
                crate::json::Value::Num(backup.backup_id as f64),
            ),
            ("entry".into(), Self::entry_to_value(&backup.entry)),
            (
                "created_at".into(),
                crate::json::Value::Num(backup.created_at as f64),
            ),
        ])
    }

    pub fn load(&mut self, data_dir: &Path) {
        let path = data_dir.join("prompts.json");
        if let Ok(raw) = std::fs::read_to_string(&path) {
            if let Ok(crate::json::Value::Obj(fields)) = crate::json::parse(&raw) {
                let find_field = |field_name: &str| {
                    fields
                        .iter()
                        .find(|(key, _)| key == field_name)
                        .map(|(_, field_value)| field_value)
                };
                if let Some(crate::json::Value::Arr(items)) = find_field("entries") {
                    self.entries = items.iter().filter_map(Self::entry_from_value).collect();
                }
                if let Some(crate::json::Value::Arr(items)) = find_field("backups") {
                    self.backups = items.iter().filter_map(Self::backup_from_value).collect();
                }
                if let Some(next_id) =
                    find_field("next_backup_id").and_then(|field_value| field_value.as_u64())
                {
                    self.next_backup_id = next_id;
                }
            }
        }
    }

    pub fn save(&self, data_dir: &Path) -> Result<(), String> {
        use std::io::Write as _;
        let path = data_dir.join("prompts.json");
        let payload = crate::json::Value::Obj(vec![
            (
                "entries".into(),
                crate::json::Value::Arr(self.entries.iter().map(Self::entry_to_value).collect()),
            ),
            (
                "backups".into(),
                crate::json::Value::Arr(self.backups.iter().map(Self::backup_to_value).collect()),
            ),
            (
                "next_backup_id".into(),
                crate::json::Value::Num(self.next_backup_id as f64),
            ),
        ]);
        let mut encoded = crate::json::to_string(&payload);
        encoded.push('\n');
        let temp_path = data_dir.join("prompts.json.tmp");
        let mut file =
            std::fs::File::create(&temp_path).map_err(|e| format!("prompts write create: {e}"))?;
        file.write_all(encoded.as_bytes())
            .map_err(|e| format!("prompts write: {e}"))?;
        file.flush().map_err(|e| format!("prompts flush: {e}"))?;
        std::fs::rename(&temp_path, &path).map_err(|e| format!("prompts rename: {e}"))?;
        Ok(())
    }

    pub fn seed_builtin_prompts(&mut self) {
        let prefix = format!("{HOST_BUILTIN_NS}.");
        self.prompts
            .retain(|prompt| !prompt.id.starts_with(&prefix));
        self.factory_entries
            .retain(|prompt| !prompt.id.starts_with(&prefix));
        for def in HOST_BUILTIN_PROMPTS {
            let entry = PromptEntry {
                plugin_id: HOST_BUILTIN_NS.to_string(),
                id: format!("{prefix}{}", def.id),
                name: def.name.to_string(),
                kind: def.kind,
                content: def.content.to_string(),
                tags: def.tags.iter().map(|tag| tag.to_string()).collect(),
                enabled: true,
                readonly: true,
                created_at: 0,
            };
            self.prompts.push(entry.clone());
            self.factory_entries.push(entry);
        }
    }

    pub fn set_plugin_prompts(
        &mut self,
        plugin_id: &str,
        prompt_defs: &[ManifestPrompt],
        plugin_dir: &Path,
        placeholder: &PlaceholderContext,
    ) {
        let prefix = format!("{plugin_id}.");
        self.prompts
            .retain(|prompt| !prompt.id.starts_with(&prefix));
        self.entries.retain(|prompt| prompt.plugin_id != plugin_id);
        self.factory_entries
            .retain(|prompt| !prompt.id.starts_with(&prefix));
        for prompt_def in prompt_defs {
            let content = placeholder.resolve(&prompt_def.content, Some(&plugin_dir.to_path_buf()));
            let entry = PromptEntry {
                plugin_id: plugin_id.to_string(),
                id: format!("{prefix}{}", prompt_def.id),
                name: prompt_def.name.clone(),
                kind: prompt_def.kind,
                content: content.clone(),
                tags: prompt_def.tags.clone(),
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
        self.prompts
            .retain(|prompt| !prompt.id.starts_with(&prefix));
        self.factory_entries
            .retain(|prompt| !prompt.id.starts_with(&prefix));
    }

    pub fn list(&self) -> Vec<&PromptEntry> {
        self.entries
            .iter()
            .filter(|prompt| prompt.enabled)
            .chain(self.prompts.iter().filter(|prompt| prompt.enabled))
            .collect()
    }

    pub fn get_all(&self) -> Vec<&PromptEntry> {
        self.entries.iter().chain(self.prompts.iter()).collect()
    }

    pub fn add(
        &mut self,
        name: &str,
        kind: &PromptKind,
        content: &str,
        tags: Vec<String>,
    ) -> Result<String, String> {
        let timestamp = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_secs())
            .unwrap_or(0);
        let id = format!("user_{timestamp}");
        self.entries.push(PromptEntry {
            plugin_id: String::new(),
            id: id.clone(),
            name: name.to_string(),
            kind: *kind,
            content: content.to_string(),
            tags,
            enabled: true,
            readonly: false,
            created_at: timestamp,
        });
        Ok(id)
    }

    pub fn update(
        &mut self,
        id: &str,
        name: &str,
        content: &str,
        tags: Vec<String>,
    ) -> Result<(), String> {
        if let Some(index) = self
            .entries
            .iter()
            .position(|prompt| prompt.id == id && !prompt.readonly)
        {
            let entry = self.entries[index].clone();
            self.push_backup(&entry);
            let entry = self.entries.get_mut(index).unwrap();
            entry.name = name.to_string();
            entry.content = content.to_string();
            entry.tags = tags;
            Ok(())
        } else {
            Err(format!("提示词不存在或不可编辑：{id}"))
        }
    }

    pub fn remove(&mut self, id: &str) -> Result<(), String> {
        if let Some(index) = self
            .entries
            .iter()
            .position(|prompt| prompt.id == id && !prompt.readonly)
        {
            let entry = self.entries.remove(index);
            self.push_backup(&entry);
            Ok(())
        } else {
            Err(format!("提示词不存在或不可删除：{id}"))
        }
    }

    pub fn toggle(&mut self, id: &str) -> Result<bool, String> {
        if let Some(index) = self
            .entries
            .iter()
            .position(|prompt| prompt.id == id && !prompt.readonly)
        {
            let entry = self.entries.get_mut(index).unwrap();
            entry.enabled = !entry.enabled;
            Ok(entry.enabled)
        } else {
            Err(format!("提示词不存在：{id}"))
        }
    }

    pub fn reset_plugin_prompt(&mut self, id: &str) -> Result<(), String> {
        if let Some(factory) = self.factory_entries.iter().find(|factory| factory.id == id) {
            if let Some(current) = self.prompts.iter_mut().find(|prompt| prompt.id == id) {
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

    pub fn restore_backup(&mut self, backup_id: u64) -> Result<String, String> {
        if let Some(index) = self
            .backups
            .iter()
            .position(|backup| backup.backup_id == backup_id)
        {
            let backup = self.backups.remove(index);
            let mut entry = backup.entry.clone();
            entry.id = format!("restored_{backup_id}");
            self.entries.push(entry.clone());
            Ok(entry.id)
        } else {
            Err(format!("备份不存在：{backup_id}"))
        }
    }

    pub fn delete_backup(&mut self, backup_id: u64) -> Result<(), String> {
        if let Some(index) = self
            .backups
            .iter()
            .position(|backup| backup.backup_id == backup_id)
        {
            self.backups.remove(index);
            Ok(())
        } else {
            Err(format!("备份不存在：{backup_id}"))
        }
    }

    pub fn validate(&self, id: &str) -> Result<bool, String> {
        if let Some(entry) = self
            .entries
            .iter()
            .chain(self.prompts.iter())
            .find(|prompt| prompt.id == id)
        {
            Ok(!entry.content.trim().is_empty())
        } else {
            Err(format!("提示词不存在：{id}"))
        }
    }

    pub fn list_all(&self) -> (&[PromptEntry], &[PromptEntry], &[PromptBackup]) {
        (&self.entries, &self.prompts, &self.backups)
    }

    pub fn list_backups(&self) -> &[PromptBackup] {
        &self.backups
    }

    fn push_backup(&mut self, entry: &PromptEntry) {
        let timestamp = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|duration| duration.as_secs())
            .unwrap_or(0);
        let backup_id = self.next_backup_id;
        self.next_backup_id += 1;
        self.backups.push(PromptBackup {
            backup_id,
            entry: entry.clone(),
            created_at: timestamp,
        });
        if self.backups.len() > 10 {
            self.backups.drain(..self.backups.len() - 10);
        }
    }
}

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
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, plugin_id: &str, rule: &ParseRule) {
        let id = format!("{}.{}", plugin_id, rule.id);
        self.parsers.retain(|parser| parser.id != id);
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
        self.parsers.retain(|parser| !parser.id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ParserEntry> {
        self.parsers.iter().collect()
    }
}

pub const KNOWN_CONTENT_ANCHORS: &[&str] = &["sidebar.top", "workspace.header", "workspace.footer"];

#[derive(Debug, Clone)]
pub struct ContentEntry {
    pub plugin_id: String,
    pub id: String,
    pub anchor: String,
    pub order: i32,
    pub title: String,
    pub html: String,
}

#[derive(Debug, Default)]
pub struct ContentRegistry {
    items: Vec<ContentEntry>,
}

impl ContentRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, plugin_id: &str, decls: &[ContentDecl]) {
        self.unregister_prefix(plugin_id);
        for decl in decls {
            self.items.push(ContentEntry {
                plugin_id: plugin_id.to_string(),
                id: format!("{}.{}", plugin_id, decl.id),
                anchor: decl.anchor.clone(),
                order: decl.order,
                title: decl.title.clone(),
                html: decl.html.clone(),
            });
        }
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.items
            .retain(|entry| entry.plugin_id != prefix && !entry.id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ContentEntry> {
        self.items.iter().collect()
    }

    pub fn for_anchor(&self, anchor: &str) -> Vec<&ContentEntry> {
        let mut entries: Vec<&ContentEntry> = self
            .items
            .iter()
            .filter(|entry| entry.anchor == anchor)
            .collect();
        entries.sort_by(|left, right| {
            left.order
                .cmp(&right.order)
                .then_with(|| left.id.cmp(&right.id))
        });
        entries
    }

    pub fn len(&self) -> usize {
        self.items.len()
    }

    pub fn is_empty(&self) -> bool {
        self.items.is_empty()
    }
}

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
    pub fn new() -> Self {
        Self::default()
    }

    pub fn register(&mut self, plugin_id: &str, subscribes: &[SubscribeDecl]) {
        for subscription in subscribes {
            self.subscriptions.push(EventSubscription {
                plugin_id: plugin_id.to_string(),
                topic: subscription.topic.clone(),
                method: subscription.method.clone(),
            });
        }
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.subscriptions
            .retain(|subscription| !subscription.plugin_id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&EventSubscription> {
        self.subscriptions.iter().collect()
    }

    pub fn match_topic(&self, topic: &str) -> Vec<&EventSubscription> {
        self.subscriptions
            .iter()
            .filter(|subscription| {
                if subscription.topic == topic {
                    return true;
                }
                if subscription.topic.ends_with(":*") {
                    let prefix = &subscription.topic[..subscription.topic.len() - 1];
                    return topic.starts_with(prefix);
                }
                false
            })
            .collect()
    }

    pub fn dispatch(
        &self,
        topic: &str,
        payload: &Value,
        sidecars: &SidecarEngine,
        paused: &std::collections::HashSet<String>,
    ) -> Vec<Value> {
        self.match_topic(topic)
            .into_iter()
            .filter(|subscription| !paused.contains(&subscription.plugin_id))
            .map(|subscription| {
                let request = Value::Obj(vec![
                    ("jsonrpc".into(), Value::Str("2.0".into())),
                    ("method".into(), Value::Str(subscription.method.clone())),
                    ("params".into(), payload.clone()),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("id".into(), Value::Num(0_f64)),
                ]);
                let line = crate::json::to_string(&request);
                sidecars.notify(&subscription.plugin_id, &line);
                Value::Obj(vec![
                    (
                        "plugin_id".into(),
                        Value::Str(subscription.plugin_id.clone()),
                    ),
                    ("topic".into(), Value::Str(topic.to_string())),
                    ("method".into(), Value::Str(subscription.method.clone())),
                    ("queued".into(), Value::Bool(true)),
                ])
            })
            .collect()
    }
}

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
    pub icon: Option<String>,
    pub source_file: Option<String>,
    pub plugin_dir: PathBuf,
}

#[derive(Debug, Clone)]
pub struct UiOverlay {
    pub plugin_id: String,
    pub id: String,
    pub slot: String,
    pub title: String,
    pub content: String,
    pub renderer: String,
    pub source_file: Option<String>,
    pub plugin_dir: PathBuf,
}

#[derive(Debug, Clone)]
pub struct UiTheme {
    pub id: String,
    pub plugin_id: String,
    pub name: String,
    pub description: Option<String>,
    pub layer: String,
    pub order: i32,
    pub tokens: UiThemeTokens,
    pub css: String,
}

#[derive(Debug, Clone)]
pub struct UiHookNode {
    pub token: String,
    pub plugin_id: String,
    pub element_type: String,
    pub parent_selector: String,
    pub content: String,
}

#[derive(Debug, Default)]
pub struct UiHookRegistry {
    pub nodes: Vec<UiHookNode>,
}

impl UiHookRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&mut self) {
        self.nodes.clear();
    }

    pub fn register_element(
        &mut self,
        plugin_id: &str,
        element_type: &str,
        parent_selector: &str,
        content: &str,
    ) -> String {
        if let Some(existing) = self.nodes.iter().find(|node| {
            node.plugin_id == plugin_id
                && node.parent_selector == parent_selector
                && node.content == content
        }) {
            return existing.token.clone();
        }
        let token = format!(
            "hook-{}-{}",
            plugin_id,
            hook_token_hash(plugin_id, element_type, parent_selector, content)
        );
        self.nodes.push(UiHookNode {
            token: token.clone(),
            plugin_id: plugin_id.to_string(),
            element_type: element_type.to_string(),
            parent_selector: parent_selector.to_string(),
            content: content.to_string(),
        });
        token
    }

    pub fn unregister_plugin(&mut self, plugin_id: &str) {
        self.nodes.retain(|node| node.plugin_id != plugin_id);
    }

    pub fn unregister_token(&mut self, token: &str) -> bool {
        let before = self.nodes.len();
        self.nodes.retain(|node| node.token != token);
        self.nodes.len() < before
    }
}

fn hook_token_hash(
    plugin_id: &str,
    element_type: &str,
    parent_selector: &str,
    content: &str,
) -> u64 {
    use std::collections::hash_map::DefaultHasher;
    use std::hash::{Hash, Hasher};
    let mut hasher = DefaultHasher::new();
    plugin_id.hash(&mut hasher);
    element_type.hash(&mut hasher);
    parent_selector.hash(&mut hasher);
    content.hash(&mut hasher);
    hasher.finish()
}

#[derive(Debug, Default)]
pub struct UiRegistry {
    pub entries: Vec<UiEntry>,
    pub overlays: Vec<UiOverlay>,
    pub themes: Vec<UiTheme>,
    pub hooks: UiHookRegistry,
}

impl UiRegistry {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn clear(&mut self) {
        self.entries.clear();
        self.overlays.clear();
        self.themes.clear();
        self.hooks.clear();
    }

    pub fn register_theme(
        &mut self,
        plugin_id: &str,
        declaration: &UiThemeDecl,
        placeholder: &PlaceholderContext,
        plugin_dir: &Path,
        log: &impl LogStore,
    ) -> Result<(), String> {
        let css = match &declaration.css {
            Some(relative_path) => {
                let path = plugin_dir.join(relative_path);
                if path.is_file() {
                    let css_text = std::fs::read_to_string(&path)
                        .map_err(|e| format!("读取主题 CSS 失败 {}: {}", path.display(), e))?;
                    placeholder.resolve(&css_text, Some(&plugin_dir.to_path_buf()))
                } else {
                    "".to_string()
                }
            }
            None => String::new(),
        };
        self.themes.retain(|theme| theme.id != plugin_id);
        let layer = declaration
            .layer
            .clone()
            .unwrap_or_else(|| "default".to_string());
        let order = declaration.order;
        if let Some(conflict) = self
            .themes
            .iter()
            .find(|theme| theme.layer == layer && theme.order == order)
        {
            log.record("host", "WARN", &format!(
                "主题 order 冲突：layer='{}' order={} 已被插件 '{}'（{}）占用，插件 '{}' 的主题将覆盖它",
                layer, order, conflict.plugin_id, conflict.name, plugin_id
            ));
        }
        self.themes.push(UiTheme {
            id: plugin_id.to_string(),
            plugin_id: plugin_id.to_string(),
            name: declaration.name.clone(),
            description: declaration.description.clone(),
            layer,
            order,
            tokens: declaration.tokens.clone(),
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

    pub fn register_overlays(
        &mut self,
        plugin_id: &str,
        overlays: &[OverlayDecl],
        placeholder: &PlaceholderContext,
        plugin_dir: &Path,
    ) {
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
        self.entries.retain(|e| e.plugin_id != prefix);
        self.overlays.retain(|e| e.plugin_id != prefix);
        self.themes.retain(|e| e.plugin_id != prefix);
        self.hooks.unregister_plugin(prefix);
    }
}

#[derive(Debug, Clone, PartialEq)]
pub enum SidecarState {
    Running,
    Stopped,
    Failed(String),
    Starting,
}

#[derive(Debug, Clone)]
pub struct SidecarInfo {
    pub id: String,
    pub plugin_id: String,
    pub state: SidecarState,
    pub command: String,
}

#[derive(Debug, Clone)]
pub struct SidecarChannel {
    pub stdin_tx: Option<mpsc::Sender<String>>,
    pub receiver: Arc<StdMutex<mpsc::Receiver<String>>>,
    pub host_cmds: Arc<StdMutex<VecDeque<String>>>,
    pub pending_id: Arc<StdMutex<Option<u64>>>,
    pub last_response: Arc<StdMutex<Option<String>>>,
    pub exit_code: Arc<StdMutex<Option<i32>>>,
    pub ready: Arc<StdMutex<bool>>,
    pub consecutive_timeouts: Arc<StdMutex<u32>>,
}

pub const CONSECUTIVE_TIMEOUT_THRESHOLD: u32 = 3;

pub const COLD_START_READY_TIMEOUT_MS: u64 = 30_000;
pub const RPC_RESPONSE_TIMEOUT_SECS: u64 = 120;

pub fn wait_sidecar_ready(ready: &Arc<StdMutex<bool>>, timeout_ms: u64) -> bool {
    let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
    loop {
        let is_ready = ready.lock().map(|guard| *guard).unwrap_or(false);
        if is_ready {
            return true;
        }
        if std::time::Instant::now() >= deadline {
            return false;
        }
        std::thread::sleep(std::time::Duration::from_millis(20));
    }
}

fn is_host_command(line: &str) -> bool {
    match crate::json::parse(line) {
        Ok(Value::Obj(fields)) => fields
            .iter()
            .any(|(key, value)| key == "host" && (value == &Value::Bool(true))),
        _ => false,
    }
}

#[derive(Debug, Default)]
pub struct SidecarEngine {
    /// plugin_id -> SidecarInfo
    pub sidecars: HashMap<String, SidecarInfo>,
    /// plugin_id -> channel for RPC communication
    pub channels: HashMap<String, SidecarChannel>,
    pub children: HashMap<String, Child>,
}

impl SidecarEngine {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn spawn(
        &mut self,
        plugin_id: &str,
        manifest: &PluginManifest,
        plugin_dir: &Path,
        placeholder: &PlaceholderContext,
        log: &impl LogStore,
    ) -> Result<(), String> {
        for permission in &manifest.permissions {
            if let Permission::Secret { name } = permission {
                log.record(
                    "host",
                    "WARN",
                    &format!(
                        "插件 {} 声明 Secret 权限: {}（当前未做强制校验）",
                        plugin_id, name
                    ),
                );
            }
        }
        let allowed = allowed_slots(manifest);
        for permission in &manifest.permissions {
            if let Permission::UiSlot { slot } = permission {
                if !allowed.contains(slot) {
                    log.record(
                        "host",
                        "WARN",
                        &format!("插件 {} 声明未知 UI Slot: {}", plugin_id, slot),
                    );
                }
            }
        }

        let runtime = manifest
            .runtime
            .as_ref()
            .ok_or_else(|| format!("插件 {} 缺少 runtime 声明", plugin_id))?;

        let command = match &runtime.command {
            Some(declared_command) => {
                placeholder.resolve(declared_command, Some(&plugin_dir.to_path_buf()))
            }
            None => return Err(format!("插件 {} runtime.command 不能为空", plugin_id)),
        };
        let args: Vec<String> = runtime
            .args
            .iter()
            .map(|arg| placeholder.resolve(arg, Some(&plugin_dir.to_path_buf())))
            .collect();
        let env: HashMap<String, String> = runtime
            .env
            .iter()
            .map(|(key, value)| {
                (
                    key.clone(),
                    placeholder.resolve(value, Some(&plugin_dir.to_path_buf())),
                )
            })
            .collect();

        self.sidecars.insert(
            plugin_id.to_string(),
            SidecarInfo {
                id: format!("sc_{}", plugin_id),
                plugin_id: plugin_id.to_string(),
                state: SidecarState::Starting,
                command: format!(
                    "{} {}",
                    command,
                    args.iter()
                        .map(|arg| arg.replace(' ', "\\ "))
                        .collect::<Vec<_>>()
                        .join(" ")
                ),
            },
        );

        log.record(
            "host",
            "INFO",
            &format!("正在启动插件 Sidecar: {} - {}", plugin_id, command),
        );

        let mut process = Command::new(&command);
        process
            .args(&args)
            .envs(&env)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        let mut child = match process.spawn() {
            Ok(child) => child,
            Err(error) => {
                if let Some(info) = self.sidecars.get_mut(plugin_id) {
                    info.state = SidecarState::Failed(error.to_string());
                }
                log.record(
                    "host",
                    "ERROR",
                    &format!("启动插件 Sidecar 失败: {} - {}", plugin_id, error),
                );
                return Err(format!("启动插件失败: {}", error));
            }
        };

        let plugin_id = plugin_id.to_string();

        if let Some(stderr) = child.stderr.take() {
            let sidecar_tag = plugin_id.clone();
            thread::spawn(move || {
                let reader = std::io::BufReader::new(stderr);
                for line in reader.lines() {
                    match line {
                        Ok(line) => eprintln!("[sidecar:{}] {}", sidecar_tag, line),
                        Err(_) => break,
                    }
                }
            });
        }

        let stdout = child.stdout.take().unwrap();
        let (line_tx, line_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();
        let receiver = Arc::new(StdMutex::new(line_rx));
        let host_commands: Arc<StdMutex<VecDeque<String>>> =
            Arc::new(StdMutex::new(VecDeque::new()));
        let ready_flag: Arc<StdMutex<bool>> = Arc::new(StdMutex::new(false));
        let ready_handle = ready_flag.clone();
        let host_commands_handle = host_commands.clone();
        thread::spawn(move || {
            let reader = std::io::BufReader::new(stdout);
            for line in reader.lines() {
                match line {
                    Ok(line) => {
                        let is_ready = crate::json::parse(&line)
                            .map(|value| {
                                value.get("method").and_then(|method| method.as_str())
                                    == Some("plugin.ready")
                            })
                            .unwrap_or(false);
                        if is_ready {
                            if let Ok(mut ready_state) = ready_handle.lock() {
                                *ready_state = true;
                            }
                            continue;
                        }
                        if is_host_command(&line) {
                            if let Ok(mut queue) = host_commands_handle.lock() {
                                queue.push_back(line);
                            }
                        } else if line_tx.send(line).is_err() {
                            break;
                        }
                    }
                    Err(_) => break,
                }
            }
        });

        let child_stdin = child.stdin.take().unwrap();
        let (stdin_tx, stdin_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();
        thread::spawn(move || {
            let mut writer = std::io::BufWriter::new(child_stdin);
            for line in stdin_rx {
                let wrote = writer.write_all(line.as_bytes()).is_ok()
                    && writer.write_all(b"\n").is_ok()
                    && writer.flush().is_ok();
                if !wrote {
                    break;
                }
            }
        });

        self.children.insert(plugin_id.clone(), child);

        self.channels.insert(
            plugin_id.clone(),
            SidecarChannel {
                stdin_tx: Some(stdin_tx),
                receiver: receiver.clone(),
                host_cmds: host_commands,
                pending_id: Arc::new(StdMutex::new(None)),
                last_response: Arc::new(StdMutex::new(None)),
                exit_code: Arc::new(StdMutex::new(None)),
                ready: ready_flag,
                consecutive_timeouts: Arc::new(StdMutex::new(0)),
            },
        );

        log.record(
            "host",
            "INFO",
            &format!("插件 Sidecar 已启动: {}", plugin_id),
        );
        Ok(())
    }

    pub fn terminate(&mut self, plugin_id: &str) -> Option<i32> {
        self.channels.remove(plugin_id);
        if let Some(mut child) = self.children.remove(plugin_id) {
            let _ = child.kill();
            match child.wait() {
                Ok(status) => {
                    let exit_code = status.code().unwrap_or(-1);
                    if let Some(info) = self.sidecars.get_mut(plugin_id) {
                        info.state = SidecarState::Stopped;
                    }
                    Some(exit_code)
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

    pub fn list(&self) -> Vec<&SidecarInfo> {
        self.sidecars.values().collect()
    }

    pub fn has(&self, plugin_id: &str) -> bool {
        self.sidecars.contains_key(plugin_id)
    }

    pub fn wait_ready(&self, plugin_id: &str, timeout_ms: u64) -> bool {
        let Some(channel) = self.channels.get(plugin_id) else {
            return false;
        };
        let deadline = std::time::Instant::now() + std::time::Duration::from_millis(timeout_ms);
        loop {
            let received = match channel.receiver.lock() {
                Ok(guard) => guard.try_recv(),
                Err(_) => return false,
            };
            if let Ok(line) = received {
                let trimmed = line.trim().to_string();
                if trimmed.is_empty() {
                    continue;
                }
                if is_host_command(&trimmed) {
                    if let Ok(mut queue) = channel.host_cmds.lock() {
                        queue.push_back(trimmed);
                    }
                    continue;
                }
                if let Ok(value) = crate::json::parse(&trimmed) {
                    if value.get("method").and_then(|method| method.as_str())
                        == Some("plugin.ready")
                    {
                        return true;
                    }
                }
            }
            if std::time::Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }

    pub fn notify(&self, plugin_id: &str, request_json: &str) {
        if let Some(channel) = self.channels.get(plugin_id) {
            if let Some(stdin_tx) = &channel.stdin_tx {
                let _ = stdin_tx.send(request_json.to_string());
            }
        }
    }

    pub fn send_request(&self, plugin_id: &str, request_json: &str) -> Result<String, String> {
        let channel = self
            .channels
            .get(plugin_id)
            .ok_or_else(|| format!("插件 {} 未运行或无通道", plugin_id))?;

        let stdin_tx = channel
            .stdin_tx
            .as_ref()
            .ok_or_else(|| format!("插件 {} stdin 通道不可用", plugin_id))?;

        let request_id: Option<u64> = parse_object_map(request_json)
            .and_then(|value| {
                value
                    .get("id")
                    .cloned()
                    .or(value.get("request_id").cloned())
            })
            .and_then(|id| id.as_u64());

        wait_sidecar_ready(&channel.ready, COLD_START_READY_TIMEOUT_MS);

        {
            let mut pending = match channel.pending_id.lock() {
                Ok(guard) => guard,
                Err(e) => {
                    eprintln!("[plugin_runtime] pending_id lock poisoned: {}", e);
                    return Err(format!("pending_id 锁被毒化: {}", e));
                }
            };
            *pending = request_id;
        }

        stdin_tx
            .send(request_json.to_string())
            .map_err(|e| format!("发送请求失败: {}", e))?;

        let target_id = request_id;
        let deadline =
            std::time::Instant::now() + std::time::Duration::from_secs(RPC_RESPONSE_TIMEOUT_SECS);
        loop {
            {
                let guard = match channel.receiver.lock() {
                    Ok(guard) => guard,
                    Err(e) => {
                        eprintln!("[plugin_runtime] receiver lock poisoned: {}", e);
                        return Err(format!("receiver 锁被毒化: {}", e));
                    }
                };
                match guard.try_recv() {
                    Ok(line) => {
                        let trimmed = line.trim().to_string();
                        if trimmed.is_empty() {
                            continue;
                        }
                        let line_id: Option<u64> = parse_object_map(&trimmed)
                            .and_then(|value| {
                                value
                                    .get("id")
                                    .cloned()
                                    .or(value.get("request_id").cloned())
                            })
                            .and_then(|id| id.as_u64());
                        if line_id == target_id {
                            let mut response = match channel.last_response.lock() {
                                Ok(guard) => guard,
                                Err(e) => {
                                    eprintln!(
                                        "[plugin_runtime] last_response lock poisoned: {}",
                                        e
                                    );
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *response = Some(trimmed.clone());
                            if let Ok(mut timeouts) = channel.consecutive_timeouts.lock() {
                                *timeouts = 0;
                            }
                            return Ok(trimmed);
                        }
                        if target_id.is_none() {
                            let mut response = match channel.last_response.lock() {
                                Ok(guard) => guard,
                                Err(e) => {
                                    eprintln!(
                                        "[plugin_runtime] last_response lock poisoned: {}",
                                        e
                                    );
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *response = Some(trimmed.clone());
                            if let Ok(mut timeouts) = channel.consecutive_timeouts.lock() {
                                *timeouts = 0;
                            }
                            return Ok(trimmed);
                        }
                    }
                    Err(mpsc::TryRecvError::Empty) => {}
                    Err(mpsc::TryRecvError::Disconnected) => break,
                }
            }
            if std::time::Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(std::time::Duration::from_millis(50));
        }

        {
            let mut timeouts = match channel.consecutive_timeouts.lock() {
                Ok(guard) => guard,
                Err(e) => {
                    eprintln!("[plugin_runtime] consecutive_timeouts lock poisoned: {}", e);
                    return Err(format!("consecutive_timeouts 锁被毒化: {}", e));
                }
            };
            *timeouts += 1;
            let count = *timeouts;
            eprintln!(
                "[plugin_runtime] 插件 {} RPC 超时（连续第 {} 次），{}/{} 次后熔断",
                plugin_id, count, count, CONSECUTIVE_TIMEOUT_THRESHOLD
            );
            if count >= CONSECUTIVE_TIMEOUT_THRESHOLD {
                eprintln!(
                    "[plugin_runtime] 插件 {} 连续超时 {} 次，待熔断（assemble 阶段 kill）",
                    plugin_id, count
                );
                drop(timeouts);
                return Err(format!(
                    "插件 {} 已熔断（连续 {} 次超时）",
                    plugin_id, CONSECUTIVE_TIMEOUT_THRESHOLD
                ));
            }
        }
        Err(format!(
            "等待插件响应超时({}s): plugin={} req={:?}",
            RPC_RESPONSE_TIMEOUT_SECS, plugin_id, target_id
        ))
    }
}

fn parse_object_map(text: &str) -> Option<HashMap<String, Value>> {
    use crate::json::{parse, Value};
    parse(text).ok().and_then(|value| {
        if let Value::Obj(fields) = value {
            Some(fields.into_iter().collect())
        } else {
            None
        }
    })
}

#[derive(Debug, Clone)]
pub struct PluginDescriptor {
    pub manifest: PluginManifest,
    pub dir: PathBuf,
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
    pub content: ContentRegistry,
    pub paused_plugins: HashSet<String>,
    pub lua: LuaEngine,
}

impl AssemblyEngine {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn pause_plugin(&mut self, plugin_id: &str) {
        self.paused_plugins.insert(plugin_id.to_string());
    }

    pub fn resume_plugin(&mut self, plugin_id: &str) {
        self.paused_plugins.remove(plugin_id);
    }

    pub fn is_paused(&self, plugin_id: &str) -> bool {
        self.paused_plugins.contains(plugin_id)
    }

    pub fn assemble(
        &mut self,
        plugins: &[PluginDescriptor],
        data_dir: &Path,
        log: &impl LogStore,
    ) -> AssemblyResult {
        self.prompts.load(data_dir);
        self.prompts.seed_builtin_prompts();

        let mut invalid: Vec<(String, String)> = Vec::new();
        for descriptor in plugins.iter().filter(|descriptor| descriptor.enabled) {
            let errors = validate_manifest(&descriptor.manifest);
            if !errors.is_empty() {
                let combined = errors.join("；");
                log.record(
                    "host",
                    "ERROR",
                    &format!(
                        "插件 {} manifest 校验失败: {}",
                        descriptor.manifest.id, combined
                    ),
                );
                invalid.push((descriptor.manifest.id.clone(), combined));
            }
        }
        let invalid_ids: HashSet<String> = invalid
            .iter()
            .map(|(plugin_id, _)| plugin_id.clone())
            .collect();

        let enabled_ids: HashSet<&str> = plugins
            .iter()
            .filter(|descriptor| {
                descriptor.enabled
                    && descriptor.manifest.kind != PluginKind::Resource
                    && !invalid_ids.contains(&descriptor.manifest.id)
            })
            .map(|descriptor| descriptor.manifest.id.as_str())
            .collect();

        for plugin_id in self.sidecars.sidecars.keys().cloned().collect::<Vec<_>>() {
            if !enabled_ids.contains(plugin_id.as_str()) {
                self.sidecars.terminate(&plugin_id);
                self.services.unregister_prefix(&plugin_id);
                self.parsers.unregister_prefix(&plugin_id);
                self.events.unregister_prefix(&plugin_id);
                self.ui.unregister_prefix(&plugin_id);
                self.prompts.drop_plugin_prompts(&plugin_id);
                self.content.unregister_prefix(&plugin_id);
                log.record("host", "INFO", &format!("插件 {plugin_id} 已回收"));
            }
        }

        let mut placeholder = PlaceholderContext::new(data_dir);
        for descriptor in plugins {
            if descriptor.manifest.kind != PluginKind::Resource {
                continue;
            }
            if let Some(runtime) = &descriptor.manifest.runtime {
                let command = match &runtime.command {
                    Some(declared_command) => {
                        placeholder.resolve(declared_command, Some(&descriptor.dir))
                    }
                    None => String::new(),
                };
                let env: HashMap<String, String> = runtime
                    .env
                    .iter()
                    .map(|(key, value)| {
                        (
                            key.clone(),
                            placeholder.resolve(value, Some(&descriptor.dir)),
                        )
                    })
                    .collect();
                placeholder.insert_resource(
                    descriptor.manifest.id.clone(),
                    ResolvedRuntime { command, env },
                );
            }
        }

        {
            let enabled_map: HashMap<&str, &str> = plugins
                .iter()
                .filter(|descriptor| descriptor.enabled)
                .map(|descriptor| {
                    (
                        descriptor.manifest.id.as_str(),
                        descriptor.manifest.version.as_str(),
                    )
                })
                .collect();
            for descriptor in plugins.iter().filter(|descriptor| descriptor.enabled) {
                for dependency in &descriptor.manifest.depends {
                    match enabled_map.get(dependency.id.as_str()) {
                        None => log.record(
                            "host",
                            "WARN",
                            &format!(
                                "插件 {} 依赖的 {} 未启用或未安装，可能出现能力缺失",
                                descriptor.manifest.id, dependency.id
                            ),
                        ),
                        Some(installed) => {
                            if let Some(required_version) = &dependency.version {
                                let is_exact =
                                    !required_version.contains(['<', '>', '^', '~', '*']);
                                if is_exact
                                    && !required_version.is_empty()
                                    && required_version != installed
                                {
                                    log.record(
                                        "host",
                                        "WARN",
                                        &format!(
                                            "插件 {} 要求 {} 版本 {}，已装 {}",
                                            descriptor.manifest.id,
                                            dependency.id,
                                            required_version,
                                            installed
                                        ),
                                    );
                                }
                            }
                        }
                    }
                }
            }
        }

        self.ui.clear();
        let mut prompts_count = 0;
        let mut parses_count = 0;
        let mut services_count = 0;
        let mut ui_entries_count = 0;
        let mut themes_count = 0;

        for descriptor in plugins {
            let plugin_id = &descriptor.manifest.id;

            if !descriptor.enabled || invalid_ids.contains(plugin_id) {
                continue;
            }

            if let Some(theme_decl) = &descriptor.manifest.theme {
                match self.ui.register_theme(
                    plugin_id,
                    theme_decl,
                    &placeholder,
                    &descriptor.dir,
                    log,
                ) {
                    Ok(()) => themes_count += 1,
                    Err(e) => log.record(
                        "host",
                        "WARN",
                        &format!("注册主题失败 {}: {}", plugin_id, e),
                    ),
                }
            }

            if !descriptor.manifest.content.is_empty() {
                self.content
                    .register(plugin_id, &descriptor.manifest.content);
            }

            for rule in &descriptor.manifest.parses {
                self.parsers.register(plugin_id, rule);
                parses_count += 1;
            }

            self.events
                .register(plugin_id, &descriptor.manifest.subscribes);

            if let Some(ui_decl) = &descriptor.manifest.ui {
                self.ui
                    .register_entries(plugin_id, ui_decl, &descriptor.dir);
                ui_entries_count += ui_decl.entries.len();
                self.ui.register_overlays(
                    plugin_id,
                    &ui_decl.overlays,
                    &placeholder,
                    &descriptor.dir,
                );
            }

            if !descriptor.manifest.prompts.is_empty() {
                self.prompts.set_plugin_prompts(
                    plugin_id,
                    &descriptor.manifest.prompts,
                    &descriptor.dir,
                    &placeholder,
                );
                prompts_count += descriptor.manifest.prompts.len();
            }

            for service_decl in &descriptor.manifest.provides {
                match self.services.register(plugin_id, service_decl, log) {
                    Ok(()) => services_count += 1,
                    Err(e) => log.record(
                        "host",
                        "WARN",
                        &format!("服务注册失败 {}: {}", plugin_id, e),
                    ),
                }
            }
        }

        let needs_restart: Vec<String> = self
            .sidecars
            .sidecars
            .iter_mut()
            .filter(|(_, info)| info.state == SidecarState::Running)
            .filter_map(|(plugin_id, _)| {
                if let Some(child) = self.sidecars.children.get_mut(plugin_id) {
                    match child.try_wait() {
                        Ok(Some(_)) => {
                            log.record(
                                "host",
                                "WARN",
                                &format!("插件 {} 进程已退出，准备重启", plugin_id),
                            );
                            Some(plugin_id.clone())
                        }
                        Ok(None) => None,
                        Err(_) => None,
                    }
                } else {
                    None
                }
            })
            .collect();
        for plugin_id in &needs_restart {
            self.sidecars.terminate(plugin_id);
            log.record(
                "host",
                "INFO",
                &format!("插件 {} 崩溃进程已清理", plugin_id),
            );
        }

        let mut spawned = Vec::new();
        let mut failed = Vec::new();
        let mut preload_ids: Vec<String> = Vec::new();

        let sorted_plugins = Self::topological_sort(plugins, log);
        for descriptor in &sorted_plugins {
            if !descriptor.enabled || invalid_ids.contains(&descriptor.manifest.id) {
                continue;
            }
            match descriptor.manifest.kind {
                PluginKind::Python | PluginKind::Wasm | PluginKind::Js => {
                    let is_restart = needs_restart.contains(&descriptor.manifest.id);
                    if self.sidecars.channels.contains_key(&descriptor.manifest.id) && !is_restart {
                        let timed_out = self
                            .sidecars
                            .channels
                            .get(&descriptor.manifest.id)
                            .and_then(|channel| channel.consecutive_timeouts.lock().ok())
                            .map(|timeouts| *timeouts >= CONSECUTIVE_TIMEOUT_THRESHOLD)
                            .unwrap_or(false);
                        if timed_out {
                            log.record(
                                "host",
                                "WARN",
                                &format!(
                                    "插件 {} 连续超时超标，kill 后跳过重启",
                                    descriptor.manifest.id
                                ),
                            );
                            self.sidecars.terminate(&descriptor.manifest.id);
                            continue;
                        }
                        continue;
                    }
                    match self.sidecars.spawn(
                        &descriptor.manifest.id,
                        &descriptor.manifest,
                        &descriptor.dir,
                        &placeholder,
                        log,
                    ) {
                        Ok(()) => {
                            spawned.push(descriptor.manifest.id.clone());
                            if is_restart {
                                log.record(
                                    "host",
                                    "INFO",
                                    &format!("插件 {} 崩溃后已重启", descriptor.manifest.id),
                                );
                            }
                        }
                        Err(e) => failed.push((descriptor.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Rust if descriptor.manifest.runtime.is_some() => {
                    let is_restart = needs_restart.contains(&descriptor.manifest.id);
                    if self.sidecars.channels.contains_key(&descriptor.manifest.id) && !is_restart {
                        continue;
                    }
                    match self.sidecars.spawn(
                        &descriptor.manifest.id,
                        &descriptor.manifest,
                        &descriptor.dir,
                        &placeholder,
                        log,
                    ) {
                        Ok(()) => {
                            spawned.push(descriptor.manifest.id.clone());
                            if is_restart {
                                log.record(
                                    "host",
                                    "INFO",
                                    &format!("插件 {} 崩溃后已重启", descriptor.manifest.id),
                                );
                            }
                        }
                        Err(e) => failed.push((descriptor.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Lua => {
                    let script_path = descriptor.dir.join(&descriptor.manifest.script);
                    let probe_dir = data_dir.join("logs");
                    let probe_path = probe_dir.join("lua-probe.ndjson");
                    let _ = std::fs::create_dir_all(&probe_dir);
                    match self
                        .lua
                        .load(&descriptor.manifest.id, &script_path, &probe_path)
                    {
                        Ok(()) => {
                            spawned.push(descriptor.manifest.id.clone());
                            log.record(
                                "host",
                                "INFO",
                                &format!(
                                    "Lua 插件 {} 已装载（{}）",
                                    descriptor.manifest.id,
                                    script_path.display()
                                ),
                            );
                        }
                        Err(e) => failed
                            .push((descriptor.manifest.id.clone(), format!("Lua 加载失败: {e}"))),
                    }
                }
                PluginKind::Rust | PluginKind::Resource => {
                    if descriptor.manifest.runtime.is_none() {
                        log.record("host", "WARN", &format!(
                            "插件 {} 形态 {:?} 未声明 runtime.command，跳过执行（Rust 插件需要 runtime.command 指定入口，Resource 插件不提供可执行进程）",
                            descriptor.manifest.id, descriptor.manifest.kind
                        ));
                    } else {
                        log.record(
                            "host",
                            "INFO",
                            &format!(
                                "插件 {} 形态 {:?} 走宿主内置路径",
                                descriptor.manifest.id, descriptor.manifest.kind
                            ),
                        );
                    }
                }
            }
        }

        for (plugin_id, reason) in invalid {
            failed.push((plugin_id, format!("manifest 校验失败: {reason}")));
        }

        log.record("host", "INFO", &format!(
            "插件装配完成：启动 {} 个，失败 {} 个，提示词 {} 条，解析规则 {} 条，服务 {} 个，UI 条目 {} 个，主题 {} 个",
            spawned.len(), failed.len(), prompts_count, parses_count, services_count, ui_entries_count, themes_count
        ));
        for (plugin_id, reason) in &failed {
            log.record(
                "host",
                "WARN",
                &format!("插件装配失败: {} - {}", plugin_id, reason),
            );
        }

        let warmers: Vec<std::sync::Arc<StdMutex<bool>>> = sorted_plugins
            .iter()
            .filter(|descriptor| {
                descriptor.enabled && !invalid_ids.contains(&descriptor.manifest.id)
            })
            .filter(|descriptor| {
                descriptor
                    .manifest
                    .runtime
                    .as_ref()
                    .is_some_and(|runtime| runtime.preload)
            })
            .filter_map(|descriptor| {
                self.sidecars
                    .channels
                    .get(&descriptor.manifest.id)
                    .map(|channel| {
                        preload_ids.push(descriptor.manifest.id.clone());
                        channel.ready.clone()
                    })
            })
            .collect();
        if !warmers.is_empty() {
            log.record(
                "host",
                "INFO",
                &format!(
                    "后台预热 {} 个 sidecar（异步、不拖慢启动）：{}",
                    warmers.len(),
                    preload_ids.join(", ")
                ),
            );
            use std::thread::Builder;
            let _ = Builder::new()
                .name("yoruprism-preheat".into())
                .spawn(move || {
                    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(30);
                    for ready_flag in &warmers {
                        loop {
                            if std::time::Instant::now() >= deadline {
                                break;
                            }
                            if let Ok(guard) = ready_flag.lock() {
                                if *guard {
                                    break;
                                }
                            } else {
                                eprintln!(
                                    "[plugin_runtime] preheat ready lock poisoned, giving up"
                                );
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

    fn topological_sort(
        plugins: &[PluginDescriptor],
        log: &impl LogStore,
    ) -> Vec<PluginDescriptor> {
        let id_set: HashSet<&str> = plugins
            .iter()
            .map(|descriptor| descriptor.manifest.id.as_str())
            .collect();
        let id_map: HashMap<&str, &PluginDescriptor> = plugins
            .iter()
            .map(|descriptor| (descriptor.manifest.id.as_str(), descriptor))
            .collect();

        let mut in_degree: HashMap<&str, usize> = HashMap::new();
        let mut dependents: HashMap<&str, Vec<&str>> = HashMap::new();
        for id in id_set.iter().copied() {
            in_degree.entry(id).or_insert(0);
        }
        for descriptor in plugins {
            for dependency in &descriptor.manifest.depends {
                if id_set.contains(dependency.id.as_str()) {
                    *in_degree
                        .entry(descriptor.manifest.id.as_str())
                        .or_insert(0) += 1;
                    dependents
                        .entry(dependency.id.as_str())
                        .or_default()
                        .push(descriptor.manifest.id.as_str());
                }
            }
        }

        let mut queue = VecDeque::new();
        for (id, &degree) in &in_degree {
            if degree == 0 {
                queue.push_back(*id);
            }
        }

        let mut sorted: Vec<String> = Vec::new();
        while let Some(id) = queue.pop_front() {
            sorted.push(id.to_string());
            if let Some(dependent_ids) = dependents.get(id) {
                for dependent_id in dependent_ids {
                    if let Some(degree) = in_degree.get_mut(dependent_id) {
                        *degree -= 1;
                        if *degree == 0 {
                            queue.push_back(*dependent_id);
                        }
                    }
                }
            }
        }

        let remaining: Vec<String> = id_set
            .iter()
            .copied()
            .filter(|plugin_id| !sorted.contains(&plugin_id.to_string()))
            .map(|plugin_id| plugin_id.to_string())
            .collect();
        if !remaining.is_empty() {
            log.record(
                "host",
                "WARN",
                &format!("插件依赖环或未知依赖，追加到末尾: {}", remaining.join(", ")),
            );
            sorted.extend(remaining);
        }

        sorted
            .iter()
            .filter_map(|plugin_id| id_map.get(plugin_id.as_str()).copied())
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
                id: id.to_string(),
                name: id.to_string(),
                version: "1.0.0".to_string(),
                description: None,
                author: None,
                icon: None,
                kind: PluginKind::Resource,
                entry: None,
                depends: depends
                    .iter()
                    .map(|dependency| Dependency {
                        id: (*dependency).to_string(),
                        version: None,
                    })
                    .collect(),
                provides: Vec::new(),
                permissions: Vec::new(),
                runtime: None,
                ui: None,
                theme: None,
                subscribes: Vec::new(),
                prompts: Vec::new(),
                parses: Vec::new(),
                content: Vec::new(),
                script: "theme.lua".to_string(),
            },
            dir: PathBuf::new(),
            enabled: true,
        }
    }

    #[test]
    fn topological_sort_places_dependencies_before_dependents() {
        let log = crate::log::LogManager::new("");
        let plugins = vec![
            descriptor("mouse-fx", &["ba-click-fx"]),
            descriptor("ba-click-fx", &[]),
        ];
        let sorted = AssemblyEngine::topological_sort(&plugins, &log);
        let plugin_ids: Vec<&str> = sorted
            .iter()
            .map(|plugin| plugin.manifest.id.as_str())
            .collect();
        assert_eq!(plugin_ids, vec!["ba-click-fx", "mouse-fx"]);
    }
}

#[derive(Default)]
pub struct LuaEngine {
    vms: HashMap<String, std::sync::Mutex<mlua::Lua>>,
}

impl std::fmt::Debug for LuaEngine {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("LuaEngine")
            .field("vms_count", &self.vms.len())
            .finish()
    }
}

impl LuaEngine {
    pub fn has(&self, plugin_id: &str) -> bool {
        self.vms.contains_key(plugin_id)
    }

    pub fn len(&self) -> usize {
        self.vms.len()
    }

    pub fn is_empty(&self) -> bool {
        self.vms.is_empty()
    }

    pub fn unload(&mut self, plugin_id: &str) -> bool {
        self.vms.remove(plugin_id).is_some()
    }

    pub fn load(
        &mut self,
        plugin_id: &str,
        script_path: &std::path::Path,
        probe_path: &std::path::Path,
    ) -> Result<(), String> {
        if self.vms.contains_key(plugin_id) {
            return Ok(());
        }
        let script = std::fs::read_to_string(script_path)
            .map_err(|e| format!("读取 Lua 脚本 {} 失败: {e}", script_path.display()))?;
        let lua = mlua::Lua::new();

        let probe_plugin_id = plugin_id.to_string();
        let probe_file = probe_path.to_path_buf();
        let probe_fn = lua
            .create_function(move |_, args: (String, String, String)| {
                use std::io::Write;
                if let Ok(mut file) = std::fs::OpenOptions::new()
                    .create(true)
                    .append(true)
                    .open(&probe_file)
                {
                    let _ = writeln!(
                        file,
                        "{{\"src\":\"lua-probe\",\"pid\":\"{}\",\"tag\":\"{}\",\"stat\":\"{}\",\"data\":\"{}\"}}",
                        probe_plugin_id, args.0, args.1, args.2
                    );
                }
                Ok(())
            })
            .map_err(|e| format!("Lua 注册 yoruprism_probe 失败: {e}"))?;
        lua.globals()
            .set("yoruprism_probe", probe_fn)
            .map_err(|e| format!("Lua set yoruprism_probe 失败: {e}"))?;

        lua.load(&script)
            .set_name(script_path.to_string_lossy().into_owned())
            .exec()
            .map_err(|e| format!("Lua 脚本执行失败: {e}"))?;

        lua.globals()
            .get::<mlua::Function>("yoruprism_dispatch")
            .map_err(|e| {
                format!(
                    "Lua 插件 {} 缺少 yoruprism_dispatch 导出: {e}",
                    script_path.display()
                )
            })?;

        self.vms
            .insert(plugin_id.to_string(), std::sync::Mutex::new(lua));
        Ok(())
    }

    pub fn dispatch(
        &self,
        plugin_id: &str,
        method: &str,
        params: &crate::json::Value,
        config: &crate::json::Value,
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
            .get("yoruprism_dispatch")
            .map_err(|e| format!("Lua 插件 {plugin_id} 缺少 yoruprism_dispatch: {e}"))?;
        let params_lua =
            value_to_lua(&lua, params).map_err(|e| format!("Lua 转换 params 失败: {e}"))?;
        let config_lua =
            value_to_lua(&lua, config).map_err(|e| format!("Lua 转换 cfg 失败: {e}"))?;
        let result_lua: mlua::Value = dispatch_fn
            .call((method.to_string(), params_lua, config_lua))
            .map_err(|e| format!("Lua 派发 {plugin_id}.{method} 失败: {e}"))?;
        let output = lua_to_value(result_lua)
            .map_err(|e| format!("Lua 返回转换失败 {plugin_id}.{method}: {e}"))?;
        if matches!(output, crate::json::Value::Null) {
            return Ok(crate::json::Value::Null);
        }
        Ok(output)
    }
}

/// crate::json::Value → mlua::Value。
fn value_to_lua(lua: &mlua::Lua, value: &crate::json::Value) -> mlua::Result<mlua::Value> {
    Ok(match value {
        crate::json::Value::Null => mlua::Value::Nil,
        crate::json::Value::Bool(flag) => mlua::Value::Boolean(*flag),
        crate::json::Value::Num(number) => mlua::Value::Number(*number),
        crate::json::Value::Str(text) => mlua::Value::String(lua.create_string(text.as_bytes())?),
        crate::json::Value::Arr(items) => {
            let table = lua.create_table()?;
            for (index, item) in items.iter().enumerate() {
                table.raw_set(index + 1, value_to_lua(lua, item)?)?;
            }
            mlua::Value::Table(table)
        }
        crate::json::Value::Obj(fields) => {
            let table = lua.create_table()?;
            for (key, field_value) in fields {
                table.raw_set(key.as_str(), value_to_lua(lua, field_value)?)?;
            }
            mlua::Value::Table(table)
        }
    })
}

fn lua_to_value(value: mlua::Value) -> mlua::Result<crate::json::Value> {
    Ok(match value {
        mlua::Value::Nil => crate::json::Value::Null,
        mlua::Value::Boolean(flag) => crate::json::Value::Bool(flag),
        mlua::Value::Integer(index) => crate::json::Value::Num(index as f64),
        mlua::Value::Number(number) => crate::json::Value::Num(number),
        mlua::Value::String(text) => crate::json::Value::Str(text.to_str()?.to_string()),
        mlua::Value::Table(table) => {
            let mut array: Vec<crate::json::Value> = Vec::new();
            let mut fields: Vec<(String, crate::json::Value)> = Vec::new();
            for pair in table.pairs::<mlua::Value, mlua::Value>() {
                let (key, item) = pair?;
                let converted = lua_to_value(item)?;
                match key {
                    mlua::Value::Integer(index) if index >= 1 => {
                        let index = index as usize;
                        if index > array.len() {
                            array.resize(index - 1, crate::json::Value::Null);
                        }
                        if index == array.len() + 1 {
                            array.push(converted);
                        } else if index <= array.len() {
                            array[index - 1] = converted;
                        }
                    }
                    mlua::Value::String(text) => {
                        fields.push((text.to_str()?.to_string(), converted));
                    }
                    other => {
                        fields.push((format!("{other:?}"), converted));
                    }
                }
            }
            if fields.is_empty() && !array.is_empty() {
                crate::json::Value::Arr(array)
            } else {
                crate::json::Value::Obj(fields)
            }
        }
        mlua::Value::Error(error) => return Err(*error),
        _ => crate::json::Value::Null,
    })
}

fn which_exec(name: &str) -> Option<String> {
    let probe_output = Command::new(if cfg!(target_os = "windows") {
        "where"
    } else {
        "which"
    })
    .arg(name)
    .stdout(Stdio::piped())
    .stderr(Stdio::null())
    .output()
    .ok();
    if let Some(output) = probe_output {
        if output.status.success() {
            let path = String::from_utf8_lossy(&output.stdout)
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

fn manual_which(name: &str) -> Option<String> {
    let extensions: Vec<String> = if cfg!(target_os = "windows") {
        let mut extensions: Vec<String> = std::env::var("PATHEXT")
            .unwrap_or_else(|_| ".COM;.EXE;.BAT;.CMD".into())
            .split(';')
            .filter(|ext| !ext.is_empty())
            .map(|ext| ext.to_string())
            .collect();
        extensions.push(String::new());
        extensions
    } else {
        vec![String::new()]
    };
    let paths = std::env::var_os("PATH")?;
    for dir in std::env::split_paths(&paths) {
        for ext in &extensions {
            let candidate = dir.join(format!("{name}{ext}"));
            if candidate.is_file() {
                return Some(candidate.to_string_lossy().into_owned());
            }
        }
    }
    None
}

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
        let mut registry = ParserRegistry::new();
        registry.register("ai-diary", &rule("diary_block"));
        registry.register("ai-diary", &rule("diary_block"));
        registry.register("ai-diary", &rule("diary_block"));
        assert_eq!(
            registry.list().len(),
            1,
            "同 id 规则重复注册必须覆盖而非追加"
        );
        registry.register("ai-diary", &rule("other"));
        registry.register("persona-state", &rule("diary_block"));
        assert_eq!(registry.list().len(), 3);
        registry.unregister_prefix("ai-diary");
        assert_eq!(registry.list().len(), 1);
        assert_eq!(registry.list()[0].plugin_id, "persona-state");
    }
}
