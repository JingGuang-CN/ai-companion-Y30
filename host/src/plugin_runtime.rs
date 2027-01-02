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
pub enum PluginKind {
    Rust,
    Python,
    Js,
    Wasm,
    Resource,
    Lua,
}

impl Default for PluginKind {
    fn default() -> Self {
        Self::Python
    }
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
    pub fn from_value(v: &crate::json::Value) -> Result<Self, String> {
        let get_str = |k: &str| -> String {
            v.get(k)
                .and_then(|x| x.as_str())
                .unwrap_or_default()
                .to_string()
        };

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

        let depends = match v.get("depends") {
            Some(Value::Arr(items)) => items
                .iter()
                .map(|i| match i {
                    Value::Str(s) => Dependency {
                        id: s.clone(),
                        version: None,
                    },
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
                        Dependency {
                            id: dep_id,
                            version,
                        }
                    }
                    _ => Dependency {
                        id: "".to_string(),
                        version: None,
                    },
                })
                .filter(|d| !d.id.is_empty())
                .collect(),
            Some(Value::Str(s)) => vec![Dependency {
                id: s.clone(),
                version: None,
            }],
            _ => vec![],
        };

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
                let env = match fields.iter().find(|(k, _)| k == "env").map(|(_, v)| v) {
                    Some(Value::Obj(kv)) => kv
                        .iter()
                        .filter_map(|(k, v)| v.as_str().map(|vs| (k.clone(), vs.to_string())))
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
                            .unwrap_or_default();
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
                            .unwrap_or_default();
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
                            .unwrap_or_default();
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
                let entries = match fields.iter().find(|(k, _)| k == "entries").map(|(_, v)| v) {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|i| {
                            if let Value::Obj(f) = i {
                                let eid = f
                                    .iter()
                                    .find(|(k, _)| k == "id")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let eslot = f
                                    .iter()
                                    .find(|(k, _)| k == "slot")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let eorder =
                                    f.iter()
                                        .find(|(k, _)| k == "order")
                                        .and_then(|(_, v)| v.as_u64())
                                        .unwrap_or(0) as i32;
                                let ekind = f
                                    .iter()
                                    .find(|(k, _)| k == "kind")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let etitle = f
                                    .iter()
                                    .find(|(k, _)| k == "title")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let eservice = f
                                    .iter()
                                    .find(|(k, _)| k == "service")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let emethod = f
                                    .iter()
                                    .find(|(k, _)| k == "method")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let erenderer = f
                                    .iter()
                                    .find(|(k, _)| k == "renderer")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let esource = f
                                    .iter()
                                    .find(|(k, _)| k == "source")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string());
                                let eicon = f
                                    .iter()
                                    .find(|(k, _)| k == "icon")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string());
                                Some(UiEntryDecl {
                                    id: eid,
                                    slot: eslot,
                                    order: eorder,
                                    kind: ekind,
                                    title: etitle,
                                    service: eservice,
                                    method: emethod,
                                    renderer: erenderer,
                                    source: esource,
                                    icon: eicon,
                                })
                            } else {
                                None
                            }
                        })
                        .collect(),
                    _ => vec![],
                };
                let overlays = match fields.iter().find(|(k, _)| k == "overlays").map(|(_, v)| v) {
                    Some(Value::Arr(items)) => items
                        .iter()
                        .filter_map(|i| {
                            if let Value::Obj(f) = i {
                                let oid = f
                                    .iter()
                                    .find(|(k, _)| k == "id")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let oslot = f
                                    .iter()
                                    .find(|(k, _)| k == "slot")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let otitle = f
                                    .iter()
                                    .find(|(k, _)| k == "title")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let ocontent = f
                                    .iter()
                                    .find(|(k, _)| k == "content")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let orenderer = f
                                    .iter()
                                    .find(|(k, _)| k == "renderer")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                let osource = f
                                    .iter()
                                    .find(|(k, _)| k == "source")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string());
                                Some(OverlayDecl {
                                    id: oid,
                                    slot: oslot,
                                    title: otitle,
                                    content: ocontent,
                                    renderer: orenderer,
                                    source: osource,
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
                if let Some(Value::Obj(mode_fields)) =
                    fields.iter().find(|(k, _)| k == "tokens").map(|(_, v)| v)
                {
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

        let permissions = match v.get("permissions") {
            Some(Value::Arr(items)) => items
                .iter()
                .filter_map(|i| {
                    if let Value::Str(s) = i {
                        Some(Permission::UiSlot { slot: s.clone() })
                    } else if let Value::Obj(fields) = i {
                        let ptype = fields
                            .iter()
                            .find(|(k, _)| k == "type")
                            .and_then(|(_, v)| v.as_str())
                            .unwrap_or("");
                        match ptype {
                            "read_path" => {
                                let path = fields
                                    .iter()
                                    .find(|(k, _)| k == "path")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                Some(Permission::ReadPath { path })
                            }
                            "write_path" => {
                                let path = fields
                                    .iter()
                                    .find(|(k, _)| k == "path")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                Some(Permission::WritePath { path })
                            }
                            "network" => Some(Permission::Network),
                            "secret" => {
                                let name = fields
                                    .iter()
                                    .find(|(k, _)| k == "name")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                Some(Permission::Secret { name })
                            }
                            "service" => {
                                let name = fields
                                    .iter()
                                    .find(|(k, _)| k == "name")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                Some(Permission::Service { name })
                            }
                            "ui_slot" => {
                                let slot = fields
                                    .iter()
                                    .find(|(k, _)| k == "slot")
                                    .and_then(|(_, v)| v.as_str())
                                    .map(|s| s.to_string())
                                    .unwrap_or_default();
                                Some(Permission::UiSlot { slot })
                            }
                            "filesystem" => {
                                let scope = fields
                                    .iter()
                                    .find(|(k, _)| k == "scope")
                                    .and_then(|(_, v)| v.as_str())
                                    .unwrap_or("");
                                match scope {
                                    "plugin" => Some(Permission::ReadPath {
                                        path: format!("[{}/**]", id),
                                    }),
                                    "data" => Some(Permission::ReadPath {
                                        path: format!(
                                            "[{}/**]",
                                            v.get("data_dir")
                                                .and_then(|x| x.as_str())
                                                .unwrap_or("data")
                                        ),
                                    }),
                                    _ => Some(Permission::Network),
                                }
                            }
                            "process" => {
                                let scope = fields
                                    .iter()
                                    .find(|(k, _)| k == "scope")
                                    .and_then(|(_, v)| v.as_str())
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
            description: v
                .get("description")
                .and_then(|x| x.as_str())
                .map(|s| s.to_string()),
            author: v
                .get("author")
                .and_then(|x| x.as_str())
                .map(|s| s.to_string()),
            icon: v
                .get("icon")
                .and_then(|x| x.as_str())
                .map(|s| s.to_string()),
            kind,
            entry: v
                .get("entry")
                .and_then(|x| x.as_str())
                .map(|s| s.to_string()),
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
            script: v
                .get("script")
                .and_then(|x| x.as_str())
                .unwrap_or("theme.lua")
                .to_string(),
        })
    }

    pub fn from_file(path: &Path) -> Result<Self, String> {
        let content = std::fs::read_to_string(path)
            .map_err(|e| format!("读取 manifest 失败 {}: {e}", path.display()))?;
        let v = crate::json::parse(&content)
            .map_err(|e| format!("manifest JSON 解析失败 {}: {e}", path.display()))?;
        Self::from_value(&v)
    }
}

pub const KNOWN_UI_SLOTS: &[&str] = &["background", "float", "effects"];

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
            .and_then(|r| r.command.as_deref())
            .map_or(false, |c| !c.trim().is_empty());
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
        let mut ctx = Self {
            data_dir: data_dir.into(),
            resources: HashMap::new(),
        };
        ctx.auto_discover_runtimes();
        ctx
    }

    fn auto_discover_runtimes(&mut self) {
        let py_probe = ["python", "python3"].iter().find_map(|&n| which_exec(n));
        if let Some(path) = py_probe {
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

    pub fn insert_resource(&mut self, id: impl Into<String>, rt: ResolvedRuntime) {
        self.resources.insert(id.into(), rt);
    }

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
        let mut result = String::new();
        let chars: Vec<char> = text.chars().collect();
        let mut i = 0;
        while i < chars.len() {
            if chars[i] == '{' {
                if let Some(end) = chars[i..].iter().position(|&c| c == '}') {
                    let end = i + end + 1;
                    let inner: String = chars[i + 1..end - 1].iter().collect();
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
        decl: &ServiceDecl,
        log: &impl LogStore,
    ) -> Result<(), String> {
        if self.services.iter().any(|s| s.name == decl.name) {
            let msg = format!(
                "service '{}' 已由插件 '{}' 注册，插件 '{}' 的重名注册被拒绝",
                decl.name,
                self.services
                    .iter()
                    .find(|s| s.name == decl.name)
                    .map(|s| &s.plugin_id)
                    .unwrap_or(&String::new()),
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
        self.services
            .iter()
            .filter(|s| s.plugin_id == plugin_id)
            .collect()
    }

    pub fn list_all(&self) -> Vec<&ServiceEntry> {
        self.services.iter().collect()
    }

    pub fn resolve(&self, name: &str) -> Option<&ServiceEntry> {
        self.services.iter().find(|s| s.name == name)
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
        let tags = f("tags")
            .and_then(|v| match v {
                crate::json::Value::Arr(items) => Some(
                    items
                        .iter()
                        .filter_map(|i| i.as_str().map(|s| s.to_string()))
                        .collect(),
                ),
                _ => None,
            })
            .unwrap_or_default();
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
            (
                "plugin_id".into(),
                crate::json::Value::Str(e.plugin_id.clone()),
            ),
            ("id".into(), crate::json::Value::Str(e.id.clone())),
            ("name".into(), crate::json::Value::Str(e.name.clone())),
            (
                "kind".into(),
                crate::json::Value::Str(Self::kind_to_str(&e.kind).to_string()),
            ),
            ("content".into(), crate::json::Value::Str(e.content.clone())),
            (
                "tags".into(),
                crate::json::Value::Arr(
                    e.tags
                        .iter()
                        .map(|s| crate::json::Value::Str(s.clone()))
                        .collect(),
                ),
            ),
            ("enabled".into(), crate::json::Value::Bool(e.enabled)),
            ("readonly".into(), crate::json::Value::Bool(e.readonly)),
            (
                "created_at".into(),
                crate::json::Value::Num(e.created_at as f64),
            ),
        ])
    }

    fn backup_to_value(b: &PromptBackup) -> crate::json::Value {
        crate::json::Value::Obj(vec![
            (
                "backup_id".into(),
                crate::json::Value::Num(b.backup_id as f64),
            ),
            ("entry".into(), Self::entry_to_value(&b.entry)),
            (
                "created_at".into(),
                crate::json::Value::Num(b.created_at as f64),
            ),
        ])
    }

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

    pub fn save(&self, data_dir: &Path) -> Result<(), String> {
        use std::io::Write as _;
        let p = data_dir.join("prompts.json");
        let obj = crate::json::Value::Obj(vec![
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
        let mut raw = crate::json::to_string(&obj);
        raw.push('\n');
        let tmp = data_dir.join("prompts.json.tmp");
        let mut f =
            std::fs::File::create(&tmp).map_err(|e| format!("prompts write create: {e}"))?;
        f.write_all(raw.as_bytes())
            .map_err(|e| format!("prompts write: {e}"))?;
        f.flush().map_err(|e| format!("prompts flush: {e}"))?;
        std::fs::rename(&tmp, &p).map_err(|e| format!("prompts rename: {e}"))?;
        Ok(())
    }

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

    pub fn set_plugin_prompts(
        &mut self,
        plugin_id: &str,
        prompt_defs: &[ManifestPrompt],
        plugin_dir: &Path,
        placeholder: &PlaceholderContext,
    ) {
        let prefix = format!("{plugin_id}.");
        self.prompts.retain(|p| !p.id.starts_with(&prefix));
        self.entries.retain(|p| p.plugin_id != plugin_id);
        self.factory_entries.retain(|p| !p.id.starts_with(&prefix));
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
        self.entries
            .iter()
            .filter(|p| p.enabled)
            .chain(self.prompts.iter().filter(|p| p.enabled))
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
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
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

    pub fn update(
        &mut self,
        id: &str,
        name: &str,
        content: &str,
        tags: Vec<String>,
    ) -> Result<(), String> {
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

    pub fn remove(&mut self, id: &str) -> Result<(), String> {
        if let Some(pos) = self.entries.iter().position(|p| p.id == id && !p.readonly) {
            let entry = self.entries.remove(pos);
            self.push_backup(&entry);
            Ok(())
        } else {
            Err(format!("提示词不存在或不可删除：{id}"))
        }
    }

    pub fn toggle(&mut self, id: &str) -> Result<bool, String> {
        if let Some(pos) = self.entries.iter().position(|p| p.id == id && !p.readonly) {
            let entry = self.entries.get_mut(pos).unwrap();
            entry.enabled = !entry.enabled;
            Ok(entry.enabled)
        } else {
            Err(format!("提示词不存在：{id}"))
        }
    }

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

    pub fn delete_backup(&mut self, backup_id: u64) -> Result<(), String> {
        if let Some(pos) = self.backups.iter().position(|b| b.backup_id == backup_id) {
            self.backups.remove(pos);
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
            .find(|p| p.id == id)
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
        let now = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_secs())
            .unwrap_or(0);
        let bid = self.next_backup_id;
        self.next_backup_id += 1;
        self.backups.push(PromptBackup {
            backup_id: bid,
            entry: entry.clone(),
            created_at: now,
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

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.items
            .retain(|e| e.plugin_id != prefix && !e.id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&ContentEntry> {
        self.items.iter().collect()
    }

    pub fn for_anchor(&self, anchor: &str) -> Vec<&ContentEntry> {
        let mut v: Vec<&ContentEntry> = self.items.iter().filter(|e| e.anchor == anchor).collect();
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
        for sub in subscribes {
            self.subscriptions.push(EventSubscription {
                plugin_id: plugin_id.to_string(),
                topic: sub.topic.clone(),
                method: sub.method.clone(),
            });
        }
    }

    pub fn unregister_prefix(&mut self, prefix: &str) {
        self.subscriptions
            .retain(|s| !s.plugin_id.starts_with(prefix));
    }

    pub fn list(&self) -> Vec<&EventSubscription> {
        self.subscriptions.iter().collect()
    }

    pub fn match_topic(&self, topic: &str) -> Vec<&EventSubscription> {
        self.subscriptions
            .iter()
            .filter(|s| {
                if s.topic == topic {
                    return true;
                }
                if s.topic.ends_with(":*") {
                    let prefix = &s.topic[..s.topic.len() - 1];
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
        if let Some(existing) = self.nodes.iter().find(|n| {
            n.plugin_id == plugin_id && n.parent_selector == parent_selector && n.content == content
        }) {
            return existing.token.clone();
        }
        let token = format!(
            "hook-{}-{}",
            plugin_id,
            uuid_v4_hash(plugin_id, element_type, parent_selector, content)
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
        self.nodes.retain(|n| n.plugin_id != plugin_id);
    }

    pub fn unregister_token(&mut self, token: &str) -> bool {
        let before = self.nodes.len();
        self.nodes.retain(|n| n.token != token);
        self.nodes.len() < before
    }
}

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
        decl: &UiThemeDecl,
        placeholder: &PlaceholderContext,
        plugin_dir: &Path,
        log: &impl LogStore,
    ) -> Result<(), String> {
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
        if let Some(conflict) = self
            .themes
            .iter()
            .find(|t| t.layer == layer && t.order == order)
        {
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
        for perm in &manifest.permissions {
            match perm {
                Permission::Secret { name } => {
                    log.record(
                        "host",
                        "WARN",
                        &format!(
                            "插件 {} 声明 Secret 权限: {}（当前未做强制校验）",
                            plugin_id, name
                        ),
                    );
                }
                _ => {}
            }
        }
        let allowed = allowed_slots(manifest);
        for perm in &manifest.permissions {
            if let Permission::UiSlot { slot } = perm {
                if !allowed.contains(slot) {
                    log.record(
                        "host",
                        "WARN",
                        &format!("插件 {} 声明未知 UI Slot: {}", plugin_id, slot),
                    );
                }
            }
        }

        let rt = manifest
            .runtime
            .as_ref()
            .ok_or_else(|| format!("插件 {} 缺少 runtime 声明", plugin_id))?;

        let command = match &rt.command {
            Some(cmd) => placeholder.resolve(cmd, Some(&plugin_dir.to_path_buf())),
            None => return Err(format!("插件 {} runtime.command 不能为空", plugin_id)),
        };
        let args: Vec<String> = rt
            .args
            .iter()
            .map(|a| placeholder.resolve(a, Some(&plugin_dir.to_path_buf())))
            .collect();
        let env: HashMap<String, String> = rt
            .env
            .iter()
            .map(|(k, v)| {
                (
                    k.clone(),
                    placeholder.resolve(v, Some(&plugin_dir.to_path_buf())),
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
                        .map(|a| a.replace(' ', "\\ "))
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
                log.record(
                    "host",
                    "ERROR",
                    &format!("启动插件 Sidecar 失败: {} - {}", plugin_id, e),
                );
                return Err(format!("启动插件失败: {}", e));
            }
        };

        let plugin_id = plugin_id.to_string();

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
        let host_cmds_arc: Arc<StdMutex<VecDeque<String>>> =
            Arc::new(StdMutex::new(VecDeque::new()));
        let ready_arc: Arc<StdMutex<bool>> = Arc::new(StdMutex::new(false));
        let ready_clone = ready_arc.clone();
        let host_cmds_clone = host_cmds_arc.clone();
        thread::spawn(move || {
            let reader = std::io::BufReader::new(stdout);
            for line in reader.lines() {
                match line {
                    Ok(l) => {
                        let is_ready = crate::json::parse(&l)
                            .map(|v| {
                                v.get("method").and_then(|m| m.as_str()) == Some("plugin.ready")
                            })
                            .unwrap_or(false);
                        if is_ready {
                            if let Ok(mut r) = ready_clone.lock() {
                                *r = true;
                            }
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

        let child_stdin = child.stdin.take().unwrap();
        let (stdin_tx, stdin_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();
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

        self.children.insert(plugin_id.clone(), child);

        self.channels.insert(
            plugin_id.clone(),
            SidecarChannel {
                stdin_tx: Some(stdin_tx),
                receiver: rx_arc.clone(),
                host_cmds: host_cmds_arc,
                pending_id: Arc::new(StdMutex::new(None)),
                last_response: Arc::new(StdMutex::new(None)),
                exit_code: Arc::new(StdMutex::new(None)),
                ready: ready_arc,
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
                }
                Err(_) => {}
            }
            if std::time::Instant::now() >= deadline {
                return false;
            }
            std::thread::sleep(std::time::Duration::from_millis(10));
        }
    }

    pub fn notify(&self, plugin_id: &str, request_json: &str) {
        if let Some(ch) = self.channels.get(plugin_id) {
            if let Some(tx) = &ch.stdin_tx {
                let _ = tx.send(request_json.to_string());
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

        let req_id: Option<u64> = serde_json_from_str(request_json)
            .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
            .and_then(|id| id.as_u64());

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

        stdin_tx
            .send(request_json.to_string())
            .map_err(|e| format!("发送请求失败: {}", e))?;

        let target_id = req_id;
        let deadline =
            std::time::Instant::now() + std::time::Duration::from_secs(RPC_RESPONSE_TIMEOUT_SECS);
        loop {
            {
                let guard = match channel.receiver.lock() {
                    Ok(g) => g,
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
                        let line_id: Option<u64> = serde_json_from_str(&trimmed)
                            .and_then(|v| v.get("id").cloned().or(v.get("request_id").cloned()))
                            .and_then(|id| id.as_u64());
                        if line_id == target_id {
                            let mut resp = match channel.last_response.lock() {
                                Ok(g) => g,
                                Err(e) => {
                                    eprintln!(
                                        "[plugin_runtime] last_response lock poisoned: {}",
                                        e
                                    );
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *resp = Some(trimmed.clone());
                            if let Ok(mut cnt) = channel.consecutive_timeouts.lock() {
                                *cnt = 0;
                            }
                            return Ok(trimmed);
                        }
                        if target_id.is_none() {
                            let mut resp = match channel.last_response.lock() {
                                Ok(g) => g,
                                Err(e) => {
                                    eprintln!(
                                        "[plugin_runtime] last_response lock poisoned: {}",
                                        e
                                    );
                                    return Err(format!("last_response 锁被毒化: {}", e));
                                }
                            };
                            *resp = Some(trimmed.clone());
                            if let Ok(mut cnt) = channel.consecutive_timeouts.lock() {
                                *cnt = 0;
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
            let mut cnt = match channel.consecutive_timeouts.lock() {
                Ok(g) => g,
                Err(e) => {
                    eprintln!("[plugin_runtime] consecutive_timeouts lock poisoned: {}", e);
                    return Err(format!("consecutive_timeouts 锁被毒化: {}", e));
                }
            };
            *cnt += 1;
            let c = *cnt;
            eprintln!(
                "[plugin_runtime] 插件 {} RPC 超时（连续第 {} 次），{}/{} 次后熔断",
                plugin_id, c, c, CONSECUTIVE_TIMEOUT_THRESHOLD
            );
            if c >= CONSECUTIVE_TIMEOUT_THRESHOLD {
                eprintln!(
                    "[plugin_runtime] 插件 {} 连续超时 {} 次，待熔断（assemble 阶段 kill）",
                    plugin_id, c
                );
                drop(cnt);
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

fn serde_json_from_str(s: &str) -> Option<HashMap<String, Value>> {
    use crate::json::{parse, Value};
    parse(s).ok().and_then(|v| {
        if let Value::Obj(fields) = v {
            Some(fields.into_iter().map(|(k, v)| (k, v)).collect())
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
        for d in plugins.iter().filter(|d| d.enabled) {
            let errs = validate_manifest(&d.manifest);
            if !errs.is_empty() {
                let joined = errs.join("；");
                log.record(
                    "host",
                    "ERROR",
                    &format!("插件 {} manifest 校验失败: {}", d.manifest.id, joined),
                );
                invalid.push((d.manifest.id.clone(), joined));
            }
        }
        let invalid_ids: HashSet<String> = invalid.iter().map(|(id, _)| id.clone()).collect();

        let enabled_ids: HashSet<&str> = plugins
            .iter()
            .filter(|d| {
                d.enabled
                    && d.manifest.kind != PluginKind::Resource
                    && !invalid_ids.contains(&d.manifest.id)
            })
            .map(|d| d.manifest.id.as_str())
            .collect();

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
                let env: HashMap<String, String> = rt
                    .env
                    .iter()
                    .map(|(k, v)| (k.clone(), placeholder.resolve(v, Some(&d.dir))))
                    .collect();
                placeholder
                    .insert_resource(d.manifest.id.clone(), ResolvedRuntime { command, env });
            }
        }

        {
            let enabled_map: HashMap<&str, &str> = plugins
                .iter()
                .filter(|d| d.enabled)
                .map(|d| (d.manifest.id.as_str(), d.manifest.version.as_str()))
                .collect();
            for d in plugins.iter().filter(|d| d.enabled) {
                for dep in &d.manifest.depends {
                    match enabled_map.get(dep.id.as_str()) {
                        None => log.record(
                            "host",
                            "WARN",
                            &format!(
                                "插件 {} 依赖的 {} 未启用或未安装，可能出现能力缺失",
                                d.manifest.id, dep.id
                            ),
                        ),
                        Some(installed) => {
                            if let Some(req) = &dep.version {
                                let is_exact = !req.contains(['<', '>', '^', '~', '*']);
                                if is_exact && !req.is_empty() && req != installed {
                                    log.record(
                                        "host",
                                        "WARN",
                                        &format!(
                                            "插件 {} 要求 {} 版本 {}，已装 {}",
                                            d.manifest.id, dep.id, req, installed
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

        for d in plugins {
            let id = &d.manifest.id;

            if !d.enabled || invalid_ids.contains(id) {
                continue;
            }

            if let Some(theme_decl) = &d.manifest.theme {
                match self
                    .ui
                    .register_theme(id, theme_decl, &placeholder, &d.dir, log)
                {
                    Ok(()) => themes_count += 1,
                    Err(e) => log.record("host", "WARN", &format!("注册主题失败 {}: {}", id, e)),
                }
            }

            if !d.manifest.content.is_empty() {
                self.content.register(id, &d.manifest.content);
            }

            for rule in &d.manifest.parses {
                self.parsers.register(id, rule);
                parses_count += 1;
            }

            self.events.register(id, &d.manifest.subscribes);

            if let Some(ui_decl) = &d.manifest.ui {
                self.ui.register_entries(id, ui_decl, &d.dir);
                ui_entries_count += ui_decl.entries.len();
                self.ui
                    .register_overlays(id, &ui_decl.overlays, &placeholder, &d.dir);
            }

            if !d.manifest.prompts.is_empty() {
                self.prompts
                    .set_plugin_prompts(id, &d.manifest.prompts, &d.dir, &placeholder);
                prompts_count += d.manifest.prompts.len();
            }

            for decl in &d.manifest.provides {
                match self.services.register(id, decl, log) {
                    Ok(()) => services_count += 1,
                    Err(e) => log.record("host", "WARN", &format!("服务注册失败 {}: {}", id, e)),
                }
            }
        }

        let needs_restart: Vec<String> = self
            .sidecars
            .sidecars
            .iter_mut()
            .filter(|(_, info)| info.state == SidecarState::Running)
            .filter_map(|(id, _)| {
                if let Some(child) = self.sidecars.children.get_mut(id) {
                    match child.try_wait() {
                        Ok(Some(_)) => {
                            log.record(
                                "host",
                                "WARN",
                                &format!("插件 {} 进程已退出，准备重启", id),
                            );
                            Some(id.clone())
                        }
                        Ok(None) => None,
                        Err(_) => None,
                    }
                } else {
                    None
                }
            })
            .collect();
        for pid in &needs_restart {
            self.sidecars.terminate(pid);
            log.record("host", "INFO", &format!("插件 {} 崩溃进程已清理", pid));
        }

        let mut spawned = Vec::new();
        let mut failed = Vec::new();
        let mut preload_ids: Vec<String> = Vec::new();

        let sorted_plugins = Self::topological_sort(plugins, log);
        for d in &sorted_plugins {
            if !d.enabled || invalid_ids.contains(&d.manifest.id) {
                continue;
            }
            match d.manifest.kind {
                PluginKind::Python | PluginKind::Wasm | PluginKind::Js => {
                    let is_restart = needs_restart.contains(&d.manifest.id);
                    if self.sidecars.channels.contains_key(&d.manifest.id) && !is_restart {
                        let over = self
                            .sidecars
                            .channels
                            .get(&d.manifest.id)
                            .and_then(|ch| ch.consecutive_timeouts.lock().ok())
                            .map(|cnt| *cnt >= CONSECUTIVE_TIMEOUT_THRESHOLD)
                            .unwrap_or(false);
                        if over {
                            log.record(
                                "host",
                                "WARN",
                                &format!("插件 {} 连续超时超标，kill 后跳过重启", d.manifest.id),
                            );
                            self.sidecars.terminate(&d.manifest.id);
                            continue;
                        }
                        continue;
                    }
                    match self.sidecars.spawn(
                        &d.manifest.id,
                        &d.manifest,
                        &d.dir,
                        &placeholder,
                        log,
                    ) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            if is_restart {
                                log.record(
                                    "host",
                                    "INFO",
                                    &format!("插件 {} 崩溃后已重启", d.manifest.id),
                                );
                            }
                        }
                        Err(e) => failed.push((d.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Rust if d.manifest.runtime.is_some() => {
                    let is_restart = needs_restart.contains(&d.manifest.id);
                    if self.sidecars.channels.contains_key(&d.manifest.id) && !is_restart {
                        continue;
                    }
                    match self.sidecars.spawn(
                        &d.manifest.id,
                        &d.manifest,
                        &d.dir,
                        &placeholder,
                        log,
                    ) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            if is_restart {
                                log.record(
                                    "host",
                                    "INFO",
                                    &format!("插件 {} 崩溃后已重启", d.manifest.id),
                                );
                            }
                        }
                        Err(e) => failed.push((d.manifest.id.clone(), e)),
                    }
                }
                PluginKind::Lua => {
                    let script_path = d.dir.join(&d.manifest.script);
                    let probe_dir = data_dir.join("logs");
                    let probe_path = probe_dir.join("lua-probe.ndjson");
                    let _ = std::fs::create_dir_all(&probe_dir);
                    match self.lua.load(&d.manifest.id, &script_path, &probe_path) {
                        Ok(()) => {
                            spawned.push(d.manifest.id.clone());
                            log.record(
                                "host",
                                "INFO",
                                &format!(
                                    "Lua 插件 {} 已装载（{}）",
                                    d.manifest.id,
                                    script_path.display()
                                ),
                            );
                        }
                        Err(e) => {
                            failed.push((d.manifest.id.clone(), format!("Lua 加载失败: {e}")))
                        }
                    }
                }
                PluginKind::Rust | PluginKind::Resource => {
                    if d.manifest.runtime.is_none() {
                        log.record("host", "WARN", &format!(
                            "插件 {} 形态 {:?} 未声明 runtime.command，跳过执行（Rust 插件需要 runtime.command 指定入口，Resource 插件不提供可执行进程）",
                            d.manifest.id, d.manifest.kind
                        ));
                    } else {
                        log.record(
                            "host",
                            "INFO",
                            &format!(
                                "插件 {} 形态 {:?} 走宿主内置路径",
                                d.manifest.id, d.manifest.kind
                            ),
                        );
                    }
                }
            }
        }

        for (pid, reason) in invalid {
            failed.push((pid, format!("manifest 校验失败: {reason}")));
        }

        log.record("host", "INFO", &format!(
            "插件装配完成：启动 {} 个，失败 {} 个，提示词 {} 条，解析规则 {} 条，服务 {} 个，UI 条目 {} 个，主题 {} 个",
            spawned.len(), failed.len(), prompts_count, parses_count, services_count, ui_entries_count, themes_count
        ));
        for (pid, reason) in &failed {
            log.record(
                "host",
                "WARN",
                &format!("插件装配失败: {} - {}", pid, reason),
            );
        }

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
                    for ready in &warmers {
                        loop {
                            if std::time::Instant::now() >= deadline {
                                break;
                            }
                            if let Ok(g) = ready.lock() {
                                if *g {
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
        let id_set: HashSet<&str> = plugins.iter().map(|d| d.manifest.id.as_str()).collect();
        let id_map: HashMap<&str, &PluginDescriptor> = plugins
            .iter()
            .map(|d| (d.manifest.id.as_str(), d))
            .collect();

        let mut in_degree: HashMap<&str, usize> = HashMap::new();
        let mut dependents: HashMap<&str, Vec<&str>> = HashMap::new();
        for id in id_set.iter().copied() {
            in_degree.entry(id).or_insert(0);
        }
        for d in plugins {
            for dep in &d.manifest.depends {
                if id_set.contains(dep.id.as_str()) {
                    *in_degree.entry(d.manifest.id.as_str()).or_insert(0) += 1;
                    dependents
                        .entry(dep.id.as_str())
                        .or_default()
                        .push(d.manifest.id.as_str());
                }
            }
        }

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

        let remaining: Vec<String> = id_set
            .iter()
            .copied()
            .filter(|id| !sorted.contains(&id.to_string()))
            .map(|s| s.to_string())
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
                    .map(|dep| Dependency {
                        id: (*dep).to_string(),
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
        let ids: Vec<&str> = sorted
            .iter()
            .map(|plugin| plugin.manifest.id.as_str())
            .collect();
        assert_eq!(ids, vec!["ba-click-fx", "mouse-fx"]);
    }
}

pub struct LuaEngine {
    vms: HashMap<String, std::sync::Mutex<mlua::Lua>>,
}

impl Default for LuaEngine {
    fn default() -> Self {
        Self {
            vms: HashMap::new(),
        }
    }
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
        let src = std::fs::read_to_string(script_path)
            .map_err(|e| format!("读取 Lua 脚本 {} 失败: {e}", script_path.display()))?;
        let lua = mlua::Lua::new();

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
            .map_err(|e| format!("Lua 注册 yoruprism_probe 失败: {e}"))?;
        lua.globals()
            .set("yoruprism_probe", probe_fn)
            .map_err(|e| format!("Lua set yoruprism_probe 失败: {e}"))?;

        lua.load(&src)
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
            .get("yoruprism_dispatch")
            .map_err(|e| format!("Lua 插件 {plugin_id} 缺少 yoruprism_dispatch: {e}"))?;
        let params_l =
            value_to_lua(&lua, params).map_err(|e| format!("Lua 转换 params 失败: {e}"))?;
        let cfg_l = value_to_lua(&lua, cfg).map_err(|e| format!("Lua 转换 cfg 失败: {e}"))?;
        let t0 = std::time::Instant::now();
        let result_l: mlua::Value = dispatch_fn
            .call((method.to_string(), params_l, cfg_l))
            .map_err(|e| format!("Lua 派发 {plugin_id}.{method} 失败: {e}"))?;
        let out = lua_to_value(&lua, result_l)
            .map_err(|e| format!("Lua 返回转换失败 {plugin_id}.{method}: {e}"))?;
        if matches!(out, crate::json::Value::Null) {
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
                crate::json::Value::Obj(fields)
            }
        }
        mlua::Value::Error(e) => return Err(*e),
        _ => crate::json::Value::Null,
    })
}

fn which_exec(name: &str) -> Option<String> {
    let probe = Command::new(if cfg!(target_os = "windows") {
        "where"
    } else {
        "which"
    })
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
        reg.register("ai-diary", &rule("other"));
        reg.register("persona-state", &rule("diary_block"));
        assert_eq!(reg.list().len(), 3);
        reg.unregister_prefix("ai-diary");
        assert_eq!(reg.list().len(), 1);
        assert_eq!(reg.list()[0].plugin_id, "persona-state");
    }
}
