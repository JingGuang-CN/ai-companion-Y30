use std::fs;
use std::io::Write as _;
use std::path::PathBuf;

use crate::json::{parse, to_string, Value};

#[derive(Debug, Clone)]
pub struct LogEntry {
    pub timestamp: u64,
    pub level: String,
    pub source: String,
    pub message: String,
}

impl LogEntry {
    pub fn to_ndjson(&self) -> String {
        let value = Value::Obj(vec![
            ("timestamp".into(), Value::Num(self.timestamp as f64)),
            ("level".into(), Value::Str(self.level.clone())),
            ("source".into(), Value::Str(self.source.clone())),
            ("message".into(), Value::Str(self.message.clone())),
        ]);
        to_string(&value)
    }

    pub fn from_ndjson(line: &str) -> Option<Self> {
        let value = parse(line).ok()?;
        let get_str = |key: &str| -> Option<String> {
            value
                .get(key)
                .and_then(|field| field.as_str())
                .map(|text| text.to_string())
        };
        let timestamp = value.get("timestamp").and_then(|x| x.as_u64())?;
        Some(LogEntry {
            timestamp,
            level: get_str("level")?,
            source: get_str("source")?,
            message: get_str("message")?,
        })
    }
}

#[derive(Debug)]
pub struct LogManager {
    log_path: PathBuf,
}

impl LogManager {
    pub fn new(area: &str) -> Self {
        let log_path = if area.is_empty() {
            std::env::temp_dir().join("yoruprism_app.log")
        } else {
            let logs_dir = PathBuf::from(area).join("logs");
            let _ = fs::create_dir_all(&logs_dir);
            logs_dir.join("app.ndjson")
        };
        if !log_path.exists() {
            let _ = fs::write(&log_path, "");
        }
        Self { log_path }
    }

    pub fn append(&self, level: &str, source: &str, message: &str) {
        let entry = LogEntry {
            timestamp: now_u64(),
            level: level.to_string(),
            source: source.to_string(),
            message: message.to_string(),
        };
        if let Err(error) = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .open(&self.log_path)
            .and_then(|mut file| writeln!(file, "{}", entry.to_ndjson()))
        {
            eprintln!("[log] 写入失败: {}: {}", self.log_path.display(), error);
        }
    }

    pub fn list(
        &self,
        limit: usize,
        offset: usize,
        level: Option<&str>,
        source: Option<&str>,
    ) -> Vec<Value> {
        let Ok(content) = fs::read_to_string(&self.log_path) else {
            return vec![];
        };
        let mut entries: Vec<LogEntry> = content
            .lines()
            .filter_map(|line| LogEntry::from_ndjson(line.trim()))
            .collect();
        entries.sort_by_key(|entry| std::cmp::Reverse(entry.timestamp));
        if let Some(level_filter) = level {
            entries.retain(|entry| entry.level == level_filter);
        }
        if let Some(source_filter) = source {
            entries.retain(|entry| entry.source == source_filter);
        }
        entries
            .into_iter()
            .skip(offset)
            .take(limit)
            .map(|entry| {
                Value::Obj(vec![
                    ("timestamp".into(), Value::Num(entry.timestamp as f64)),
                    ("level".into(), Value::Str(entry.level)),
                    ("source".into(), Value::Str(entry.source)),
                    ("message".into(), Value::Str(entry.message)),
                ])
            })
            .collect()
    }

    pub fn export(&self, limit: usize) -> Result<String, String> {
        let Ok(content) = fs::read_to_string(&self.log_path) else {
            return Ok(String::new());
        };
        let mut entries: Vec<LogEntry> = content
            .lines()
            .filter_map(|line| LogEntry::from_ndjson(line.trim()))
            .collect();
        entries.sort_by_key(|a| a.timestamp);
        let mut result = String::new();
        for entry in entries.into_iter().take(limit) {
            use std::fmt::Write as _;
            let _ = write!(
                result,
                "[{}] [{}] {}",
                entry.timestamp, entry.level, entry.message
            );
        }
        Ok(result)
    }

    pub fn clear(&self) -> Result<String, String> {
        fs::write(&self.log_path, "").map_err(|e| format!("清空日志失败: {e}"))?;
        Ok("ok".to_string())
    }

    pub fn log_path(&self) -> String {
        self.log_path.to_string_lossy().to_string()
    }
}

impl crate::plugin_runtime::LogStore for LogManager {
    fn record(&self, source: &str, level: &str, message: &str) {
        self.append(level, source, message);
    }
}

fn now_u64() -> u64 {
    use std::time::{SystemTime, UNIX_EPOCH};
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|duration| duration.as_secs())
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn append_and_list() {
        let area = std::env::temp_dir()
            .join("yoruprism_log_test")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let manager = LogManager::new(&area);
            manager.append("INFO", "test", "message 1");
            manager.append("WARN", "test", "message 2");
            manager.append("ERROR", "test", "message 3");

            let entries = manager.list(10, 0, None, None);
            assert_eq!(entries.len(), 3, "应有 3 条日志");

            let infos = manager.list(10, 0, Some("INFO"), None);
            assert_eq!(infos.len(), 1, "只有 1 条 INFO");
        }
        let _ = fs::remove_dir_all(&area);
    }

    #[test]
    fn clear_removes_all() {
        let area = std::env::temp_dir()
            .join("yoruprism_log_clear")
            .to_string_lossy()
            .into_owned();
        let _ = fs::create_dir_all(&area);
        {
            let manager = LogManager::new(&area);
            manager.append("INFO", "test", "msg");
            assert!(manager.clear().is_ok());
            let entries = manager.list(10, 0, None, None);
            assert_eq!(entries.len(), 0, "清空后应为空");
        }
        let _ = fs::remove_dir_all(&area);
    }
}
