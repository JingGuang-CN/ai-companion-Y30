use std::fs;
use std::path::PathBuf;

use crate::json::{parse, to_string, Value};

fn default_config() -> Value {
    let fields = vec![
        ("theme".into(), Value::Str("default".into())),
        ("language".into(), Value::Str("zh".into())),
        (
            "themeColors".into(),
            Value::Obj(vec![
                (
                    "light".into(),
                    Value::Obj(vec![
                        ("--accent".into(), Value::Str("#009faa".into())),
                        ("--accent-light1".into(), Value::Str("#00b8c5".into())),
                        ("--accent-dark1".into(), Value::Str("#008691".into())),
                        ("--accent-dark2".into(), Value::Str("#006e78".into())),
                        ("--bg".into(), Value::Str("#f3f3f3".into())),
                        ("--bg-secondary".into(), Value::Str("#fafafa".into())),
                        (
                            "--bg-card".into(),
                            Value::Str("rgba(255, 255, 255, 0.82)".into()),
                        ),
                        (
                            "--bg-input".into(),
                            Value::Str("rgba(255, 255, 255, 0.72)".into()),
                        ),
                        (
                            "--nav-bg".into(),
                            Value::Str("rgba(249, 249, 249, 0.92)".into()),
                        ),
                        ("--text".into(), Value::Str("#1a1a1a".into())),
                        ("--text-secondary".into(), Value::Str("#616161".into())),
                        ("--text-muted".into(), Value::Str("#999".into())),
                        ("--text-on-accent".into(), Value::Str("#ffffff".into())),
                        ("--border".into(), Value::Str("rgba(0, 0, 0, 0.08)".into())),
                        (
                            "--border-strong".into(),
                            Value::Str("rgba(0, 0, 0, 0.15)".into()),
                        ),
                        (
                            "--border-accent".into(),
                            Value::Str("rgba(0, 159, 170, 0.35)".into()),
                        ),
                        ("--success".into(), Value::Str("#107c10".into())),
                        (
                            "--success-bg".into(),
                            Value::Str("rgba(16, 124, 16, 0.08)".into()),
                        ),
                        ("--warning".into(), Value::Str("#ff8c00".into())),
                        (
                            "--warning-bg".into(),
                            Value::Str("rgba(255, 140, 0, 0.08)".into()),
                        ),
                        ("--danger".into(), Value::Str("#e81123".into())),
                        (
                            "--danger-bg".into(),
                            Value::Str("rgba(232, 17, 35, 0.08)".into()),
                        ),
                        ("--info".into(), Value::Str("#2196f3".into())),
                        (
                            "--info-bg".into(),
                            Value::Str("rgba(33, 150, 243, 0.08)".into()),
                        ),
                        ("--purple".into(), Value::Str("#8764b8".into())),
                        (
                            "--purple-bg".into(),
                            Value::Str("rgba(135, 100, 184, 0.08)".into()),
                        ),
                        ("--teal".into(), Value::Str("#00b7c3".into())),
                        (
                            "--teal-bg".into(),
                            Value::Str("rgba(0, 183, 195, 0.08)".into()),
                        ),
                        ("--pink".into(), Value::Str("#e91e63".into())),
                        (
                            "--pink-bg".into(),
                            Value::Str("rgba(233, 30, 99, 0.08)".into()),
                        ),
                        (
                            "--shadow".into(),
                            Value::Str("0 2px 8px rgba(0,0,0,0.08)".into()),
                        ),
                        (
                            "--shadow-lg".into(),
                            Value::Str("0 8px 24px rgba(0,0,0,0.12)".into()),
                        ),
                    ]),
                ),
                (
                    "dark".into(),
                    Value::Obj(vec![
                        ("--accent".into(), Value::Str("#009faa".into())),
                        ("--accent-light1".into(), Value::Str("#00b8c5".into())),
                        ("--accent-dark1".into(), Value::Str("#008691".into())),
                        ("--accent-dark2".into(), Value::Str("#006e78".into())),
                        ("--bg".into(), Value::Str("#202020".into())),
                        ("--bg-secondary".into(), Value::Str("#2d2d2d".into())),
                        (
                            "--bg-card".into(),
                            Value::Str("rgba(45, 45, 45, 0.80)".into()),
                        ),
                        (
                            "--bg-input".into(),
                            Value::Str("rgba(50, 50, 50, 0.75)".into()),
                        ),
                        (
                            "--nav-bg".into(),
                            Value::Str("rgba(32, 32, 32, 0.92)".into()),
                        ),
                        ("--text".into(), Value::Str("#e0e0e0".into())),
                        ("--text-secondary".into(), Value::Str("#999999".into())),
                        ("--text-muted".into(), Value::Str("#666".into())),
                        ("--text-on-accent".into(), Value::Str("#ffffff".into())),
                        (
                            "--border".into(),
                            Value::Str("rgba(255, 255, 255, 0.08)".into()),
                        ),
                        (
                            "--border-strong".into(),
                            Value::Str("rgba(255, 255, 255, 0.15)".into()),
                        ),
                        (
                            "--border-accent".into(),
                            Value::Str("rgba(0, 159, 170, 0.35)".into()),
                        ),
                        ("--success".into(), Value::Str("#107c10".into())),
                        (
                            "--success-bg".into(),
                            Value::Str("rgba(16, 124, 16, 0.12)".into()),
                        ),
                        ("--warning".into(), Value::Str("#ff8c00".into())),
                        (
                            "--warning-bg".into(),
                            Value::Str("rgba(255, 140, 0, 0.12)".into()),
                        ),
                        ("--danger".into(), Value::Str("#e81123".into())),
                        (
                            "--danger-bg".into(),
                            Value::Str("rgba(232, 17, 35, 0.12)".into()),
                        ),
                        ("--info".into(), Value::Str("#2196f3".into())),
                        (
                            "--info-bg".into(),
                            Value::Str("rgba(33, 150, 243, 0.12)".into()),
                        ),
                        ("--purple".into(), Value::Str("#8764b8".into())),
                        (
                            "--purple-bg".into(),
                            Value::Str("rgba(135, 100, 184, 0.12)".into()),
                        ),
                        ("--teal".into(), Value::Str("#00b7c3".into())),
                        (
                            "--teal-bg".into(),
                            Value::Str("rgba(0, 183, 195, 0.12)".into()),
                        ),
                        ("--pink".into(), Value::Str("#e91e63".into())),
                        (
                            "--pink-bg".into(),
                            Value::Str("rgba(233, 30, 99, 0.12)".into()),
                        ),
                        (
                            "--shadow".into(),
                            Value::Str("0 2px 8px rgba(0,0,0,0.25)".into()),
                        ),
                        (
                            "--shadow-lg".into(),
                            Value::Str("0 8px 24px rgba(0,0,0,0.35)".into()),
                        ),
                    ]),
                ),
            ]),
        ),
    ];
    Value::Obj(fields)
}

