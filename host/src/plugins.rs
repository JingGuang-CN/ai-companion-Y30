//! 插件管理模块（G-17 补缺）：插件列表、安装、卸载、启停。
//!
//! 插件目录结构：
//! - 用户插件目录：<area>/plugins/（持久化）
//! - 每个插件一个子目录：<plugin_id>/
//! - 插件清单：<plugin_id>/plugin.json 或 <plugin_id>/manifest.json
//!
//! 协议接口：
//! - core.plugins.list → 列出所有插件（enabled/disabled）
//! - core.plugins.install_dir → 从目录安装插件
//! - core.plugins.uninstall → 卸载插件（连同目录）
//! - core.plugins.set_enabled → 启用/停用插件

use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::json::{parse, Value};
use crate::log::LogManager;

/// 插件清单（plugin.json）。
#[derive(Debug, Clone)]
pub struct PluginManifest {
    pub id: String,
    pub name: String,
    pub version: String,
    pub description: String,
    pub author: Option<String>,
    pub kind: Option<String>,
    pub bundled: bool,
    pub depends: Vec<String>,
    pub config: Value,
}

impl PluginManifest {
    /// 从 JSON 解析。
    pub fn from_value(v: &Value) -> Result<Self, String> {
        let get_str = |k: &str| -> String {
            v.get(k)
                .and_then(|x| x.as_str())
                .unwrap_or_default()
                .to_string()
        };
        let id = get_str("id");
        if id.is_empty() {
            return Err("plugin.json 缺少 id 字段".to_string());
        }
        Ok(PluginManifest {
            id: id.clone(),
            name: get_str("name"),
            version: get_str("version"),
            description: get_str("description"),
            author: v.get("author").and_then(|x| x.as_str()).map(|s| s.to_string()),
            kind: v.get("kind").and_then(|x| x.as_str()).map(|s| s.to_string()),
            bundled: v.get("bundled").and_then(|x| x.as_bool()).unwrap_or(false),
            depends: match v.get("depends") {
                Some(Value::Arr(items)) => items
                    .iter()
                    .filter_map(|i| i.as_str().map(|s| s.to_string()))
                    .collect(),
                _ => vec![],
            },
            // 插件默认配置（供前端渲染编辑器；运行时经 core.config.ns 读写持久值）。
            config: v.get("config").cloned().unwrap_or(Value::Null),
        })
    }

    /// 序列化为 JSON。
    pub fn to_value(&self) -> Value {
        let mut fields = vec![
            ("id".into(), Value::Str(self.id.clone())),
            ("name".into(), Value::Str(self.name.clone())),
            ("version".into(), Value::Str(self.version.clone())),
            ("description".into(), Value::Str(self.description.clone())),
        ];
        if let Some(ref author) = self.author {
            fields.push(("author".into(), Value::Str(author.clone())));
        }
        if let Some(ref kind) = self.kind {
            fields.push(("kind".into(), Value::Str(kind.clone())));
        }
        fields.push(("bundled".into(), Value::Bool(self.bundled)));
        fields.push((
            "depends".into(),
            Value::Arr(
                self.depends
                    .iter()
                    .map(|s| Value::Str(s.clone()))
                    .collect(),
            ),
        ));
        // 默认配置仅在声明时带上（对象或空对象）。
        if let Value::Obj(_) = &self.config {
            fields.push(("config".into(), self.config.clone()));
        }
        Value::Obj(fields)
    }
}

/// 插件状态：在磁盘上存在 + 当前启用标志。
#[derive(Debug, Clone)]
pub struct PluginEntry {
    pub id: String,
    pub manifest: PluginManifest,
    pub enabled: bool,
    /// 插件目录路径。
    pub path: PathBuf,
}

/// 插件管理器：持有插件注册表。
#[derive(Debug)]
pub struct PluginRegistry {
    /// 插件目录。
    plugins_dir: PathBuf,
    /// 已加载的插件（按 id）。
    plugins: BTreeMap<String, PluginEntry>,
    /// 可选日志注入：扫描/安装时记录文件读取结果（全程追踪与路径/读取错误诊断）。
    logger: Option<Arc<Mutex<LogManager>>>,
}

