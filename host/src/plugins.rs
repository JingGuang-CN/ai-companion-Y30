use std::collections::BTreeMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::json::{parse, Value};
use crate::log::LogManager;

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
    pub fn from_value(value: &Value) -> Result<Self, String> {
        let get_str = |key: &str| -> String {
            value
                .get(key)
                .and_then(|field| field.as_str())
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
            author: value
                .get("author")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
            kind: value
                .get("kind")
                .and_then(|field| field.as_str())
                .map(|text| text.to_string()),
            bundled: value
                .get("bundled")
                .and_then(|field| field.as_bool())
                .unwrap_or(false),
            depends: match value.get("depends") {
                Some(Value::Arr(items)) => items
                    .iter()
                    .filter_map(|item| item.as_str().map(|text| text.to_string()))
                    .collect(),
                _ => vec![],
            },
            config: value.get("config").cloned().unwrap_or(Value::Null),
        })
    }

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
                    .map(|dependency| Value::Str(dependency.clone()))
                    .collect(),
            ),
        ));
        if let Value::Obj(_) = &self.config {
            fields.push(("config".into(), self.config.clone()));
        }
        Value::Obj(fields)
    }
}

#[derive(Debug, Clone)]
pub struct PluginEntry {
    pub id: String,
    pub manifest: PluginManifest,
    pub enabled: bool,
    pub path: PathBuf,
}

#[derive(Debug)]
pub struct PluginRegistry {
    plugins_dir: PathBuf,
    plugins: BTreeMap<String, PluginEntry>,
    logger: Option<Arc<Mutex<LogManager>>>,
}

impl PluginRegistry {
    pub fn new(area: &str) -> Self {
        Self::new_with_log(area, None)
    }

    pub fn new_with_log(area: &str, logger: Option<Arc<Mutex<LogManager>>>) -> Self {
        let plugins_dir = if area.is_empty() {
            let fallback_dir = std::env::temp_dir().join("yoruprism_plugins");
            let _ = fs::create_dir_all(&fallback_dir);
            fallback_dir
        } else {
            let plugins_dir = PathBuf::from(area).join("plugins");
            let _ = fs::create_dir_all(&plugins_dir);
            plugins_dir
        };
        let mut registry = Self {
            plugins_dir: plugins_dir.clone(),
            plugins: BTreeMap::new(),
            logger,
        };
        registry.scan();
        registry
    }

    pub fn rescan(&mut self) {
        self.plugins.clear();
        self.scan();
    }

    fn scan(&mut self) {
        if !self.plugins_dir.exists() {
            self.log_warn(&format!("插件目录不存在: {}", self.plugins_dir.display()));
            return;
        }
        self.log_info(&format!("扫描插件目录: {}", self.plugins_dir.display()));
        let Ok(entries) = fs::read_dir(&self.plugins_dir) else {
            self.log_error(&format!("读取插件目录失败: {}", self.plugins_dir.display()));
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
                self.log_error(&format!("读取清单文件失败: {}", manifest_path.display()));
                continue;
            };
            let Ok(value) = parse(&content) else {
                self.log_error(&format!("清单 JSON 解析失败: {}", manifest_path.display()));
                continue;
            };
            let Value::Obj(ref fields) = value else {
                self.log_error(&format!("清单不是 JSON 对象: {}", manifest_path.display()));
                continue;
            };
            if !fields.iter().any(|(key, _)| key == "id") {
                self.log_warn(&format!("清单缺少 id 字段: {}", manifest_path.display()));
                continue;
            }
            match PluginManifest::from_value(&value) {
                Ok(manifest) => {
                    self.log_info(&format!(
                        "插件清单读取成功: {} <- {}",
                        manifest.id,
                        manifest_path.display()
                    ));
                    let enabled = self.is_enabled(&manifest.id, &dir_name);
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
                Err(error) => {
                    self.log_error(&format!(
                        "插件清单字段无效({}): {error}",
                        manifest_path.display()
                    ));
                    continue;
                }
            }
        }
    }

    fn log_info(&self, msg: &str) {
        self.log("INFO", msg);
    }

    fn log_warn(&self, msg: &str) {
        self.log("WARN", msg);
    }

    fn log_error(&self, msg: &str) {
        self.log("ERROR", msg);
    }

    fn log(&self, level: &str, msg: &str) {
        if let Some(logger) = &self.logger {
            if let Ok(log_manager) = logger.lock() {
                log_manager.append(level, "plugins", msg);
            }
        }
    }