#[derive(Debug)]
pub struct ConfigManager {
    area: String,
    config: Value,
}

impl ConfigManager {
    pub fn new(area: &str) -> Self {
        let config = match Self::load(area) {
            Ok(config) => config,
            Err(_) => default_config(),
        };
        Self {
            area: area.to_string(),
            config,
        }
    }

    fn load(area: &str) -> Result<Value, String> {
        let path = PathBuf::from(area).join("config.json");
        let content = fs::read_to_string(&path).map_err(|e| format!("读取配置失败: {e}"))?;
        let value = parse(&content).map_err(|e| format!("解析配置失败: {e}"))?;
        Ok(value)
    }

    fn save(&self) -> Result<(), String> {
        if self.area.is_empty() {
            return Ok(());
        }
        let path = PathBuf::from(&self.area).join("config.json");
        let temp_path = format!("{}.tmp", path.display());
        let content = to_string(&self.config);
        fs::write(&temp_path, content).map_err(|e| format!("写配置失败: {e}"))?;
        fs::rename(&temp_path, &path).map_err(|e| format!("保存配置失败: {e}"))?;
        Ok(())
    }

    pub fn get(&self) -> Value {
        self.config.clone()
    }

    pub fn get_ns(&self, plugin_id: &str) -> Value {
        match &self.config {
            Value::Obj(fields) => fields
                .iter()
                .find(|(key, _)| key == "plugins")
                .and_then(|(_, value)| match value {
                    Value::Obj(plugins) => plugins
                        .iter()
                        .find(|(key, _)| key == plugin_id)
                        .map(|(_, value)| value.clone()),
                    _ => None,
                })
                .unwrap_or(Value::Obj(vec![])),
            _ => Value::Obj(vec![]),
        }
    }