impl PluginRegistry {
    /// 初始化：扫描插件目录，加载所有有效插件（不注入日志）。
    pub fn new(area: &str) -> Self {
        Self::new_with_log(area, None)
    }

    /// 初始化：带日志注入。扫描插件目录，加载所有有效插件。
    pub fn new_with_log(
        area: &str,
        logger: Option<Arc<Mutex<LogManager>>>,
    ) -> Self {
        let plugins_dir = if area.is_empty() {
            // 内存态：使用临时目录。
            let tmp = std::env::temp_dir().join("y30_plugins");
            let _ = fs::create_dir_all(&tmp);
            tmp
        } else {
            let p = PathBuf::from(area).join("plugins");
            let _ = fs::create_dir_all(&p);
            p
        };
        let mut reg = Self {
            plugins_dir: plugins_dir.clone(),
            plugins: BTreeMap::new(),
            logger,
        };
        reg.scan();
        reg
    }

    /// 在线重扫：清空后重新扫描插件目录（新增/删除插件目录后调用，无需重启宿主）。
    pub fn rescan(&mut self) {
        self.plugins.clear();
        self.scan();
    }

    /// 扫描插件目录，加载所有有效插件。
    fn scan(&mut self) {
        if !self.plugins_dir.exists() {
            self.log_warn(&format!(
                "插件目录不存在: {}",
                self.plugins_dir.display()
            ));
            return;
        }
        self.log_info(&format!("扫描插件目录: {}", self.plugins_dir.display()));
        let Ok(entries) = fs::read_dir(&self.plugins_dir) else {
            self.log_error(&format!(
                "读取插件目录失败: {}",
                self.plugins_dir.display()
            ));
            return;
        };
        for entry in entries.flatten() {
            let path = entry.path();
            if !path.is_dir() {
                continue;
            }
            let dir_name = path
                .file_name()
                .map(|s| s.to_string_lossy().into_owned())
                .unwrap_or_default();
            // 先尝试 plugin.json（旧格式），找不到则回退到 manifest.json（新格式）。
            let manifest_path = path.join("plugin.json");
            let manifest_path = if manifest_path.exists() {
                manifest_path
            } else {
                let alt = path.join("manifest.json");
                if alt.exists() {
                    alt
                } else {
                    self.log_warn(&format!(
                        "插件目录缺少清单(plugin.json/manifest.json): {}",
                        dir_name
                    ));
                    continue;
                }
            };
            let Ok(content) = fs::read_to_string(&manifest_path) else {
                self.log_error(&format!(
                    "读取清单文件失败: {}",
                    manifest_path.display()
                ));
                continue;
            };
            let Ok(v) = parse(&content) else {
                self.log_error(&format!(
                    "清单 JSON 解析失败: {}",
                    manifest_path.display()
                ));
                continue;
            };
            let Value::Obj(ref fields) = v else {
                self.log_error(&format!(
                    "清单不是 JSON 对象: {}",
                    manifest_path.display()
                ));
                continue;
            };
            // 检查是否有 id 字段。
            if !fields.iter().any(|(k, _)| k == "id") {
                self.log_warn(&format!(
                    "清单缺少 id 字段: {}",
                    manifest_path.display()
                ));
                continue;
            }
            match PluginManifest::from_value(&v) {
                Ok(manifest) => {
                    self.log_info(&format!(
                        "插件清单读取成功: {} <- {}",
                        manifest.id,
                        manifest_path.display()
                    ));
                    // 启停标志：先按清单 id 查 `{id}.enabled`；找不到再兼容目录短名
                    // `{目录名}.enabled`（修正历史样例"id≠目录名被静默禁用"的坑）。
                    let short = path
                        .file_name()
                        .map(|s| s.to_string_lossy().into_owned())
                        .unwrap_or_default();
                    let enabled = self.is_enabled(&manifest.id, &short);
                    self.plugins.insert(
                        manifest.id.clone(),
                        PluginEntry {
                            id: manifest.id.clone(),
                            manifest: manifest.clone(),
                            enabled,
                            path: path.clone(),
                        },
                    );
                }
                Err(e) => {
                    self.log_error(&format!(
                        "插件清单字段无效({}): {e}",
                        manifest_path.display()
                    ));
                    continue;
                }
            }
        }
    }