    fn is_enabled(&self, id: &str, dir_name: &str) -> bool {
        let by_id = self.plugins_dir.join(format!("{id}.enabled"));
        if by_id.exists() {
            return true;
        }
        let by_dir = self.plugins_dir.join(format!("{dir_name}.enabled"));
        by_dir.exists()
    }

    pub fn list(&self) -> Vec<Value> {
        self.plugins
            .values()
            .map(|entry| {
                let mut value = entry.manifest.to_value();
                if let Value::Obj(ref mut object_fields) = value {
                    object_fields.push(("enabled".into(), Value::Bool(entry.enabled)));
                    object_fields.push((
                        "path".into(),
                        Value::Str(entry.path.to_string_lossy().to_string()),
                    ));
                }
                value
            })
            .collect()
    }

    pub fn install_dir(&mut self, dir_path: &str) -> Result<String, String> {
        let src = Path::new(dir_path);
        if !src.exists() {
            return Err(format!("目录不存在：{dir_path}"));
        }
        if !src.is_dir() {
            return Err(format!("路径不是目录：{dir_path}"));
        }
        let manifest_path = src.join("plugin.json");
        let manifest_path = if manifest_path.exists() {
            manifest_path
        } else {
            let alt = src.join("manifest.json");
            if alt.exists() {
                alt
            } else {
                return Err("目录中缺少 plugin.json 或 manifest.json".to_string());
            }
        };
        let Ok(content) = fs::read_to_string(&manifest_path) else {
            return Err("读取清单文件失败".to_string());
        };
        let Ok(value) = parse(&content) else {
            return Err("插件清单格式错误".to_string());
        };
        let manifest = PluginManifest::from_value(&value).map_err(|error| error.to_string())?;

        let dest = self.plugins_dir.join(&manifest.id);
        if dest.exists() {
            return Err(format!("插件 {} 已存在", manifest.id));
        }
        copy_dir_all(src, &dest).map_err(|error| error.to_string())?;
        let flag_path = self.plugins_dir.join(format!("{}.enabled", manifest.id));
        fs::write(&flag_path, "").map_err(|error| format!("写入启用标志失败: {error}"))?;

        self.plugins.insert(
            manifest.id.clone(),
            PluginEntry {
                id: manifest.id.clone(),
                manifest: manifest.clone(),
                enabled: true,
                path: dest,
            },
        );
        self.log_info(&format!(
            "插件清单读取成功: {} <- {}",
            manifest.id,
            manifest_path.display()
        ));
        Ok("ok".to_string())
    }

    pub fn set_enabled(&mut self, id: &str, enabled: bool) -> Result<String, String> {
        let dir_name = self
            .plugins
            .get(id)
            .and_then(|entry| entry.path.file_name())
            .map(|dir_text| dir_text.to_string_lossy().into_owned())
            .unwrap_or_default();
        let flag_id = self.plugins_dir.join(format!("{id}.enabled"));
        if enabled {
            fs::write(&flag_id, "").map_err(|e| format!("写入启用标志失败: {e}"))?;
        } else {
            for flag in [
                &flag_id,
                &self.plugins_dir.join(format!("{dir_name}.enabled")),
            ] {
                if flag.exists() {
                    fs::remove_file(flag).map_err(|e| format!("删除启用标志失败: {e}"))?;
                }
            }
        }
        if let Some(entry) = self.plugins.get_mut(id) {
            entry.enabled = enabled;
        }
        Ok("ok".to_string())
    }

    pub fn uninstall(&mut self, id: &str) -> Result<String, String> {
        let entry = match self.plugins.remove(id) {
            Some(entry) => entry,
            None => return Err(format!("插件 {} 不存在", id)),
        };
        if entry.path.exists() {
            fs::remove_dir_all(&entry.path)
                .map_err(|error| format!("删除插件目录失败: {error}"))?;
        }
        let flag_path = self.plugins_dir.join(format!("{id}.enabled"));
        let _ = fs::remove_file(&flag_path);
        Ok("ok".to_string())
    }

    pub fn install_dir_path(&self) -> String {
        self.plugins_dir.to_string_lossy().to_string()
    }

    pub fn get_status(&self, id: &str) -> Option<String> {
        self.plugins
            .get(id)
            .map(|entry| {
                format!(
                    "{{\"id\":\"{}\",\"name\":\"{}\",\"version\":\"{}\",\"enabled\":{},\"path\":\"{}\"}}",
                    entry.id, entry.manifest.name, entry.manifest.version, entry.enabled, entry.path.to_string_lossy()
                )
            })
    }