    pub fn get_ns_key(&self, plugin_id: &str, key: &str) -> Value {
        self.get_ns(plugin_id)
            .get(key)
            .cloned()
            .unwrap_or(Value::Null)
    }

    pub fn all_ns(&self) -> Vec<(String, Value)> {
        match &self.config {
            Value::Obj(fields) => fields
                .iter()
                .find(|(key, _)| key == "plugins")
                .and_then(|(_, value)| match value {
                    Value::Obj(plugins) => Some(plugins.clone()),
                    _ => None,
                })
                .unwrap_or_default(),
            _ => vec![],
        }
    }

    pub fn set_ns(&mut self, plugin_id: &str, updates: &Value) -> Result<(), String> {
        if plugin_id.is_empty() {
            return Err("插件 id 不能为空".to_string());
        }
        let Value::Obj(updates) = updates else {
            return Err("配置更新必须是对象".to_string());
        };
        let target = plugin_ns_mut(&mut self.config, plugin_id)
            .ok_or_else(|| "配置结构异常，无法写入插件命名空间".to_string())?;
        let entries: Vec<(String, Value)> = updates
            .iter()
            .map(|(key, value)| (key.clone(), value.clone()))
            .collect();
        for (key, value) in entries {
            target.retain(|(existing_key, _)| existing_key != &key);
            target.push((key, value));
        }
        self.save()
    }

    pub fn set(&mut self, updates: &Value) -> Result<String, String> {
        let Value::Obj(updates) = updates else {
            return Err("配置更新必须是对象".to_string());
        };
        if let Value::Obj(ref mut current) = self.config {
            let entries: Vec<(String, Value)> = updates
                .iter()
                .map(|(key, value)| (key.clone(), value.clone()))
                .collect();
            for (key, value) in entries {
                current.retain(|(existing_key, _)| *existing_key != key);
                current.push((key, value));
            }
        }
        self.save()?;
        Ok("ok".to_string())
    }

    pub fn reset(&mut self) -> Result<String, String> {
        self.config = default_config();
        self.save()?;
        Ok("ok".to_string())
    }
}