    /// 写一条 INFO 日记（若注入了日志器）。
    fn log_info(&self, msg: &str) {
        self.log("INFO", msg);
    }

    /// 写一条 WARN 日记（若注入了日志器）。
    fn log_warn(&self, msg: &str) {
        self.log("WARN", msg);
    }

    /// 写一条 ERROR 日记（若注入了日志器）。
    fn log_error(&self, msg: &str) {
        self.log("ERROR", msg);
    }

    /// 统一日记写入：source 固定为 `plugins`。
    fn log(&self, level: &str, msg: &str) {
        if let Some(lg) = &self.logger {
            if let Ok(lm) = lg.lock() {
                lm.append(level, "plugins", msg);
            }
        }
    }

    /// 检查插件是否启用：`{id}.enabled` 优先，兼容 `{目录名}.enabled`。
    fn is_enabled(&self, id: &str, dir_name: &str) -> bool {
        let by_id = self.plugins_dir.join(format!("{id}.enabled"));
        if by_id.exists() {
            return true;
        }
        let by_dir = self.plugins_dir.join(format!("{dir_name}.enabled"));
        by_dir.exists()
    }

    /// 列出所有插件。
    pub fn list(&self) -> Vec<Value> {
        self.plugins
            .values()
            .map(|p| {
                let mut fields = p.manifest.to_value();
                if let Value::Obj(ref mut f) = fields {
                    f.push(("enabled".into(), Value::Bool(p.enabled)));
                    f.push(("path".into(), Value::Str(p.path.to_string_lossy().to_string())));
                }
                fields
            })
            .collect()
    }

    /// 安装目录插件。
    pub fn install_dir(&mut self, dir_path: &str) -> Result<String, String> {
        let src = Path::new(dir_path);
        if !src.exists() {
            return Err(format!("目录不存在：{dir_path}"));
        }
        if !src.is_dir() {
            return Err(format!("路径不是目录：{dir_path}"));
        }
        // 读取 plugin.json 或 manifest.json。
        let manifest_path = src.join("plugin.json");
        let manifest_path = if manifest_path.exists() {
            manifest_path
        } else {
            let alt = src.join("manifest.json");
            if alt.exists() { alt } else { return Err("目录中缺少 plugin.json 或 manifest.json".to_string()) }
        };
        let Ok(content) = fs::read_to_string(&manifest_path) else {
            return Err("读取清单文件失败".to_string());
        };
        let Ok(v) = parse(&content) else {
            return Err("插件清单格式错误".to_string());
        };
        let manifest = PluginManifest::from_value(&v).map_err(|e| e.to_string())?;

        // 目标目录。
        let dest = self.plugins_dir.join(&manifest.id);
        if dest.exists() {
            return Err(format!("插件 {} 已存在", manifest.id));
        }
        // 复制目录。
        copy_dir_all(src, &dest).map_err(|e| e.to_string())?;
        // 默认启用。
        let flag_path = self.plugins_dir.join(format!("{}.enabled", manifest.id));
        fs::write(&flag_path, "").map_err(|e| format!("写入启用标志失败: {e}"))?;

        // 加载到注册表。
        self.plugins.insert(
            manifest.id.clone(),
            PluginEntry {
                id: manifest.id.clone(),
                manifest: manifest.clone(),
                enabled: true,
                path: dest,
            },
        );
        // 与 scan() 的清单读取日志保持同格式，保证健康体检(audit.py)等
        // 依赖「插件清单读取成功」消息的统计在「安装式装入」路径下也有证据可查。
        self.log_info(&format!(
            "插件清单读取成功: {} <- {}",
            manifest.id,
            manifest_path.display()
        ));
        Ok("ok".to_string())
    }