    pub fn running_count(&self) -> usize {
        self.plugins.values().filter(|entry| entry.enabled).count()
    }

    pub fn list_descriptors(&self) -> Vec<crate::plugin_runtime::PluginDescriptor> {
        self.plugins
            .values()
            .map(|entry| {
                let manifest = Self::read_rich_manifest(&entry.path).unwrap_or_else(|| {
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
                        depends: entry
                            .manifest
                            .depends
                            .iter()
                            .map(|dependency| crate::plugin_runtime::Dependency {
                                id: dependency.clone(),
                                version: None,
                            })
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

    fn read_rich_manifest(dir: &Path) -> Option<crate::plugin_runtime::PluginManifest> {
        for name in ["manifest.json", "plugin.json"] {
            let path = dir.join(name);
            if !path.is_file() {
                continue;
            }
            if let Ok(content) = std::fs::read_to_string(&path) {
                if let Ok(value) = crate::json::parse(&content) {
                    if let Ok(manifest) = crate::plugin_runtime::PluginManifest::from_value(&value)
                    {
                        return Some(manifest);
                    }
                }
            }
        }
        None
    }
}

fn copy_dir_all(src: &Path, dst: &Path) -> Result<(), String> {
    fs::create_dir_all(dst).map_err(|error| format!("创建目录失败: {error}"))?;
    for entry in fs::read_dir(src).map_err(|error| format!("读取目录失败: {error}"))? {
        let entry = entry.map_err(|error| format!("读取条目失败: {error}"))?;
        let file_type = entry
            .file_type()
            .map_err(|error| format!("获取文件类型失败: {error}"))?;
        if file_type.is_dir() {
            copy_dir_all(&entry.path(), &dst.join(entry.file_name()))?;
        } else {
            fs::copy(entry.path(), dst.join(entry.file_name()))
                .map_err(|error| format!("复制文件失败: {error}"))?;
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
            .join(format!(
                "yoruprism_plugins_test_{tag}_{}",
                crate::state::now_u64()
            ))
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&dir);
        dir
    }

    #[test]
    fn install_and_list() {
        let area = tmp_area("install_list");
        let mut registry = PluginRegistry::new(&area);
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest = r#"{"id":"test-plugin","name":"Test Plugin","version":"1.0.0","description":"A test plugin"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();

        let result = registry.install_dir(plugin_dir.to_str().unwrap());
        assert!(result.is_ok(), "安装应成功");

        let plugins = registry.list();
        assert_eq!(plugins.len(), 1, "应有一个插件");
        let plugin = &plugins[0];
        assert_eq!(plugin.get("id").unwrap().as_str(), Some("test-plugin"));
        assert_eq!(plugin.get("name").unwrap().as_str(), Some("Test Plugin"));
        assert_eq!(plugin.get("enabled").unwrap().as_bool(), Some(true));

        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn enable_disable() {
        let area = tmp_area("enable_disable");
        let mut registry = PluginRegistry::new(&area);
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest =
            r#"{"id":"test-plugin","name":"Test","version":"1.0.0","description":"test"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();
        registry.install_dir(plugin_dir.to_str().unwrap()).unwrap();

        assert!(registry.set_enabled("test-plugin", false).is_ok());
        let plugins = registry.list();
        assert_eq!(plugins[0].get("enabled").unwrap().as_bool(), Some(false));

        assert!(registry.set_enabled("test-plugin", true).is_ok());
        let plugins = registry.list();
        assert_eq!(plugins[0].get("enabled").unwrap().as_bool(), Some(true));

        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn uninstall_removes_dir() {
        let area = tmp_area("uninstall");
        let mut registry = PluginRegistry::new(&area);
        let plugin_dir = PathBuf::from(&area).join("test-plugin");
        fs::create_dir_all(&plugin_dir).unwrap();
        let manifest =
            r#"{"id":"test-plugin","name":"Test","version":"1.0.0","description":"test"}"#;
        fs::write(plugin_dir.join("plugin.json"), manifest).unwrap();
        registry.install_dir(plugin_dir.to_str().unwrap()).unwrap();

        assert!(registry.uninstall("test-plugin").is_ok());
        let installed_path = registry.install_dir_path();
        let removed_path = PathBuf::from(&installed_path).join("test-plugin");
        assert!(!removed_path.exists(), "插件目录应被删除");
        assert_eq!(registry.list().len(), 0, "插件应从列表移除");

        let _ = fs::remove_dir_all(&area);
    }
}