fn plugin_ns_mut<'a>(
    config: &'a mut Value,
    plugin_id: &str,
) -> Option<&'a mut Vec<(String, Value)>> {
    let fields = match config {
        Value::Obj(fields) => fields,
        _ => return None,
    };
    if !fields.iter().any(|(key, _)| key == "plugins") {
        fields.push(("plugins".into(), Value::Obj(vec![])));
    }
    let plugins_idx = fields.iter().position(|(key, _)| key == "plugins")?;
    let plugins = match &mut fields[plugins_idx].1 {
        Value::Obj(plugins) => plugins,
        _ => return None,
    };
    if !plugins.iter().any(|(key, _)| key == plugin_id) {
        plugins.push((plugin_id.to_string(), Value::Obj(vec![])));
    }
    let ns_idx = plugins.iter().position(|(key, _)| key == plugin_id)?;
    match &mut plugins[ns_idx].1 {
        Value::Obj(namespace) => Some(namespace),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn default_config_has_expected_keys() {
        let config = default_config();
        assert!(config.get("theme").is_some());
        assert!(config.get("language").is_some());
    }

    #[test]
    fn set_and_get() {
        let area = std::env::temp_dir()
            .join("yoruprism_config_test")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mut manager = ConfigManager::new(&area);
            let before = manager.get();
            assert_eq!(before.get("theme").unwrap().as_str(), Some("default"));

            manager
                .set(&Value::Obj(vec![(
                    "theme".into(),
                    Value::Str("dark".into()),
                )]))
                .unwrap();
            let after = manager.get();
            assert_eq!(after.get("theme").unwrap().as_str(), Some("dark"));
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn reset_restores_defaults() {
        let area = std::env::temp_dir()
            .join("yoruprism_config_reset")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mut manager = ConfigManager::new(&area);
            manager
                .set(&Value::Obj(vec![(
                    "theme".into(),
                    Value::Str("dark".into()),
                )]))
                .unwrap();
            manager.reset().unwrap();
            let config = manager.get();
            assert_eq!(config.get("theme").unwrap().as_str(), Some("default"));
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn ns_set_get_and_isolated_per_plugin() {
        let area = std::env::temp_dir()
            .join("yoruprism_config_ns_set_get")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mut manager = ConfigManager::new(&area);
            assert_eq!(manager.get_ns("plug-a"), Value::Obj(vec![]));
            assert_eq!(manager.get_ns_key("plug-a", "x"), Value::Null);

            manager
                .set_ns(
                    "plug-a",
                    &Value::Obj(vec![
                        ("greeting".into(), Value::Str("hi".into())),
                        ("tick".into(), Value::Num(1.0)),
                    ]),
                )
                .unwrap();
            manager
                .set_ns(
                    "plug-b",
                    &Value::Obj(vec![("greeting".into(), Value::Str("yo".into()))]),
                )
                .unwrap();

            assert_eq!(
                manager.get_ns_key("plug-a", "greeting").as_str(),
                Some("hi")
            );
            assert_eq!(
                manager.get_ns_key("plug-b", "greeting").as_str(),
                Some("yo")
            );
            assert_eq!(manager.get_ns_key("plug-a", "nope"), Value::Null);

            let all = manager.all_ns();
            let ids: Vec<&str> = all.iter().map(|(key, _)| key.as_str()).collect();
            assert!(ids.contains(&"plug-a") && ids.contains(&"plug-b"));
            assert_eq!(all.len(), 2);
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn ns_set_partial_merge_and_persist() {
        let area = std::env::temp_dir()
            .join("yoruprism_config_ns_persist")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let mut manager = ConfigManager::new(&area);
            manager
                .set_ns(
                    "plug-p",
                    &Value::Obj(vec![
                        ("a".into(), Value::Str("1".into())),
                        ("b".into(), Value::Str("2".into())),
                    ]),
                )
                .unwrap();
        }
        {
            let mut manager = ConfigManager::new(&area);
            assert_eq!(manager.get_ns_key("plug-p", "a").as_str(), Some("1"));
            manager
                .set_ns(
                    "plug-p",
                    &Value::Obj(vec![
                        ("b".into(), Value::Str("22".into())),
                        ("c".into(), Value::Bool(true)),
                    ]),
                )
                .unwrap();
            assert_eq!(manager.get_ns_key("plug-p", "a").as_str(), Some("1"));
            assert_eq!(manager.get_ns_key("plug-p", "b").as_str(), Some("22"));
            assert_eq!(manager.get_ns_key("plug-p", "c").as_bool(), Some(true));
        }
        {
            let manager = ConfigManager::new(&area);
            assert_eq!(manager.get_ns_key("plug-p", "b").as_str(), Some("22"));
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn ns_empty_id_rejected() {
        let mut manager = ConfigManager::new("");
        let result = manager.set_ns("", &Value::Obj(vec![]));
        assert!(result.is_err());
    }
}