    /// 启用/停用插件。
    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> Result<String, String> {
        let dir_name = self
            .plugins
            .get(id)
            .and_then(|p| p.path.file_name())
            .map(|s| s.to_string_lossy().into_owned())
            .unwrap_or_default();
        let flag_id = self.plugins_dir.join(format!("{id}.enabled"));
        if enabled {
            fs::write(&flag_id, "").map_err(|e| format!("写入启用标志失败: {e}"))?;
        } else {
            // 停用：两种命名形式都要删（id 标志 + 兼容的目录名标志），避免残留下一次又判成启用。
            for flag in [&flag_id, &self.plugins_dir.join(format!("{dir_name}.enabled"))] {
                if flag.exists() {
                    fs::remove_file(flag).map_err(|e| format!("删除启用标志失败: {e}"))?;
                }
            }
        }
        if let Some(p) = self.plugins.get_mut(id) {
            p.enabled = enabled;
        }
        Ok("ok".to_string())
    }

    /// 卸载插件（连同目录）。
    pub fn uninstall(&mut self, id: &str) -> Result<String, String> {
        let entry = match self.plugins.remove(id) {
            Some(e) => e,
            None => return Err(format!("插件 {} 不存在", id)),
        };
        // 删除目录。
        if entry.path.exists() {
            fs::remove_dir_all(&entry.path).map_err(|e| format!("删除插件目录失败: {e}"))?;
        }
        // 删除启用标志。
        let flag_path = self.plugins_dir.join(format!("{id}.enabled"));
        let _ = fs::remove_file(&flag_path);
        Ok("ok".to_string())
    }

    /// 返回插件安装目录路径。
    pub fn install_dir_path(&self) -> String {
        self.plugins_dir.to_string_lossy().to_string()
    }

    /// 获取单个插件的状态（用于 core.plugins.status）。
    pub fn get_status(&self, id: &str) -> Option<String> {
        self.plugins
            .get(id)
            .map(|p| {
                format!(
                    "{{\"id\":\"{}\",\"name\":\"{}\",\"version\":\"{}\",\"enabled\":{},\"path\":\"{}\"}}",
                    p.id, p.manifest.name, p.manifest.version, p.enabled, p.path.to_string_lossy()
                )
            })
    }

    /// 统计当前启用的插件数量。
    pub fn running_count(&self) -> usize {
        self.plugins.values().filter(|p| p.enabled).count()
    }

    /// 列出所有插件的描述符（用于 AssemblyEngine 装配）。
    pub fn list_descriptors(&self) -> Vec<crate::plugin_runtime::PluginDescriptor> {
        self.plugins
            .values()
            .map(|entry| {
                let manifest = Self::read_rich_manifest(&entry.path).unwrap_or_else(|| {
                    // 兜底：从旧版 manifest 提取已知字段，扩展字段留空（不应走到）
                    let kind_str = entry.manifest.kind.clone();
                    crate::plugin_runtime::PluginManifest {
                        id: entry.manifest.id.clone(),
                        name: entry.manifest.name.clone(),
                        version: entry.manifest.version.clone(),
                        description: Some(entry.manifest.description.clone()),
                        author: entry.manifest.author.clone(),
                        icon: None,
                        kind: match kind_str.as_deref() {
                            Some("rust") => crate::plugin_runtime::PluginKind::Rust,
                            Some("js") => crate::plugin_runtime::PluginKind::Js,
                            Some("wasm") => crate::plugin_runtime::PluginKind::Wasm,
                            Some("resource") => crate::plugin_runtime::PluginKind::Resource,
                            _ => crate::plugin_runtime::PluginKind::Python,
                        },
                        entry: None,
                        depends: entry.manifest.depends.iter()
                            .map(|d| crate::plugin_runtime::Dependency { id: d.clone(), version: None })
                            .collect(),
                        provides: vec![],
                        permissions: vec![],
                        runtime: None,
                        ui: None,
                        theme: None,
                        subscribes: vec![],
                        prompts: vec![],
                        parses: vec![],
                        content: vec![],
                        script: "theme.lua".to_string(),
                    }
                });
                crate::plugin_runtime::PluginDescriptor {
                    manifest,
                    dir: entry.path.clone(),
                    enabled: entry.enabled,
                }
            })
            .collect()
    }

    /// 读取插件的完整富清单。无论 manifest.json 还是 plugin.json，
    /// 都用 plugin_runtime::PluginManifest 解析，保证 runtime/prompts/ui 等能力不丢。
    /// 优先 manifest.json（新格式）。
    fn read_rich_manifest(dir: &Path) -> Option<crate::plugin_runtime::PluginManifest> {
        for name in ["manifest.json", "plugin.json"] {
            let path = dir.join(name);
            if !path.is_file() {
                continue;
            }
            if let Ok(content) = std::fs::read_to_string(&path) {
                if let Ok(v) = crate::json::parse(&content) {
                    if let Ok(m) = crate::plugin_runtime::PluginManifest::from_value(&v) {
                        return Some(m);
                    }
                }
            }
        }
        None
    }
}

/// 递归复制目录。
fn copy_dir_all(src: &Path, dst: &Path) -> Result<(), String> {
    fs::create_dir_all(dst).map_err(|e| format!("创建目录失败: {e}"))?;
    for entry in fs::read_dir(src).map_err(|e| format!("读取目录失败: {e}"))? {
        let entry = entry.map_err(|e| format!("读取条目失败: {e}"))?;
        let ty = entry.file_type().map_err(|e| format!("获取文件类型失败: {e}"))?;
        if ty.is_dir() {
            copy_dir_all(&entry.path(), &dst.join(entry.file_name()))?;
        } else {
            fs::copy(&entry.path(), &dst.join(entry.file_name())).map_err(|e| format!("复制文件失败: {e}"))?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn tmp_area(tag: &str) -> String {
        let dir = std::env::temp_dir()
            .join(format!("y30_plugins_test_{tag}_{}", crate::state::now_u64()))
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&dir);
        dir
    }

    #[test]
    fn install_and_list() {
        let area = tmp_area("install_list");
        let mut reg = PluginRegistry::new(&area);
        // 创建一个测试插件目录。
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest = r#"{"id":"test-plugin","name":"Test Plugin","version":"1.0.0","description":"A test plugin"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();

        let result = reg.install_dir(plugin_dir.to_str().unwrap());
        assert!(result.is_ok(), "安装应成功");

        let plugins = reg.list();
        assert_eq!(plugins.len(), 1, "应有一个插件");
        let p = &plugins[0];
        assert_eq!(p.get("id").unwrap().as_str(), Some("test-plugin"));
        assert_eq!(p.get("name").unwrap().as_str(), Some("Test Plugin"));
        assert_eq!(p.get("enabled").unwrap().as_bool(), Some(true));

        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn enable_disable() {
        let area = tmp_area("enable_disable");
        let mut reg = PluginRegistry::new(&area);
        // 安装插件。
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest = r#"{"id":"test-plugin","name":"Test","version":"1.0.0","description":"test"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();
        reg.install_dir(plugin_dir.to_str().unwrap()).unwrap();

        // 停用。
        assert!(reg.set_enabled("test-plugin", false).is_ok());
        let plugins = reg.list();
        assert_eq!(plugins[0].get("enabled").unwrap().as_bool(), Some(false));

        // 启用。
        assert!(reg.set_enabled("test-plugin", true).is_ok());
        let plugins = reg.list();
        assert_eq!(plugins[0].get("enabled").unwrap().as_bool(), Some(true));

        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn uninstall_removes_dir() {
        let area = tmp_area("uninstall");
        let mut reg = PluginRegistry::new(&area);
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest = r#"{"id":"test-plugin","name":"Test","version":"1.0.0","description":"test"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();
        reg.install_dir(plugin_dir.to_str().unwrap()).unwrap();

        assert!(reg.uninstall("test-plugin").is_ok());
        let installed_path = reg.install_dir_path();
        let removed_path = PathBuf::from(&installed_path).join("test-plugin");
        assert!(!removed_path.exists(), "插件目录应被删除");
        assert_eq!(reg.list().len(), 0, "插件应从列表移除");

        let _ = fs::remove_dir_all(&area);
    }
}
